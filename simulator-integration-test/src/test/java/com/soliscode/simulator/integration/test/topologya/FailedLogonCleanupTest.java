/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.BootstrapConfig;
import com.soliscode.simulator.connector.ArtioInitiationException;
import com.soliscode.simulator.connector.ArtioMarketConnector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A connector that cannot be made leaves no session at the market
 * (T-0050, F-003 R-05): the sessions of it that had logged on are logged
 * out before the factory method throws, with the bootstrap still open,
 * and the same agent's connector can then be made on the same bootstrap.
 */
final class FailedLogonCleanupTest {

    private static final String AGENT = TopologyAFixture.AGENT1_ID;
    private static final String OE = AGENT + ".OE";
    private static final String MD = AGENT + ".MD";
    /** Short, so a logon to a counterparty that never answers fails quickly. */
    private static final long LOGON_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(3);
    /** Well inside the ten seconds the market waited before T-0050, and the bootstrap stays open throughout. */
    private static final Duration PROMPTLY = Duration.ofSeconds(2);
    /** How long a session must stay absent from the market to count as gone. */
    private static final Duration HOLDS_FOR = Duration.ofSeconds(1);
    private static final int READ_TIMEOUT_MILLIS = 30_000;

    @Nullable private TopologyAFixture fixture;

    @BeforeEach
    void start() {
        fixture = TopologyAFixture.startWithoutConnectors(BootstrapConfig.defaults()
                .withLogonTimeoutNanos(LOGON_TIMEOUT_NANOS).withReconnectPolicy(null));
    }

    @AfterEach
    void stop() {
        final TopologyAFixture f = fixture;
        if (f != null) {
            f.close();
        }
    }

    @Test
    void aFailedMarketDataLogonShouldLogOrderEntryOutAndLetTheAgentTryAgain() throws IOException {
        final TopologyAFixture f = running();
        final long began;
        try (ServerSocket mute = new ServerSocket(0)) {
            began = System.nanoTime();
            assertThatThrownBy(() -> f.createSplitConnector(AGENT, mute.getLocalPort(), (_, _) -> { }))
                    .isInstanceOf(ArtioInitiationException.class)
                    .as("the exception names the logon that failed")
                    .hasMessageContaining(MD);
        }

        assertThat(Duration.ofNanos(System.nanoTime() - began))
                .as("the failure is reported after the logon timeout and the logout, not after a close")
                .isLessThan(Duration.ofNanos(LOGON_TIMEOUT_NANOS).plus(Duration.ofSeconds(5)));
        staysGone("the order-entry session that had logged on was logged out at once",
                () -> f.marketHasOrderEntrySession(OE));

        final ArtioMarketConnector again = f.createSplitConnector(AGENT, f.marketDataPort(), (_, _) -> { });

        assertThat(again.state()).isEqualTo(MarketConnectorState.READY);
        // The market records a session on its own poll thread just after it sends the Logon reply,
        // so a moment after the connector is READY (T-0070).
        Awaitility.await("both sessions at the market").atMost(PROMPTLY)
                .pollInterval(10, TimeUnit.MILLISECONDS)
                .until(() -> f.marketHasOrderEntrySession(OE) && f.marketHasMarketDataSession(MD));
        again.disconnect();
        assertThat(f.awaitLogouts(TimeUnit.SECONDS.toNanos(10))).isTrue();
    }

    @Test
    void aConnectorThatFailsAfterItsLogonsShouldLeaveNoSession() {
        final TopologyAFixture f = running();

        assertThatThrownBy(() -> f.createSplitConnector(AGENT, f.marketDataPort(), new Refusing()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("refused");

        staysGone("order entry logged out", () -> f.marketHasOrderEntrySession(OE));
        staysGone("market data logged out", () -> f.marketHasMarketDataSession(MD));
        final ArtioMarketConnector again = f.createSplitConnector(AGENT, f.marketDataPort(), (_, _) -> { });
        assertThat(again.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void aSharedConnectorThatFailsAfterItsLogonShouldLeaveNoSession() {
        final TopologyAFixture f = running();

        // The market has no port for a shared session; its order-entry port takes one named as an
        // order-entry session, which is all this needs.
        assertThatThrownBy(() -> f.createSharedConnector(OE, f.orderEntryPort(), new Refusing()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("refused");

        staysGone("the one session logged out", () -> f.marketHasOrderEntrySession(OE));
    }

    @Test
    void aFailedSharedLogonShouldLeaveNoConnectionOpen() throws Exception {
        final TopologyAFixture f = running();
        try (ServerSocket mute = new ServerSocket(0)) {
            mute.setSoTimeout(READ_TIMEOUT_MILLIS);
            final CompletableFuture<Boolean> closed = CompletableFuture.supplyAsync(() -> closedByPeer(mute));

            assertThatThrownBy(() -> f.createSharedConnector(AGENT, mute.getLocalPort(), (_, _) -> { }))
                    .isInstanceOf(ArtioInitiationException.class)
                    .hasMessageContaining(AGENT);

            assertThat(closed.get(READ_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS))
                    .as("the connection of the logon that failed was closed, with the bootstrap still open")
                    .isTrue();
        }
    }

    private TopologyAFixture running() {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();
        return f;
    }

    /**
     * The market holds no such session, and goes on holding none for a
     * while: it registers a session a moment after the logon completes,
     * so a single look straight after a failure could miss one left behind.
     */
    private static void staysGone(final String what, final Callable<Boolean> marketHasIt) {
        Awaitility.await(what)
                .pollDelay(Duration.ZERO)
                .during(HOLDS_FOR)
                .atMost(HOLDS_FOR.plus(PROMPTLY))
                .until(() -> !marketHasIt.call());
    }

    /** Accept one connection, say nothing, and report whether the other side closed it. */
    private static boolean closedByPeer(final ServerSocket server) {
        try (Socket socket = server.accept()) {
            socket.setSoTimeout(READ_TIMEOUT_MILLIS);
            final InputStream in = socket.getInputStream();
            final byte[] chunk = new byte[1024];
            while (in.read(chunk) >= 0) {
                // Whatever the session sends (its Logon) is not answered.
            }
            return true;
        } catch (final IOException _) {
            return false;
        }
    }

    /** A mailbox that refuses every event, so that making the connector throws after its logons. */
    private static final class Refusing implements MailboxSink {
        @Override
        public void enqueue(final AgentId target, final Event event) {
            throw new IllegalStateException("refused");
        }
    }
}

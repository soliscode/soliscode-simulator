/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.BootstrapConfig;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.SessionEndpoint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests what the bootstrap puts in the Logon it sends (F-003 R-06).
 * The counterparty is a plain socket that reads what arrives and never
 * answers, so the logon itself times out; the test is about the bytes.
 */
final class ArtioConnectorBootstrapLogonTest {

    private static final int READ_TIMEOUT_MILLIS = 10_000;
    private static final long LOGON_TIMEOUT_NANOS = 1_500_000_000L;

    @Test
    void shouldProposeThirtySecondsUnlessToldOtherwise() throws Exception {
        assertThat(BootstrapConfig.defaults().heartbeatIntervalSeconds()).isEqualTo(30);
        assertThat(logonSentWith(BootstrapConfig.defaults())).contains("|35=A|").contains("|108=30|");
    }

    @Test
    void shouldProposeTheConfiguredHeartbeatInterval() throws Exception {
        assertThat(logonSentWith(BootstrapConfig.defaults().withHeartbeatIntervalSeconds(7)))
                .contains("|35=A|").contains("|108=7|");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 3601})
    void shouldRefuseAHeartbeatIntervalOutOfRange(final int seconds) {
        assertThatThrownBy(() -> BootstrapConfig.defaults().withHeartbeatIntervalSeconds(seconds))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("heartbeatIntervalSeconds");
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -1L})
    void shouldRefuseALogoutTimeoutThatIsNotPositive(final long nanos) {
        assertThatThrownBy(() -> BootstrapConfig.defaults().withLogoutTimeoutNanos(nanos))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("logoutTimeoutNanos");
    }

    @Test
    void shouldWaitFiveSecondsForALogoutUnlessToldOtherwise() {
        assertThat(BootstrapConfig.defaults().logoutTimeoutNanos()).isEqualTo(5_000_000_000L);
        assertThat(BootstrapConfig.defaults().withLogoutTimeoutNanos(250_000_000L).logoutTimeoutNanos())
                .isEqualTo(250_000_000L);
    }

    /** The first message a session sends to a counterparty that says nothing, with SOH shown as a bar. */
    private static String logonSentWith(final BootstrapConfig config) throws Exception {
        try (ServerSocket mute = new ServerSocket(0);
             ArtioConnectorBootstrap bootstrap = new ArtioConnectorBootstrap(
                     config.withLogonTimeoutNanos(LOGON_TIMEOUT_NANOS).withReconnectPolicy(null))) {
            mute.setSoTimeout(READ_TIMEOUT_MILLIS);
            final CompletableFuture<String> received = CompletableFuture.supplyAsync(() -> firstMessage(mute));

            assertThatThrownBy(() -> bootstrap.createSharedConnector(
                    new AgentId("AGENT01"), new FakeKernelHandle(0L), new CapturingMailboxSink(),
                    new SessionEndpoint("127.0.0.1", mute.getLocalPort(), "MARKET")))
                    .as("nothing answers the Logon")
                    .isInstanceOf(RuntimeException.class);

            return received.get(READ_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        }
    }

    private static String firstMessage(final ServerSocket server) {
        final StringBuilder text = new StringBuilder();
        try (Socket socket = server.accept()) {
            socket.setSoTimeout(READ_TIMEOUT_MILLIS);
            final InputStream in = socket.getInputStream();
            final byte[] chunk = new byte[1024];
            // A FIX message ends with its checksum field, tag 10, and an SOH.
            while (text.indexOf("|10=") < 0 || text.charAt(text.length() - 1) != '|') {
                final int read = in.read(chunk);
                if (read < 0) {
                    break;
                }
                text.append(new String(chunk, 0, read, StandardCharsets.US_ASCII).replace('\u0001', '|'));
            }
        } catch (final SocketTimeoutException e) {
            throw new IllegalStateException("no Logon arrived; got: " + text, e);
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }
        return text.toString();
    }
}

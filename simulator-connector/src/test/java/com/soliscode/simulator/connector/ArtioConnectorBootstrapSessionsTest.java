/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.BootstrapConfig;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.SessionEndpoint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The bootstrap's sessions against a FIX counterparty ({@link
 * FakeFixAcceptor}) that logs them on: a connector is {@code READY}
 * once the market answers its check of order entry (F-003 R-18), a FIX
 * 5.0 SP2 market-data session logs on over {@code FIXT.1.1} (R-32), a
 * connector whose check is never answered is refused and its session
 * logged out, or cut when its {@code Logout} is not answered either
 * (T-0050), a logon never answered is given up at the logon timeout,
 * and a dropped session is logged on again (R-10): market data afresh,
 * order entry continuing its numbers, waiting for the market to resend
 * what it missed (T-0082).
 */
final class ArtioConnectorBootstrapSessionsTest {

    private static final long LOGON_TIMEOUT_NANOS = 3_000_000_000L;
    private static final long SHORT_LOGON_TIMEOUT_NANOS = 1_500_000_000L;
    private static final long LONG_LOGON_TIMEOUT_NANOS = 120_000_000_000L;
    private static final long LOGOUT_TIMEOUT_NANOS = 300_000_000L;
    private static final long WAIT_SECONDS = 15L;

    private FakeFixAcceptor market;
    private ArtioConnectorBootstrap bootstrap;

    @BeforeEach
    void setUp() throws Exception {
        market = new FakeFixAcceptor();
    }

    @AfterEach
    void tearDown() throws Exception {
        // The market first: a session it has closed is not waited for as the runtime closes.
        market.close();
        if (bootstrap != null) {
            bootstrap.close();
        }
    }

    @Test
    void aSharedConnectorIsReadyOnceTheMarketAnswersItsCheck() {
        bootstrap = new ArtioConnectorBootstrap(config(LOGON_TIMEOUT_NANOS).withReconnectPolicy(null));

        final ArtioMarketConnector connector = bootstrap.createSharedConnector(new AgentId("AGENT01"),
                new FakeKernelHandle(0L), new CapturingMailboxSink(), endpoint(WireProtocol.FIX_4_4));

        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(market.received("AGENT01", "A")).singleElement()
                .satisfies(logon -> assertThat(FakeFixAcceptor.field(logon, "141")).isEqualTo("Y"));
        assertThat(market.received("AGENT01", "D")).isNotEmpty()
                .allSatisfy(check -> assertThat(FakeFixAcceptor.field(check, "55"))
                        .isEqualTo(ArtioMarketConnector.CHECK_SYMBOL));
    }

    @Test
    void aFix50Sp2MarketDataSessionLogsOnOverFixt() {
        bootstrap = new ArtioConnectorBootstrap(config(LOGON_TIMEOUT_NANOS).withReconnectPolicy(null));

        final ArtioMarketConnector connector = bootstrap.createSplitConnector(new AgentId("AGENT02"),
                new FakeKernelHandle(0L), new CapturingMailboxSink(), endpoint(WireProtocol.FIX_4_4),
                endpoint(WireProtocol.FIX_5_0_SP2));

        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(bootstrap.beginStringOf("AGENT02.OE")).hasValue("FIX.4.4");
        assertThat(bootstrap.beginStringOf("AGENT02.MD")).hasValue("FIXT.1.1");
        assertThat(market.received("AGENT02.MD", "A")).singleElement()
                .satisfies(logon -> assertThat(FakeFixAcceptor.field(logon, "8")).isEqualTo("FIXT.1.1"));
    }

    @Test
    void aConnectorWhoseCheckIsNeverAnsweredIsRefusedAndItsSessionLoggedOut() {
        market.answersChecks(false);
        bootstrap = new ArtioConnectorBootstrap(config(SHORT_LOGON_TIMEOUT_NANOS).withReconnectPolicy(null));

        assertThatThrownBy(() -> bootstrap.createSharedConnector(new AgentId("AGENT03"),
                new FakeKernelHandle(0L), new CapturingMailboxSink(), endpoint(WireProtocol.FIX_4_4)))
                .isInstanceOf(ArtioInitiationException.class)
                .hasMessageContaining("the market answered no check of order entry");

        assertThat(market.received("AGENT03", "5")).as("a Logout").hasSize(1);
    }

    @Test
    void aLogoutTheMarketDoesNotAnswerIsCutAtTheLogoutTimeout() {
        market.answersChecks(false);
        // Market data's Logout is answered, and its connection closed by the market; order entry's is not.
        market.ignoresLogoutFrom("AGENT04.OE");
        bootstrap = new ArtioConnectorBootstrap(config(SHORT_LOGON_TIMEOUT_NANOS).withReconnectPolicy(null));

        assertThatThrownBy(() -> bootstrap.createSplitConnector(new AgentId("AGENT04"),
                new FakeKernelHandle(0L), new CapturingMailboxSink(), endpoint(WireProtocol.FIX_4_4),
                endpoint(WireProtocol.FIX_4_4)))
                .isInstanceOf(ArtioInitiationException.class)
                .hasMessageContaining("the market answered no check of order entry");

        assertThat(market.received("AGENT04.OE", "5")).as("a Logout on order entry").hasSize(1);
        assertThat(market.received("AGENT04.MD", "5")).as("a Logout on market data").hasSize(1);
        assertThat(FakeFixAcceptor.await(() -> market.closedByPeer("AGENT04.OE"), WAIT_SECONDS))
                .as("order entry's connection closed by the simulator").isTrue();
    }

    @Test
    void aLogonTheMarketNeverAnswersIsGivenUpAtTheLogonTimeout() {
        market.answersLogons(false);
        bootstrap = new ArtioConnectorBootstrap(config(SHORT_LOGON_TIMEOUT_NANOS).withReconnectPolicy(null));

        assertThatThrownBy(() -> bootstrap.createSharedConnector(new AgentId("AGENT05"),
                new FakeKernelHandle(0L), new CapturingMailboxSink(), endpoint(WireProtocol.FIX_4_4)))
                .isInstanceOf(ArtioInitiationException.class)
                .hasMessageContaining("Logon did not complete within");
        assertThat(market.received("AGENT05", "A")).hasSize(1);
    }

    @Test
    void aLogonInProgressIsGivenUpWhenTheBootstrapCloses() throws Exception {
        market.answersLogons(false);
        bootstrap = new ArtioConnectorBootstrap(config(LONG_LOGON_TIMEOUT_NANOS).withReconnectPolicy(null));
        final CompletableFuture<ArtioMarketConnector> making = CompletableFuture.supplyAsync(() ->
                bootstrap.createSharedConnector(new AgentId("AGENT09"), new FakeKernelHandle(0L),
                        new CapturingMailboxSink(), endpoint(WireProtocol.FIX_4_4)));
        assertThat(FakeFixAcceptor.await(() -> !market.received("AGENT09", "A").isEmpty(), WAIT_SECONDS)).isTrue();

        bootstrap.close();

        // Long before the logon timeout: the wait for the logon ended with the runtime.
        assertThatThrownBy(() -> making.get(WAIT_SECONDS, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause().isInstanceOf(ArtioInitiationException.class)
                .hasMessageContaining("Logon did not complete within");
    }

    @Test
    void aDroppedMarketDataSessionIsLoggedOnAfreshAndOrderEntryLeftAlone() {
        bootstrap = new ArtioConnectorBootstrap(config(LOGON_TIMEOUT_NANOS));
        final ArtioMarketConnector connector = bootstrap.createSplitConnector(new AgentId("AGENT06"),
                new FakeKernelHandle(0L), new CapturingMailboxSink(), endpoint(WireProtocol.FIX_4_4),
                endpoint(WireProtocol.FIX_4_4));

        market.drop("AGENT06.MD");

        assertThat(FakeFixAcceptor.await(() -> market.received("AGENT06.MD", "A").size() == 2
                && connector.state() == MarketConnectorState.READY, WAIT_SECONDS)).as("logged on again").isTrue();
        assertThat(market.received("AGENT06.MD", "A")).allSatisfy(
                logon -> assertThat(FakeFixAcceptor.field(logon, "141")).isEqualTo("Y"));
        assertThat(market.received("AGENT06.OE", "A")).as("order entry stayed up").hasSize(1);
    }

    @Test
    void aDroppedOrderEntrySessionContinuesItsNumbersAndWaitsForWhatItMissed() {
        bootstrap = new ArtioConnectorBootstrap(config(LOGON_TIMEOUT_NANOS));
        final ArtioMarketConnector connector = bootstrap.createSharedConnector(new AgentId("AGENT07"),
                new FakeKernelHandle(0L), new CapturingMailboxSink(), endpoint(WireProtocol.FIX_4_4));
        final int checksBefore = market.received("AGENT07", "D").size();
        // The market sent three messages while the session was down.
        market.skipsOnNextContinuedLogon(3);

        market.drop("AGENT07");

        assertThat(FakeFixAcceptor.await(() -> market.received("AGENT07", "A").size() == 2
                && connector.state() == MarketConnectorState.READY, WAIT_SECONDS)).as("logged on again").isTrue();
        final String again = market.received("AGENT07", "A").get(1);
        assertThat(FakeFixAcceptor.field(again, "141")).as("no reset: the numbers continue").isNotEqualTo("Y");
        assertThat(Integer.parseInt(String.valueOf(FakeFixAcceptor.field(again, "34")))).isGreaterThan(1);
        assertThat(market.received("AGENT07", "2")).as("a ResendRequest for what was missed").isNotEmpty();
        assertThat(market.received("AGENT07", "D")).as("order entry checked again").hasSizeGreaterThan(checksBefore);
    }

    @Test
    void aContinuedOrderEntrySessionIsUsedWhenWhatItMissedIsNotResentWithinTheLogonTimeout() {
        bootstrap = new ArtioConnectorBootstrap(config(SHORT_LOGON_TIMEOUT_NANOS));
        final ArtioMarketConnector connector = bootstrap.createSharedConnector(new AgentId("AGENT08"),
                new FakeKernelHandle(0L), new CapturingMailboxSink(), endpoint(WireProtocol.FIX_4_4));
        market.skipsOnNextContinuedLogon(3);
        market.answersResendRequests(false);

        market.drop("AGENT08");

        assertThat(FakeFixAcceptor.await(() -> market.received("AGENT08", "A").size() == 2
                && !market.received("AGENT08", "2").isEmpty(), WAIT_SECONDS)).as("asked for what it missed").isTrue();
        final int checksBefore = market.received("AGENT08", "D").size();
        assertThat(FakeFixAcceptor.await(() -> market.received("AGENT08", "D").size() > checksBefore, WAIT_SECONDS))
                .as("order entry checked on the session all the same").isTrue();
        assertThat(connector.state()).isNotEqualTo(MarketConnectorState.FAILED);
    }

    private static BootstrapConfig config(final long logonTimeoutNanos) {
        return BootstrapConfig.defaults()
                .withLibraries(1)
                .withLogonTimeoutNanos(logonTimeoutNanos)
                .withLogoutTimeoutNanos(LOGOUT_TIMEOUT_NANOS)
                .withReconnectPolicy(new ReconnectPolicy(50_000_000L, 200_000_000L, 0));
    }

    private SessionEndpoint endpoint(final WireProtocol protocol) {
        return new SessionEndpoint("127.0.0.1", market.port(), "MARKET", protocol);
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.BootstrapConfig;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.SessionEndpoint;
import com.soliscode.simulator.connector.fixp.sbe.oe.generated.NewOrderSingleDecoder;

import static com.soliscode.simulator.connector.FixpSessionMessages.ESTABLISH;
import static com.soliscode.simulator.connector.FixpSessionMessages.NEGOTIATE;
import static com.soliscode.simulator.connector.FixpSessionMessages.TERMINATE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F-003 R-33: a connector whose order entry is a FIXP session and whose
 * market data is FIX, made by the bootstrap against a scripted FIXP
 * acceptor and a FIX counterparty: {@code READY} once its check (on {@code
 * SIM-OE-CHECK}) is answered, re-established after a drop, ended with
 * {@code Terminate} on {@code disconnect()} and when it cannot be made, and
 * refused where FIXP cannot go.
 */
final class ArtioConnectorBootstrapFixpTest {

    private static final long LOGON_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(3L);
    private static final long LOGOUT_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(300L);
    private static final long WAIT_SECONDS = 15L;

    private ScriptedFixpAcceptor orderEntry;
    private FakeFixAcceptor marketData;
    private ArtioConnectorBootstrap bootstrap;

    @BeforeEach
    void setUp() throws Exception {
        orderEntry = new ScriptedFixpAcceptor();
        marketData = new FakeFixAcceptor();
    }

    @AfterEach
    void tearDown() throws Exception {
        orderEntry.close();
        marketData.close();
        if (bootstrap != null) {
            bootstrap.close();
        }
    }

    @Test
    void aFixpConnectorIsReadyOnceItsCheckIsAnsweredAndEndsWithTerminateOnDisconnect() {
        bootstrap = new ArtioConnectorBootstrap(config().withReconnectPolicy(null));

        final ArtioMarketConnector connector = create("AGENT01");

        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(orderEntry.application(OeSbeV1Codec.NEW_ORDER_SINGLE)).isNotEmpty().allSatisfy(check ->
                assertThat(new NewOrderSingleDecoder().wrap(check.buffer(), check.block(), check.blockLength, 1)
                        .symbol()).isEqualTo("SIM-OE-CHECK"));
        assertThat(bootstrap.fixpCounters().negotiations()).isEqualTo(1L);
        assertThat(bootstrap.beginStringOf("AGENT01.MD")).hasValue("FIX.4.4");

        connector.disconnect();

        assertThat(bootstrap.awaitLogouts()).isTrue();
        assertThat(orderEntry.session(TERMINATE)).singleElement()
                .satisfies(t -> assertThat(t.terminateReason()).isEqualTo("Finished"));
        assertThat(FakeFixAcceptor.await(() -> connector.state() == MarketConnectorState.STOPPED, WAIT_SECONDS))
                .isTrue();
    }

    @Test
    void aDroppedFixpSessionIsEstablishedAgainWithTheSameSessionId() {
        bootstrap = new ArtioConnectorBootstrap(config());
        final ArtioMarketConnector connector = create("AGENT02");

        assertThat(connector.dropConnection()).isTrue();

        assertThat(FakeFixAcceptor.await(() -> orderEntry.session(ESTABLISH).size() == 2
                && connector.state() == MarketConnectorState.READY, WAIT_SECONDS)).as("up again").isTrue();
        assertThat(orderEntry.session(NEGOTIATE)).hasSize(1);
        assertThat(bootstrap.fixpCounters().establishments()).isEqualTo(2L);
        assertThat(orderEntry.session(ESTABLISH).get(1).uuidMsb())
                .isEqualTo(orderEntry.session(ESTABLISH).get(0).uuidMsb());
    }

    @Test
    void aReconnectLeavesAFixpSessionThatIsStillOpenAlone() {
        bootstrap = new ArtioConnectorBootstrap(config());
        final ArtioMarketConnector connector = create("AGENT07");
        orderEntry.send(ScriptedFixpAcceptor.finishedSending(orderEntry.sessionMsb(), orderEntry.sessionLsb(),
                orderEntry.nextOut() + 2L));
        orderEntry.awaitSession(FixpSessionMessages.RETRANSMIT_REQUEST, 0);

        marketData.drop("AGENT07.MD");

        assertThat(FakeFixAcceptor.await(() -> marketData.received("AGENT07.MD", "A").size() == 2, WAIT_SECONDS))
                .as("market data logged on again").isTrue();
        assertThat(orderEntry.session(ESTABLISH)).as("the finishing FIXP session left alone").hasSize(1);
        assertThat(orderEntry.connections()).isEqualTo(1);
        assertThat(connector.state()).isNotEqualTo(MarketConnectorState.FAILED);
    }

    @Test
    void aFinishingFixpSessionDoesNotUseUpTheReconnectBudgetAndANewSessionFollowsTheFinish() {
        bootstrap = new ArtioConnectorBootstrap(config()
                .withReconnectPolicy(new ReconnectPolicy(50_000_000L, 200_000_000L, 1)));
        final ArtioMarketConnector connector = create("AGENT08");
        final long checks = orderEntry.nextOut() - 1L;
        orderEntry.send(ScriptedFixpAcceptor.finishedSending(orderEntry.sessionMsb(), orderEntry.sessionLsb(),
                checks + 2L));
        final ScriptedFixpAcceptor.Frame request = orderEntry.awaitSession(FixpSessionMessages.RETRANSMIT_REQUEST, 0);

        marketData.drop("AGENT08.MD");
        assertThat(FakeFixAcceptor.await(() -> marketData.received("AGENT08.MD", "A").size() == 2, WAIT_SECONDS))
                .isTrue();
        java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(600L));
        assertThat(connector.state()).as("one attempt allowed, none used by the finish")
                .isNotEqualTo(MarketConnectorState.FAILED);

        orderEntry.send(ScriptedFixpAcceptor.retransmission(orderEntry.sessionMsb(), orderEntry.sessionLsb(),
                request.requestTimestamp(), request.requestFrom(), request.requestCount()));
        for (long n = request.requestFrom(); n < request.requestFrom() + request.requestCount(); n++) {
            orderEntry.send(FixpSessionTest.report(n));
        }
        orderEntry.awaitSession(FixpSessionMessages.FINISHED_RECEIVING, 0);
        orderEntry.answersTerminate(false);
        orderEntry.send(ScriptedFixpAcceptor.terminate(orderEntry.sessionMsb(), orderEntry.sessionLsb(),
                com.soliscode.simulator.connector.fixp.sbe.session.generated.TerminationCode.Finished, "Finished"));

        assertThat(FakeFixAcceptor.await(() -> orderEntry.session(NEGOTIATE).size() == 2
                && connector.state() == MarketConnectorState.READY, WAIT_SECONDS)).as("a new session").isTrue();
    }

    @Test
    void aFinishThatEndsWhileThePausingAttemptLogsMarketDataOnStillLeadsToANewSession() {
        bootstrap = new ArtioConnectorBootstrap(config()
                .withReconnectPolicy(new ReconnectPolicy(50_000_000L, 200_000_000L, 1)));
        final ArtioMarketConnector connector = create("AGENT09");
        final long checks = orderEntry.nextOut() - 1L;
        orderEntry.send(ScriptedFixpAcceptor.finishedSending(orderEntry.sessionMsb(), orderEntry.sessionLsb(),
                checks + 2L));
        final ScriptedFixpAcceptor.Frame request = orderEntry.awaitSession(FixpSessionMessages.RETRANSMIT_REQUEST, 0);
        final java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean();
        marketData.holdLogonsUntil(finished::get);

        marketData.drop("AGENT09.MD");
        assertThat(FakeFixAcceptor.await(() -> marketData.received("AGENT09.MD", "A").size() == 2, WAIT_SECONDS))
                .as("the attempt's market-data Logon, held").isTrue();
        orderEntry.send(ScriptedFixpAcceptor.retransmission(orderEntry.sessionMsb(), orderEntry.sessionLsb(),
                request.requestTimestamp(), request.requestFrom(), request.requestCount()));
        for (long n = request.requestFrom(); n < request.requestFrom() + request.requestCount(); n++) {
            orderEntry.send(FixpSessionTest.report(n));
        }
        orderEntry.awaitSession(FixpSessionMessages.FINISHED_RECEIVING, 0);
        orderEntry.answersTerminate(false);
        orderEntry.send(ScriptedFixpAcceptor.terminate(orderEntry.sessionMsb(), orderEntry.sessionLsb(),
                com.soliscode.simulator.connector.fixp.sbe.session.generated.TerminationCode.Finished, "Finished"));
        assertThat(orderEntry.awaitClosed(0)).as("the finish closed during the attempt").isTrue();
        java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(200L));
        finished.set(true);

        assertThat(FakeFixAcceptor.await(() -> orderEntry.session(NEGOTIATE).size() == 2
                && connector.state() == MarketConnectorState.READY, WAIT_SECONDS)).as("a new session").isTrue();
        marketData.holdLogonsUntil(null);
    }

    @Test
    void aConnectorThatCannotBeMadeEndsItsFixpSession() {
        orderEntry.answersChecks(false);
        bootstrap = new ArtioConnectorBootstrap(config().withReconnectPolicy(null)
                .withLogonTimeoutNanos(TimeUnit.MILLISECONDS.toNanos(1_500L)));

        assertThatThrownBy(() -> create("AGENT03")).isInstanceOf(ArtioInitiationException.class)
                .hasMessageContaining("the market answered no check of order entry");

        assertThat(orderEntry.session(TERMINATE)).singleElement()
                .satisfies(t -> assertThat(t.terminateCode()).isZero());
        assertThat(orderEntry.awaitClosed(0)).isTrue();
    }

    @Test
    void aFixpSessionWhoseTerminateIsNotAnsweredIsClosedAtTheLogoutTimeout() {
        orderEntry.answersChecks(false);
        orderEntry.answersTerminate(false);
        bootstrap = new ArtioConnectorBootstrap(config().withReconnectPolicy(null)
                .withLogonTimeoutNanos(TimeUnit.MILLISECONDS.toNanos(1_500L)));

        assertThatThrownBy(() -> create("AGENT04")).isInstanceOf(ArtioInitiationException.class);

        assertThat(orderEntry.awaitClosed(0)).isTrue();
    }

    @Test
    void statusRequestsOnAFixpOrderEntrySessionAreRefused() {
        bootstrap = new ArtioConnectorBootstrap(config().withTradingStatusRequests(TradingStatusRequests.ORDER_ENTRY));

        assertThatThrownBy(() -> create("AGENT05")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requests for trading status cannot go on the order-entry session of AGENT05");
        assertThat(orderEntry.connections()).isZero();
    }

    @Test
    void fixpIsRefusedForASharedSessionAndForMarketData() {
        bootstrap = new ArtioConnectorBootstrap(config());

        assertThatThrownBy(() -> bootstrap.createSharedConnector(new AgentId("AGENT06"), new FakeKernelHandle(0L),
                new CapturingMailboxSink(), fixpEndpoint())).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("serves order entry alone");
        assertThatThrownBy(() -> bootstrap.createSplitConnector(new AgentId("AGENT06"), new FakeKernelHandle(0L),
                new CapturingMailboxSink(), fixpEndpoint(), fixpEndpoint()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("fixp-1.1 serves no market data");
    }

    @Test
    void anEndpointHasFixpSettingsExactlyWhenItIsFixp() {
        assertThatThrownBy(() -> new SessionEndpoint("127.0.0.1", 1, "", WireProtocol.FIXP_1_1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("needs its FIXP settings");
        assertThatThrownBy(() -> new SessionEndpoint("127.0.0.1", 1, "M", WireProtocol.FIX_4_4,
                new FixpSettings("oe-sbe-v1"))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("takes no FIXP settings");
        assertThat(fixpEndpoint().fixp()).isEqualTo(new FixpSettings("oe-sbe-v1", Duration.ofSeconds(10)));
    }

    @Test
    void theFixpSettingsAreChecked() {
        assertThatThrownBy(() -> new FixpSettings("pillar")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no FIXP application schema pillar; it has oe-sbe-v1");
        assertThatThrownBy(() -> new FixpSettings("oe-sbe-v1", Duration.ofMillis(99)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FixpSettings("oe-sbe-v1", Duration.ofHours(2)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FixpSettings("oe-sbe-v1", Duration.ofNanos(100_000_001L)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new FixpSettings("oe-sbe-v1").applicationSchema()).isSameAs(OeSbeV1Application.INSTANCE);
    }

    @Test
    void theFixpConfigurationIsChecked() {
        final BootstrapConfig defaults = BootstrapConfig.defaults();
        assertThat(defaults.fixpIoThreads()).isEqualTo(2);
        assertThat(defaults.fixpSendBufferBytes()).isEqualTo(256 * 1_024);
        assertThat(defaults.fixpRetransmitBatch()).isEqualTo(1_000);
        assertThat(defaults.withFixpSendBufferBytes(70_000).fixpSendBufferBytes()).isEqualTo(70_000);
        assertThat(defaults.withFixpRetransmitBatch(5).fixpRetransmitBatch()).isEqualTo(5);
        assertThatThrownBy(() -> defaults.withFixpIoThreads(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> defaults.withFixpIoThreads(65)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> defaults.withFixpSendBufferBytes(1_024)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> defaults.withFixpRetransmitBatch(0)).isInstanceOf(IllegalArgumentException.class);
    }

    private ArtioMarketConnector create(final String agent) {
        return bootstrap.createSplitConnector(new AgentId(agent), new FakeKernelHandle(0L),
                new CapturingMailboxSink(), fixpEndpoint(),
                new SessionEndpoint("127.0.0.1", marketData.port(), "MARKET", WireProtocol.FIX_4_4));
    }

    private SessionEndpoint fixpEndpoint() {
        return SessionEndpoint.fixp("127.0.0.1", orderEntry.port(), new FixpSettings("oe-sbe-v1"));
    }

    private static BootstrapConfig config() {
        return BootstrapConfig.defaults()
                .withLibraries(1)
                .withFixpIoThreads(1)
                .withLogonTimeoutNanos(LOGON_TIMEOUT_NANOS)
                .withLogoutTimeoutNanos(LOGOUT_TIMEOUT_NANOS)
                .withTradingStatusRequests(TradingStatusRequests.MARKET_DATA)
                .withReconnectPolicy(new ReconnectPolicy(50_000_000L, 200_000_000L, 0));
    }
}

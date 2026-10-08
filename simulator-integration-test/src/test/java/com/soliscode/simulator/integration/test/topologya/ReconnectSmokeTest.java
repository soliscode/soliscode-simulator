package com.soliscode.simulator.integration.test.topologya;

import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ConnectorNotReadyException;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.BootstrapConfig;
import com.soliscode.simulator.connector.ArtioMarketConnector;
import com.soliscode.simulator.connector.ReconnectPolicy;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Reconnect smoke (F-004 / T-0022). The market drops the agent's live
 * order-entry session; the connector must notice, go {@code DEGRADED},
 * re-establish the session by itself under its {@link ReconnectPolicy},
 * return to {@code READY}, and carry orders again — all without the
 * agent being stopped.
 */
final class ReconnectSmokeTest {

    private static final long INITIAL_BACKOFF_MS = 500L;
    private static final long MAX_BACKOFF_MS = 2_000L;
    private static final int MAX_ATTEMPTS = 5;
    private static final ReconnectPolicy POLICY = new ReconnectPolicy(
            TimeUnit.MILLISECONDS.toNanos(INITIAL_BACKOFF_MS),
            TimeUnit.MILLISECONDS.toNanos(MAX_BACKOFF_MS),
            MAX_ATTEMPTS);
    /// Budget for the first attempt: its backoff, plus generous room for the
    /// FIX logon round-trip on a loaded build machine.
    private static final long FIRST_ATTEMPT_BUDGET_MS = INITIAL_BACKOFF_MS + 5_000L;
    private static final long ORDER_QTY = 100L;
    /// Nothing else quotes in this test, so a buy at this price rests.
    private static final long RESTING_PRICE_TICKS = 50L;
    private static final String OE_COMP_ID = TopologyAFixture.AGENT1_ID + ".OE";

    @Nullable private TopologyAFixture fixture;

    @BeforeEach
    void start() {
        fixture = TopologyAFixture.start(BootstrapConfig.defaults().withReconnectPolicy(POLICY));
    }

    @AfterEach
    void stop() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    void connectorReconnectsAfterMarketDropsOrderEntrySession() {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();
        final ArtioMarketConnector connector = f.connector1();
        final ReconnectProbeAgent agent = new ReconnectProbeAgent(
                new AgentId(TopologyAFixture.AGENT1_ID), connector,
                TopologyAFixture.INSTRUMENT, ORDER_QTY, RESTING_PRICE_TICKS);
        f.register(agent);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);

        // The venue logs the client out and closes the connection, mid-run.
        final long droppedAt = System.nanoTime();
        assertThat(f.dropSessionFromMarket(OE_COMP_ID)).as("market had a live OE session to drop").isTrue();

        // 1. The drop is noticed: the agent is told the connector is DEGRADED...
        Awaitility.await("agent told DEGRADED")
                .atMost(5, TimeUnit.SECONDS)
                .pollInterval(10, TimeUnit.MILLISECONDS)
                .until(() -> agent.sessionStates().contains(MarketConnectorState.DEGRADED.name()));

        // 2. ...and a submit in that window is refused, not queued.
        Awaitility.await("submit attempted while DEGRADED")
                .atMost(5, TimeUnit.SECONDS)
                .pollInterval(10, TimeUnit.MILLISECONDS)
                .until(() -> agent.submitFailureWhileDegraded() != null
                        || agent.unexpectedlyAcceptedWhileDegraded() != null);
        assertThat(agent.unexpectedlyAcceptedWhileDegraded()).as("order accepted while DEGRADED").isNull();
        final ConnectorNotReadyException refused = agent.submitFailureWhileDegraded();
        assertThat(refused).isNotNull();
        assertThat(refused.observedState()).isEqualTo(MarketConnectorState.DEGRADED);

        // 3. The connector re-establishes the session by itself, on the first
        //    attempt its policy allows.
        Awaitility.await("connector READY again")
                .atMost(FIRST_ATTEMPT_BUDGET_MS, TimeUnit.MILLISECONDS)
                .pollInterval(10, TimeUnit.MILLISECONDS)
                .until(() -> connector.state() == MarketConnectorState.READY);
        final long downMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - droppedAt);
        assertThat(downMs).as("no reconnect before the initial backoff").isGreaterThanOrEqualTo(INITIAL_BACKOFF_MS);

        // 4. The new session carries orders: the agent's post-reconnect order
        //    is acknowledged by the market.
        Awaitility.await("post-reconnect order acknowledged")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> acknowledged(agent));
        assertThat(agent.sessionStates())
                .as("states delivered to the agent")
                .containsSubsequence(MarketConnectorState.DEGRADED.name(), MarketConnectorState.READY.name());
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(f.connector2().state()).as("other agent unaffected").isEqualTo(MarketConnectorState.READY);
    }

    private static boolean acknowledged(final ReconnectProbeAgent agent) {
        final ClOrdId id = agent.orderAfterReconnect();
        return id != null && agent.reports().stream()
                .anyMatch(r -> r.clOrdId().equals(id) && r.execType() == ExecType.NEW);
    }
}

package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.awaitility.core.ConditionTimeoutException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ConnectorNotReadyException;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.agents.core.NoiseAgent;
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
 *
 * <p>A second test drops the market-data session instead and checks
 * that the agent's subscription is restored with it (T-0028).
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
    /// How long an order sent after the reconnect may go unanswered before it is sent again: the
    /// market can lose one sent in the moments after a logon, without a reject (T-0075).
    private static final long ANSWER_WAIT_MS = 3_000L;
    /// Sends of the post-reconnect order, the first included.
    private static final int MAX_SENDS = 3;
    private static final long ORDER_QTY = 100L;
    /// Nothing else quotes in this test, so a buy at this price rests.
    private static final long RESTING_PRICE_TICKS = 50L;
    private static final int MD_DEPTH = 5;
    /// Budget for restoring a subscription: the reconnect backoff, a re-send
    /// after the default 2 s confirmation timeout, and room for logons and
    /// snapshots.
    private static final long RESTORE_BUDGET_MS = 10_000L;
    private static final String OE_COMP_ID = TopologyAFixture.AGENT1_ID + ".OE";
    private static final String MD_COMP_ID = TopologyAFixture.AGENT1_ID + ".MD";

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
        //    is acknowledged by the market. One sent in the moments after the
        //    logon can be lost without a reject, as the market documents; it is
        //    then sent again, as a client should, and any acknowledgement shows
        //    the session works (T-0075).
        Awaitility.await("post-reconnect order sent")
                .atMost(5, TimeUnit.SECONDS)
                .pollInterval(10, TimeUnit.MILLISECONDS)
                .until(() -> !agent.ordersAfterReconnect().isEmpty());
        for (int sends = 1; !awaitAcknowledged(agent) && sends < MAX_SENDS; sends++) {
            agent.resubmit();
        }
        assertThat(acknowledged(agent)).as("one of %s acknowledged", agent.ordersAfterReconnect()).isTrue();
        assertThat(agent.sessionStates())
                .as("states delivered to the agent")
                .containsSubsequence(MarketConnectorState.DEGRADED.name(), MarketConnectorState.READY.name());
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(f.connector2().state()).as("other agent unaffected").isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void marketDataSubscriptionIsRestoredAfterMarketDataSessionDrops() {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();
        final ArtioMarketConnector connector = f.connector1();
        // Agent 1 subscribes once, from onStart, and never again. The scheduler
        // is not run, so neither agent trades by itself.
        final NoiseAgent subscriber = new NoiseAgent(
                new AgentId(TopologyAFixture.AGENT1_ID), connector, new Random(1L), 1.0, 1L,
                TopologyAFixture.INSTRUMENT, ORDER_QTY, RESTING_PRICE_TICKS,
                new MarketDataSubscriptionRequest(
                        List.of(TopologyAFixture.INSTRUMENT), MD_DEPTH, /* includeTrades */ false,
                        /* incremental */ false));
        final NoiseAgent quoter = new NoiseAgent(
                new AgentId(TopologyAFixture.AGENT2_ID), f.connector2(), new Random(2L), 1.0, 1L,
                TopologyAFixture.INSTRUMENT, ORDER_QTY, RESTING_PRICE_TICKS);
        f.register(subscriber);
        f.register(quoter);

        Awaitility.await("initial snapshot from the original subscription")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> subscriber.receivedMarketData() >= 1L);

        final long eventsBeforeDrop = subscriber.receivedMarketData();

        // The venue logs the client out of its market-data session, mid-run.
        assertThat(f.dropMarketDataSessionFromMarket(MD_COMP_ID))
                .as("market had a live MD session to drop").isTrue();
        Awaitility.await("connector DEGRADED")
                .atMost(5, TimeUnit.SECONDS)
                .pollInterval(5, TimeUnit.MILLISECONDS)
                .until(() -> connector.state() == MarketConnectorState.DEGRADED);
        // READY means more than a re-established session here: the connector
        // reports it only once market data has arrived on the restored
        // subscription. Before the market's release 1.0.4 it could lose a
        // request sent straight after logon, and the connector sent it again
        // after its confirmation timeout; the budget still covers a re-send.
        Awaitility.await("connector READY again, subscription confirmed")
                .atMost(RESTORE_BUDGET_MS, TimeUnit.MILLISECONDS)
                .pollInterval(10, TimeUnit.MILLISECONDS)
                .until(() -> connector.state() == MarketConnectorState.READY);
        final long eventsBeforeQuote = subscriber.receivedMarketData();
        assertThat(eventsBeforeQuote).as("market data received after the reconnect").isGreaterThan(eventsBeforeDrop);

        // Change the book. Only a live subscription on the new session can
        // tell agent 1, and the agent has not subscribed again.
        f.connector2().submit(new Order(
                TopologyAFixture.INSTRUMENT, Side.BUY, OrderType.LIMIT, TimeInForce.DAY,
                ORDER_QTY, RESTING_PRICE_TICKS, null));

        Awaitility.await("book change delivered on the restored subscription")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> showsBid(subscriber.lastMarketData()));
        assertThat(subscriber.receivedMarketData()).isGreaterThanOrEqualTo(eventsBeforeQuote);
        assertThat(f.inboundDecodeFailures()).as("inbound messages that failed to decode").isZero();
    }

    private static boolean showsBid(final @Nullable MarketDataEvent event) {
        return event != null
                && event.bids().contains(new MarketDataEvent.DepthLevel(RESTING_PRICE_TICKS, ORDER_QTY));
    }

    /** Whether an order sent after the reconnect is acknowledged within {@link #ANSWER_WAIT_MS}. */
    private static boolean awaitAcknowledged(final ReconnectProbeAgent agent) {
        try {
            Awaitility.await("post-reconnect order acknowledged")
                    .atMost(ANSWER_WAIT_MS, TimeUnit.MILLISECONDS)
                    .pollInterval(50, TimeUnit.MILLISECONDS)
                    .until(() -> acknowledged(agent));
            return true;
        } catch (final ConditionTimeoutException e) {
            return false;
        }
    }

    private static boolean acknowledged(final ReconnectProbeAgent agent) {
        final List<ClOrdId> sent = agent.ordersAfterReconnect();
        return agent.reports().stream()
                .anyMatch(r -> sent.contains(r.clOrdId()) && r.execType() == ExecType.NEW);
    }
}

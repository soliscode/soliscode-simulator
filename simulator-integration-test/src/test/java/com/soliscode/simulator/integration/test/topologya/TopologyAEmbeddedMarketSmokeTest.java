/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agents.core.NoiseAgent;
import com.soliscode.simulator.connector.ArtioMarketConnector;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Topology A embedded-market smoke (F-004 / T-0018, tightened in T-0019).
 * First real end-to-end FIX 4.4 round-trip between the simulator and
 * the sibling market — both running inside this JVM — that also
 * exercises the matching engine.
 *
 * <p>Two {@link NoiseAgent}s ({@code SIM_AGENT1}, {@code SIM_AGENT2})
 * each open an OE+MD FIX session pair against the embedded market and
 * submit random-direction LIMIT orders at the same {@code AAPL} price.
 * Random sides at one price mean fills are practically guaranteed. The
 * market's self-match prevention does not interfere: it keys on the
 * order's account, and these orders carry none. The market state
 * is explicitly opened by {@link TopologyAFixture#start()} so the
 * matching engine accepts orders instead of returning
 * {@code REJECTED("Market not open for trading")}.
 *
 * <p>Both agents also subscribe to {@code AAPL} market data on their MD
 * session (T-0020): agent 1 in full-refresh mode (35=W), agent 2 in
 * incremental mode (35=X). The orders the agents rest and match move
 * the book, so each agent must see decoded {@link MarketDataEvent}s.
 *
 * <p>The cancel / cancel-replace smokes (T-0021) instead drive a single
 * {@link ScriptedAmendAgent} that rests a LIMIT buy well below any
 * offer, then cancels or replaces it, and assert on the market's
 * confirmation. Two more have the market reject a cancel and a replace
 * for an order it has never seen.
 *
 * <p>The self-match smoke (T-0023) has one agent cross its own resting
 * order with both orders on one account, and asserts the market cancels
 * both and neither trades. Every smoke also ends by asserting that no
 * inbound message failed to decode.
 *
 * <p>Market, Artio runtime, kernel, and connectors come from {@link
 * TopologyAFixture}, which also owns the F-004 R-10 teardown order.
 */
final class TopologyAEmbeddedMarketSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(TopologyAEmbeddedMarketSmokeTest.class);
    /// Under the connector's logout timeout of five seconds.
    private static final long WITHIN_LOGOUT_TIMEOUT_NANOS = 4_000_000_000L;

    private static final String INSTRUMENT = TopologyAFixture.INSTRUMENT;
    private static final long ORDER_QTY = 100L;
    /// AAPL's tick is 0.01 in the fixture YAML, so 100 ticks go to the
    /// market as 1.00. Both agents use the same price so their
    /// random-side orders cross.
    private static final long ORDER_PRICE_TICKS = 100L;
    private static final int MD_DEPTH = 5;
    /// Far below ORDER_PRICE_TICKS, and nothing else quotes in the amend
    /// smokes, so a buy at this price rests instead of matching.
    private static final long RESTING_PRICE_TICKS = 50L;
    private static final long REPLACEMENT_QTY = 150L;
    private static final String SELF_MATCH_ACCOUNT = "SIM_ACCT1";
    private static final int SELF_MATCH_ACCOUNT_ID = 7001;
    /// FIX 4.4 `CxlRejReason (102) = 1`, unknown order.
    private static final int CXL_REJ_UNKNOWN_ORDER = 1;

    @Nullable private TopologyAFixture fixture;
    @Nullable private NoiseAgent agent1;
    @Nullable private NoiseAgent agent2;

    @BeforeEach
    void startMarketAndConnectors() {
        fixture = TopologyAFixture.start();
    }

    /** Registers the two crossing, market-data-subscribed noise agents. */
    private void registerNoiseAgents() {
        agent1 = new NoiseAgent(
                new AgentId(TopologyAFixture.AGENT1_ID), fixture().connector1(),
                new Random(42L),
                /* arrivalRateHz */ 20.0,
                /* stopAfterWakeups */ 50L,
                INSTRUMENT, ORDER_QTY, ORDER_PRICE_TICKS,
                new MarketDataSubscriptionRequest(
                        List.of(INSTRUMENT), MD_DEPTH, /* includeTrades */ true, /* incremental */ false));
        agent2 = new NoiseAgent(
                new AgentId(TopologyAFixture.AGENT2_ID), fixture().connector2(),
                new Random(99L),
                20.0,
                50L,
                INSTRUMENT, ORDER_QTY, ORDER_PRICE_TICKS,
                new MarketDataSubscriptionRequest(
                        List.of(INSTRUMENT), MD_DEPTH, /* includeTrades */ true, /* incremental */ true));
        fixture().register(agent1);
        fixture().register(agent2);
    }

    /**
     * F-003 R-09: disconnecting sends a Logout on each session, the
     * market answers, and the sessions close on that answer. The wait
     * allowed here is shorter than the connector's logout timeout, so a
     * session closed in time was closed by the market's answer and not
     * by the timeout.
     */
    @Test
    void disconnectLogsOutAndTheMarketAnswers() {
        final TopologyAFixture f = fixture();
        final ArtioMarketConnector connector = f.connector1();
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);

        final long started = System.nanoTime();
        connector.disconnect();
        final boolean closed = f.awaitLogouts(WITHIN_LOGOUT_TIMEOUT_NANOS);
        final long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        LOG.info("Logout smoke: both sessions closed={} after {} ms", closed, tookMillis);

        assertThat(closed).as("both sessions closed before the logout timeout, after %d ms", tookMillis).isTrue();
        Awaitility.await("connector stopped")
                .atMost(5, TimeUnit.SECONDS)
                .pollInterval(20, TimeUnit.MILLISECONDS)
                .until(() -> connector.state() == MarketConnectorState.STOPPED);
        assertThat(f.dropSessionFromMarket(TopologyAFixture.AGENT1_ID + ".OE"))
                .as("the market has no order-entry session of ours left").isFalse();
    }

    @Test
    void crossingAgentsProduceAtLeastOneTrade() {
        // The two agents' sessions belong to different Artio libraries, each read by its own poll
        // thread: an order sent through one is matched against one sent through the other (T-0062).
        assertThat(fixture().libraryOf(TopologyAFixture.AGENT1_ID))
                .as("the agents' libraries").isNotEqualTo(fixture().libraryOf(TopologyAFixture.AGENT2_ID));
        registerNoiseAgents();
        // Drive simulated time forward — the scheduler dispatches each
        // wakeup synchronously. 2 s × 20 Hz × 2 agents → ~80 outbound
        // orders; random sides on the same instrument+price produce
        // cross-agent matches via the open AAPL book.
        fixture().scheduler().runUntil(2_000_000_000L);

        final NoiseAgent a1 = agent1;
        final NoiseAgent a2 = agent2;
        assertThat(a1).as("agent1 registered").isNotNull();
        assertThat(a2).as("agent2 registered").isNotNull();

        Awaitility.await("agents submitted at least one order each")
                .atMost(10, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> a1.submittedOrders() >= 1L && a2.submittedOrders() >= 1L);

        // The strict tightening — at least one ExecType.TRADE landed on
        // one of the two agents, which can only happen if the matching
        // engine matched orders end-to-end.
        Awaitility.await("at least one ExecType.TRADE delivered")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> a1.receivedTrades() + a2.receivedTrades() >= 1L);

        assertThat(a1.submittedOrders()).as("agent1 submitted orders").isPositive();
        assertThat(a2.submittedOrders()).as("agent2 submitted orders").isPositive();
        assertThat(a1.receivedReports() + a2.receivedReports())
                .as("total execution reports").isPositive();
        assertThat(a1.receivedTrades() + a2.receivedTrades())
                .as("cross-agent trades").isPositive();
    }

    @Test
    void subscribedAgentsReceiveDecodedMarketData() {
        registerNoiseAgents();
        fixture().scheduler().runUntil(2_000_000_000L);

        final NoiseAgent a1 = agent1;
        final NoiseAgent a2 = agent2;
        assertThat(a1).as("agent1 registered").isNotNull();
        assertThat(a2).as("agent2 registered").isNotNull();

        Awaitility.await("full-refresh subscriber received market data")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                // Counted before it is kept: wait for both.
                .until(() -> a1.receivedMarketData() >= 1L && a1.lastMarketData() != null);
        Awaitility.await("incremental subscriber received market data")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> a2.receivedMarketData() >= 1L && a2.lastMarketData() != null);

        assertMarketDataForInstrument(a1.lastMarketData());
        assertMarketDataForInstrument(a2.lastMarketData());
        LOG.info("Topology A smoke: market data events agent1={} agent2={}",
                a1.receivedMarketData(), a2.receivedMarketData());
    }

    private static void assertMarketDataForInstrument(final @Nullable MarketDataEvent event) {
        assertThat(event).as("last market data event").isNotNull();
        assertThat(event.instrument()).isEqualTo(INSTRUMENT);
        // Every order in this test is priced at ORDER_PRICE_TICKS, so any
        // level or trade the market reports must carry that price.
        assertThat(event.bids()).allSatisfy(l -> assertThat(l.priceTicks()).isEqualTo(ORDER_PRICE_TICKS));
        assertThat(event.asks()).allSatisfy(l -> assertThat(l.priceTicks()).isEqualTo(ORDER_PRICE_TICKS));
        assertThat(event.lastTradePriceTicks()).isIn(0L, ORDER_PRICE_TICKS);
    }

    @Test
    void restingOrderIsCancelled() {
        final ScriptedAmendAgent agent = registerAmendAgent(ScriptedAmendAgent.Script.CANCEL);

        final ExecutionReportEvent cancelled = awaitReport(agent, ExecType.CANCELED);

        assertThat(cancelled.clOrdId()).as("cancel request id").isEqualTo(agent.amendId());
        assertThat(cancelled.origClOrdId()).as("cancelled order id").isEqualTo(agent.restingId());
        assertThat(cancelled.instrument()).isEqualTo(INSTRUMENT);
        assertThat(cancelled.leavesQty()).isZero();
        assertThat(cancelled.cumQty()).isZero();
        assertThat(agent.cancelRejects()).isEmpty();
    }

    @Test
    void restingOrderQuantityIsReplaced() {
        final ScriptedAmendAgent agent = registerAmendAgent(ScriptedAmendAgent.Script.REPLACE_QUANTITY);

        final ExecutionReportEvent replaced = awaitReport(agent, ExecType.REPLACED);

        assertThat(replaced.clOrdId()).as("replacement order id").isEqualTo(agent.amendId());
        assertThat(replaced.origClOrdId()).as("replaced order id").isEqualTo(agent.restingId());
        assertThat(replaced.instrument()).isEqualTo(INSTRUMENT);
        assertThat(replaced.leavesQty()).as("restated quantity").isEqualTo(REPLACEMENT_QTY);
        assertThat(replaced.cumQty()).isZero();
        assertThat(agent.cancelRejects()).isEmpty();
    }

    @Test
    void cancelOfUnknownOrderIsRejected() {
        final ScriptedAmendAgent agent = registerAmendAgent(ScriptedAmendAgent.Script.CANCEL_UNKNOWN_ORDER);

        final OrderCancelRejectEvent reject = awaitCancelReject(agent);

        assertThat(reject.clOrdId()).as("rejected request id").isEqualTo(agent.amendId());
        assertThat(reject.origClOrdId()).isEqualTo(ScriptedAmendAgent.UNKNOWN_ORDER);
        assertThat(reject.responseTo()).isEqualTo(OrderCancelRejectEvent.ResponseTo.CANCEL);
        assertThat(reject.rejectReason()).as("CxlRejReason: unknown order").isEqualTo(CXL_REJ_UNKNOWN_ORDER);
        assertThat(reject.text()).isNotBlank();
        assertThat(agent.reports()).isEmpty();
    }

    @Test
    void replaceOfUnknownOrderIsRejectedAsAReplace() {
        final ScriptedAmendAgent agent = registerAmendAgent(ScriptedAmendAgent.Script.REPLACE_UNKNOWN_ORDER);

        final OrderCancelRejectEvent reject = awaitCancelReject(agent);

        // The connector reports what the market sent: the request kind comes
        // from CxlRejResponseTo on the wire, not from connector bookkeeping.
        assertThat(reject.clOrdId()).as("rejected request id").isEqualTo(agent.amendId());
        assertThat(reject.origClOrdId()).isEqualTo(ScriptedAmendAgent.UNKNOWN_ORDER);
        assertThat(reject.responseTo()).isEqualTo(OrderCancelRejectEvent.ResponseTo.REPLACE);
        assertThat(reject.rejectReason()).as("CxlRejReason: unknown order").isEqualTo(CXL_REJ_UNKNOWN_ORDER);
        assertThat(agent.reports()).isEmpty();
    }

    @Test
    void selfMatchIsCancelledOnBothSides() {
        // The market keys self-match prevention on the order's account, so the
        // two orders must carry one the market knows.
        fixture().createAccount(SELF_MATCH_ACCOUNT_ID, TopologyAFixture.AGENT1_FIRM_ID, SELF_MATCH_ACCOUNT);
        final SelfMatchAgent agent = new SelfMatchAgent(
                new AgentId(TopologyAFixture.AGENT1_ID), fixture().connector1(),
                INSTRUMENT, ORDER_QTY, RESTING_PRICE_TICKS, SELF_MATCH_ACCOUNT);
        fixture().register(agent);

        Awaitility.await("both self-matched orders cancelled")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> cancelReportFor(agent, agent.restingBuyId()).isPresent()
                        && cancelReportFor(agent, agent.crossingSellId()).isPresent());

        final ExecutionReportEvent buyCancelled = cancelReportFor(agent, agent.restingBuyId()).orElseThrow();
        assertThat(buyCancelled.instrument()).isEqualTo(INSTRUMENT);
        assertThat(buyCancelled.side()).as("resting order side").isEqualTo(Side.BUY);
        assertThat(buyCancelled.cumQty()).isZero();
        assertThat(buyCancelled.leavesQty()).as("nothing left working on the cancelled resting order").isZero();

        final ExecutionReportEvent sellCancelled = cancelReportFor(agent, agent.crossingSellId()).orElseThrow();
        assertThat(sellCancelled.instrument()).isEqualTo(INSTRUMENT);
        assertThat(sellCancelled.side()).as("crossing order side").isEqualTo(Side.SELL);
        assertThat(sellCancelled.cumQty()).isZero();
        assertThat(sellCancelled.leavesQty()).as("nothing left working on the cancelled crossing order").isZero();

        // CANCEL_BOTH: the orders must not have traded with each other.
        assertThat(agent.reports())
                .as("no fill of a self-matched order")
                .noneMatch(r -> r.execType() == ExecType.TRADE
                        || r.execType() == ExecType.FILL
                        || r.execType() == ExecType.PARTIAL_FILL);
    }

    @AfterEach
    void teardown() {
        final TopologyAFixture f = fixture;
        if (f == null) {
            return;
        }
        try {
            // Holds for every smoke: nothing the market sent was dropped as undecodable.
            assertThat(f.inboundDecodeFailures()).as("inbound messages that failed to decode").isZero();
        } finally {
            f.close();
        }
    }

    // ---- helpers ---------------------------------------------------------

    private TopologyAFixture fixture() {
        return Objects.requireNonNull(fixture, "fixture not started");
    }

    private ScriptedAmendAgent registerAmendAgent(final ScriptedAmendAgent.Script script) {
        final ScriptedAmendAgent agent = new ScriptedAmendAgent(
                new AgentId(TopologyAFixture.AGENT1_ID), fixture().connector1(), script,
                INSTRUMENT, ORDER_QTY, REPLACEMENT_QTY, RESTING_PRICE_TICKS);
        fixture().register(agent);
        return agent;
    }

    private static ExecutionReportEvent awaitReport(final ScriptedAmendAgent agent, final ExecType type) {
        Awaitility.await(type + " report delivered")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> firstReport(agent, type).isPresent());
        return firstReport(agent, type).orElseThrow();
    }

    private static OrderCancelRejectEvent awaitCancelReject(final ScriptedAmendAgent agent) {
        Awaitility.await("cancel reject delivered")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> !agent.cancelRejects().isEmpty());
        return agent.cancelRejects().get(0);
    }

    private static Optional<ExecutionReportEvent> cancelReportFor(final SelfMatchAgent agent,
                                                                  final @Nullable ClOrdId id) {
        if (id == null) {
            return Optional.empty();
        }
        return agent.reports().stream()
                .filter(r -> r.execType() == ExecType.CANCELED && r.clOrdId().equals(id))
                .findFirst();
    }

    private static Optional<ExecutionReportEvent> firstReport(final ScriptedAmendAgent agent,
                                                              final ExecType type) {
        return agent.reports().stream().filter(r -> r.execType() == type).findFirst();
    }
}

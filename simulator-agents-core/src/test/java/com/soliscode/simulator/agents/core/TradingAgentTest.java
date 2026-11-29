/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.lang.management.ManagementFactory;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.LifecycleState;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.Side;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link TradingAgent}: order tracking through every
 * execution-report path, position and P&amp;L, the market view, and
 * behaviour across a connector reconnect. No market and no FIX session
 * — events are fed to the agent's handlers directly.
 */
final class TradingAgentTest {

    private static final int UNKNOWN_ORDER = 1;
    private static final int TOO_LATE = 0;
    private static final int OTHER = 99;
    private static final long ALLOCATION_NOISE_BYTES = 16L * 1_024L;

    private FakeConnector connector;
    private RecordingTradingAgent agent;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        agent = new RecordingTradingAgent(connector, List.of(Events.AAPL));
    }

    // ---- submit, acknowledge, fill -----------------------------------------

    @Test
    void shouldTrackSubmittedOrderAsWorking() {
        final OpenOrder order = agent.buy(100, 50);

        assertThat(order).isNotNull();
        assertThat(agent.openOrderCount()).isEqualTo(1);
        assertThat(agent.openOrder(0)).isSameAs(order);
        assertThat(order.clOrdId()).isEqualTo(connector.last().id());
        assertThat(order.instrument()).isEqualTo(Events.AAPL);
        assertThat(order.side()).isEqualTo(Side.BUY);
        assertThat(order.priceTicks()).isEqualTo(50L);
        assertThat(order.quantity()).isEqualTo(100L);
        assertThat(order.cumQty()).isZero();
        assertThat(order.leavesQty()).isEqualTo(100L);
        assertThat(order.hasPendingRequest()).isFalse();
        assertThat(agent.workingQuantity(0, Side.BUY)).isEqualTo(100L);
        assertThat(agent.workingQuantity(0, Side.SELL)).isZero();
    }

    @Test
    void shouldNotTrackOrderTheConnectorRefused() {
        connector.setState(MarketConnectorState.DEGRADED);

        assertThat(agent.buy(100, 50)).isNull();
        assertThat(agent.openOrderCount()).isZero();
        assertThat(agent.sendFailures()).isEqualTo(1L);
    }

    @Test
    void shouldApplyPartialFillToOrderAndPosition() {
        final OpenOrder order = agent.buy(100, 50);
        agent.onExecutionReport(Events.acknowledged(order.clOrdId(), Side.BUY, 100));

        agent.onExecutionReport(Events.fill(order.clOrdId(), Side.BUY, 40, 50, 40, 60));

        assertThat(order.cumQty()).isEqualTo(40L);
        assertThat(order.leavesQty()).isEqualTo(60L);
        assertThat(agent.openOrderCount()).isEqualTo(1);
        assertThat(agent.position(0)).isEqualTo(40L);
        assertThat(agent.position(Events.AAPL)).isEqualTo(40L);
        assertThat(agent.boughtQuantity(0)).isEqualTo(40L);
        assertThat(agent.fills()).containsExactly("BUY 40@50");
        assertThat(agent.closed()).isEmpty();
    }

    @Test
    void shouldCloseOrderWhenItFillsCompletely() {
        final OpenOrder order = agent.sell(100, 50);
        final ClOrdId id = order.clOrdId();

        agent.onExecutionReport(Events.fill(id, Side.SELL, 40, 50, 40, 60));
        agent.onExecutionReport(Events.fill(id, Side.SELL, 60, 51, 100, 0));

        assertThat(agent.openOrderCount()).isZero();
        assertThat(agent.closed()).containsExactly(id);
        assertThat(agent.position(0)).isEqualTo(-100L);
        assertThat(agent.soldQuantity(0)).isEqualTo(100L);
        assertThat(agent.fills()).containsExactly("SELL 40@50", "SELL 60@51");
    }

    @Test
    void shouldCountAFillReportedTwiceOnlyOnce() {
        final OpenOrder order = agent.buy(100, 50);
        final ExecutionReportEvent fill = Events.fill(order.clOrdId(), Side.BUY, 40, 50, 40, 60);

        agent.onExecutionReport(fill);
        agent.onExecutionReport(fill);

        assertThat(agent.position(0)).isEqualTo(40L);
        assertThat(agent.fills()).hasSize(1);
        assertThat(agent.duplicateFillReports()).isEqualTo(1L);
    }

    @Test
    void shouldCloseOrderTheMarketRejects() {
        final OpenOrder order = agent.buy(100, 50);
        final ClOrdId id = order.clOrdId();

        agent.onExecutionReport(Events.report(id, null, Side.BUY, ExecType.REJECTED, 0, 0, 0, 0));

        assertThat(agent.openOrderCount()).isZero();
        assertThat(agent.closed()).containsExactly(id);
        assertThat(agent.position(0)).isZero();
    }

    @Test
    void shouldApplyFillForOrderItIsNotTrackingAndCountIt() {
        agent.onExecutionReport(Events.fill(new ClOrdId("ELSEWHERE-1"), Side.BUY, 25, 50, 25, 0));

        assertThat(agent.position(0)).isEqualTo(25L);
        assertThat(agent.untrackedReports()).isEqualTo(1L);
        assertThat(agent.untrackedFills()).isEqualTo(1L);
        assertThat(agent.openOrderCount()).isZero();
    }

    // ---- cancel ------------------------------------------------------------

    @Test
    void shouldCloseOrderWhenCancelIsConfirmed() {
        final OpenOrder order = agent.buy(100, 50);
        final ClOrdId orderId = order.clOrdId();

        assertThat(agent.cancelOrder(order)).isTrue();
        final ClOrdId cancelId = connector.last().id();
        assertThat(connector.cancels().get(0).origClOrdId()).isEqualTo(orderId);
        assertThat(order.hasPendingRequest()).isTrue();
        assertThat(order.isFinalReportDue()).as("a cancel is answered by the order's final report").isTrue();
        assertThat(agent.openOrderCount()).as("still working until confirmed").isEqualTo(1);

        agent.onExecutionReport(Events.cancelled(cancelId, orderId, Side.BUY));

        assertThat(agent.openOrderCount()).isZero();
        assertThat(agent.closed()).containsExactly(orderId);
    }

    @Test
    void shouldCloseOrderOnUnsolicitedCancel() {
        final OpenOrder order = agent.buy(100, 50);
        final ClOrdId id = order.clOrdId();

        // The market cancels it unasked, e.g. self-match prevention: its own id, no OrigClOrdID.
        agent.onExecutionReport(Events.report(id, null, Side.BUY, ExecType.CANCELED, 0, 0, 0, 0));

        assertThat(agent.openOrderCount()).isZero();
        assertThat(agent.closed()).containsExactly(id);
    }

    @Test
    void shouldKeepOrderWorkingWhenCancelIsRejected() {
        final OpenOrder order = agent.buy(100, 50);
        agent.cancelOrder(order);

        agent.onOrderCancelReject(Events.cancelReject(connector.last().id(), order.clOrdId(), OTHER));

        assertThat(agent.openOrderCount()).isEqualTo(1);
        assertThat(order.hasPendingRequest()).isFalse();
        assertThat(order.isFinalReportDue()).as("refused, so working again").isFalse();
        assertThat(agent.cancelOrder(order)).as("free to try again").isTrue();
    }

    @Test
    void shouldDropOrderTheMarketDoesNotKnow() {
        final OpenOrder order = agent.buy(100, 50);
        final ClOrdId id = order.clOrdId();
        agent.cancelOrder(order);

        agent.onOrderCancelReject(Events.cancelReject(connector.last().id(), id, UNKNOWN_ORDER));

        assertThat(agent.openOrderCount()).isZero();
        assertThat(agent.closed()).containsExactly(id);
        assertThat(agent.ordersGoneAtMarket()).isEqualTo(1L);
    }

    @Test
    void shouldWaitForFinalReportWhenRejectSaysOrderAlreadyFinished() {
        final OpenOrder order = agent.buy(100, 50);
        final ClOrdId id = order.clOrdId();
        agent.replaceOrder(order, 150, 52);
        assertThat(order.isFinalReportDue()).as("a replace in flight leaves the order working").isFalse();
        final int sentSoFar = connector.sent().size();

        // The order filled as the replace went out. The market's reject comes from
        // a different part of it than the fill report, and can arrive first.
        agent.onOrderCancelReject(Events.cancelReject(connector.last().id(), id, TOO_LATE));

        assertThat(agent.openOrderCount()).as("kept until the report that finished it arrives").isEqualTo(1);
        assertThat(agent.ordersGoneAtMarket()).isZero();
        assertThat(order.hasPendingRequest()).as("not to be touched meanwhile").isTrue();
        assertThat(order.isFinalReportDue()).as("the report that finished it is on its way").isTrue();
        assertThat(agent.cancelOrder(order)).isFalse();
        assertThat(agent.replaceOrder(order, 150, 52)).isFalse();
        assertThat(connector.sent()).hasSize(sentSoFar);

        agent.onExecutionReport(Events.fill(id, Side.BUY, 100, 50, 100, 0));

        assertThat(agent.openOrderCount()).isZero();
        assertThat(agent.position(0)).isEqualTo(100L);
        assertThat(agent.untrackedReports()).as("the fill found its order").isZero();
        assertThat(agent.closed()).containsExactly(id);
    }

    @Test
    void shouldCountOrderAsStrandedWhenItsFinalReportNeverComes() {
        final OpenOrder order = agent.buy(100, 50);
        agent.replaceOrder(order, 150, 52);
        agent.onOrderCancelReject(Events.cancelReject(connector.last().id(), order.clOrdId(), TOO_LATE));

        assertThat(agent.isStranded(order)).as("the report may simply be on its way").isFalse();
        assertThat(agent.strandedOrderCount()).isZero();

        agent.clock().advanceSeconds(2.0);

        assertThat(agent.isStranded(order)).isTrue();
        assertThat(agent.strandedOrderCount()).isEqualTo(1);
        assertThat(agent.openOrderCount()).as("still tracked").isEqualTo(1);

        // If the market does finish it after all, that is counted as usual.
        agent.onExecutionReport(Events.fill(order.clOrdId(), Side.BUY, 100, 50, 100, 0));
        assertThat(agent.position(0)).isEqualTo(100L);
        assertThat(agent.openOrderCount()).isZero();
        assertThat(agent.strandedOrderCount()).isZero();
    }

    @Test
    void shouldNotCountAnOrdinaryWorkingOrderAsStranded() {
        final OpenOrder order = agent.buy(100, 50);
        agent.cancelOrder(order);

        agent.clock().advanceSeconds(60.0);

        assertThat(agent.isStranded(order)).as("a request in flight is not the market saying it is finished").isFalse();
    }

    @Test
    void shouldApplyFillReportedUnderPendingCancelId() {
        final OpenOrder order = agent.buy(100, 50);
        agent.cancelOrder(order);
        final ClOrdId cancelId = connector.last().id();

        // A fill that races the cancel: the market already knows the order by the cancel's id.
        agent.onExecutionReport(Events.fill(cancelId, Side.BUY, 30, 50, 30, 70));

        assertThat(order.cumQty()).isEqualTo(30L);
        assertThat(agent.position(0)).isEqualTo(30L);
        assertThat(agent.untrackedReports()).isZero();
    }

    @Test
    void shouldRefuseSecondRequestWhileOneIsInFlight() {
        final OpenOrder order = agent.buy(100, 50);
        agent.cancelOrder(order);
        final int sentSoFar = connector.sent().size();

        assertThat(agent.cancelOrder(order)).isFalse();
        assertThat(agent.replaceOrder(order, 200, 51)).isFalse();
        assertThat(connector.sent()).hasSize(sentSoFar);
    }

    @Test
    void shouldCancelEveryIdleWorkingOrder() {
        final OpenOrder first = agent.buy(100, 50);
        agent.buy(100, 49);
        agent.sell(100, 60);
        agent.cancelOrder(first);
        connector.clear();

        assertThat(agent.cancelAll()).as("the one already being cancelled is skipped").isEqualTo(2);
        assertThat(connector.cancels()).hasSize(2);
    }

    // ---- replace -----------------------------------------------------------

    @Test
    void shouldFollowOrderThroughReplace() {
        final OpenOrder order = agent.buy(100, 50);
        final ClOrdId oldId = order.clOrdId();

        assertThat(agent.replaceOrder(order, 150, 52)).isTrue();
        final ClOrdId newId = connector.last().id();
        assertThat(connector.replaces().get(0).origClOrdId()).isEqualTo(oldId);
        assertThat(order.priceTicks()).as("unchanged until the market confirms").isEqualTo(50L);

        agent.onExecutionReport(Events.replaced(newId, oldId, Side.BUY, 150));

        assertThat(agent.openOrderCount()).isEqualTo(1);
        assertThat(order.clOrdId()).isEqualTo(newId);
        assertThat(order.quantity()).isEqualTo(150L);
        assertThat(order.priceTicks()).isEqualTo(52L);
        assertThat(order.leavesQty()).isEqualTo(150L);
        assertThat(order.hasPendingRequest()).isFalse();

        // Fills now arrive under the new id.
        agent.onExecutionReport(Events.fill(newId, Side.BUY, 150, 52, 150, 0));
        assertThat(agent.position(0)).isEqualTo(150L);
        assertThat(agent.closed()).containsExactly(newId);
    }

    @Test
    void shouldKeepOrderIdWhenFillArrivesUnderPendingReplaceIdAndReplaceIsThenRefused() {
        final OpenOrder order = agent.buy(100, 50);
        final ClOrdId oldId = order.clOrdId();
        agent.replaceOrder(order, 100, 55);
        final ClOrdId replaceId = connector.last().id();

        // The market reports a fill under the replace's id, then refuses the replace
        // and goes back to knowing the order by its old id.
        agent.onExecutionReport(Events.fill(replaceId, Side.BUY, 40, 50, 40, 60));
        assertThat(order.clOrdId()).as("a fill does not answer the replace").isEqualTo(oldId);
        assertThat(order.hasPendingRequest()).isTrue();

        agent.onOrderCancelReject(Events.cancelReject(replaceId, oldId, OTHER));
        agent.onExecutionReport(Events.fill(oldId, Side.BUY, 60, 50, 100, 0));

        assertThat(agent.position(0)).isEqualTo(100L);
        assertThat(order.priceTicks()).as("terms unchanged by the refused replace").isEqualTo(50L);
        assertThat(agent.openOrderCount()).isZero();
        assertThat(agent.untrackedFills()).isZero();
        assertThat(agent.untrackedReports()).isZero();
    }

    @Test
    void shouldRekeyOrderWhenReplaceIsConfirmedAfterFillUnderItsId() {
        final OpenOrder order = agent.buy(100, 50);
        final ClOrdId oldId = order.clOrdId();
        agent.replaceOrder(order, 100, 55);
        final ClOrdId newId = connector.last().id();

        // The market reports the replaced order's fill before it confirms the replace.
        agent.onExecutionReport(Events.fill(newId, Side.BUY, 40, 55, 40, 60));
        agent.onExecutionReport(Events.report(newId, oldId, Side.BUY, ExecType.REPLACED, 60, 40, 0, 0));

        assertThat(order.clOrdId()).isEqualTo(newId);
        assertThat(order.priceTicks()).isEqualTo(55L);
        assertThat(order.cumQty()).isEqualTo(40L);
        assertThat(order.leavesQty()).isEqualTo(60L);
        assertThat(order.hasPendingRequest()).isFalse();
        assertThat(agent.position(0)).isEqualTo(40L);
        assertThat(agent.untrackedReports()).isZero();
    }

    @Test
    void shouldCountLateReplaceConfirmationForFinishedOrderAsUntrackedReportOnly() {
        final OpenOrder order = agent.buy(100, 50);
        final ClOrdId oldId = order.clOrdId();
        agent.replaceOrder(order, 100, 55);
        final ClOrdId newId = connector.last().id();

        agent.onExecutionReport(Events.fill(newId, Side.BUY, 100, 55, 100, 0));
        agent.onExecutionReport(Events.report(newId, oldId, Side.BUY, ExecType.REPLACED, 0, 100, 0, 0));

        assertThat(agent.openOrderCount()).isZero();
        assertThat(agent.position(0)).isEqualTo(100L);
        assertThat(agent.untrackedReports()).isEqualTo(1L);
        assertThat(agent.untrackedFills()).as("no fill went unaccounted").isZero();
    }

    @Test
    void shouldKeepOriginalTermsWhenReplaceIsRejected() {
        final OpenOrder order = agent.buy(100, 50);
        final ClOrdId id = order.clOrdId();
        agent.replaceOrder(order, 150, 52);

        agent.onOrderCancelReject(Events.cancelReject(connector.last().id(), id, OTHER));

        assertThat(order.clOrdId()).isEqualTo(id);
        assertThat(order.quantity()).isEqualTo(100L);
        assertThat(order.priceTicks()).isEqualTo(50L);
        assertThat(order.hasPendingRequest()).isFalse();
    }

    // ---- position and P&L --------------------------------------------------

    @Test
    void shouldTrackRealisedAndUnrealisedPnl() {
        final OpenOrder buy = agent.buy(100, 50);
        agent.onExecutionReport(Events.fill(buy.clOrdId(), Side.BUY, 100, 50, 100, 0));
        agent.onMarketData(Events.book(new long[] {53, 10}, new long[] {55, 10}));

        // Long 100 at 50, market mid 54.
        assertThat(agent.unrealisedPnl(0)).isEqualTo(400L);
        assertThat(agent.realisedPnl(0)).isZero();

        final OpenOrder sell = agent.sell(60, 55);
        agent.onExecutionReport(Events.fill(sell.clOrdId(), Side.SELL, 60, 55, 60, 0));

        assertThat(agent.position(0)).isEqualTo(40L);
        assertThat(agent.realisedPnl(0)).isEqualTo(300L);
        assertThat(agent.unrealisedPnl(0)).isEqualTo(160L);
    }

    @Test
    void shouldReportNoUnrealisedPnlWithNothingToMarkAgainst() {
        final OpenOrder buy = agent.buy(100, 50);
        agent.onExecutionReport(Events.fill(buy.clOrdId(), Side.BUY, 100, 50, 100, 0));

        assertThat(agent.markTimesTwo(0)).isEqualTo(TradingAgent.NO_PRICE);
        assertThat(agent.unrealisedPnl(0)).isZero();
    }

    // ---- market view -------------------------------------------------------

    @Test
    void shouldHoldLatestBookAndLastTrade() {
        agent.onMarketData(Events.bookWithTrade(
                new long[] {99, 300, 98, 150}, new long[] {101, 200}, 100, 25));

        assertThat(agent.bestBid(0)).isEqualTo(99L);
        assertThat(agent.bestAsk(0)).isEqualTo(101L);
        assertThat(agent.bidLevelCount(0)).isEqualTo(2);
        assertThat(agent.bidPrice(0, 1)).isEqualTo(98L);
        assertThat(agent.bidSize(0, 1)).isEqualTo(150L);
        assertThat(agent.askSize(0, 0)).isEqualTo(200L);
        assertThat(agent.lastTradePrice(0)).isEqualTo(100L);
        assertThat(agent.markTimesTwo(0)).isEqualTo(200L);

        // A later book with one side empty and no new trade: the last trade is kept.
        agent.onMarketData(Events.book(new long[] {}, new long[] {101, 200}));

        assertThat(agent.bestBid(0)).isEqualTo(TradingAgent.NO_PRICE);
        assertThat(agent.lastTradePrice(0)).isEqualTo(100L);
        assertThat(agent.markTimesTwo(0)).as("one side missing: mark at the last trade").isEqualTo(200L);
    }

    @Test
    void shouldIgnoreMarketDataForInstrumentItDoesNotTrade() {
        agent.onMarketData(new MarketDataEvent(1L, "MSFT", List.of(), List.of(), 400L, 10L));

        assertThat(agent.indexOf("MSFT")).isEqualTo(-1);
        assertThat(agent.lastTradePrice(0)).isEqualTo(TradingAgent.NO_PRICE);
        assertThat(agent.position("MSFT")).isZero();
    }

    // ---- reconnect ---------------------------------------------------------

    @Test
    void shouldCancelWorkingOrdersWhenConnectorComesBack() {
        final OpenOrder stillThere = agent.buy(100, 50);
        final OpenOrder gone = agent.sell(100, 60);
        final ClOrdId stillThereId = stillThere.clOrdId();
        final ClOrdId goneId = gone.clOrdId();
        connector.clear();

        agent.onSessionState(Events.state(MarketConnectorState.DEGRADED));
        assertThat(connector.sent()).as("nothing can be sent while degraded").isEmpty();
        agent.onSessionState(Events.state(MarketConnectorState.READY));

        assertThat(agent.reconnects()).isEqualTo(1);
        assertThat(connector.cancels()).hasSize(2);
        final ClOrdId cancelOfStillThere = connector.sent().get(0).id();
        final ClOrdId cancelOfGone = connector.sent().get(1).id();

        // One was still working: its cancel is confirmed.
        agent.onExecutionReport(Events.cancelled(cancelOfStillThere, stillThereId, Side.BUY));
        // The market cancelled the other when the session dropped, and its report was
        // lost with the session: to the market the order is simply finished.
        agent.onOrderCancelReject(Events.cancelReject(cancelOfGone, goneId, TOO_LATE));

        assertThat(agent.openOrderCount()).isZero();
        assertThat(agent.closed()).containsExactlyInAnyOrder(stillThereId, goneId);
        assertThat(agent.ordersGoneAtMarket()).isEqualTo(1L);
    }

    @Test
    void shouldNotDoubleCountFillResentAfterReconnect() {
        final OpenOrder order = agent.buy(100, 50);
        final ExecutionReportEvent fill = Events.fill(order.clOrdId(), Side.BUY, 40, 50, 40, 60);
        agent.onExecutionReport(fill);

        agent.onSessionState(Events.state(MarketConnectorState.DEGRADED));
        agent.onSessionState(Events.state(MarketConnectorState.READY));
        // The market replays the report it had already sent.
        agent.onExecutionReport(fill);

        assertThat(agent.position(0)).isEqualTo(40L);
        assertThat(agent.duplicateFillReports()).isEqualTo(1L);
    }

    @Test
    void shouldDiscardRequestThatWasInFlightWhenSessionDropped() {
        final OpenOrder order = agent.buy(100, 50);
        agent.replaceOrder(order, 150, 52);
        connector.clear();

        agent.onSessionState(Events.state(MarketConnectorState.DEGRADED));
        agent.onSessionState(Events.state(MarketConnectorState.READY));

        // The replace will never be answered; the order is cancelled under its original id.
        assertThat(connector.cancels()).hasSize(1);
        assertThat(connector.cancels().get(0).origClOrdId()).isEqualTo(order.clOrdId());
        assertThat(order.quantity()).isEqualTo(100L);
    }

    @Test
    void shouldNotReconcileOnFirstReady() {
        agent.buy(100, 50);
        connector.clear();

        agent.onSessionState(Events.state(MarketConnectorState.READY));

        assertThat(agent.reconnects()).isZero();
        assertThat(connector.sent()).isEmpty();
    }

    // ---- allocation --------------------------------------------------------

    @Test
    void shouldReuseOrderEntries() {
        final OpenOrder first = agent.buy(100, 50);
        agent.onExecutionReport(Events.fill(first.clOrdId(), Side.BUY, 100, 50, 100, 0));

        final OpenOrder second = agent.buy(100, 50);

        assertThat(second).as("the closed order's entry is reused").isSameAs(first);
        assertThat(second.cumQty()).isZero();
        assertThat(second.leavesQty()).isEqualTo(100L);
    }

    @Test
    void shouldNotAllocateWhenApplyingReportsAndMarketData() {
        final com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        final int rounds = 2_000;

        // Everything the agent is handed is built first; only the agent's own work is measured,
        // so the test subclass's recording hooks are switched off.
        agent.stopRecording();
        // Larger than everything that will fill, so the order stays working throughout.
        final OpenOrder order = agent.buy(10L * rounds * 2 + 100L, 50);
        final ClOrdId id = order.clOrdId();
        final ExecutionReportEvent[] fills = new ExecutionReportEvent[rounds * 2];
        for (int i = 0; i < fills.length; i++) {
            final long cum = 10L * (i + 1);
            fills[i] = Events.fill(id, Side.BUY, 10, 50 + i % 3, cum, order.quantity() - cum);
        }
        final MarketDataEvent book = Events.bookWithTrade(
                new long[] {49, 100, 48, 100}, new long[] {51, 100, 52, 100}, 50, 10);
        final ExecutionReportEvent duplicate = fills[0];

        // Warm up: let the JIT settle and any lazily created structures appear.
        for (int i = 0; i < rounds; i++) {
            agent.onExecutionReport(fills[i]);
            agent.onMarketData(book);
            agent.onExecutionReport(duplicate);
        }

        final long before = threads.getCurrentThreadAllocatedBytes();
        for (int i = rounds; i < rounds * 2; i++) {
            agent.onExecutionReport(fills[i]);
            agent.onMarketData(book);
            agent.onExecutionReport(duplicate);
        }
        final long allocated = threads.getCurrentThreadAllocatedBytes() - before;

        assertThat(agent.position(0)).isEqualTo(10L * rounds * 2);
        // The smallest object is 16 bytes, so one allocated per event of any one of the three
        // kinds would show as at least 32 KB over these 2,000 rounds. The bound is half that.
        // What the measurement and the JIT cost once has been seen to pass 1 KB.
        assertThat(allocated)
                .as("bytes allocated applying %d fills and %d market-data updates", rounds * 2, rounds)
                .isLessThan(ALLOCATION_NOISE_BYTES);
    }

    // ---- stopping ----------------------------------------------------------

    @Test
    void shouldRefuseNewOrdersAndReplacesOnceItIsBeingStoppedButStillCancel() {
        final OpenOrder resting = agent.buy(100, 50);
        assertThat(resting).isNotNull();
        agent.onExecutionReport(Events.acknowledged(resting.clOrdId(), Side.BUY, 100));
        connector.clear();

        AgentDriver.setLifecycleState(agent, LifecycleState.STOPPING);

        assertThat(agent.buy(10, 50)).as("no new order from a stopping agent").isNull();
        assertThat(agent.replaceOrder(resting, 200, 51)).as("and no replace").isFalse();
        assertThat(agent.sendsRefusedWhileStopping()).isEqualTo(2L);
        assertThat(agent.sendFailures()).as("refusing is not a connector failure").isZero();
        assertThat(connector.sent()).isEmpty();

        assertThat(agent.cancelAll()).as("cancelling what it has working is what stopping is for").isEqualTo(1);
        assertThat(connector.cancels()).hasSize(1);
    }

    @Test
    void shouldStillCountAFillThatArrivesWhileItIsBeingStopped() {
        final OpenOrder resting = agent.buy(100, 50);
        assertThat(resting).isNotNull();
        AgentDriver.setLifecycleState(agent, LifecycleState.STOPPING);

        agent.onExecutionReport(Events.fill(resting.clOrdId(), Side.BUY, 40, 50, 40, 60));

        assertThat(agent.position(0)).isEqualTo(40L);
    }

    @Test
    void shouldRefuseToSendOnceStoppedOrFailed() {
        AgentDriver.setLifecycleState(agent, LifecycleState.STOPPED);
        assertThat(agent.buy(10, 50)).isNull();
        AgentDriver.setLifecycleState(agent, LifecycleState.FAILED);
        assertThat(agent.sell(10, 50)).isNull();

        assertThat(agent.sendsRefusedWhileStopping()).isEqualTo(2L);
        assertThat(connector.sent()).isEmpty();
    }
}

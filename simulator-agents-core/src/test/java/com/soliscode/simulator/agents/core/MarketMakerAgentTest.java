/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.LifecycleState;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link MarketMakerAgent}'s quoting logic, with no
 * market: the agent is fed market data and execution reports directly
 * and its orders are read off a {@link FakeConnector}.
 */
final class MarketMakerAgentTest {

    private static final long REFERENCE = 100L;
    private static final long HALF_SPREAD = 2L;
    private static final long QUOTE_SIZE = 100L;
    private static final long MAX_POSITION = 300L;
    private static final long REQUOTE_INTERVAL = 1_000_000L;

    private FakeConnector connector;
    private FakeKernel kernel;
    private MarketMakerAgent maker;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        kernel = new FakeKernel();
        // One tick of skew per 100 shares, capped at 5 ticks.
        maker = new MarketMakerAgent(new AgentId("MM"), connector, Events.AAPL,
                new MarketMakerAgent.Parameters(REFERENCE, HALF_SPREAD, QUOTE_SIZE, 100L, 1L, 5L,
                        MAX_POSITION, REQUOTE_INTERVAL, 5));
        AgentDriver.wireKernel(maker, kernel);
    }

    @Test
    void shouldSubscribeAndQuoteAroundReferencePriceOnStart() {
        maker.onStart(new StartContext(kernel));

        assertThat(connector.subscriptions()).hasSize(1);
        assertThat(connector.subscriptions().get(0).instruments()).containsExactly(Events.AAPL);
        final List<Order> orders = connector.orders();
        assertThat(orders).hasSize(2);
        assertThat(orders.get(0).side()).isEqualTo(Side.BUY);
        assertThat(orders.get(0).limitPriceTicks()).isEqualTo(REFERENCE - HALF_SPREAD);
        assertThat(orders.get(0).quantity()).isEqualTo(QUOTE_SIZE);
        assertThat(orders.get(1).side()).isEqualTo(Side.SELL);
        assertThat(orders.get(1).limitPriceTicks()).isEqualTo(REFERENCE + HALF_SPREAD);
        assertThat(maker.bidQuote(0)).isNotNull();
        assertThat(maker.askQuote(0)).isNotNull();
        assertThat(kernel.wakeupDelays()).containsExactly(REQUOTE_INTERVAL);
    }

    @Test
    void shouldNotChaseItsOwnQuotes() {
        maker.onStart(new StartContext(kernel));
        connector.clear();

        // The book shows only the maker's own two quotes.
        maker.onMarketData(Events.book(new long[] {98, QUOTE_SIZE}, new long[] {102, QUOTE_SIZE}));

        assertThat(maker.fairValue(0)).as("own quotes are not the market").isEqualTo(REFERENCE);
        assertThat(connector.sent()).as("nothing to change").isEmpty();
    }

    @Test
    void shouldMoveQuotesWhenTheMarketMoves() {
        maker.onStart(new StartContext(kernel));
        final ClOrdId bidId = connector.sent().get(0).id();
        final ClOrdId askId = connector.sent().get(1).id();
        connector.clear();

        // Someone else is quoting 108 / 112, outside the maker's own 98 / 102.
        maker.onMarketData(Events.book(
                new long[] {108, 500, 98, QUOTE_SIZE}, new long[] {102, QUOTE_SIZE, 112, 500}));

        assertThat(maker.fairValue(0)).isEqualTo(110L);
        final List<ReplaceRequest> replaces = connector.replaces();
        assertThat(replaces).hasSize(2);
        assertThat(replaces.get(0).side()).isEqualTo(Side.BUY);
        assertThat(replaces.get(0).limitPriceTicks())
                .as("the bid follows only to one tick below the maker's own ask, still at 102").isEqualTo(101L);
        assertThat(replaces.get(0).quantity()).isEqualTo(QUOTE_SIZE);
        assertThat(replaces.get(1).side()).isEqualTo(Side.SELL);
        assertThat(replaces.get(1).limitPriceTicks()).as("the ask leads").isEqualTo(112L);

        // The market confirms both moves; with the ask out of the way the bid completes its own.
        final ClOrdId bidReplace = connector.sent().get(0).id();
        final ClOrdId askReplace = connector.sent().get(1).id();
        maker.onExecutionReport(Events.replaced(bidReplace, bidId, Side.BUY, QUOTE_SIZE));
        maker.onExecutionReport(Events.replaced(askReplace, askId, Side.SELL, QUOTE_SIZE));
        connector.clear();
        maker.onMarketData(Events.book(
                new long[] {108, 500, 101, QUOTE_SIZE}, new long[] {112, 500 + QUOTE_SIZE}));

        assertThat(connector.replaces()).extracting(ReplaceRequest::limitPriceTicks).containsExactly(108L);
    }

    @Test
    void shouldNeverSendAQuoteThroughItsOwnOtherSide() {
        maker.onStart(new StartContext(kernel));
        connector.clear();

        // The market falls a long way at once: someone else now quotes 78 / 82.
        maker.onMarketData(Events.book(
                new long[] {98, QUOTE_SIZE, 78, 500}, new long[] {82, 500, 102, QUOTE_SIZE}));

        assertThat(maker.fairValue(0)).isEqualTo(80L);
        final List<ReplaceRequest> replaces = connector.replaces();
        assertThat(replaces).hasSize(2);
        assertThat(replaces.get(0).side()).isEqualTo(Side.BUY);
        assertThat(replaces.get(0).limitPriceTicks()).as("the bid leads down").isEqualTo(78L);
        assertThat(replaces.get(1).side()).isEqualTo(Side.SELL);
        assertThat(replaces.get(1).limitPriceTicks())
                .as("the ask stops one tick above the maker's own bid, still at 98").isEqualTo(99L);
    }

    @Test
    void shouldStayClearOfThePriceAReplaceInFlightAsksFor() {
        maker.onStart(new StartContext(kernel));
        final ClOrdId bidId = connector.sent().get(0).id();
        // The market falls: the bid goes to 78 and the ask is sent down to 99, unanswered so far.
        maker.onMarketData(Events.book(
                new long[] {98, QUOTE_SIZE, 78, 500}, new long[] {82, 500, 102, QUOTE_SIZE}));
        maker.onExecutionReport(Events.replaced(connector.sent().get(2).id(), bidId, Side.BUY, QUOTE_SIZE));
        connector.clear();

        // It comes straight back: someone else now quotes 108 / 112.
        maker.onMarketData(Events.book(
                new long[] {108, 500, 78, QUOTE_SIZE}, new long[] {102, QUOTE_SIZE, 112, 500}));

        // The ask may be at 102 or already at 99. The bid stays under both.
        assertThat(connector.replaces()).extracting(ReplaceRequest::limitPriceTicks).containsExactly(98L);
    }

    @Test
    void shouldUseLastTradeWhenNoOneElseIsQuoting() {
        maker.onStart(new StartContext(kernel));
        connector.clear();

        maker.onMarketData(Events.bookWithTrade(
                new long[] {98, QUOTE_SIZE}, new long[] {102, QUOTE_SIZE}, 105, 10));

        assertThat(maker.fairValue(0)).isEqualTo(105L);
        assertThat(connector.replaces()).extracting(ReplaceRequest::limitPriceTicks)
                .as("bid held below the maker's own ask at 102 until that has moved").containsExactly(101L, 107L);
    }

    @Test
    void shouldWaitForPendingReplaceBeforeSendingAnother() {
        maker.onStart(new StartContext(kernel));
        final ClOrdId bidId = connector.sent().get(0).id();
        final ClOrdId askId = connector.sent().get(1).id();
        maker.onMarketData(Events.bookWithTrade(new long[] {}, new long[] {}, 105, 10));
        final ClOrdId bidReplace = connector.sent().get(2).id();
        final ClOrdId askReplace = connector.sent().get(3).id();
        connector.clear();

        // The market moves again before the first replaces are answered.
        maker.onMarketData(Events.bookWithTrade(new long[] {}, new long[] {}, 110, 10));
        assertThat(connector.sent()).as("replaces still in flight").isEmpty();

        maker.onExecutionReport(Events.replaced(bidReplace, bidId, Side.BUY, QUOTE_SIZE));
        maker.onExecutionReport(Events.replaced(askReplace, askId, Side.SELL, QUOTE_SIZE));
        maker.onWakeup(new WakeupContext(kernel, 1L, "requote"));

        // The quotes now stand at 101 / 107; the bid may go no higher than 106 until the ask has moved on.
        assertThat(connector.replaces()).extracting(ReplaceRequest::limitPriceTicks).containsExactly(106L, 112L);
        assertThat(connector.replaces().get(0).origClOrdId()).as("replaces the replaced order").isEqualTo(bidReplace);
    }

    @Test
    void shouldSkewQuotesDownWhenLongAndRestoreTheFilledSide() {
        maker.onStart(new StartContext(kernel));
        final ClOrdId bidId = connector.sent().get(0).id();
        connector.clear();

        // The bid is hit for its full size: the maker is long 100.
        maker.onExecutionReport(Events.fill(bidId, Side.BUY, QUOTE_SIZE, 98, QUOTE_SIZE, 0));

        assertThat(maker.position(0)).isEqualTo(QUOTE_SIZE);
        // No trade in market data yet, so fair is still the reference; one tick of skew for 100 long.
        final List<Order> orders = connector.orders();
        assertThat(orders).as("a new bid replaces the filled one").hasSize(1);
        assertThat(orders.get(0).side()).isEqualTo(Side.BUY);
        assertThat(orders.get(0).limitPriceTicks()).isEqualTo(REFERENCE - HALF_SPREAD - 1L);
        assertThat(connector.replaces()).hasSize(1);
        assertThat(connector.replaces().get(0).side()).isEqualTo(Side.SELL);
        assertThat(connector.replaces().get(0).limitPriceTicks()).isEqualTo(REFERENCE + HALF_SPREAD - 1L);
    }

    @Test
    void shouldSkewQuotesUpWhenShort() {
        maker.onStart(new StartContext(kernel));
        final ClOrdId askId = connector.sent().get(1).id();
        connector.clear();

        maker.onExecutionReport(Events.fill(askId, Side.SELL, QUOTE_SIZE, 102, QUOTE_SIZE, 0));

        assertThat(maker.position(0)).isEqualTo(-QUOTE_SIZE);
        assertThat(connector.replaces().get(0).side()).isEqualTo(Side.BUY);
        assertThat(connector.replaces().get(0).limitPriceTicks()).isEqualTo(REFERENCE - HALF_SPREAD + 1L);
        assertThat(connector.orders().get(0).side()).isEqualTo(Side.SELL);
        assertThat(connector.orders().get(0).limitPriceTicks()).isEqualTo(REFERENCE + HALF_SPREAD + 1L);
    }

    @Test
    void shouldRestoreQuoteSizeAfterPartialFill() {
        maker.onStart(new StartContext(kernel));
        final ClOrdId askId = connector.sent().get(1).id();
        connector.clear();

        maker.onExecutionReport(Events.fill(askId, Side.SELL, 40, 102, 40, 60));

        // Short 40 is less than a skew lot: prices stay, the ask is topped back up to full size.
        assertThat(connector.orders()).isEmpty();
        assertThat(connector.replaces()).hasSize(1);
        final ReplaceRequest topUp = connector.replaces().get(0);
        assertThat(topUp.side()).isEqualTo(Side.SELL);
        assertThat(topUp.limitPriceTicks()).isEqualTo(REFERENCE + HALF_SPREAD);
        assertThat(topUp.quantity()).as("filled 40 plus 100 working").isEqualTo(140L);
    }

    @Test
    void shouldQuoteAfreshWhenTheMarketStrandsAQuote() {
        maker.onStart(new StartContext(kernel));
        final OpenOrder strandedBid = maker.bidQuote(0);
        assertThat(strandedBid).isNotNull();
        final ClOrdId strandedId = strandedBid.clOrdId();
        final ClOrdId askId = connector.sent().get(1).id();
        maker.onMarketData(Events.bookWithTrade(new long[] {}, new long[] {}, 105, 10));
        final ClOrdId bidReplace = connector.sent().get(2).id();
        // The ask's move to 107 goes through.
        maker.onExecutionReport(Events.replaced(connector.sent().get(3).id(), askId, Side.SELL, QUOTE_SIZE));

        // The market refuses the replace, saying the bid is finished, and never says how.
        maker.onOrderCancelReject(Events.cancelReject(bidReplace, strandedId, 0));
        connector.clear();
        maker.onWakeup(new WakeupContext(kernel, 1L, "requote"));
        assertThat(connector.orders()).as("within its patience the maker waits for the final report").isEmpty();

        kernel.advanceSeconds(2.0);
        maker.onWakeup(new WakeupContext(kernel, 1L, "requote"));

        // The stranded bid is left alone and a new one posted in its place.
        final List<Order> orders = connector.orders();
        assertThat(orders).hasSize(1);
        assertThat(orders.get(0).side()).isEqualTo(Side.BUY);
        assertThat(orders.get(0).limitPriceTicks()).isEqualTo(103L);
        assertThat(maker.bidQuote(0)).isNotNull();
        assertThat(maker.bidQuote(0).clOrdId()).isNotEqualTo(strandedId);
        assertThat(maker.strandedOrderCount()).isEqualTo(1);
        assertThat(maker.openOrderCount()).as("two managed quotes and the stranded one").isEqualTo(3);

        // The stranded bid is still in the book at 98. It is the maker's own and must not be
        // mistaken for another participant's quote when working out fair value.
        connector.clear();
        maker.onMarketData(Events.bookWithTrade(
                new long[] {103, QUOTE_SIZE, 98, QUOTE_SIZE}, new long[] {107, QUOTE_SIZE}, 105, 10));
        assertThat(maker.fairValue(0)).as("fair value still the last trade").isEqualTo(105L);
        assertThat(connector.sent()).as("nothing to change").isEmpty();

        // A fill of the stranded order, should the market produce one, still reaches the position.
        maker.onExecutionReport(Events.fill(strandedId, Side.BUY, QUOTE_SIZE, 98, QUOTE_SIZE, 0));
        assertThat(maker.position(0)).isEqualTo(QUOTE_SIZE);
        assertThat(maker.strandedOrderCount()).isZero();
    }

    @Test
    void shouldWithdrawBidAtPositionLimit() {
        maker.onStart(new StartContext(kernel));
        long cum = 0L;
        for (int i = 0; i < 3; i++) {
            final OpenOrder bid = maker.bidQuote(0);
            assertThat(bid).isNotNull();
            cum = bid.cumQty() + QUOTE_SIZE;
            maker.onExecutionReport(Events.fill(bid.clOrdId(), Side.BUY, QUOTE_SIZE, 98, cum, 0));
        }

        assertThat(maker.position(0)).isEqualTo(MAX_POSITION);
        assertThat(maker.bidQuote(0)).as("no bid at the long limit").isNull();
        assertThat(maker.askQuote(0)).isNotNull();
    }

    @Test
    void shouldStayInsideOtherQuotesInsteadOfCrossingThem() {
        maker.onStart(new StartContext(kernel));
        connector.clear();

        // Last trade far above an ask someone else is still showing at 101.
        maker.onMarketData(Events.bookWithTrade(new long[] {}, new long[] {101, 500}, 110, 10));

        assertThat(connector.replaces().get(0).side()).isEqualTo(Side.BUY);
        assertThat(connector.replaces().get(0).limitPriceTicks()).as("one tick inside the other ask").isEqualTo(100L);
    }

    @Test
    void shouldNotQuoteWhileConnectorIsNotReady() {
        connector.setState(MarketConnectorState.DEGRADED);

        maker.onWakeup(new WakeupContext(kernel, 1L, "requote"));

        assertThat(connector.sent()).isEmpty();
        assertThat(maker.sendFailures()).as("it does not even try").isZero();
        assertThat(kernel.wakeupDelays()).as("but it keeps its requote timer running").hasSize(1);
    }

    @Test
    void shouldRequoteWhenConnectorBecomesReady() {
        connector.setState(MarketConnectorState.DEGRADED);
        maker.onWakeup(new WakeupContext(kernel, 1L, "requote"));

        connector.setState(MarketConnectorState.READY);
        maker.onSessionState(Events.state(MarketConnectorState.READY));

        assertThat(connector.orders()).hasSize(2);
    }

    @Test
    void shouldNotRequoteOnAFillThatArrivesWhileItIsBeingStopped() {
        maker.onStart(new StartContext(kernel));
        final OpenOrder bid = maker.bidQuote(0);
        assertThat(bid).isNotNull();
        connector.clear();
        AgentDriver.setLifecycleState(maker, LifecycleState.STOPPING);

        // Its whole bid is filled. A running maker would post a new one.
        maker.onExecutionReport(Events.fill(bid.clOrdId(), Side.BUY, QUOTE_SIZE, 98, QUOTE_SIZE, 0));

        assertThat(maker.position(0)).as("the fill is counted").isEqualTo(QUOTE_SIZE);
        assertThat(connector.sent()).as("and nothing new goes to the market").isEmpty();
        assertThat(maker.sendsRefusedWhileStopping()).isPositive();
    }

    // ---- fair value when its own quotes are the only ones trading ----------

    @Test
    void buyersLiftingAShadedAskShouldRaiseFairValueNotLowerIt() {
        final Solo solo = makerHolding(500L);
        final long fairBefore = solo.maker.fairValue(0);
        final OpenOrder ask = solo.maker.askQuote(0);
        assertThat(ask).isNotNull();
        assertThat(ask.priceTicks()).as("long 500: the ask is shaded five ticks down, below fair value")
                .isEqualTo(fairBefore + HALF_SPREAD - 5L);

        // Three buyers in turn lift the maker's ask. Each time the trade prints and the maker requotes.
        long previous = fairBefore;
        for (int buyer = 0; buyer < 3; buyer++) {
            solo.tradeAt(Side.SELL, 40L);
            assertThat(solo.maker.fairValue(0)).as("fair value after buyer %d", buyer + 1)
                    .isEqualTo(previous + HALF_SPREAD);
            previous = solo.maker.fairValue(0);
        }
    }

    @Test
    void sellersHittingAShadedBidShouldLowerFairValueByTheHalfSpreadOnly() {
        final Solo solo = makerHolding(-500L);
        final long fairBefore = solo.maker.fairValue(0);
        final OpenOrder bid = solo.maker.bidQuote(0);
        assertThat(bid).isNotNull();
        assertThat(bid.priceTicks()).as("short 500: the bid is shaded five ticks up, above fair value")
                .isEqualTo(fairBefore - HALF_SPREAD + 5L);

        solo.tradeAt(Side.BUY, 40L);

        assertThat(solo.maker.fairValue(0)).isEqualTo(fairBefore - HALF_SPREAD);
    }

    @Test
    void theTradePrintMayArriveBeforeTheFillReportWithTheSameResult() {
        final Solo solo = makerHolding(500L);
        final long fairBefore = solo.maker.fairValue(0);
        final OpenOrder ask = solo.maker.askQuote(0);
        assertThat(ask).isNotNull();
        final long price = ask.priceTicks();
        final ClOrdId id = ask.clOrdId();
        final long cum = ask.cumQty();
        final long leaves = ask.leavesQty();

        // The market-data session is ahead of the order-entry session this time.
        solo.maker.onMarketData(Events.bookWithTrade(new long[] {}, new long[] {price, leaves - 40}, price, 40));
        assertThat(solo.maker.fairValue(0)).as("already unshaded: the print is at its own ask")
                .isEqualTo(fairBefore + HALF_SPREAD);
        solo.confirmEverythingSent();
        solo.maker.onExecutionReport(Events.fill(id, Side.SELL, 40, price, cum + 40, leaves - 40));

        assertThat(solo.maker.fairValue(0)).isEqualTo(fairBefore + HALF_SPREAD);
    }

    @Test
    void aTradeBetweenOthersIsTakenAsItIs() {
        final Solo solo = makerHolding(500L);

        // A print at a price the maker has no order at and was not filled at.
        solo.maker.onMarketData(Events.bookWithTrade(new long[] {}, new long[] {}, 120, 10));

        assertThat(solo.maker.fairValue(0)).isEqualTo(120L);
    }

    /**
     * A maker alone in the market, holding the given position, with both quotes resting
     * and confirmed around a fair value of 100 that it learned from a trade between others.
     */
    private Solo makerHolding(final long position) {
        final FakeConnector own = new FakeConnector("MM" + position);
        final MarketMakerAgent m = new MarketMakerAgent(new AgentId("MM" + position), own, Events.AAPL,
                new MarketMakerAgent.Parameters(REFERENCE, HALF_SPREAD, QUOTE_SIZE, 100L, 1L, 5L,
                        5_000L, REQUOTE_INTERVAL, 5));
        AgentDriver.wireKernel(m, kernel);
        final Solo solo = new Solo(m, own);
        m.onStart(new StartContext(kernel));
        solo.confirmEverythingSent();
        // Build the position with one fill of the right quote.
        final boolean buy = position > 0L;
        final OpenOrder quote = buy ? m.bidQuote(0) : m.askQuote(0);
        assertThat(quote).isNotNull();
        m.onExecutionReport(Events.fill(quote.clOrdId(), buy ? Side.BUY : Side.SELL, Math.abs(position),
                quote.priceTicks(), Math.abs(position), 0));
        solo.confirmEverythingSent();
        // Others then trade at 100 with nobody else quoting: that is what the maker has to go on.
        m.onMarketData(Events.bookWithTrade(new long[] {}, new long[] {}, REFERENCE, 10));
        solo.confirmEverythingSent();
        assertThat(m.position(0)).isEqualTo(position);
        assertThat(m.fairValue(0)).isEqualTo(REFERENCE);
        return solo;
    }

    /** One maker with its own connector, and the market's side of the conversation played by hand. */
    private static final class Solo {

        private final MarketMakerAgent maker;
        private final FakeConnector connector;
        private int confirmed;

        Solo(final MarketMakerAgent makerArg, final FakeConnector connectorArg) {
            this.maker = makerArg;
            this.connector = connectorArg;
        }

        /** Have the market accept every new order and replace the maker has sent and not had answered. */
        void confirmEverythingSent() {
            // Confirming can make the maker send more, so the list is re-read each time round.
            while (confirmed < connector.sent().size()) {
                final FakeConnector.Sent sent = connector.sent().get(confirmed++);
                if (sent.order() != null) {
                    maker.onExecutionReport(Events.acknowledged(sent.id(), sent.order().side(),
                            sent.order().quantity()));
                } else if (sent.replace() != null) {
                    final long filled = filledSoFar(sent.replace().origClOrdId());
                    maker.onExecutionReport(Events.replaced(sent.id(), sent.replace().origClOrdId(),
                            sent.replace().side(), sent.replace().quantity() - filled));
                }
            }
        }

        /** Someone trades {@code quantity} against the maker's quote on {@code makerSide}. */
        void tradeAt(final Side makerSide, final long quantity) {
            final OpenOrder quote = makerSide == Side.SELL ? maker.askQuote(0) : maker.bidQuote(0);
            assertThat(quote).isNotNull();
            final long price = quote.priceTicks();
            maker.onExecutionReport(Events.fill(quote.clOrdId(), makerSide, quantity, price,
                    quote.cumQty() + quantity, quote.leavesQty() - quantity));
            confirmEverythingSent();
            // The print, with the book showing only the maker's own quotes. The market publishes the
            // book again each time the maker moves a quote, so this repeats until the maker is still.
            int sentBefore;
            do {
                sentBefore = connector.sent().size();
                final OpenOrder bid = maker.bidQuote(0);
                final OpenOrder ask = maker.askQuote(0);
                maker.onMarketData(Events.bookWithTrade(
                        bid == null ? new long[] {} : new long[] {bid.priceTicks(), bid.leavesQty()},
                        ask == null ? new long[] {} : new long[] {ask.priceTicks(), ask.leavesQty()},
                        price, quantity));
                confirmEverythingSent();
            } while (connector.sent().size() > sentBefore);
        }

        private long filledSoFar(final ClOrdId orderId) {
            for (int i = 0; i < maker.openOrderCount(); i++) {
                if (maker.openOrder(i).clOrdId().equals(orderId)) {
                    return maker.openOrder(i).cumQty();
                }
            }
            return 0L;
        }
    }
}

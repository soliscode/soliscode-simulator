/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.List;
import java.util.Map;
import java.util.Random;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * What a dealer learns from a request's end (T-0123, F-005 R-23, AC-37):
 * a win, a cover, traded away, and the price traded where a market sends
 * one. No market: the messages are fed in directly.
 *
 * <p>The dealer's half spread is 10 ticks at the reference size, so at a
 * value of 25,600 it offers a buyer 25,610 and bids a seller 25,590 while
 * its multiplier is 1.
 */
final class RfqDealerLearningTest {

    private static final String BOND = "UST10Y";
    private static final double VALUE = 25_600.0;
    private static final long SIZE = 1_000L;
    private static final long LIMIT = 3_000L;
    private static final long SECOND = 1_000_000_000L;
    private static final double RATE = 0.1;
    private static final double EPS = 1e-12;

    private FakeConnector connector;
    private FakeKernel kernel;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        kernel = new FakeKernel();
    }

    // ---- without a price ----------------------------------------------------

    @Test
    void aWinWidensTradedAwayNarrowsByTheRateAndACoverByItsWeightOfIt() {
        final RfqDealerAgent d = dealer(0.5, 0.0);

        final QuoteId won = quoted(d, "R1", Side.BUY);
        d.onExecutionReport(fill(won.value(), Side.SELL));
        assertThat(d.spreadMultiplier(0)).isCloseTo(1.1, within(EPS));

        d.onRfq(outcome(quoted(d, "R2", Side.SELL), QuoteResponseEvent.ResponseType.DONE_AWAY, RfqEvent.NO_PRICE,
                null));
        assertThat(d.spreadMultiplier(0)).isCloseTo(1.1 * 0.9, within(EPS));

        d.onRfq(outcome(quoted(d, "R3", Side.BUY), QuoteResponseEvent.ResponseType.COVER, RfqEvent.NO_PRICE, null));
        assertThat(d.spreadMultiplier(0)).isCloseTo(1.1 * 0.9 * 0.95, within(EPS));

        assertThat(d.won()).isEqualTo(1L);
        assertThat(d.lost()).isEqualTo(2L);
        assertThat(d.tradedAway()).isEqualTo(1L);
        assertThat(d.covered()).isEqualTo(1L);
        assertThat(d.pricedLosses()).isZero();
    }

    @Test
    void withoutTheNewSettingsACoverIsALossAsAnyAndAPriceIsUnused() {
        final RfqDealerAgent d = new RfqDealerAgent(new AgentId("DEALER"), connector, List.of(BOND),
                new Random(1L), new RfqDealerAgent.Settings(0.5, 0.0, 500_000_000L, RATE, 0.5, 2.0, 600 * SECOND,
                        5 * SECOND, 0.0, 500_000_000L, false, 0.0, 0.5), Map.of(BOND, dealing()));
        AgentDriver.wireKernel(d, kernel);
        observe(d, VALUE);
        assertThat(d.spreadMultiplier(0)).isEqualTo(1.0);

        d.onRfq(outcome(quoted(d, "R1", Side.BUY), QuoteResponseEvent.ResponseType.COVER, 25_606L, Side.BUY));
        assertThat(d.spreadMultiplier(0)).isCloseTo(0.9, within(EPS));
        assertThat(d.pricedLosses()).isZero();
    }

    @Test
    void theBoundsHold() {
        final RfqDealerAgent d = dealer(1.0, 0.0);
        for (int k = 0; k < 20; k++) {
            d.onRfq(outcome(quoted(d, "L" + k, Side.BUY), QuoteResponseEvent.ResponseType.COVER, RfqEvent.NO_PRICE,
                    null));
        }
        assertThat(d.spreadMultiplier(0)).isEqualTo(0.5);
        assertThat(d.covered()).isEqualTo(20L);
    }

    @Test
    void withALearningRateOfZeroNothingMovesButTheOutcomesAreCounted() {
        final RfqDealerAgent d = dealer(0.5, 0.5, 0.0);
        d.onRfq(outcome(quoted(d, "R1", Side.BUY), QuoteResponseEvent.ResponseType.COVER, 25_606L, Side.BUY));
        d.onRfq(outcome(quoted(d, "R2", Side.BUY), QuoteResponseEvent.ResponseType.DONE_AWAY, RfqEvent.NO_PRICE,
                null));
        assertThat(d.spreadMultiplier(0)).isEqualTo(1.0);
        assertThat(d.covered()).isEqualTo(1L);
        assertThat(d.tradedAway()).isEqualTo(1L);
        assertThat(d.pricedLosses()).isZero();
    }

    // ---- with a price -------------------------------------------------------

    @Test
    void aPriceAtickOrMoreBetterMovesItsShareOfTheWayToTheMultiplierThatWouldHaveWonOnABuyAndASell() {
        // Offered 25,610 (h 10): traded 25,606, a gap of 4. A tick inside wants h - 5, so m* = 0.5, and a half
        // of the way from 1 is 0.75.
        final RfqDealerAgent d = dealer(1.0, 0.5);
        d.onRfq(outcome(quoted(d, "R1", Side.BUY), QuoteResponseEvent.ResponseType.DONE_AWAY, 25_606L, Side.BUY));
        assertThat(d.spreadMultiplier(0)).isCloseTo(0.75, within(EPS));
        assertThat(d.pricedLosses()).isEqualTo(1L);
        assertThat(d.tradedAway()).isEqualTo(1L);

        // Bid to a seller at 0.75 (h 7.5, so 25,592): traded 25,594, a gap of 2. m* = 0.75 * 4.5 / 7.5 = 0.45,
        // and a half of the way, 0.6, clear of the floor of 0.5, so the weight and m_q both show.
        final RfqDealerAgent s = dealer(1.0, 0.5);
        final QuoteId first = quoted(s, "S0", Side.BUY);
        s.onRfq(outcome(first, QuoteResponseEvent.ResponseType.COVER, 25_606L, Side.BUY));
        final QuoteId bid = quoted(s, "S1", Side.SELL);
        assertThat(lastQuote().priceTicks()).isEqualTo(25_592L);
        s.onRfq(outcome(bid, QuoteResponseEvent.ResponseType.COVER, 25_594L, Side.SELL));
        assertThat(s.spreadMultiplier(0)).isCloseTo(0.6, within(EPS));
        assertThat(s.covered()).isEqualTo(2L);
        assertThat(s.pricedLosses()).isEqualTo(2L);
    }

    @Test
    void aGapLargerThanItsHalfSpreadTakesItTowardsNothingWithinItsBounds() {
        final RfqDealerAgent d = dealer(1.0, 1.0);
        d.onRfq(outcome(quoted(d, "R1", Side.BUY), QuoteResponseEvent.ResponseType.DONE_AWAY, 25_595L, Side.BUY));
        assertThat(d.spreadMultiplier(0)).isEqualTo(0.5);
    }

    @Test
    void aPriceAtOrWorseThanItsQuoteIsLearntFromAsNoPrice() {
        final RfqDealerAgent d = dealer(0.5, 0.5);
        // At its own offer: a tie it did not get.
        d.onRfq(outcome(quoted(d, "R1", Side.BUY), QuoteResponseEvent.ResponseType.COVER, 25_610L, Side.BUY));
        assertThat(d.spreadMultiplier(0)).isCloseTo(0.95, within(EPS));
        // Worse than its offer for the buyer: the client took a worse quote.
        d.onRfq(outcome(quoted(d, "R2", Side.BUY), QuoteResponseEvent.ResponseType.DONE_AWAY, 25_620L, Side.BUY));
        assertThat(d.spreadMultiplier(0)).isCloseTo(0.95 * 0.9, within(EPS));
        assertThat(d.pricedLosses()).isZero();
    }

    @Test
    void aLossNeverWidensItsSpreadWhenOtherLossesHaveNarrowedItSince() {
        final RfqDealerAgent d = dealer(1.0, 0.5);
        final QuoteId early = quoted(d, "R0", Side.BUY);
        // Three losses without a price since: 0.729.
        for (int k = 1; k <= 3; k++) {
            d.onRfq(outcome(quoted(d, "R" + k, Side.BUY), QuoteResponseEvent.ResponseType.DONE_AWAY,
                    RfqEvent.NO_PRICE, null));
        }
        assertThat(d.spreadMultiplier(0)).isCloseTo(0.729, within(EPS));
        // The early quote, at 1, lost by a tick: m* = 0.8, above 0.729. It stays.
        d.onRfq(outcome(early, QuoteResponseEvent.ResponseType.DONE_AWAY, 25_609L, Side.BUY));
        assertThat(d.spreadMultiplier(0)).isCloseTo(0.729, within(EPS));
        assertThat(d.pricedLosses()).isEqualTo(1L);
    }

    @Test
    void aTwoWayQuoteIsLearntFromOnTheSideTheResponseNames() {
        // Two-way, premium 0.25: h 12.5, bid 25,587, offer 25,613. Lifted elsewhere at 25,609: a gap of 4.
        final RfqDealerAgent d = dealer(1.0, 0.5, RATE, true);
        d.onRfq(new QuoteRequestEvent(0L, new QuoteReqId("T1"), BOND, null, SIZE, true, null));
        due(d, "T1");
        final DealerQuote both = lastQuote();
        assertThat(both.bidPriceTicks()).isEqualTo(25_587L);
        assertThat(both.offerPriceTicks()).isEqualTo(25_613L);
        d.onRfq(outcome(lastQuoteId(), QuoteResponseEvent.ResponseType.DONE_AWAY, 25_609L, Side.BUY));
        final double target = (12.5 - 4.0 - 1.0) / 12.5;
        assertThat(d.spreadMultiplier(0)).isCloseTo(1.0 + 0.5 * (target - 1.0), within(EPS));

        // Without a side on a two-way request it has no side to measure by: as no price.
        final RfqDealerAgent e = dealer(1.0, 0.5, RATE, true);
        e.onRfq(new QuoteRequestEvent(0L, new QuoteReqId("T2"), BOND, null, SIZE, true, null));
        due(e, "T2");
        e.onRfq(outcome(lastQuoteId(), QuoteResponseEvent.ResponseType.DONE_AWAY, 25_609L, null));
        assertThat(e.spreadMultiplier(0)).isCloseTo(0.9, within(EPS));
        assertThat(e.pricedLosses()).isZero();
    }

    // ---- which quote --------------------------------------------------------

    @Test
    void anOutcomeNamingItsEarlierQuoteWhileARevisionIsOnItsWayIsLearntFromByThatQuote() {
        final RfqDealerAgent d = dealer(1.0, 0.5);
        final QuoteId first = quoted(d, "R1", Side.BUY);
        assertThat(lastQuote().priceTicks()).isEqualTo(25_610L);
        // The value rises by 2: revised to 25,612.
        observe(d, VALUE + 2.0);
        assertThat(lastQuote().priceTicks()).isEqualTo(25_612L);
        assertThat(lastQuoteId()).isNotEqualTo(first);

        // The market had the first standing: traded 25,606, a gap of 4 from it (6 from the revision).
        d.onRfq(outcome(first, QuoteResponseEvent.ResponseType.DONE_AWAY, 25_606L, Side.BUY));
        assertThat(d.lost()).isEqualTo(1L);
        assertThat(d.tradedAway()).isEqualTo(1L);
        assertThat(d.spreadMultiplier(0)).isCloseTo(0.75, within(EPS));
        assertThat(d.openResponses()).isZero();
    }

    @Test
    void anOutcomeNamingAWithdrawnQuoteIsNoOutcome() {
        final RfqDealerAgent d = dealer(1.0, 0.0);
        final QuoteId quote = quoted(d, "R1", Side.BUY);
        // A trade elsewhere leaves it short 2,500: selling 1,000 more would pass its limit, so it withdraws.
        d.onExecutionReport(new ExecutionReportEvent(0L, new ClOrdId("ELSEWHERE"), null, BOND, Side.SELL,
                ExecType.TRADE, 0L, 2_500L, 2_500L, (long) VALUE, null, true));
        observe(d, VALUE);
        assertThat(connector.rfq("Z")).hasSize(1);

        d.onRfq(outcome(quote, QuoteResponseEvent.ResponseType.DONE_AWAY, RfqEvent.NO_PRICE, null));
        assertThat(d.lost()).isZero();
        assertThat(d.tradedAway()).isZero();
        assertThat(d.endedWithoutOutcome()).isEqualTo(1L);
        assertThat(d.spreadMultiplier(0)).isEqualTo(1.0);
    }

    // ---- the settings -------------------------------------------------------

    @Test
    void theWeightsAreChecked() {
        assertThatThrownBy(() -> settings(1.5, 0.0, RATE, false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> settings(-0.1, 0.0, RATE, false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> settings(0.5, 1.1, RATE, false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> settings(0.5, Double.NaN, RATE, false)).isInstanceOf(IllegalArgumentException.class);
        assertThat(settings(0.0, 1.0, RATE, false).coverWeight()).isZero();
    }

    // ---- helpers ------------------------------------------------------------

    private RfqDealerAgent dealer(final double coverWeight, final double priceWeight) {
        return dealer(coverWeight, priceWeight, RATE);
    }

    private RfqDealerAgent dealer(final double coverWeight, final double priceWeight, final double rate) {
        return dealer(coverWeight, priceWeight, rate, false);
    }

    private RfqDealerAgent dealer(final double coverWeight, final double priceWeight, final double rate,
                                  final boolean twoWay) {
        final RfqDealerAgent d = new RfqDealerAgent(new AgentId("DEALER"), connector, List.of(BOND),
                new Random(1L), settings(coverWeight, priceWeight, rate, twoWay), Map.of(BOND, dealing()));
        AgentDriver.wireKernel(d, kernel);
        observe(d, VALUE);
        return d;
    }

    private static RfqDealerAgent.Settings settings(final double coverWeight, final double priceWeight,
                                                    final double rate, final boolean twoWay) {
        return new RfqDealerAgent.Settings(0.5, 0.0, 500_000_000L, rate, 0.5, 2.0, 600 * SECOND, 5 * SECOND, 0.0,
                500_000_000L, twoWay, twoWay ? 0.25 : 0.0, 0.5, coverWeight, priceWeight);
    }

    /** Half spread 10 ticks at the reference size, no skew while flat, a 1-tick requote threshold. */
    private static RfqDealerAgent.Parameters dealing() {
        return new RfqDealerAgent.Parameters(new ValueModel(VALUE, 0.0, 1.0, 0.0), 10.0, SIZE, LIMIT, SIZE, 0.5,
                2.0, 1.0);
    }

    private QuoteId quoted(final RfqDealerAgent d, final String request, final Side side) {
        d.onRfq(new QuoteRequestEvent(0L, new QuoteReqId(request), BOND, side, SIZE, true, null));
        due(d, request);
        return lastQuoteId();
    }

    private void due(final RfqDealerAgent d, final String request) {
        d.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqDealerAgent.quoteTag(new QuoteReqId(request),
                BOND)));
    }

    private void observe(final RfqDealerAgent d, final double value) {
        d.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND, value));
    }

    private DealerQuote lastQuote() {
        final List<FakeConnector.RfqSent> quotes = connector.rfq("S");
        return (DealerQuote) quotes.get(quotes.size() - 1).payload();
    }

    private QuoteId lastQuoteId() {
        final List<FakeConnector.RfqSent> quotes = connector.rfq("S");
        return new QuoteId(quotes.get(quotes.size() - 1).id());
    }

    private static QuoteResponseEvent outcome(final QuoteId quote, final QuoteResponseEvent.ResponseType type,
                                              final long price, final @Nullable Side side) {
        return new QuoteResponseEvent(0L, quote, BOND, type, type.code(), price, null, side, 0L, null);
    }

    private static ExecutionReportEvent fill(final String id, final Side side) {
        return new ExecutionReportEvent(0L, new ClOrdId(id), null, BOND, side, ExecType.TRADE, 0L, SIZE, SIZE,
                (long) VALUE, null, true);
    }
}

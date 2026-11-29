/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * Two-way requests (T-0124, F-005 R-21, AC-31 and AC-32): when a
 * requester asks for both sides, what it does with a two-way quote, and
 * how a dealer quotes one. No market: the messages are fed in directly.
 */
final class RfqTwoWayTest {

    private static final String BOND = "UST10Y";
    private static final String OTHER = "UST30Y";
    private static final double VALUE = 25_600.0;
    private static final long SIZE = 1_000L;
    private static final long LIMIT = 3_000L;
    private static final double MAX_COST = 4.0;
    private static final double BID_OFFER = 2.0;
    private static final long SECOND = 1_000_000_000L;

    private FakeConnector connector;
    private FakeKernel kernel;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        kernel = new FakeKernel();
    }

    // ---- the chance --------------------------------------------------------

    @Test
    void theChanceIsTheShareAtTheReferencesAndRisesWithSizeAndBidOfferCappedAtOne() {
        final RfqRequesterAgent.TwoWay twoWay = new RfqRequesterAgent.TwoWay(0.2, SIZE, BID_OFFER, 0.5, 1.0);

        assertThat(twoWay.chance(SIZE, BID_OFFER)).isCloseTo(0.2, within(1e-12));
        assertThat(twoWay.chance(4 * SIZE, BID_OFFER)).as("four times the size, to the power 0.5")
                .isCloseTo(0.4, within(1e-12));
        assertThat(twoWay.chance(SIZE, 3 * BID_OFFER)).as("three times the bid-offer").isCloseTo(0.6, within(1e-12));
        assertThat(twoWay.chance(SIZE / 4, BID_OFFER / 2)).as("smaller and tighter").isCloseTo(0.05, within(1e-12));
        assertThat(twoWay.chance(16 * SIZE, 2 * BID_OFFER)).as("capped").isEqualTo(1.0);
        assertThat(RfqRequesterAgent.TwoWay.NONE.chance(16 * SIZE, 10 * BID_OFFER)).isZero();
    }

    @Test
    void theTwoWaySettingsAreChecked() {
        assertThatThrownBy(() -> new RfqRequesterAgent.TwoWay(1.5, SIZE, BID_OFFER, 1.0, 1.0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RfqRequesterAgent.TwoWay(0.2, 0L, BID_OFFER, 1.0, 1.0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RfqRequesterAgent.TwoWay(0.2, SIZE, 0.0, 1.0, 1.0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RfqRequesterAgent.TwoWay(0.2, SIZE, BID_OFFER, 4.5, 1.0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> requester(new RfqRequesterAgent.TwoWay(0.2, SIZE, BID_OFFER, 1.0, 1.0), 1L, 0.0))
                .as("asking two-way needs each instrument's bid-offer").isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void overManyRequestsItAsksTwoWayAtItsChance() {
        // At twice the reference bid-offer and the reference size, power 1: 0.15 x 2 = 0.3.
        final RfqRequesterAgent.TwoWay twoWay = new RfqRequesterAgent.TwoWay(0.15, SIZE, BID_OFFER / 2, 1.0, 1.0);
        int twoWayCount = 0;
        final int n = 4_000;
        for (long seed = 1; seed <= n; seed++) {
            connector.clearRfq();
            final RfqRequesterAgent a = requester(twoWay, seed, BID_OFFER);
            assertThat(a.twoWayChance(0)).isCloseTo(0.3, within(1e-12));
            arrive(a);
            if (((RfqRequest) connector.rfq("R").get(0).payload()).twoWay()) {
                twoWayCount++;
                assertThat(a.twoWaySent()).isEqualTo(1L);
            }
        }
        // Binomial(4000, 0.3): a standard deviation of about 29.
        assertThat(twoWayCount).isBetween(1_080, 1_320);
    }

    @Test
    void withoutATwoWayShareItAsksNoneAndDrawsAsBefore() {
        // An arrival without lists or a panel draws its instrument, its side and the next arrival's delay; asking
        // two-way adds one draw, between the side and the delay, and only with a share.
        final CountingRandom without = new CountingRandom(7L);
        final RfqRequesterAgent none = requester(RfqRequesterAgent.TwoWay.NONE, without, 0.0);
        arrive(none);
        assertThat(((RfqRequest) connector.rfq("R").get(0).payload()).twoWay()).isFalse();
        assertThat(none.twoWaySent()).isZero();
        assertThat(without.ints).isEqualTo(1);
        assertThat(without.booleans).isEqualTo(1);
        assertThat(without.doubles).as("the next arrival's delay alone").isEqualTo(1);

        connector.clearRfq();
        final CountingRandom with = new CountingRandom(7L);
        arrive(requester(new RfqRequesterAgent.TwoWay(0.01, SIZE, BID_OFFER, 1.0, 1.0), with, BID_OFFER));
        assertThat(with.doubles).as("the two-way draw, then the delay").isEqualTo(2);
    }

    @Test
    void itsListsStayOneWay() {
        final RfqRequesterAgent a = new RfqRequesterAgent(new AgentId("REQ"), connector, List.of(BOND, OTHER),
                new Random(3L), timing(), new RfqRequesterAgent.Lists(1.0, 2, 2, SECOND),
                RfqRequesterAgent.Panel.NONE, new RfqRequesterAgent.TwoWay(1.0, SIZE, BID_OFFER, 1.0, 1.0),
                Map.of(BOND, parameters(BID_OFFER), OTHER, parameters(BID_OFFER)));
        AgentDriver.wireKernel(a, kernel);
        a.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND, VALUE));
        a.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, OTHER, VALUE));

        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));

        final List<FakeConnector.RfqSent> lists = connector.rfq("RL");
        assertThat(lists).hasSize(1);
        @SuppressWarnings("unchecked")
        final List<RfqRequest> lines = (List<RfqRequest>) lists.get(0).payload();
        assertThat(lines).hasSize(2).noneMatch(RfqRequest::twoWay);
        assertThat(a.twoWaySent()).isZero();
    }

    // ---- the requester with two-way quotes ---------------------------------

    @Test
    void itTakesTheSideItDrewAtThatSidesPriceAndCountsTheTrade() {
        // The bid a tick below value, within the cost of 4; the offer 6 above, past it. A seller accepts at the
        // bid, a buyer passes: the price it weighs is its own side's.
        int sold = 0;
        int passedBuying = 0;
        for (long seed = 1; seed <= 16; seed++) {
            connector.clearRfq();
            final RfqRequesterAgent a = requester(alwaysTwoWay(), seed, BID_OFFER);
            final QuoteReqId request = arrive(a);
            assertThat(((RfqRequest) connector.rfq("R").get(0).payload()).side()).isNull();

            a.onRfq(twoWayQuote(request, "Q1", (long) VALUE - 1, (long) VALUE + 6));
            choose(a);

            if (connector.rfq("ACCEPT").isEmpty()) {
                assertThat(connector.rfq("PASS")).as("seed %d: a buyer passes", seed).hasSize(1);
                passedBuying++;
                continue;
            }
            final QuoteAcceptance acceptance = accepted();
            assertThat(acceptance.side()).as("seed %d: only a seller accepts", seed).isEqualTo(Side.SELL);
            assertThat(acceptance.quote()).isEqualTo(new QuoteId("Q1"));
            assertThat(acceptance.quantity()).isEqualTo(SIZE);
            assertThat(a.twoWaySent()).isEqualTo(1L);
            final ClOrdId id = new ClOrdId(connector.rfq("ACCEPT").get(0).id());
            a.onExecutionReport(fill(id, Side.SELL, (long) VALUE - 1));
            assertThat(a.position(0)).isEqualTo(-SIZE);
            assertThat(a.traded()).isEqualTo(1L);
            assertThat(a.twoWayTraded()).isEqualTo(1L);
            sold++;
        }
        assertThat(sold).as("seeds that drew a sell").isPositive();
        assertThat(passedBuying).as("seeds that drew a buy").isPositive();
    }

    @Test
    void anAnswerAfterAReconnectWithOneSideOnlyIsNotTakenForATwoWayRequestsQuote() {
        final RfqRequesterAgent a = requester(alwaysTwoWay(), 1L, BID_OFFER);
        final QuoteReqId request = arrive(a);
        dropOrderEntry(a);
        final String ask = connector.rfq("a").get(0).id();
        // Its quote shown again, with each side only; on the side it drew, if one-sided, it is not a quote.
        a.onRfq(answer(ask, request, "Q1", RfqEvent.NO_PRICE, (long) VALUE + 1));
        a.onRfq(answer(ask, request, "Q2", (long) VALUE - 1, RfqEvent.NO_PRICE));
        choose(a);
        assertThat(connector.rfq("ACCEPT")).isEmpty();
        assertThat(a.requestsRecovered()).isEqualTo(1L);

        // With both, it is, and taken.
        a.onRfq(answer(ask, request, "Q3", (long) VALUE - 1, (long) VALUE + 1));
        choose(a);
        assertThat(accepted().quote()).isEqualTo(new QuoteId("Q3"));
    }

    @Test
    void itPassesWhenItsSidesPriceIsBeyondItsCostWhateverTheOtherSide() {
        final RfqRequesterAgent a = requester(alwaysTwoWay(), 1L, BID_OFFER);
        final QuoteReqId request = arrive(a);
        // Both sides 5 ticks from value, past its cost of 4 whichever side it drew.
        a.onRfq(twoWayQuote(request, "Q1", (long) VALUE - 5, (long) VALUE + 5));
        choose(a);

        assertThat(connector.rfq("ACCEPT")).isEmpty();
        assertThat(connector.rfq("PASS")).hasSize(1);
        assertThat(a.passed()).isEqualTo(1L);
    }

    @Test
    void aOneSidedAnswerToATwoWayRequestIsIgnored() {
        final RfqRequesterAgent a = requester(alwaysTwoWay(), 1L, BID_OFFER);
        final QuoteReqId request = arrive(a);
        a.onRfq(new QuoteEvent(kernel.currentTime(), request, new QuoteId("Q1"), BOND, RfqEvent.NO_PRICE, 0L,
                (long) VALUE + 1, SIZE, true, null));
        a.onRfq(new QuoteEvent(kernel.currentTime(), request, new QuoteId("Q2"), BOND, (long) VALUE - 1, SIZE,
                RfqEvent.NO_PRICE, 0L, true, null));
        choose(a);

        assertThat(a.quotesShown()).isZero();
        assertThat(a.requestsQuoted()).isZero();
        assertThat(connector.rfq("ACCEPT")).isEmpty();
        assertThat(connector.rfq("PASS")).isEmpty();
    }

    // ---- the dealer ----------------------------------------------------------

    @Test
    void aDealerQuotesBothSidesWiderByItsPremium() {
        final RfqDealerAgent d = dealer(true, 0.5, VALUE);
        d.onRfq(twoWayInvitation("R1", SIZE));
        due(d, "R1");

        final DealerQuote quote = lastQuote();
        assertThat(quote.twoWay()).isTrue();
        // Its one-way half spread of 2 at the reference size, times 1.5: 3 a side.
        assertThat(quote.bidPriceTicks()).isEqualTo(25_597L);
        assertThat(quote.offerPriceTicks()).isEqualTo(25_603L);
        assertThat(quote.quantity()).isEqualTo(SIZE);
        assertThat(d.priceFor(0, Side.BUY, SIZE)).as("one-way, to a buyer").isEqualTo(25_602L);
        assertThat(d.twoWayPriceFor(0, SIZE)).isEqualTo(new RfqDealerAgent.TwoWayPrice(25_597L, 25_603L));
        assertThat(d.twoWayInvited()).isEqualTo(1L);
        assertThat(d.twoWayQuoted()).isEqualTo(1L);
        assertThat(d.quoted()).isEqualTo(1L);
    }

    @Test
    void bothSidesAreSkewedAlikeByItsInventory() {
        final RfqDealerAgent longDealer = dealer(true, 0.5, VALUE);
        // Long 2,000: 2 lots x 0.5 = 1 tick, lowering both.
        longDealer.onExecutionReport(dealerFill("EARLIER", Side.BUY, 2 * SIZE));
        assertThat(longDealer.twoWayPriceFor(0, SIZE)).isEqualTo(new RfqDealerAgent.TwoWayPrice(25_596L, 25_602L));

        final RfqDealerAgent shortDealer = dealer(true, 0.5, VALUE);
        shortDealer.onExecutionReport(dealerFill("EARLIER", Side.SELL, 2 * SIZE));
        assertThat(shortDealer.twoWayPriceFor(0, SIZE)).isEqualTo(new RfqDealerAgent.TwoWayPrice(25_598L, 25_604L));
    }

    @Test
    void theBidIsAtLeastATickAndBelowTheOffer() {
        final RfqDealerAgent cheap = dealer(true, 0.5, 0.5);
        final RfqDealerAgent.TwoWayPrice price = cheap.twoWayPriceFor(0, SIZE);
        assertThat(price.bidTicks()).isEqualTo(1L);
        assertThat(price.offerTicks()).isGreaterThan(price.bidTicks());
    }

    @Test
    void withoutTheSettingItDeclinesATwoWayInvitation() {
        final RfqDealerAgent d = dealer(false, 0.0, VALUE);
        d.onRfq(twoWayInvitation("R1", SIZE));

        assertThat(connector.rfq("AG")).hasSize(1);
        assertThat(connector.rfq("S")).isEmpty();
        assertThat(d.declined()).isEqualTo(1L);
        assertThat(d.twoWayInvited()).isZero();
    }

    @Test
    void itPassesWhenATradeOnEitherSideWouldTakeItPastItsLimit() {
        final RfqDealerAgent d = dealer(true, 0.5, VALUE);
        // Long 2,500: selling to a buyer leaves 1,500, but buying from a seller 3,500, past 3,000.
        d.onExecutionReport(dealerFill("EARLIER", Side.BUY, 2_500L));
        d.onRfq(twoWayInvitation("R1", SIZE));

        assertThat(connector.rfq("AG")).hasSize(1);
        assertThat(connector.rfq("S")).isEmpty();
        assertThat(d.passed()).isEqualTo(1L);
        assertThat(d.twoWayInvited()).isEqualTo(1L);
        assertThat(d.twoWayQuoted()).isZero();
    }

    @Test
    void aLiveTwoWayQuoteIsWithdrawnOnceATradeOnEitherSideWouldTakeItPastItsLimit() {
        final RfqDealerAgent d = dealer(true, 0.5, VALUE);
        d.onRfq(twoWayInvitation("R1", SIZE));
        due(d, "R1");
        // Long 2,500 since: buying 1,000 more from a seller would take it to 3,500, past 3,000.
        d.onExecutionReport(dealerFill("ELSEWHERE", Side.BUY, 2_500L));
        observe(d, VALUE);

        assertThat(connector.rfq("Z")).hasSize(1);
        assertThat(d.withdrawn()).isEqualTo(1L);
    }

    @Test
    void aTwoWayLineAddsNothingToTheSkewOfTheListsOtherLines() {
        final RfqDealerAgent d = new RfqDealerAgent(new AgentId("DEALER"), connector, List.of(BOND, OTHER),
                new Random(1L), new RfqDealerAgent.Settings(0.5, 0.0, 500_000_000L, 0.0, 0.5, 2.0, 600 * SECOND,
                5 * SECOND, 0.0, 500_000_000L, true, 0.5),
                Map.of(BOND, dealing(), OTHER, dealing()));
        AgentDriver.wireKernel(d, kernel);
        observe(d, VALUE);
        d.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, OTHER,
                VALUE));
        // A list invited whole: a two-way line in BOND, a buyer's line in OTHER.
        // Twice the lot: counted long or short by mistake, it would move the other line's offer a whole tick.
        d.onRfq(new QuoteRequestEvent(0L, new QuoteReqId("L1"), BOND, null, 2 * SIZE, true, null, "L1"));
        d.onRfq(new QuoteRequestEvent(0L, new QuoteReqId("L1"), OTHER, Side.BUY, SIZE, true, null, "L1"));
        d.onWakeup(new WakeupContext(kernel, kernel.currentTime(),
                RfqDealerAgent.quoteTag(new QuoteReqId("L1"), OTHER)));

        // As the line alone: half spread 2 from the value, no skew; a one-way buyer's line would add a lot short.
        assertThat(lastQuote().priceTicks()).isEqualTo(25_602L);
    }

    @Test
    void itRevisesWhenEitherSideMovesItsThresholdAndCountsTheQuoteOnce() {
        final RfqDealerAgent d = dealer(true, 0.5, VALUE);
        d.onRfq(twoWayInvitation("R1", SIZE));
        due(d, "R1");
        assertThat(connector.rfq("S")).hasSize(1);

        // Both sides move 2 ticks, past its 1-tick threshold.
        observe(d, VALUE + 2.0);
        assertThat(connector.rfq("S")).hasSize(2);
        assertThat(lastQuote().twoWay()).isTrue();
        assertThat(d.revised()).isEqualTo(1L);
        assertThat(d.twoWayQuoted()).as("a revision is not a quote").isEqualTo(1L);
    }

    // ---- helpers -------------------------------------------------------------

    private static RfqRequesterAgent.TwoWay alwaysTwoWay() {
        return new RfqRequesterAgent.TwoWay(1.0, SIZE, BID_OFFER, 1.0, 1.0);
    }

    private RfqRequesterAgent requester(final RfqRequesterAgent.TwoWay twoWay, final long seed,
                                        final double bidOffer) {
        return requester(twoWay, new Random(seed), bidOffer);
    }

    private RfqRequesterAgent requester(final RfqRequesterAgent.TwoWay twoWay, final Random rng,
                                        final double bidOffer) {
        final RfqRequesterAgent a = new RfqRequesterAgent(new AgentId("REQ"), connector, List.of(BOND),
                rng, timing(), RfqRequesterAgent.Lists.NONE, RfqRequesterAgent.Panel.NONE, twoWay,
                Map.of(BOND, parameters(bidOffer)));
        AgentDriver.wireKernel(a, kernel);
        a.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND,
                VALUE));
        return a;
    }

    private static RfqRequesterAgent.Timing timing() {
        return new RfqRequesterAgent.Timing(1.0, 3 * SECOND, 200_000_000L, 600 * SECOND, 5 * SECOND);
    }

    private static RfqRequesterAgent.Parameters parameters(final double bidOffer) {
        return new RfqRequesterAgent.Parameters(new ValueModel(VALUE, 0.0, 1.0, 0.0), SIZE, 5 * SIZE, MAX_COST,
                SIZE, RfqRequesterAgent.DEFAULT_DEALERS_MIN, RfqRequesterAgent.DEFAULT_DEALERS_MAX, bidOffer);
    }

    private QuoteReqId arrive(final RfqRequesterAgent a) {
        final int before = connector.rfq("R").size();
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        final List<FakeConnector.RfqSent> requests = connector.rfq("R");
        assertThat(requests.size()).isGreaterThan(before);
        return new QuoteReqId(requests.get(requests.size() - 1).id());
    }

    private void choose(final RfqRequesterAgent a) {
        kernel.advanceSeconds(3.0);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.CHOOSE_TAG));
    }

    private void dropOrderEntry(final RfqRequesterAgent a) {
        a.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.DEGRADED.name()));
        a.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.READY.name(), true));
    }

    /** An answer 0 to the status request {@code ask}, about a quote with these prices. */
    private QuoteStatusEvent answer(final String ask, final QuoteReqId request, final String quote, final long bid,
                                    final long offer) {
        return new QuoteStatusEvent(kernel.currentTime(), request, new QuoteId(quote), BOND,
                QuoteStatusEvent.Status.ACCEPTED, QuoteStatusEvent.Status.ACCEPTED.code(), null,
                new QuoteStatusReqId(ask), bid, bid == RfqEvent.NO_PRICE ? 0L : SIZE, offer,
                offer == RfqEvent.NO_PRICE ? 0L : SIZE, true, null);
    }

    private QuoteEvent twoWayQuote(final QuoteReqId request, final String quote, final long bid, final long offer) {
        return new QuoteEvent(kernel.currentTime(), request, new QuoteId(quote), BOND, bid, SIZE, offer, SIZE, true,
                null);
    }

    private QuoteAcceptance accepted() {
        final List<FakeConnector.RfqSent> acceptances = connector.rfq("ACCEPT");
        assertThat(acceptances).hasSize(1);
        return (QuoteAcceptance) acceptances.get(0).payload();
    }

    private static ExecutionReportEvent fill(final ClOrdId id, final Side side, final long price) {
        return new ExecutionReportEvent(0L, id, null, BOND, side, ExecType.TRADE, 0L, SIZE, SIZE, price, null, true);
    }

    private RfqDealerAgent dealer(final boolean twoWay, final double premium, final double mean) {
        final RfqDealerAgent d = new RfqDealerAgent(new AgentId("DEALER"), connector, List.of(BOND), new Random(1L),
                new RfqDealerAgent.Settings(0.5, 0.0, 500_000_000L, 0.0, 0.5, 2.0, 600 * SECOND, 5 * SECOND, 0.0,
                        500_000_000L, twoWay, premium),
                Map.of(BOND, new RfqDealerAgent.Parameters(new ValueModel(mean, 0.0, 1.0, 0.0), 2.0, SIZE, LIMIT,
                        SIZE, 0.5, 2.0, 1.0)));
        AgentDriver.wireKernel(d, kernel);
        observe(d, mean);
        return d;
    }

    private static RfqDealerAgent.Parameters dealing() {
        return new RfqDealerAgent.Parameters(new ValueModel(VALUE, 0.0, 1.0, 0.0), 2.0, SIZE, LIMIT, SIZE, 0.5, 2.0,
                1.0);
    }

    private void observe(final RfqDealerAgent d, final double value) {
        d.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND, value));
    }

    private static QuoteRequestEvent twoWayInvitation(final String id, final long size) {
        return new QuoteRequestEvent(0L, new QuoteReqId(id), BOND, null, size, true, null);
    }

    private void due(final RfqDealerAgent d, final String id) {
        d.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqDealerAgent.quoteTag(new QuoteReqId(id), BOND)));
    }

    private DealerQuote lastQuote() {
        final List<FakeConnector.RfqSent> quotes = connector.rfq("S");
        return (DealerQuote) quotes.get(quotes.size() - 1).payload();
    }

    /** A random stream that counts its draws, by kind. */
    private static final class CountingRandom extends Random {

        private static final long serialVersionUID = 1L;
        private int doubles;
        private int booleans;
        private int ints;

        CountingRandom(final long seed) {
            super(seed);
        }

        @Override
        public double nextDouble() {
            doubles++;
            return super.nextDouble();
        }

        @Override
        public boolean nextBoolean() {
            booleans++;
            return super.nextBoolean();
        }

        @Override
        public int nextInt(final int bound) {
            ints++;
            return super.nextInt(bound);
        }
    }

    private static ExecutionReportEvent dealerFill(final String id, final Side side, final long quantity) {
        return new ExecutionReportEvent(0L, new ClOrdId(id), null, BOND, side, ExecType.TRADE, 0L, quantity, quantity,
                (long) VALUE, null, true);
    }
}

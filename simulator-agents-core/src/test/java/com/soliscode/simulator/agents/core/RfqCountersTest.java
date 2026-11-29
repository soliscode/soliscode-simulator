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
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteCounter;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StopContext;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * Counters (T-0121, F-005 R-22, AC-34 and AC-35): when a requester
 * counters a quote and what it does with the answer, and how a dealer
 * answers one. No market: the messages are fed in directly.
 */
final class RfqCountersTest {

    private static final String BOND = "UST10Y";
    private static final String OTHER = "UST30Y";
    private static final double VALUE = 25_600.0;
    private static final long SIZE = 1_000L;
    private static final long LIMIT = 3_000L;
    private static final double MAX_COST = 4.0;
    private static final double MARGIN = 3.0;
    private static final double BID_OFFER = 2.0;
    private static final long SECOND = 1_000_000_000L;
    private static final long BUY_LIMIT = (long) VALUE + (long) MAX_COST;

    private FakeConnector connector;
    private FakeKernel kernel;
    private @Nullable QuoteReqId lastRequest;
    private @Nullable Side lastSide;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        kernel = new FakeKernel();
    }

    // ---- the chance and the settings -------------------------------------

    @Test
    void theChanceIsTheShareAtTheReferencesAndRisesWithSizeAndBidOfferCappedAtOne() {
        final RfqRequesterAgent.Counters counters = new RfqRequesterAgent.Counters(0.2, SIZE, BID_OFFER, 0.5, 1.0,
                0.5);

        assertThat(counters.chance(SIZE, BID_OFFER)).isCloseTo(0.2, within(1e-12));
        assertThat(counters.chance(4 * SIZE, BID_OFFER)).isCloseTo(0.4, within(1e-12));
        assertThat(counters.chance(SIZE, 3 * BID_OFFER)).isCloseTo(0.6, within(1e-12));
        assertThat(counters.chance(16 * SIZE, 2 * BID_OFFER)).isEqualTo(1.0);
        assertThat(RfqRequesterAgent.Counters.NONE.chance(16 * SIZE, 10 * BID_OFFER)).isZero();
    }

    @Test
    void theCounterSettingsAreChecked() {
        assertThatThrownBy(() -> new RfqRequesterAgent.Counters(1.5, SIZE, BID_OFFER, 1.0, 1.0, 0.5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RfqRequesterAgent.Counters(0.2, SIZE, BID_OFFER, 1.0, 1.0, 1.0))
                .as("a fraction of 1 counters at the quote").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> requester(always(), new Random(1L), 0.0))
                .as("countering needs a margin").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RfqDealerAgent.Parameters(new ValueModel(VALUE, 0.0, 1.0, 0.0), 2.0, SIZE,
                LIMIT, SIZE, 0.5, 2.0, 1.0, -1.0)).isInstanceOf(IllegalArgumentException.class);
    }

    // ---- when the requester counters --------------------------------------

    @Test
    void itAcceptsWithinItsLimitPassesFarPastItAndCountersJustPastIt() {
        // Within the limit: accepted, as before.
        RfqRequesterAgent a = buying(always());
        a.onRfq(quote(lastRequest(), "Q1", BUY_LIMIT));
        choose(a);
        assertThat(connector.rfq("ACCEPT")).hasSize(1);
        assertThat(connector.rfq("COUNTER")).isEmpty();

        // Past it by more than the margin (3): passed on.
        connector.clearRfq();
        a = buying(always());
        a.onRfq(quote(lastRequest(), "Q2", BUY_LIMIT + 4));
        choose(a);
        assertThat(connector.rfq("PASS")).hasSize(1);
        assertThat(connector.rfq("COUNTER")).isEmpty();

        // Past it by 2, within the margin: countered halfway, at 25,605, the best quote, its side and size.
        connector.clearRfq();
        a = buying(always());
        a.onRfq(quote(lastRequest(), "Q3", BUY_LIMIT + 3));
        a.onRfq(quote(lastRequest(), "Q4", BUY_LIMIT + 2));
        choose(a);
        final QuoteCounter counter = onlyCounter();
        assertThat(counter.quote()).isEqualTo(new QuoteId("Q4"));
        assertThat(counter.side()).isEqualTo(Side.BUY);
        assertThat(counter.quantity()).isEqualTo(SIZE);
        assertThat(counter.priceTicks()).isEqualTo(BUY_LIMIT + 1);
        assertThat(connector.rfq("PASS")).isEmpty();
        assertThat(a.countersSent()).isEqualTo(1L);
    }

    @Test
    void aSellerCountersUpAndAtLeastATickBetterThanTheQuote() {
        final RfqRequesterAgent a = selling(always());
        final long sellLimit = (long) VALUE - (long) MAX_COST;
        // A tick past its limit: halfway is 25,595.5, rounded up in its favour to 25,596, a tick above the quote.
        a.onRfq(quote(lastRequest(), "Q1", sellLimit - 1));
        choose(a);
        assertThat(onlyCounter().priceTicks()).isEqualTo(sellLimit);
    }

    @Test
    void overManyRequestsItCountersAtItsChance() {
        final RfqRequesterAgent.Counters counters = new RfqRequesterAgent.Counters(0.3, SIZE, BID_OFFER, 1.0, 1.0,
                0.5);
        int countered = 0;
        final int n = 2_000;
        for (long seed = 1; seed <= n; seed++) {
            connector.clearRfq();
            final RfqRequesterAgent a = requester(counters, new Random(seed), MARGIN);
            final QuoteReqId request = arrive(a);
            final Side side = ((RfqRequest) connector.rfq("R").get(0).payload()).side();
            a.onRfq(quote(request, "Q1", side == Side.BUY ? BUY_LIMIT + 1 : (long) VALUE - (long) MAX_COST - 1));
            choose(a);
            if (!connector.rfq("COUNTER").isEmpty()) {
                countered++;
            } else {
                assertThat(connector.rfq("PASS")).hasSize(1);
            }
        }
        // Binomial(2000, 0.3): a standard deviation of about 20.
        assertThat(countered).isBetween(540, 660);
    }

    @Test
    void withoutCountersItDrawsAsBefore() {
        final CountingRandom rng = new CountingRandom(7L);
        final RfqRequesterAgent a = requester(RfqRequesterAgent.Counters.NONE, rng, 0.0);
        final QuoteReqId request = arrive(a);
        final int before = rng.doubles;
        final Side side = ((RfqRequest) connector.rfq("R").get(0).payload()).side();
        a.onRfq(quote(request, "Q1", side == Side.BUY ? BUY_LIMIT + 1 : (long) VALUE - (long) MAX_COST - 1));
        choose(a);
        assertThat(connector.rfq("PASS")).hasSize(1);
        assertThat(rng.doubles).as("no draw for a counter").isEqualTo(before);
    }

    // ---- the answers --------------------------------------------------------

    @Test
    void whileItsCounterIsUnansweredNothingIsSentAndItsFillIsTheTrade() {
        final RfqRequesterAgent a = buying(always());
        a.onRfq(quote(lastRequest(), "Q1", BUY_LIMIT + 2));
        choose(a);
        final ClOrdId counter = counterId();
        connector.clearRfq();

        choose(a);
        a.onRfq(quote(lastRequest(), "Q2", BUY_LIMIT + 3));
        choose(a);
        assertThat(connector.rfq()).as("nothing about the request while countered").isEmpty();
        assertThat(a.rfqAnswersDue()).containsExactly(counter);

        a.onExecutionReport(fill(counter, Side.BUY, BUY_LIMIT + 1));
        assertThat(a.position(0)).isEqualTo(SIZE);
        assertThat(a.traded()).isEqualTo(1L);
        assertThat(a.countersAccepted()).isEqualTo(1L);
        assertThat(a.hasOpenRequest(0)).isFalse();
        assertThat(a.rfqAnswersDue()).isEmpty();
    }

    @Test
    void aReQuoteWithinTheReachItCounteredWithinIsTakenAndNeverCountered() {
        final RfqRequesterAgent a = buying(always());
        a.onRfq(quote(lastRequest(), "Q1", BUY_LIMIT + 3));
        choose(a);
        final ClOrdId counter = counterId();
        connector.clearRfq();

        // As the market project's venue sends a re-quote: the old quote removed, then the new one naming the counter.
        a.onRfq(status(new QuoteId("Q1"), QuoteStatusEvent.Status.REMOVED_FROM_MARKET, null));
        assertThat(connector.rfq()).isEmpty();
        a.onRfq(requote(lastRequest(), "Q2", BUY_LIMIT + 1, counter.value()));

        final QuoteAcceptance taken = accepted();
        assertThat(taken.quote()).isEqualTo(new QuoteId("Q2"));
        assertThat(a.countersRequoted()).isEqualTo(1L);
        a.onExecutionReport(fill(new ClOrdId(connector.rfq("ACCEPT").get(0).id()), Side.BUY, BUY_LIMIT + 1));
        assertThat(a.requotesTraded()).isEqualTo(1L);
        assertThat(connector.rfq("COUNTER")).isEmpty();
    }

    @Test
    void aReQuoteStillPastTheReachIsPassedOnNotCounteredAgain() {
        final RfqRequesterAgent a = buying(always());
        a.onRfq(quote(lastRequest(), "Q1", BUY_LIMIT + 3));
        choose(a);
        final ClOrdId counter = counterId();
        connector.clearRfq();

        a.onRfq(requote(lastRequest(), "Q2", BUY_LIMIT + 4, counter.value()));
        assertThat(connector.rfq("PASS")).hasSize(1);
        assertThat(connector.rfq("COUNTER")).isEmpty();
    }

    @Test
    void aDeclineOrAnExpiryHasItChooseAndAStatusNamingAnotherCounterDoesNot() {
        final RfqRequesterAgent a = buying(always());
        a.onRfq(quote(lastRequest(), "Q1", BUY_LIMIT + 2));
        choose(a);
        final ClOrdId counter = counterId();
        connector.clearRfq();

        a.onRfq(status(new QuoteId("Q1"), QuoteStatusEvent.Status.ACCEPTED, "V-OTHER"));
        assertThat(connector.rfq()).as("about another counter").isEmpty();
        a.onRfq(status(new QuoteId("Q1"), QuoteStatusEvent.Status.ACCEPTED, counter.value()));
        assertThat(a.countersDeclined()).isEqualTo(1L);
        assertThat(connector.rfq("PASS")).as("the quote stands, past its limit: passed on").hasSize(1);
        assertThat(connector.rfq("COUNTER")).isEmpty();
    }

    @Test
    void aZeroWithoutTheCountersIdAboutTheCounteredQuoteEndsIt() {
        final RfqRequesterAgent a = buying(always());
        a.onRfq(quote(lastRequest(), "Q1", BUY_LIMIT + 2));
        choose(a);
        connector.clearRfq();

        a.onRfq(status(new QuoteId("Q1"), QuoteStatusEvent.Status.ACCEPTED, null));
        assertThat(a.countersDeclined()).isEqualTo(1L);
        assertThat(connector.rfq("PASS")).hasSize(1);
    }

    @Test
    void aRefusalByStatusByBusinessRejectOrByExecutionReportHasItChoose() {
        RfqRequesterAgent a = buying(always());
        a.onRfq(quote(lastRequest(), "Q1", BUY_LIMIT + 2));
        choose(a);
        a.onRfq(status(new QuoteId("R1"), QuoteStatusEvent.Status.REJECTED, counterId().value()));
        assertThat(a.countersRefused()).isEqualTo(1L);
        assertThat(connector.rfq("PASS")).hasSize(1);

        connector.clearRfq();
        a = buying(always());
        a.onRfq(quote(lastRequest(), "Q1", BUY_LIMIT + 2));
        choose(a);
        a.onBusinessReject(new BusinessRejectEvent(0L, "AJ", counterId().value(), 0, "Negotiation is not enabled"));
        assertThat(a.countersRefused()).isEqualTo(1L);
        assertThat(connector.rfq("PASS")).hasSize(1);

        connector.clearRfq();
        a = buying(always());
        a.onRfq(quote(lastRequest(), "Q1", BUY_LIMIT + 2));
        choose(a);
        a.onExecutionReport(new ExecutionReportEvent(0L, counterId(), null, BOND, Side.BUY, ExecType.REJECTED, 0L,
                0L, 0L, 0L, "refused", true));
        assertThat(a.countersRefused()).isEqualTo(1L);
        assertThat(connector.rfq("PASS")).hasSize(1);
    }

    @Test
    void itsQuoteGoneWithNoReQuoteWithinTheGatherEndsTheCounter() {
        final RfqRequesterAgent a = buying(always());
        a.onRfq(quote(lastRequest(), "Q1", BUY_LIMIT + 2));
        choose(a);
        connector.clearRfq();

        a.onRfq(status(new QuoteId("Q1"), QuoteStatusEvent.Status.REMOVED_FROM_MARKET, null));
        kernel.advanceSeconds(0.1);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.CHOOSE_TAG));
        assertThat(connector.rfq()).as("still within the gather").isEmpty();
        kernel.advanceSeconds(0.2);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.CHOOSE_TAG));
        assertThat(a.countersRefused()).isEqualTo(1L);
        assertThat(connector.rfq("PASS")).hasSize(1);
    }

    @Test
    void atStopItsCounterIsOwedAndTheRequestNotPassedOn() {
        final RfqRequesterAgent a = buying(always());
        a.onRfq(quote(lastRequest(), "Q1", BUY_LIMIT + 2));
        choose(a);
        final ClOrdId counter = counterId();
        connector.clearRfq();

        a.onStop(new StopContext(kernel, "end"));
        assertThat(connector.rfq("PASS")).isEmpty();
        assertThat(a.rfqAnswersDue()).containsExactly(counter);
    }

    @Test
    void aCounterInFlightAtAReconnectIsNotChosenForUntilAnswered() {
        final RfqRequesterAgent a = buying(always());
        a.onRfq(quote(lastRequest(), "Q1", BUY_LIMIT + 2));
        choose(a);
        final ClOrdId counter = counterId();
        a.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.DEGRADED.name()));
        a.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.READY.name(), true));
        assertThat(a.rfqAnswersDue()).contains(counter);
        // Taken up by an answer about its request and its quote; its time to choose has long passed.
        final String ask = connector.rfq("a").get(0).id();
        connector.clearRfq();
        a.onRfq(new QuoteStatusEvent(kernel.currentTime(), lastRequest(), new QuoteId("Q1"), BOND,
                QuoteStatusEvent.Status.ACCEPTED, 0, null, new com.soliscode.simulator.agent.api.QuoteStatusReqId(ask),
                RfqEvent.NO_PRICE, 0L, BUY_LIMIT + 2, SIZE, true, null));
        assertThat(a.requestsRecovered()).isEqualTo(1L);
        choose(a);
        assertThat(connector.rfq()).as("nothing sent while its counter is unanswered").isEmpty();
        a.onExecutionReport(fill(counter, Side.BUY, BUY_LIMIT + 1));
        assertThat(a.countersAccepted()).isEqualTo(1L);
        assertThat(a.traded()).isEqualTo(1L);
    }

    @Test
    void aListsLineCountersAtItsLineSize() {
        final RfqRequesterAgent a = new RfqRequesterAgent(new AgentId("REQ"), connector, List.of(BOND, OTHER),
                new Random(3L), timing(), new RfqRequesterAgent.Lists(1.0, 2, 2, 3 * SECOND),
                RfqRequesterAgent.Panel.NONE, RfqRequesterAgent.TwoWay.NONE,
                new RfqRequesterAgent.Counters(1.0, SIZE, BID_OFFER, 0.0, 1.0, 0.5),
                Map.of(BOND, parameters(MARGIN), OTHER, parameters(MARGIN)));
        AgentDriver.wireKernel(a, kernel);
        a.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND, VALUE));
        a.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, OTHER, VALUE));
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        final FakeConnector.RfqSent sent = connector.rfq("RL").get(0);
        @SuppressWarnings("unchecked")
        final List<RfqRequest> lines = (List<RfqRequest>) sent.payload();
        final RfqRequest first = lines.get(0);
        final long past = first.side() == Side.BUY ? BUY_LIMIT + 2 : (long) VALUE - (long) MAX_COST - 2;
        a.onRfq(new QuoteEvent(0L, new QuoteReqId(sent.id()), new QuoteId("L1"), first.instrument(),
                first.side() == Side.SELL ? past : RfqEvent.NO_PRICE, 0L,
                first.side() == Side.BUY ? past : RfqEvent.NO_PRICE, 0L, true, null));
        choose(a);
        assertThat(onlyCounter().quantity()).isEqualTo(SIZE / 2);
        assertThat(a.listCountersSent()).isEqualTo(1L);
    }

    // ---- the dealer -----------------------------------------------------------

    @Test
    void aDealerAcceptsACounterAtOrBeyondItsLimitAfterItsDelayAndItsFillIsAWin() {
        final RfqDealerAgent d = dealer(1.0, 0.5);
        final QuoteId quote = quoted(d, "R1");
        assertThat(lastQuote().priceFor(Side.BUY)).isEqualTo((long) VALUE + 2);

        d.onRfq(counter(quote, (long) VALUE + 1, Side.BUY));
        assertThat(connector.rfq("ACCEPT_COUNTER")).as("not before its delay").isEmpty();
        answer(d, "R1");
        final FakeConnector.AcceptedCounter accept =
                (FakeConnector.AcceptedCounter) connector.rfq("ACCEPT_COUNTER").get(0).payload();
        assertThat(accept.quote()).isEqualTo(quote);
        assertThat(accept.priceTicks()).isEqualTo((long) VALUE + 1);
        assertThat(d.countersAccepted()).isEqualTo(1L);
        assertThat(d.rfqAnswersDue()).containsExactly(new ClOrdId(quote.value()));

        d.onExecutionReport(dealerFill(quote.value(), Side.SELL, (long) VALUE + 1));
        assertThat(d.won()).isEqualTo(1L);
        assertThat(d.position(0)).isEqualTo(-SIZE);
        assertThat(d.rfqAnswersDue()).isEmpty();
    }

    @Test
    void belowItsLimitItReQuotesAtItsLimitNamingTheCounter() {
        final RfqDealerAgent d = dealer(1.0, 1.0);
        final QuoteId quote = quoted(d, "R1");
        d.onRfq(counter(quote, (long) VALUE, Side.BUY));
        answer(d, "R1");

        assertThat(connector.rfq("S")).hasSize(2);
        final DealerQuote requote = lastQuote();
        assertThat(requote.counter()).isEqualTo("V1");
        assertThat(requote.priceFor(Side.BUY)).isEqualTo((long) VALUE + 1);
        assertThat(d.countersRequoted()).isEqualTo(1L);
        assertThat(d.revised()).isEqualTo(1L);
    }

    @Test
    void aReQuoteThatWouldNotBeATickBetterIsADecline() {
        final RfqDealerAgent d = dealer(1.5, 1.0);
        final QuoteId quote = quoted(d, "R1");
        d.onRfq(counter(quote, (long) VALUE, Side.BUY));
        answer(d, "R1");

        assertThat(connector.rfq("S")).hasSize(1);
        assertThat(connector.rfq("DECLINE_COUNTER")).hasSize(1);
        assertThat(d.countersDeclined()).isEqualTo(1L);
    }

    @Test
    void withoutItsReQuoteChanceItDeclines() {
        final RfqDealerAgent d = dealer(1.0, 0.0);
        final QuoteId quote = quoted(d, "R1");
        d.onRfq(counter(quote, (long) VALUE, Side.BUY));
        answer(d, "R1");
        assertThat(connector.rfq("DECLINE_COUNTER").get(0).payload()).isEqualTo(quote);
    }

    @Test
    void itDeclinesAtOnceWhatItCannotAnswer() {
        // No least edge.
        RfqDealerAgent d = dealer(Double.NaN, 0.5);
        QuoteId quote = quoted(d, "R1");
        d.onRfq(counter(quote, (long) VALUE + 1, Side.BUY));
        assertThat(connector.rfq("DECLINE_COUNTER")).hasSize(1);

        // No price.
        connector.clearRfq();
        d = dealer(1.0, 0.5);
        quote = quoted(d, "R2");
        d.onRfq(counterEvent(quote, RfqEvent.NO_PRICE, Side.BUY, SIZE));
        assertThat(connector.rfq("DECLINE_COUNTER")).hasSize(1);

        // Past its inventory limit at the counter's size.
        connector.clearRfq();
        d = dealer(1.0, 0.5);
        quote = quoted(d, "R3");
        d.onRfq(counterEvent(quote, (long) VALUE + 1, Side.BUY, 4 * SIZE));
        assertThat(connector.rfq("DECLINE_COUNTER")).hasSize(1);
        assertThat(d.countersDeclined()).isEqualTo(1L);
    }

    @Test
    void itDoesNotReviseACounteredQuoteAndTheMarketsWindowEndsAnUnansweredCounter() {
        final RfqDealerAgent d = dealer(1.0, 0.5);
        final QuoteId quote = quoted(d, "R1");
        d.onRfq(counter(quote, (long) VALUE + 1, Side.BUY));
        observe(d, VALUE + 5.0);
        assertThat(connector.rfq("S")).as("no revision while countered").hasSize(1);

        d.onRfq(new QuoteStatusEvent(0L, null, quote, BOND, QuoteStatusEvent.Status.ACCEPTED, 0,
                "Counter expired: the quote stands"));
        assertThat(d.countersExpired()).isEqualTo(1L);
        answer(d, "R1");
        assertThat(connector.rfq("ACCEPT_COUNTER")).isEmpty();
        observe(d, VALUE + 10.0);
        assertThat(connector.rfq("S")).as("revised again once the counter is over").hasSize(2);
    }

    @Test
    void aRefusedAnswerLeavesTheQuoteLive() {
        final RfqDealerAgent d = dealer(1.0, 0.5);
        final QuoteId quote = quoted(d, "R1");
        d.onRfq(counter(quote, (long) VALUE + 1, Side.BUY));
        answer(d, "R1");
        d.onRfq(new QuoteStatusEvent(0L, null, quote, BOND, QuoteStatusEvent.Status.REJECTED, 5,
                "No counter outstanding on this quote"));
        assertThat(d.counterAnswersRefused()).isEqualTo(1L);
        assertThat(d.quotesRefused()).isZero();
        observe(d, VALUE + 5.0);
        assertThat(connector.rfq("S")).as("its quote still live, so revised").hasSize(2);
    }

    @Test
    void aRefusedDeclineLeavesTheQuoteLive() {
        final RfqDealerAgent d = dealer(1.0, 0.0);
        final QuoteId quote = quoted(d, "R1");
        d.onRfq(counter(quote, (long) VALUE, Side.BUY));
        answer(d, "R1");
        assertThat(connector.rfq("DECLINE_COUNTER")).hasSize(1);
        // The market's window closed as the decline went: it is refused, and the quote still stands.
        d.onRfq(new QuoteStatusEvent(0L, null, quote, BOND, QuoteStatusEvent.Status.REJECTED, 5,
                "No counter outstanding on this quote"));
        assertThat(d.counterAnswersRefused()).isEqualTo(1L);
        assertThat(d.quotesRefused()).isZero();
        assertThat(d.openResponses()).isEqualTo(1);
        observe(d, VALUE + 5.0);
        assertThat(connector.rfq("S")).as("its quote still live, so revised").hasSize(2);
    }

    @Test
    void aCounterWithoutItsIdIsDeclinedAtOnce() {
        final RfqDealerAgent d = dealer(1.0, 0.5);
        final QuoteId quote = quoted(d, "R1");
        d.onRfq(new QuoteResponseEvent(0L, quote, BOND, QuoteResponseEvent.ResponseType.COUNTER, 2,
                (long) VALUE + 1, null, Side.BUY, SIZE, null));
        assertThat(connector.rfq("DECLINE_COUNTER")).hasSize(1);
        answer(d, "R1");
        assertThat(connector.rfq("ACCEPT_COUNTER")).isEmpty();
    }

    @Test
    void aQuoteCounteredAndUnansweredAtADropIsNotRevisedAgain() {
        final RfqDealerAgent d = dealer(1.0, 0.5);
        final QuoteId quote = quoted(d, "R1");
        d.onRfq(counter(quote, (long) VALUE + 1, Side.BUY));
        d.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.DEGRADED.name()));
        d.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.READY.name(), true));
        // Its quote answered live, so kept.
        final String ask = connector.rfq("a").get(0).id();
        d.onRfq(new QuoteStatusEvent(0L, new QuoteReqId("R1"), quote, BOND, QuoteStatusEvent.Status.ACCEPTED, 0,
                null, new com.soliscode.simulator.agent.api.QuoteStatusReqId(ask), RfqEvent.NO_PRICE, 0L,
                (long) VALUE + 2, SIZE, true, null));
        observe(d, VALUE + 5.0);
        assertThat(connector.rfq("S")).hasSize(1);
        answer(d, "R1");
        assertThat(connector.rfq("ACCEPT_COUNTER")).as("forgotten at the reconnect").isEmpty();
    }

    @Test
    void aTwoWayReQuoteQuotesBothSidesTheOtherAsNowAndTheBidBelowTheOffer() {
        final RfqDealerAgent d = new RfqDealerAgent(new AgentId("DEALER"), connector, List.of(BOND),
                new Random(1L), new RfqDealerAgent.Settings(0.5, 0.0, 500_000_000L, 0.0, 0.5, 2.0, 600 * SECOND,
                5 * SECOND, 0.0, 500_000_000L, true, 0.25, 1.0), Map.of(BOND, dealing(1.0)));
        AgentDriver.wireKernel(d, kernel);
        observe(d, VALUE);
        d.onRfq(new QuoteRequestEvent(0L, new QuoteReqId("R1"), BOND, null, SIZE, true, null));
        d.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqDealerAgent.quoteTag(new QuoteReqId("R1"),
                BOND)));
        final QuoteId quote = new QuoteId(connector.rfq("S").get(0).id());
        final DealerQuote first = lastQuote();

        d.onRfq(counter(quote, (long) VALUE, Side.BUY));
        answer(d, "R1");
        final DealerQuote requote = lastQuote();
        assertThat(requote.twoWay()).isTrue();
        assertThat(requote.offerPriceTicks()).isEqualTo((long) VALUE + 1);
        assertThat(requote.bidPriceTicks()).isEqualTo(first.bidPriceTicks());
        assertThat(requote.counter()).isEqualTo("V1");
    }

    // ---- helpers -------------------------------------------------------------

    private static RfqRequesterAgent.Counters always() {
        return new RfqRequesterAgent.Counters(1.0, SIZE, BID_OFFER, 1.0, 1.0, 0.5);
    }

    /** A requester whose first request buys: seeds are tried until one draws a buy. */
    private RfqRequesterAgent buying(final RfqRequesterAgent.Counters counters) {
        return onSide(counters, Side.BUY);
    }

    private RfqRequesterAgent selling(final RfqRequesterAgent.Counters counters) {
        return onSide(counters, Side.SELL);
    }

    private RfqRequesterAgent onSide(final RfqRequesterAgent.Counters counters, final Side want) {
        for (long seed = 1; seed < 100; seed++) {
            connector.clearRfq();
            final RfqRequesterAgent a = requester(counters, new Random(seed), MARGIN);
            arrive(a);
            if (((RfqRequest) connector.rfq("R").get(0).payload()).side() == want) {
                return a;
            }
        }
        throw new IllegalStateException("no seed drew " + want);
    }

    private RfqRequesterAgent requester(final RfqRequesterAgent.Counters counters, final Random rng,
                                        final double margin) {
        final RfqRequesterAgent a = new RfqRequesterAgent(new AgentId("REQ"), connector, List.of(BOND), rng,
                timing(), RfqRequesterAgent.Lists.NONE, RfqRequesterAgent.Panel.NONE, RfqRequesterAgent.TwoWay.NONE,
                counters, Map.of(BOND, parameters(margin)));
        AgentDriver.wireKernel(a, kernel);
        a.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND,
                VALUE));
        return a;
    }

    private static RfqRequesterAgent.Timing timing() {
        return new RfqRequesterAgent.Timing(1.0, 3 * SECOND, 200_000_000L, 600 * SECOND, 5 * SECOND);
    }

    private static RfqRequesterAgent.Parameters parameters(final double margin) {
        return new RfqRequesterAgent.Parameters(new ValueModel(VALUE, 0.0, 1.0, 0.0), SIZE, 5 * SIZE, MAX_COST,
                SIZE / 2, RfqRequesterAgent.DEFAULT_DEALERS_MIN, RfqRequesterAgent.DEFAULT_DEALERS_MAX, BID_OFFER,
                margin);
    }

    private QuoteReqId arrive(final RfqRequesterAgent a) {
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        final List<FakeConnector.RfqSent> requests = connector.rfq("R");
        final FakeConnector.RfqSent sent = requests.get(requests.size() - 1);
        lastRequest = new QuoteReqId(sent.id());
        lastSide = ((RfqRequest) sent.payload()).side();
        return lastRequest;
    }

    /** The latest single request sent, remembered past the connector's record being cleared. */
    private QuoteReqId lastRequest() {
        final QuoteReqId request = lastRequest;
        if (request == null) {
            throw new IllegalStateException("no request sent");
        }
        return request;
    }

    private void choose(final RfqRequesterAgent a) {
        kernel.advanceSeconds(3.0);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.CHOOSE_TAG));
    }

    /** A one-way quote on the requester's side: an offer to a buyer, a bid to a seller. */
    private QuoteEvent quote(final QuoteReqId request, final String quote, final long price) {
        final Side side = lastSide;
        return new QuoteEvent(kernel.currentTime(), request, new QuoteId(quote), BOND,
                side == Side.SELL ? price : RfqEvent.NO_PRICE, side == Side.SELL ? SIZE : 0L,
                side == Side.BUY ? price : RfqEvent.NO_PRICE, side == Side.BUY ? SIZE : 0L, true, null);
    }

    /** A re-quote naming the counter, an offer, of QuoteType 3 read as tradeable. */
    private QuoteEvent requote(final QuoteReqId request, final String quote, final long offer, final String counter) {
        return new QuoteEvent(kernel.currentTime(), request, new QuoteId(quote), BOND, RfqEvent.NO_PRICE, 0L, offer,
                SIZE, true, null, null, counter);
    }

    private QuoteStatusEvent status(final QuoteId quote, final QuoteStatusEvent.Status status,
                                    final @Nullable String responseId) {
        return new QuoteStatusEvent(kernel.currentTime(), lastRequest(), quote, BOND, status, status.code(), null,
                null, RfqEvent.NO_PRICE, 0L, RfqEvent.NO_PRICE, 0L, true, null, responseId);
    }

    private QuoteCounter onlyCounter() {
        final List<FakeConnector.RfqSent> counters = connector.rfq("COUNTER");
        assertThat(counters).hasSize(1);
        return (QuoteCounter) counters.get(0).payload();
    }

    private ClOrdId counterId() {
        return new ClOrdId(connector.rfq("COUNTER").get(0).id());
    }

    private QuoteAcceptance accepted() {
        final List<FakeConnector.RfqSent> acceptances = connector.rfq("ACCEPT");
        assertThat(acceptances).hasSize(1);
        return (QuoteAcceptance) acceptances.get(0).payload();
    }

    private static ExecutionReportEvent fill(final ClOrdId id, final Side side, final long price) {
        return new ExecutionReportEvent(0L, id, null, BOND, side, ExecType.TRADE, 0L, SIZE, SIZE, price, null, true);
    }

    private static ExecutionReportEvent dealerFill(final String id, final Side side, final long price) {
        return new ExecutionReportEvent(0L, new ClOrdId(id), null, BOND, side, ExecType.TRADE, 0L, SIZE, SIZE, price,
                null, true);
    }

    private RfqDealerAgent dealer(final double edge, final double requote) {
        final RfqDealerAgent d = new RfqDealerAgent(new AgentId("DEALER"), connector, List.of(BOND), new Random(1L),
                new RfqDealerAgent.Settings(0.5, 0.0, 500_000_000L, 0.0, 0.5, 2.0, 600 * SECOND, 5 * SECOND, 0.0,
                        500_000_000L, false, 0.0, requote),
                Map.of(BOND, dealing(edge)));
        AgentDriver.wireKernel(d, kernel);
        observe(d, VALUE);
        return d;
    }

    /** Half spread 2 ticks, no skew while flat, a 1-tick requote threshold, an inventory limit of three sizes. */
    private static RfqDealerAgent.Parameters dealing(final double edge) {
        return new RfqDealerAgent.Parameters(new ValueModel(VALUE, 0.0, 1.0, 0.0), 2.0, SIZE, LIMIT, SIZE, 0.5, 2.0,
                1.0, edge);
    }

    /** Invited by a buyer under {@code request} and quoted after its delay; the quote's id. */
    private QuoteId quoted(final RfqDealerAgent d, final String request) {
        d.onRfq(new QuoteRequestEvent(0L, new QuoteReqId(request), BOND, Side.BUY, SIZE, true, null));
        d.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqDealerAgent.quoteTag(new QuoteReqId(request),
                BOND)));
        final List<FakeConnector.RfqSent> quotes = connector.rfq("S");
        return new QuoteId(quotes.get(quotes.size() - 1).id());
    }

    private void answer(final RfqDealerAgent d, final String request) {
        d.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqDealerAgent.counterTag(new QuoteReqId(request),
                BOND)));
    }

    private void observe(final RfqDealerAgent d, final double value) {
        d.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND, value));
    }

    private static QuoteResponseEvent counter(final QuoteId quote, final long price, final Side side) {
        return counterEvent(quote, price, side, SIZE);
    }

    private static QuoteResponseEvent counterEvent(final QuoteId quote, final long price, final Side side,
                                                   final long size) {
        return new QuoteResponseEvent(0L, quote, BOND, QuoteResponseEvent.ResponseType.COUNTER, 2, price, "Counter",
                side, size, "V1");
    }

    private DealerQuote lastQuote() {
        final List<FakeConnector.RfqSent> quotes = connector.rfq("S");
        return (DealerQuote) quotes.get(quotes.size() - 1).payload();
    }

    /** A random stream that counts its doubles. */
    private static final class CountingRandom extends Random {

        private static final long serialVersionUID = 1L;
        private int doubles;

        CountingRandom(final long seed) {
            super(seed);
        }

        @Override
        public double nextDouble() {
            doubles++;
            return super.nextDouble();
        }
    }
}

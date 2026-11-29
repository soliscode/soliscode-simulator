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
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestRejectEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What {@link RfqRequesterAgent} does in the cases {@link RfqRequesterAgentTest} and {@link RfqCountersTest} leave
 * out: arrivals it cannot ask at, lists left with one line or none or refused by the connector, reports naming no
 * request of its, a list down to its last line, a line acknowledged twice, and reports about its counter that do
 * not end it. No market: the market's messages are fed in directly.
 */
final class RfqRequesterPathsTest {

    private static final String BOND = "UST10Y";
    private static final String OTHER = "UST30Y";
    private static final double VALUE = 25_600.0;
    private static final long SIZE = 1_000L;
    private static final long LINE_SIZE = 500L;
    private static final double MAX_COST = 4.0;
    private static final double MARGIN = 3.0;
    private static final double BID_OFFER = 2.0;
    private static final long SECOND = 1_000_000_000L;
    private static final long STATUS_WAIT = 5 * SECOND;
    private static final long BUY_LIMIT = (long) VALUE + (long) MAX_COST;
    /** Past a list's limit of 10 sizes by more than a request's size, either way: no side is within it. */
    private static final long BEYOND_LIMIT = 11_500L;

    private FakeConnector connector;
    private FakeKernel kernel;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        kernel = new FakeKernel();
    }

    // ---- arrivals ------------------------------------------------------------

    @Test
    void anArrivalWhileTheConnectorIsNotReadyAsksNothingAndTheNextIsScheduled() {
        final RfqRequesterAgent a = lister(1L);
        connector.setState(MarketConnectorState.DEGRADED);

        arrive(a);

        assertThat(connector.rfq()).isEmpty();
        assertThat(kernel.wakeupTags()).containsExactly(RfqRequesterAgent.ARRIVAL_TAG);
    }

    @Test
    void anArrivalWithNoSideWithinItsLimitAsksNothing() {
        final RfqRequesterAgent a = new RfqRequesterAgent(new AgentId("REQ"), connector, List.of(BOND),
                new Random(1L), timing(), Map.of(BOND, new RfqRequesterAgent.Parameters(
                        new ValueModel(VALUE, 0.0, 1.0, 0.0), SIZE, 5 * SIZE, MAX_COST)));
        AgentDriver.wireKernel(a, kernel);
        observe(a, BOND);
        a.onExecutionReport(untrackedFill(BOND, 7_000L));

        arrive(a);

        assertThat(connector.rfq()).isEmpty();
        assertThat(a.hasOpenRequest(0)).isFalse();
    }

    @Test
    void aListLeftWithOneLineIsAskedAsASingleRequestOnlyWhereItsSideIsWithin() {
        boolean sentSingle = false;
        boolean sentNothing = false;
        for (long seed = 1; seed <= 20; seed++) {
            connector.clearRfq();
            final RfqRequesterAgent a = lister(seed);
            a.onExecutionReport(untrackedFill(OTHER, BEYOND_LIMIT));

            arrive(a);

            assertThat(connector.rfq("RL")).isEmpty();
            assertThat(a.hasOpenRequest(a.indexOf(OTHER))).isFalse();
            final List<FakeConnector.RfqSent> singles = connector.rfq("R");
            if (singles.isEmpty()) {
                sentNothing = true;
            } else {
                assertThat(singles).singleElement()
                        .satisfies(s -> assertThat(((RfqRequest) s.payload()).instrument()).isEqualTo(BOND));
                sentSingle = true;
            }
        }
        assertThat(sentSingle).as("the single request falls on the free security with a side").isTrue();
        assertThat(sentNothing).as("or on the other, which has none").isTrue();
    }

    @Test
    void aListLeftWithNoLineAsksNothing() {
        final RfqRequesterAgent a = lister(1L);
        a.onExecutionReport(untrackedFill(BOND, BEYOND_LIMIT));
        a.onExecutionReport(untrackedFill(OTHER, BEYOND_LIMIT));

        arrive(a);

        assertThat(connector.rfq()).isEmpty();
        assertThat(a.listsSent()).isZero();
        assertThat(a.requestsSent()).isZero();
    }

    @Test
    void aListTheConnectorRefusesIsNotSentAgainAsASingleRequest() {
        final RfqRequesterAgent a = lister(1L);
        connector.refuseSends();

        arrive(a);

        assertThat(a.listsSent()).isZero();
        assertThat(a.requestsSent()).isZero();
        assertThat(a.sendFailures()).isEqualTo(1L);
        assertThat(a.hasOpenRequest(0)).isFalse();
        assertThat(a.hasOpenRequest(1)).isFalse();
    }

    // ---- what a report names -----------------------------------------------

    @Test
    void aQuoteForNoRequestOfItsIsIgnored() {
        final RfqRequesterAgent a = lister(1L);
        final QuoteReqId list = sendList(a);

        a.onRfq(quote(new QuoteReqId("NOT-MINE"), "Q1", BOND, Side.BUY, (long) VALUE));
        a.onRfq(quote(new QuoteReqId("NOT-MINE"), "Q2", "UST2Y", Side.BUY, (long) VALUE));
        a.onRfq(quote(list, "Q3", "UST2Y", Side.BUY, (long) VALUE));

        assertThat(a.quotesShown()).isZero();
        assertThat(a.listQuotesShown()).isZero();
    }

    @Test
    void aListDownToItsLastLineFindsThatLineByItsInstrument() {
        final RfqRequesterAgent a = lister(1L);
        final QuoteReqId list = sendList(a);
        a.onRfq(new QuoteRequestRejectEvent(0L, list, OTHER, 0, "refused"));
        assertThat(a.hasOpenRequest(a.indexOf(OTHER))).isFalse();

        a.onRfq(quote(list, "Q1", BOND, lineSide(BOND), (long) VALUE));

        assertThat(a.listQuotesShown()).isEqualTo(1L);
        assertThat(a.hasOpenRequest(a.indexOf(BOND))).isTrue();
    }

    @Test
    void anAnswerNamingAListButNoLineSettlesNoLine() {
        final RfqRequesterAgent a = lister(1L);
        final QuoteReqId list = sendList(a);
        a.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.DEGRADED.name()));
        a.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.READY.name(), true));
        final String ask = connector.rfq("a").get(0).id();

        a.onRfq(new QuoteStatusEvent(kernel.currentTime(), list, null, null, QuoteStatusEvent.Status.CANCELED_ALL, 4,
                null, new QuoteStatusReqId(ask), RfqEvent.NO_PRICE, 0L, RfqEvent.NO_PRICE, 0L, true, null));

        assertThat(a.hasOpenRequest(0)).isTrue();
        assertThat(a.hasOpenRequest(1)).isTrue();
        assertThat(a.requestsLost()).isZero();
        assertThat(a.listLinesEndedByMarket()).isZero();
    }

    @Test
    void aStatusNamingNeitherARequestNorAQuoteOfItsChangesNothing() {
        final RfqRequesterAgent a = lister(1L);
        sendList(a);

        a.onRfq(status(null, "UNKNOWN", BOND, QuoteStatusEvent.Status.REMOVED_FROM_MARKET, null));
        a.onRfq(status(new QuoteReqId("NOT-MINE"), null, BOND, QuoteStatusEvent.Status.REMOVED_FROM_MARKET, null));

        assertThat(a.hasOpenRequest(0)).isTrue();
        assertThat(a.hasOpenRequest(1)).isTrue();
        assertThat(a.listLinesEndedByMarket()).isZero();
    }

    @Test
    void aLineAcknowledgedTwiceKeepsTheQuoteIdOfItsFirstAcknowledgement() {
        final RfqRequesterAgent a = lister(1L);
        final QuoteReqId list = sendList(a);
        a.onRfq(status(list, "LQ1", BOND, QuoteStatusEvent.Status.ACCEPTED, null));
        a.onRfq(status(list, "LQ2", BOND, QuoteStatusEvent.Status.ACCEPTED, null));

        a.onRfq(status(null, "LQ2", null, QuoteStatusEvent.Status.REMOVED_FROM_MARKET, null));
        assertThat(a.hasOpenRequest(a.indexOf(BOND))).as("LQ2 names no line").isTrue();
        a.onRfq(status(null, "LQ1", null, QuoteStatusEvent.Status.REMOVED_FROM_MARKET, null));

        assertThat(a.hasOpenRequest(a.indexOf(BOND))).isFalse();
        assertThat(a.hasOpenRequest(a.indexOf(OTHER))).isTrue();
    }

    // ---- a counter's reports and re-quotes -------------------------------------

    @Test
    void anUntradeableReQuoteAnswersTheCounterAndItChoosesAmongTheRest() {
        final RfqRequesterAgent a = countering();
        a.onRfq(quote(lastRequest(), "Q1", BOND, Side.BUY, BUY_LIMIT + 2));
        choose(a);
        final ClOrdId counter = counterId();

        a.onRfq(new QuoteEvent(kernel.currentTime(), lastRequest(), new QuoteId("Q2"), BOND, RfqEvent.NO_PRICE, 0L,
                BUY_LIMIT + 1, SIZE, false, null, null, counter.value()));

        assertThat(a.countersRequoted()).isEqualTo(1L);
        assertThat(connector.rfq("ACCEPT")).as("the re-quote is not tradeable").isEmpty();
        assertThat(connector.rfq("PASS")).as("the countered quote, past its limit, is passed on").hasSize(1);
    }

    @Test
    void aQuoteArrivingWhileItsCounterIsOutstandingDoesNotStartAGather() {
        final RfqRequesterAgent a = countering();
        a.onRfq(quote(lastRequest(), "Q1", BOND, Side.BUY, BUY_LIMIT + 2));
        choose(a);
        final int wakeups = kernel.wakeupTags().size();

        a.onRfq(quote(lastRequest(), "Q2", BOND, Side.BUY, BUY_LIMIT + 3));

        assertThat(a.quotesShown()).isEqualTo(2L);
        assertThat(kernel.wakeupTags()).hasSize(wakeups);
    }

    @Test
    void aQuoteArrivingWhileItsAcceptanceIsInFlightDoesNotStartAGather() {
        final RfqRequesterAgent a = countering();
        a.onRfq(quote(lastRequest(), "Q1", BOND, Side.BUY, BUY_LIMIT));
        choose(a);
        assertThat(connector.rfq("ACCEPT")).hasSize(1);
        final int wakeups = kernel.wakeupTags().size();

        a.onRfq(quote(lastRequest(), "Q2", BOND, Side.BUY, BUY_LIMIT - 1));

        assertThat(kernel.wakeupTags()).hasSize(wakeups);
        assertThat(connector.rfq("ACCEPT")).hasSize(1);
    }

    @Test
    void aCancelNamingItsCounterLeavesTheCounterOutstanding() {
        final RfqRequesterAgent a = countering();
        a.onRfq(quote(lastRequest(), "Q1", BOND, Side.BUY, BUY_LIMIT + 2));
        choose(a);
        final QuoteReqId request = lastRequest();
        final String counter = counterId().value();
        connector.clearRfq();

        a.onRfq(status(request, "Q1", BOND, QuoteStatusEvent.Status.CANCELED_FOR_SYMBOL, counter));

        assertThat(a.countersDeclined()).isZero();
        assertThat(a.countersRefused()).isZero();
        assertThat(connector.rfq()).isEmpty();
        assertThat(a.hasOpenRequest(0)).isTrue();
    }

    @Test
    void aRemovalNamingItsCounterButNoQuoteIsAboutTheRequest() {
        final RfqRequesterAgent a = countering();
        a.onRfq(quote(lastRequest(), "Q1", BOND, Side.BUY, BUY_LIMIT + 2));
        choose(a);

        a.onRfq(status(lastRequest(), null, BOND, QuoteStatusEvent.Status.REMOVED_FROM_MARKET, counterId().value()));

        assertThat(a.hasOpenRequest(0)).isFalse();
        assertThat(a.endedByMarket()).isEqualTo(1L);
    }

    @Test
    void anExpiryNamingItsCounterAndAnotherQuoteIsAboutThatQuote() {
        final RfqRequesterAgent a = countering();
        a.onRfq(quote(lastRequest(), "Q1", BOND, Side.BUY, BUY_LIMIT + 2));
        choose(a);
        a.onRfq(quote(lastRequest(), "Q2", BOND, Side.BUY, BUY_LIMIT + 3));

        a.onRfq(status(lastRequest(), "Q2", BOND, QuoteStatusEvent.Status.EXPIRED, counterId().value()));

        assertThat(a.quotesExpired()).isEqualTo(1L);
        assertThat(a.countersRefused()).as("the countered quote stands").isZero();
        assertThat(a.hasOpenRequest(0)).isTrue();
    }

    // ---- helpers -------------------------------------------------------------

    /** A requester on two securities with an estimate in each, every arrival a list of both. */
    private RfqRequesterAgent lister(final long seed) {
        final RfqRequesterAgent.Parameters each = new RfqRequesterAgent.Parameters(
                new ValueModel(VALUE, 0.0, 1.0, 0.0), SIZE, 10 * SIZE, MAX_COST, LINE_SIZE);
        final RfqRequesterAgent a = new RfqRequesterAgent(new AgentId("LIST"), connector, List.of(BOND, OTHER),
                new Random(seed), timing(), new RfqRequesterAgent.Lists(1.0, 2, 2, 20 * SECOND),
                Map.of(BOND, each, OTHER, each));
        AgentDriver.wireKernel(a, kernel);
        observe(a, BOND);
        observe(a, OTHER);
        return a;
    }

    /** A list sent at an arrival; its id. */
    private QuoteReqId sendList(final RfqRequesterAgent a) {
        arrive(a);
        final List<FakeConnector.RfqSent> lists = connector.rfq("RL");
        assertThat(lists).hasSize(1);
        return new QuoteReqId(lists.get(0).id());
    }

    @SuppressWarnings("unchecked")
    private Side lineSide(final String instrument) {
        final List<RfqRequest> lines = (List<RfqRequest>) connector.rfq("RL").get(0).payload();
        return lines.stream().filter(l -> l.instrument().equals(instrument)).findFirst().orElseThrow().side();
    }

    /** A requester that counters whenever it may, whose first request buys: seeds are tried until one does. */
    private RfqRequesterAgent countering() {
        final RfqRequesterAgent.Counters always = new RfqRequesterAgent.Counters(1.0, SIZE, BID_OFFER, 1.0, 1.0,
                0.5);
        for (long seed = 1; seed < 100; seed++) {
            connector.clearRfq();
            final RfqRequesterAgent a = new RfqRequesterAgent(new AgentId("REQ"), connector, List.of(BOND),
                    new Random(seed), timing(), RfqRequesterAgent.Lists.NONE, RfqRequesterAgent.Panel.NONE,
                    RfqRequesterAgent.TwoWay.NONE, always, Map.of(BOND, new RfqRequesterAgent.Parameters(
                            new ValueModel(VALUE, 0.0, 1.0, 0.0), SIZE, 5 * SIZE, MAX_COST, SIZE / 2,
                            RfqRequesterAgent.DEFAULT_DEALERS_MIN, RfqRequesterAgent.DEFAULT_DEALERS_MAX, BID_OFFER,
                            MARGIN)));
            AgentDriver.wireKernel(a, kernel);
            observe(a, BOND);
            arrive(a);
            if (((RfqRequest) connector.rfq("R").get(0).payload()).side() == Side.BUY) {
                return a;
            }
        }
        throw new IllegalStateException("no seed drew a buy");
    }

    private QuoteReqId lastRequest() {
        final List<FakeConnector.RfqSent> requests = connector.rfq("R");
        return new QuoteReqId(requests.get(requests.size() - 1).id());
    }

    private ClOrdId counterId() {
        final List<FakeConnector.RfqSent> counters = connector.rfq("COUNTER");
        assertThat(counters).hasSize(1);
        return new ClOrdId(counters.get(0).id());
    }

    private void choose(final RfqRequesterAgent a) {
        kernel.advanceSeconds(3.0);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.CHOOSE_TAG));
    }

    private void arrive(final RfqRequesterAgent a) {
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
    }

    private void observe(final RfqRequesterAgent a, final String instrument) {
        a.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, instrument,
                VALUE));
    }

    private static RfqRequesterAgent.Timing timing() {
        return new RfqRequesterAgent.Timing(1.0, 3 * SECOND, 200_000_000L, 600 * SECOND, STATUS_WAIT);
    }

    /** A fill of an order it does not know, buying {@code quantity}: it moves the position all the same. */
    private static ExecutionReportEvent untrackedFill(final String instrument, final long quantity) {
        return new ExecutionReportEvent(0L, new ClOrdId("ELSEWHERE-" + instrument), null, instrument, Side.BUY,
                ExecType.TRADE, 0L, quantity, quantity, (long) VALUE, null);
    }

    /** A one-way quote on {@code side}'s side: an offer to a buyer, a bid to a seller. */
    private QuoteEvent quote(final QuoteReqId request, final String quote, final String instrument, final Side side,
                             final long price) {
        return new QuoteEvent(kernel.currentTime(), request, new QuoteId(quote), instrument,
                side == Side.SELL ? price : RfqEvent.NO_PRICE, side == Side.SELL ? SIZE : 0L,
                side == Side.BUY ? price : RfqEvent.NO_PRICE, side == Side.BUY ? SIZE : 0L, true, null);
    }

    private QuoteStatusEvent status(final @Nullable QuoteReqId request, final @Nullable String quote,
                                    final @Nullable String instrument, final QuoteStatusEvent.Status s,
                                    final @Nullable String responseId) {
        return new QuoteStatusEvent(kernel.currentTime(), request, quote == null ? null : new QuoteId(quote),
                instrument, s, s.code(), null, null, RfqEvent.NO_PRICE, 0L, RfqEvent.NO_PRICE, 0L, true, null,
                responseId);
    }
}

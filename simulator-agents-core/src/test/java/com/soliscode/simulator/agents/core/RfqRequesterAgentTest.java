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
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.LifecycleState;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteRequestRejectEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StopContext;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RfqRequesterAgent} (T-0087, F-005 R-16, AC-19): when it asks,
 * how it chooses among the quotes shown, and how a request ends; and
 * after a reconnect of order entry, how it asks where its requests stand
 * and settles each by the answers (T-0131, F-005 R-18, AC-24). No
 * market: the market's messages are fed in directly.
 */
final class RfqRequesterAgentTest {

    private static final String BOND = "UST10Y";
    private static final double VALUE = 25_600.0;
    private static final long SIZE = 1_000L;
    private static final double MAX_COST = 4.0;
    private static final long SECOND = 1_000_000_000L;
    private static final long STATUS_WAIT = 5 * SECOND;
    private static final String OTHER_BOND = "UST30Y";
    private static final String THIRD_BOND = "UST2Y";
    private static final long LINE_SIZE = 500L;

    private FakeConnector connector;
    private FakeKernel kernel;
    private RfqRequesterAgent agent;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        kernel = new FakeKernel();
        agent = requester(5_000L, 1L);
        observe(VALUE);
    }

    // ---- asking -------------------------------------------------------------

    @Test
    void itAsksAtAnArrivalForItsSizeAndOnlyOnceAnInstrument() {
        arrive();
        agent.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));

        final List<FakeConnector.RfqSent> requests = connector.rfq("R");
        assertThat(requests).hasSize(1);
        final RfqRequest request = (RfqRequest) requests.get(0).payload();
        assertThat(request.instrument()).isEqualTo(BOND);
        assertThat(request.quantity()).isEqualTo(SIZE);
        assertThat(agent.requestsSent()).isEqualTo(1L);
        assertThat(agent.hasOpenRequest(0)).isTrue();
        assertThat(kernel.wakeupTags()).contains(RfqRequesterAgent.CHOOSE_TAG);
    }

    @Test
    void itAsksNothingBeforeItHasAnEstimate() {
        final RfqRequesterAgent fresh = requester(5_000L, 2L);

        fresh.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));

        assertThat(connector.rfq("R")).isEmpty();
    }

    @Test
    void atItsLimitItAsksOnTheSideThatReducesItsPosition() {
        for (long seed = 1; seed <= 8; seed++) {
            connector.clearRfq();
            final RfqRequesterAgent limited = requester(SIZE, seed);
            limited.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND, VALUE));
            // Long its whole limit, by a trade of an earlier request.
            limited.onExecutionReport(rfqReport(new ClOrdId("EARLIER"), Side.BUY, ExecType.TRADE, SIZE));

            limited.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));

            assertThat(((RfqRequest) connector.rfq("R").get(0).payload()).side()).as("seed %d", seed)
                    .isEqualTo(Side.SELL);
        }
    }

    @Test
    void anInvitationToQuoteIsDeclined() {
        agent.onRfq(new QuoteRequestEvent(0L, new QuoteReqId("R9"), BOND, Side.BUY, SIZE, true, null));

        assertThat(connector.rfq("AG")).hasSize(1);
        assertThat(agent.invitationsDeclined()).isEqualTo(1L);
    }

    // ---- choosing -----------------------------------------------------------

    @Test
    void afterItsWaitItAcceptsTheBestLiveQuoteWithinItsCostTheEarliestOfEquals() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 3);
        show(request, "Q2", 2);
        show(request, "Q3", 2);

        chooseAfter(3.0);

        assertThat(accepted().quote()).isEqualTo(new QuoteId("Q2"));
        assertThat(accepted().quantity()).isEqualTo(SIZE);
        assertThat(agent.acceptancesSent()).isEqualTo(1L);
        assertThat(agent.requestsQuoted()).isEqualTo(1L);
        assertThat(agent.quotesShown()).isEqualTo(3L);
    }

    @Test
    void itPassesOnTheBestQuoteWhenNoneIsWithinItsCost() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 10);
        show(request, "Q2", 7);

        chooseAfter(3.0);

        assertThat(connector.rfq("ACCEPT")).isEmpty();
        assertThat(connector.rfq("PASS")).extracting(FakeConnector.RfqSent::payload)
                .containsExactly(new QuoteId("Q2"));
        assertThat(agent.passed()).isEqualTo(1L);
        assertThat(agent.hasOpenRequest(0)).isFalse();
    }

    @Test
    void aQuoteReportedRemovedOrExpiredIsNotChosen() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 3);
        show(request, "Q2", 1);
        show(request, "Q3", 0);
        agent.onRfq(status(request, "Q2", QuoteStatusEvent.Status.REMOVED_FROM_MARKET));
        agent.onRfq(status(request, "Q3", QuoteStatusEvent.Status.EXPIRED));

        chooseAfter(3.0);

        assertThat(accepted().quote()).isEqualTo(new QuoteId("Q1"));
    }

    @Test
    void aQuoteWithoutAPriceOnItsSideIsIgnored() {
        final QuoteReqId request = arrive();
        final Side side = sideOf(0);
        agent.onRfq(new QuoteEvent(kernel.currentTime(), request, new QuoteId("Q1"), BOND,
                side == Side.BUY ? 25_590L : RfqEvent.NO_PRICE, SIZE,
                side == Side.BUY ? RfqEvent.NO_PRICE : 25_610L, SIZE, true, null));

        chooseAfter(3.0);

        assertThat(agent.quotesShown()).isZero();
        assertThat(connector.rfq("ACCEPT")).isEmpty();
        assertThat(connector.rfq("PASS")).isEmpty();
    }

    @Test
    void withNoQuoteByItsWaitItChoosesAGatheringTimeAfterTheFirstAmongAllThatCame() {
        final QuoteReqId request = arrive();
        chooseAfter(3.0);
        assertThat(connector.rfq("ACCEPT")).isEmpty();

        kernel.advanceSeconds(10.0);
        show(request, "Q1", 3);
        show(request, "Q2", 1);
        assertThat(kernel.wakeupDelays()).contains(200_000_000L);
        chooseAfter(0.2);

        assertThat(accepted().quote()).isEqualTo(new QuoteId("Q2"));
    }

    @Test
    void withNoQuoteAtAllItSendsNothingAndTheMarketEndsTheRequest() {
        final QuoteReqId request = arrive();
        chooseAfter(3.0);

        agent.onRfq(new QuoteStatusEvent(kernel.currentTime(), request, null, BOND,
                QuoteStatusEvent.Status.EXPIRED, 7, "No quotes"));

        assertThat(connector.rfq("PASS")).isEmpty();
        assertThat(agent.endedByMarket()).isEqualTo(1L);
        assertThat(agent.hasOpenRequest(0)).isFalse();
    }

    @Test
    void aStatusNamingAQuoteItWasNotShownIsAboutTheRequest() {
        final QuoteReqId request = arrive();

        agent.onRfq(new QuoteStatusEvent(kernel.currentTime(), request, new QuoteId("RFQ-LEVEL"), BOND,
                QuoteStatusEvent.Status.CANCELED_ALL, 4, null));

        assertThat(agent.hasOpenRequest(0)).isFalse();
        assertThat(agent.endedByMarket()).isEqualTo(1L);
    }

    @Test
    void afterARefusedAcceptanceItChoosesAgainAmongTheLiveQuotes() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 3);
        show(request, "Q2", 1);
        chooseAfter(3.0);
        final ClOrdId first = new ClOrdId(connector.rfq("ACCEPT").get(0).id());

        agent.onExecutionReport(rfqReport(first, sideOf(0), ExecType.REJECTED, 0L));

        assertThat(connector.rfq("ACCEPT")).hasSize(2);
        assertThat(((QuoteAcceptance) connector.rfq("ACCEPT").get(1).payload()).quote())
                .isEqualTo(new QuoteId("Q1"));
        assertThat(agent.acceptancesRefused()).isEqualTo(1L);
    }

    // ---- outcomes -----------------------------------------------------------

    @Test
    void aFillEndsTheRequestTradedAndMovesThePosition() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 1);
        chooseAfter(3.0);
        final ClOrdId acceptance = new ClOrdId(connector.rfq("ACCEPT").get(0).id());
        assertThat(agent.rfqAnswersDue()).containsExactly(acceptance);

        agent.onExecutionReport(rfqReport(acceptance, sideOf(0), ExecType.TRADE, SIZE));

        assertThat(agent.traded()).isEqualTo(1L);
        assertThat(agent.hasOpenRequest(0)).isFalse();
        assertThat(Math.abs(agent.position(0))).isEqualTo(SIZE);
        assertThat(agent.rfqAnswersDue()).isEmpty();
    }

    @Test
    void aRepeatOrALaterPartOfTheFillAfterTheRequestEndedIsMeasuredNotAddedAgain() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 1);
        chooseAfter(3.0);
        final ClOrdId acceptance = new ClOrdId(connector.rfq("ACCEPT").get(0).id());
        final Side side = sideOf(0);

        agent.onExecutionReport(rfqReport(acceptance, side, ExecType.TRADE, 400L));
        agent.onExecutionReport(rfqReport(acceptance, side, ExecType.TRADE, 400L));
        agent.onExecutionReport(rfqReport(acceptance, side, ExecType.TRADE, SIZE));

        assertThat(Math.abs(agent.position(0))).as("the whole size, once").isEqualTo(SIZE);
        assertThat(agent.duplicateFillReports()).isEqualTo(1L);
        assertThat(agent.traded()).isEqualTo(1L);
    }

    @Test
    void anAcceptanceRefusedWithoutOrdTypeIsStillRecognised() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 3);
        show(request, "Q2", 1);
        chooseAfter(3.0);
        final ClOrdId first = new ClOrdId(connector.rfq("ACCEPT").get(0).id());

        agent.onExecutionReport(new ExecutionReportEvent(0L, first, null, BOND, sideOf(0), ExecType.REJECTED, 0L,
                0L, 0L, 0L, null, false));

        assertThat(connector.rfq("ACCEPT")).hasSize(2);
    }

    @Test
    void aRefusalOrABusinessRejectEndsTheRequest() {
        final QuoteReqId request = arrive();
        agent.onRfq(new QuoteRequestRejectEvent(kernel.currentTime(), request, BOND, 2, "Exchange closed"));
        assertThat(agent.requestsRefused()).isEqualTo(1L);
        assertThat(agent.hasOpenRequest(0)).isFalse();

        kernel.advanceSeconds(1.0);
        final QuoteReqId second = arrive();
        agent.onBusinessReject(new BusinessRejectEvent(kernel.currentTime(), "R", second.value(), 6, null));
        assertThat(agent.hasOpenRequest(0)).isFalse();
    }

    @Test
    void aRequestTheMarketHasNotEndedIsForgottenAfterItsTimeout() {
        arrive();
        kernel.advanceSeconds(601.0);

        arrive();

        assertThat(agent.forgotten()).isEqualTo(1L);
        assertThat(connector.rfq("R")).hasSize(2);
    }

    // ---- after a reconnect (T-0131, F-005 R-18, AC-24) ----------------------

    @Test
    void aReconnectOfMarketDataAloneDoesNothingOfRfqs() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 3);

        dropMarketData();

        assertThat(connector.rfq("a")).isEmpty();
        assertThat(connector.rfq("PASS")).isEmpty();
        assertThat(agent.hasOpenRequest(0)).isTrue();
        assertThat(kernel.wakeupTags()).doesNotContain(RfqRecovery.STATUS_TAG);
        assertThat(agent.statusRequests()).isZero();
    }

    @Test
    void aReconnectOfOrderEntryAsksOnceForEachInstrumentWithARequestAndNothingWithNone() {
        final RfqRequesterAgent two = new RfqRequesterAgent(new AgentId("REQ2"), connector,
                List.of(BOND, OTHER_BOND), new Random(3L), timing(),
                Map.of(BOND, parameters(5_000L), OTHER_BOND, parameters(5_000L)));
        AgentDriver.wireKernel(two, kernel);
        two.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND, VALUE));
        two.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        assertThat(connector.rfq("R")).hasSize(1);

        dropOrderEntry(two);

        assertThat(connector.rfq("a")).extracting(FakeConnector.RfqSent::payload).containsExactly(BOND);
        assertThat(two.statusRequests()).isEqualTo(1L);
        assertThat(kernel.wakeupTags()).contains(RfqRecovery.STATUS_TAG);
        assertThat(kernel.wakeupDelays().get(kernel.wakeupDelays().size() - 1)).isEqualTo(STATUS_WAIT);

        // With nothing open, a reconnect asks nothing.
        connector.clearRfq();
        final RfqRequesterAgent idle = requester(5_000L, 4L);
        dropOrderEntry(idle);
        assertThat(connector.rfq("a")).isEmpty();
        assertThat(idle.statusRequests()).isZero();
    }

    @Test
    void nothingIsSentAboutARequestBeforeItIsSettled() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 1);
        dropOrderEntry(agent);

        chooseAfter(3.0);
        assertThat(connector.rfq("ACCEPT")).isEmpty();
        assertThat(connector.rfq("PASS")).isEmpty();

        // Nor is it forgotten past its timeout while held.
        kernel.advanceSeconds(601.0);
        agent.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        assertThat(agent.forgotten()).isZero();
        assertThat(agent.hasOpenRequest(0)).isTrue();
    }

    @Test
    void anAnswerZeroAboutTheRequestTakesItUpWithOnlyTheQuotesAnsweredZeroLive() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 1);
        show(request, "Q2", 3);
        dropOrderEntry(agent);
        final String ask = lastAsk();

        agent.onRfq(answer(ask, request, null, QuoteStatusEvent.Status.ACCEPTED));
        assertThat(agent.requestsRecovered()).isEqualTo(1L);
        agent.onRfq(answer(ask, request, "Q2", QuoteStatusEvent.Status.ACCEPTED));
        // Its choosing time has not come: it chooses then.
        assertThat(connector.rfq("ACCEPT")).isEmpty();

        chooseAfter(3.0);

        // Q1 was cheaper, but no answer reported it live.
        assertThat(accepted().quote()).isEqualTo(new QuoteId("Q2"));
        endWait();
        assertThat(agent.requestsLost()).isZero();
        assertThat(agent.endedByMarket()).isZero();
    }

    @Test
    void aVenueThatReportsOnlyQuotesHasTheRequestTakenUpByThemAndItChoosesAtOnceIfItsTimeHasPassed() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 1);
        kernel.advanceSeconds(3.5);
        dropOrderEntry(agent);
        // Its choosing wakeup came while the request was held: nothing sent.
        agent.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.CHOOSE_TAG));
        assertThat(connector.rfq("ACCEPT")).isEmpty();

        agent.onRfq(answer(lastAsk(), request, "Q1", QuoteStatusEvent.Status.ACCEPTED));

        assertThat(agent.requestsRecovered()).isEqualTo(1L);
        assertThat(accepted().quote()).isEqualTo(new QuoteId("Q1"));
    }

    @Test
    void aPricedQuoteItWasNotShownIsAddedWithoutCountingItShown() {
        final QuoteReqId request = arrive();
        final Side side = sideOf(0);
        // Its wait passes with no quote.
        chooseAfter(3.0);
        dropOrderEntry(agent);
        assertThat(agent.quotesShown()).isZero();

        agent.onRfq(pricedAnswer(lastAsk(), request, "QX", side, 2, QuoteStatusEvent.Status.ACCEPTED));

        assertThat(agent.requestsRecovered()).isEqualTo(1L);
        assertThat(agent.quotesShown()).isZero();
        // Its wait had passed with no quote: it gathers from this one, then chooses it.
        chooseAfter(0.2);
        assertThat(accepted().quote()).isEqualTo(new QuoteId("QX"));
    }

    @Test
    void aLaterFourSixOrSevenAboutARequestTakenUpEndsItAsAnUnaskedOneWouldWithNoLoss() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 1);
        dropOrderEntry(agent);
        final String ask = lastAsk();
        agent.onRfq(answer(ask, request, null, QuoteStatusEvent.Status.ACCEPTED));

        agent.onRfq(answer(ask, request, null, QuoteStatusEvent.Status.REMOVED_FROM_MARKET));

        assertThat(agent.hasOpenRequest(0)).isFalse();
        assertThat(agent.endedByMarket()).isEqualTo(1L);
        assertThat(agent.requestsRecovered()).isEqualTo(1L);
        assertThat(agent.requestsLost()).isZero();
        assertThat(connector.rfq("PASS")).isEmpty();
    }

    @Test
    void anEarlierSixDoesNotEndARequestALaterZeroTakesUp() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 1);
        dropOrderEntry(agent);
        final String ask = lastAsk();

        // A removed quote reported without its prices reads as about the request.
        agent.onRfq(answer(ask, request, "Q-GONE", QuoteStatusEvent.Status.REMOVED_FROM_MARKET));
        assertThat(agent.hasOpenRequest(0)).isTrue();
        agent.onRfq(answer(ask, request, "Q1", QuoteStatusEvent.Status.ACCEPTED));

        assertThat(agent.requestsRecovered()).isEqualTo(1L);
        endWait();
        assertThat(agent.hasOpenRequest(0)).isTrue();
        assertThat(agent.requestsLost()).isZero();
    }

    @Test
    void aRequestNotTakenUpByTheEndOfTheWaitIsLostAndEndedByTheMarketAndItsAcceptanceNoLongerOwed() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 1);
        chooseAfter(3.0);
        assertThat(agent.rfqAnswersDue()).hasSize(1);
        dropOrderEntry(agent);
        agent.onRfq(answer(lastAsk(), request, null, QuoteStatusEvent.Status.REMOVED_FROM_MARKET));
        assertThat(agent.hasOpenRequest(0)).as("not ended until the wait is over").isTrue();

        endWait();

        assertThat(agent.hasOpenRequest(0)).isFalse();
        assertThat(agent.requestsLost()).isEqualTo(1L);
        assertThat(agent.endedByMarket()).isEqualTo(1L);
        assertThat(agent.rfqAnswersDue()).isEmpty();
        assertThat(connector.rfq("PASS")).isEmpty();
    }

    @Test
    void anAcceptanceInFlightStaysInFlightWhileItsRequestIsTakenUp() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 1);
        chooseAfter(3.0);
        final ClOrdId acceptance = new ClOrdId(connector.rfq("ACCEPT").get(0).id());
        dropOrderEntry(agent);

        agent.onRfq(answer(lastAsk(), request, "Q1", QuoteStatusEvent.Status.ACCEPTED));

        assertThat(connector.rfq("ACCEPT")).hasSize(1);
        assertThat(agent.rfqAnswersDue()).containsExactly(acceptance);
        agent.onExecutionReport(rfqReport(acceptance, sideOf(0), ExecType.TRADE, SIZE));
        assertThat(agent.traded()).isEqualTo(1L);
    }

    @Test
    void aRefusedAskGivesTheBehaviourBeforeTheRecoveryByAnyOfItsThreeRefusals() {
        // 5 Rejected.
        QuoteReqId request = arrive();
        show(request, "Q1", 3);
        dropOrderEntry(agent);
        agent.onRfq(answer(lastAsk(), null, null, QuoteStatusEvent.Status.REJECTED));
        assertThat(connector.rfq("PASS")).extracting(FakeConnector.RfqSent::payload)
                .containsExactly(new QuoteId("Q1"));
        assertThat(agent.passed()).isEqualTo(1L);
        assertThat(agent.requestsLost()).isEqualTo(1L);
        assertThat(agent.statusRefused()).isEqualTo(1L);
        assertThat(agent.hasOpenRequest(0)).isFalse();

        // A business reject of the status request.
        kernel.advanceSeconds(1.0);
        request = arrive();
        show(request, "Q2", 3);
        dropOrderEntry(agent);
        agent.onBusinessReject(new BusinessRejectEvent(kernel.currentTime(), "a", lastAsk(), 3, null));
        assertThat(connector.rfq("PASS")).hasSize(2);
        assertThat(agent.passed()).isEqualTo(2L);
        assertThat(agent.requestsLost()).isEqualTo(2L);
        assertThat(agent.statusRefused()).isEqualTo(2L);

        // The connector's refusal: nothing is sent, and the request is ended.
        kernel.advanceSeconds(1.0);
        request = arrive();
        show(request, "Q3", 3);
        agent.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.DEGRADED.name()));
        connector.setState(MarketConnectorState.DEGRADED);
        agent.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.READY.name(), true));
        assertThat(agent.statusRefused()).isEqualTo(3L);
        assertThat(agent.requestsLost()).isEqualTo(3L);
        assertThat(agent.hasOpenRequest(0)).isFalse();
        assertThat(agent.sendFailures()).isPositive();
        assertThat(agent.statusRequests()).isEqualTo(2L);
    }

    @Test
    void aQuoteNotFoundForTheAskSettlesItsRequestAsNotReported() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 1);
        dropOrderEntry(agent);

        agent.onRfq(answer(lastAsk(), null, null, QuoteStatusEvent.Status.QUOTE_NOT_FOUND));

        assertThat(agent.hasOpenRequest(0)).isFalse();
        assertThat(agent.requestsLost()).isEqualTo(1L);
        assertThat(agent.endedByMarket()).isEqualTo(1L);
        assertThat(connector.rfq("PASS")).isEmpty();
    }

    @Test
    void aDropOfOrderEntryDuringTheWaitAsksAgainAndTheOldAnswersAreIgnored() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 1);
        dropOrderEntry(agent);
        final String first = lastAsk();

        kernel.advanceSeconds(1.0);
        dropOrderEntry(agent);
        assertThat(connector.rfq("a")).hasSize(2);
        final String second = lastAsk();
        // An answer to the replaced recovery is no answer.
        agent.onRfq(answer(first, request, null, QuoteStatusEvent.Status.ACCEPTED));
        assertThat(agent.requestsRecovered()).isZero();

        // The first recovery's wakeup does not end the second.
        kernel.advanceSeconds(4.0);
        agent.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRecovery.STATUS_TAG));
        assertThat(agent.hasOpenRequest(0)).isTrue();
        agent.onRfq(answer(second, request, null, QuoteStatusEvent.Status.ACCEPTED));
        assertThat(agent.requestsRecovered()).isEqualTo(1L);
        assertThat(agent.statusRequests()).isEqualTo(2L);
    }

    @Test
    void aDropOfMarketDataAloneDuringTheWaitLeavesTheRecoveryToFinish() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 1);
        dropOrderEntry(agent);
        final String ask = lastAsk();

        agent.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.DEGRADED.name()));
        // An answer that comes while degraded still settles.
        agent.onRfq(answer(ask, request, null, QuoteStatusEvent.Status.ACCEPTED));
        agent.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.READY.name(), false));

        assertThat(connector.rfq("a")).hasSize(1);
        assertThat(agent.requestsRecovered()).isEqualTo(1L);
        agent.onRfq(answer(ask, request, "Q1", QuoteStatusEvent.Status.ACCEPTED));
        chooseAfter(3.0);
        assertThat(accepted().quote()).isEqualTo(new QuoteId("Q1"));
        endWait();
        assertThat(agent.requestsLost()).isZero();
        assertThat(agent.statusRequests()).isEqualTo(1L);
    }

    @Test
    void aWaitThatEndsWhileDegradedStillEndsWhatWasNotReportedOpen() {
        arrive();
        dropOrderEntry(agent);
        agent.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.DEGRADED.name()));

        endWait();

        assertThat(agent.hasOpenRequest(0)).isFalse();
        assertThat(agent.requestsLost()).isEqualTo(1L);
    }

    @Test
    void aReportWithoutAStatusRequestIdIsNoAnswerAndAnItemEndedSoIsCountedNeitherWay() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 1);
        dropOrderEntry(agent);

        agent.onRfq(new QuoteStatusEvent(kernel.currentTime(), request, null, BOND,
                QuoteStatusEvent.Status.ACCEPTED, 0, null));
        assertThat(agent.requestsRecovered()).isZero();
        agent.onRfq(new QuoteStatusEvent(kernel.currentTime(), request, null, BOND,
                QuoteStatusEvent.Status.EXPIRED, 7, null));
        assertThat(agent.hasOpenRequest(0)).isFalse();
        endWait();

        assertThat(agent.endedByMarket()).isEqualTo(1L);
        assertThat(agent.requestsRecovered()).isZero();
        assertThat(agent.requestsLost()).isZero();
    }

    @Test
    void aFillWhileHeldEndsTheRequestAsUsualCountedNeitherWay() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 1);
        chooseAfter(3.0);
        final ClOrdId acceptance = new ClOrdId(connector.rfq("ACCEPT").get(0).id());
        dropOrderEntry(agent);

        agent.onExecutionReport(rfqReport(acceptance, sideOf(0), ExecType.TRADE, SIZE));
        endWait();

        assertThat(agent.traded()).isEqualTo(1L);
        assertThat(agent.requestsRecovered()).isZero();
        assertThat(agent.requestsLost()).isZero();
    }

    @Test
    void aStopDuringTheWaitPassesOnEveryRequestAndLeavesTheCounts() {
        final QuoteReqId request = arrive();
        show(request, "Q1", 3);
        dropOrderEntry(agent);

        AgentDriver.setLifecycleState(agent, LifecycleState.STOPPING);
        agent.onStop(new StopContext(kernel, "test"));
        agent.onRfq(answer(lastAsk(), request, null, QuoteStatusEvent.Status.ACCEPTED));
        endWait();

        assertThat(connector.rfq("PASS")).extracting(FakeConnector.RfqSent::payload)
                .containsExactly(new QuoteId("Q1"));
        assertThat(agent.passed()).isEqualTo(1L);
        assertThat(agent.requestsRecovered()).isZero();
        assertThat(agent.requestsLost()).isZero();
    }

    @Test
    void atStopItPassesOnAnOpenRequestAndOwesTheAnswerToAnAcceptanceInFlight() {
        final RfqRequesterAgent two = new RfqRequesterAgent(new AgentId("REQ2"), connector, List.of(BOND, "UST30Y"),
                new Random(3L), timing(), Map.of(BOND, parameters(5_000L), "UST30Y", parameters(5_000L)));
        AgentDriver.wireKernel(two, kernel);
        two.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND, VALUE));
        two.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, "UST30Y", VALUE));
        two.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        two.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        final List<FakeConnector.RfqSent> requests = connector.rfq("R");
        assertThat(requests).hasSize(2);
        final RfqRequest firstAsked = (RfqRequest) requests.get(0).payload();
        final int first = two.indexOf(firstAsked.instrument());
        final int second = 1 - first;
        two.onRfq(quote(new QuoteReqId(requests.get(0).id()), "QA", firstAsked.side(), 1));
        final RfqRequest secondAsked = (RfqRequest) requests.get(1).payload();
        two.onRfq(quote(new QuoteReqId(requests.get(1).id()), "QB", secondAsked.side(), 10));
        kernel.advanceSeconds(3.0);
        two.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.CHOOSE_TAG));
        // The first was accepted; the second passed on, being too dear.
        assertThat(two.hasOpenRequest(first)).isTrue();
        assertThat(two.hasOpenRequest(second)).isFalse();

        AgentDriver.setLifecycleState(two, LifecycleState.STOPPING);
        two.onStop(new StopContext(kernel, "test"));

        assertThat(two.rfqAnswersDue()).hasSize(1);
    }

    // ---- lists (T-0119, F-005 R-19, AC-26) -------------------------------------

    @Test
    void withListShareOneAnArrivalSendsOneListOfFreeSecuritiesWithinItsLimits() {
        final RfqRequesterAgent a = lister(3, 3, 1L);

        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));

        assertThat(connector.rfq("R")).isEmpty();
        final List<FakeConnector.RfqSent> lists = connector.rfq("RL");
        assertThat(lists).hasSize(1);
        final List<RfqRequest> lines = lines(lists.get(0));
        assertThat(lines).extracting(RfqRequest::instrument).containsExactlyInAnyOrder(BOND, OTHER_BOND, THIRD_BOND);
        assertThat(lines).extracting(RfqRequest::quantity).containsOnly(LINE_SIZE);
        assertThat(a.listsSent()).isEqualTo(1L);
        assertThat(a.listLinesSent()).isEqualTo(3L);
        assertThat(a.requestsSent()).as("single requests count no line").isZero();
        for (final String s : List.of(BOND, OTHER_BOND, THIRD_BOND)) {
            assertThat(a.hasOpenRequest(a.indexOf(s))).isTrue();
        }
        // Every security is taken: the next arrival sends nothing.
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        assertThat(connector.rfq("RL")).hasSize(1);
        assertThat(connector.rfq("R")).isEmpty();
    }

    @Test
    void aListLeftWithOneFreeSecurityIsSentAsASingleRequest() {
        // Only one security has an estimate, so only one is free.
        final RfqRequesterAgent one = new RfqRequesterAgent(new AgentId("ONE"), connector,
                List.of(BOND, OTHER_BOND), new Random(2L), timing(),
                new RfqRequesterAgent.Lists(1.0, 2, 3, 20 * SECOND),
                Map.of(BOND, listParameters(), OTHER_BOND, listParameters()));
        AgentDriver.wireKernel(one, kernel);
        one.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND, VALUE));

        one.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));

        assertThat(connector.rfq("RL")).isEmpty();
        assertThat(connector.rfq("R")).hasSize(1);
        assertThat(one.requestsSent()).isEqualTo(1L);
        assertThat(one.listsSent()).isZero();
    }

    @Test
    void eachLineChoosesOnItsOwnAndEndsOnItsOwn() {
        final RfqRequesterAgent a = lister(3, 3, 3L);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        final FakeConnector.RfqSent sent = connector.rfq("RL").get(0);
        final QuoteReqId list = new QuoteReqId(sent.id());
        final Side bondSide = sideOf(sent, BOND);
        final Side otherSide = sideOf(sent, OTHER_BOND);
        // A good quote on BOND, a dear one on OTHER_BOND, none on the third.
        a.onRfq(lineQuote(list, "QA", BOND, bondSide, 1));
        a.onRfq(lineQuote(list, "QB", OTHER_BOND, otherSide, 10));
        kernel.advanceSeconds(20.0);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.CHOOSE_TAG));

        assertThat(connector.rfq("ACCEPT")).as("BOND's quote accepted").hasSize(1);
        assertThat(connector.rfq("PASS")).as("OTHER_BOND's passed on").hasSize(1);
        assertThat(a.listAcceptancesSent()).isEqualTo(1L);
        assertThat(a.listLinesPassed()).isEqualTo(1L);
        assertThat(a.hasOpenRequest(a.indexOf(BOND))).isTrue();
        assertThat(a.hasOpenRequest(a.indexOf(OTHER_BOND))).isFalse();
        assertThat(a.hasOpenRequest(a.indexOf(THIRD_BOND))).as("no quote: it waits").isTrue();

        // The acceptance is refused: BOND chooses again on its own line, with nothing live left, and passes; the
        // third is untouched.
        final ClOrdId acceptance = new ClOrdId(connector.rfq("ACCEPT").get(0).id());
        a.onExecutionReport(rejected(acceptance, BOND, bondSide));
        assertThat(a.listAcceptancesRefused()).isEqualTo(1L);
        assertThat(a.hasOpenRequest(a.indexOf(BOND))).isFalse();
        assertThat(a.listLinesPassed()).isEqualTo(2L);
        assertThat(a.hasOpenRequest(a.indexOf(THIRD_BOND))).isTrue();

        // A fill under the list's id in the third's instrument (a venue choosing itself) ends the third alone.
        final Side thirdSide = sideOf(sent, THIRD_BOND);
        a.onExecutionReport(filled(new ClOrdId(list.value()), THIRD_BOND, thirdSide));
        assertThat(a.listLinesTraded()).isEqualTo(1L);
        assertThat(a.hasOpenRequest(a.indexOf(THIRD_BOND))).isFalse();
        assertThat(a.position(a.indexOf(THIRD_BOND))).isEqualTo(thirdSide == Side.BUY ? LINE_SIZE : -LINE_SIZE);
        assertThat(a.traded() + a.passed() + a.endedByMarket()).as("no single request counted").isZero();
    }

    @Test
    void aReportUnderALinesOwnQuoteIdEndsThatLineAndARefusalNamingNoneEndsEveryLine() {
        final RfqRequesterAgent a = lister(3, 3, 4L);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        final QuoteReqId list = new QuoteReqId(connector.rfq("RL").get(0).id());
        // Each line acknowledged under its own QuoteID.
        a.onRfq(new QuoteStatusEvent(kernel.currentTime(), list, new QuoteId("R1"), BOND,
                QuoteStatusEvent.Status.ACCEPTED, 0, null));
        a.onRfq(new QuoteStatusEvent(kernel.currentTime(), list, new QuoteId("R2"), OTHER_BOND,
                QuoteStatusEvent.Status.ACCEPTED, 0, null));

        // R1 ended, its instrument left off.
        a.onRfq(new QuoteStatusEvent(kernel.currentTime(), list, new QuoteId("R1"), null,
                QuoteStatusEvent.Status.EXPIRED, 7, null));
        assertThat(a.hasOpenRequest(a.indexOf(BOND))).isFalse();
        assertThat(a.hasOpenRequest(a.indexOf(OTHER_BOND))).isTrue();
        assertThat(a.listLinesEndedByMarket()).isEqualTo(1L);

        a.onRfq(new QuoteRequestRejectEvent(kernel.currentTime(), list, List.of(), 3, "closed"));
        assertThat(a.hasOpenRequest(a.indexOf(OTHER_BOND))).isFalse();
        assertThat(a.hasOpenRequest(a.indexOf(THIRD_BOND))).isFalse();
        assertThat(a.listLinesRefused()).isEqualTo(2L);
        assertThat(a.requestsRefused()).isZero();
    }

    @Test
    void twoLinesFilledUnderTheListsIdAreEachMeasuredByTheirOwnCumQty() {
        final RfqRequesterAgent a = lister(3, 3, 7L);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        final FakeConnector.RfqSent sent = connector.rfq("RL").get(0);
        final ClOrdId list = new ClOrdId(sent.id());
        final Side bondSide = sideOf(sent, BOND);
        final Side otherSide = sideOf(sent, OTHER_BOND);

        // A venue choosing itself fills each line under the list's id, each line's CumQty its own.
        a.onExecutionReport(filled(list, BOND, bondSide));
        a.onExecutionReport(filled(list, OTHER_BOND, otherSide));

        assertThat(a.position(a.indexOf(BOND))).isEqualTo(bondSide == Side.BUY ? LINE_SIZE : -LINE_SIZE);
        assertThat(a.position(a.indexOf(OTHER_BOND))).isEqualTo(otherSide == Side.BUY ? LINE_SIZE : -LINE_SIZE);
        assertThat(a.listLinesTraded()).isEqualTo(2L);
        assertThat(a.duplicateFillReports()).isZero();
        // A repeat of one is counted once, and changes nothing.
        a.onExecutionReport(filled(list, BOND, bondSide));
        assertThat(a.duplicateFillReports()).isEqualTo(1L);
        assertThat(a.position(a.indexOf(BOND))).isEqualTo(bondSide == Side.BUY ? LINE_SIZE : -LINE_SIZE);
    }

    @Test
    void anAnswerAfterAReconnectNamingALineByItsOwnQuoteIdAloneTakesThatLineUp() {
        final RfqRequesterAgent a = lister(3, 3, 8L);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        final QuoteReqId list = new QuoteReqId(connector.rfq("RL").get(0).id());
        a.onRfq(new QuoteStatusEvent(kernel.currentTime(), list, new QuoteId("R1"), BOND,
                QuoteStatusEvent.Status.ACCEPTED, 0, null));

        dropOrderEntry(a);
        final String askBond = askFor(connector.rfq("a"), BOND);
        // The line by its own QuoteID, no instrument.
        a.onRfq(new QuoteStatusEvent(kernel.currentTime(), list, new QuoteId("R1"), null,
                QuoteStatusEvent.Status.ACCEPTED, 0, null, new QuoteStatusReqId(askBond), RfqEvent.NO_PRICE, 0L,
                RfqEvent.NO_PRICE, 0L, true, null));

        assertThat(a.requestsRecovered()).isEqualTo(1L);
        kernel.advanceSeconds(6.0);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRecovery.STATUS_TAG));
        assertThat(a.hasOpenRequest(a.indexOf(BOND))).isTrue();
        assertThat(a.requestsLost()).as("the other two lines").isEqualTo(2L);
    }

    @Test
    void anAcknowledgementNamingNoInstrumentIsNoLinesOwnQuoteId() {
        final RfqRequesterAgent a = lister(3, 3, 9L);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        final QuoteReqId list = new QuoteReqId(connector.rfq("RL").get(0).id());
        a.onRfq(new QuoteStatusEvent(kernel.currentTime(), list, new QuoteId("R1"), null,
                QuoteStatusEvent.Status.ACCEPTED, 0, null));

        // R1 was taken as no line's: its later end names none, and so every line.
        a.onRfq(new QuoteStatusEvent(kernel.currentTime(), list, new QuoteId("R1"), null,
                QuoteStatusEvent.Status.EXPIRED, 7, null));
        assertThat(a.listLinesEndedByMarket()).isEqualTo(3L);
    }

    @Test
    void aRefusalNamingLinesEndsThoseLinesAlone() {
        final RfqRequesterAgent a = lister(3, 3, 5L);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        final QuoteReqId list = new QuoteReqId(connector.rfq("RL").get(0).id());

        a.onRfq(new QuoteRequestRejectEvent(kernel.currentTime(), list, List.of(BOND, THIRD_BOND), 2, "closed"));

        assertThat(a.hasOpenRequest(a.indexOf(BOND))).isFalse();
        assertThat(a.hasOpenRequest(a.indexOf(THIRD_BOND))).isFalse();
        assertThat(a.hasOpenRequest(a.indexOf(OTHER_BOND))).isTrue();
        assertThat(a.listLinesRefused()).isEqualTo(2L);
    }

    @Test
    void aListOpenAtAReconnectIsAskedAboutLineByLineAndEachSettledOnItsOwn() {
        final RfqRequesterAgent a = lister(3, 3, 6L);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        final QuoteReqId list = new QuoteReqId(connector.rfq("RL").get(0).id());

        dropOrderEntry(a);

        final List<FakeConnector.RfqSent> asks = connector.rfq("a");
        assertThat(asks).extracting(FakeConnector.RfqSent::payload)
                .containsExactlyInAnyOrder(BOND, OTHER_BOND, THIRD_BOND);
        final String askBond = askFor(asks, BOND);
        final String askOther = askFor(asks, OTHER_BOND);
        // BOND's line reported open; OTHER_BOND's reported expired; the third not reported.
        a.onRfq(lineAnswer(askBond, list, BOND, QuoteStatusEvent.Status.ACCEPTED));
        a.onRfq(lineAnswer(askOther, list, OTHER_BOND, QuoteStatusEvent.Status.EXPIRED));
        assertThat(a.requestsRecovered()).as("BOND's line alone").isEqualTo(1L);
        kernel.advanceSeconds(6.0);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRecovery.STATUS_TAG));

        assertThat(a.hasOpenRequest(a.indexOf(BOND))).isTrue();
        assertThat(a.hasOpenRequest(a.indexOf(OTHER_BOND))).isFalse();
        assertThat(a.hasOpenRequest(a.indexOf(THIRD_BOND))).isFalse();
        assertThat(a.requestsLost()).isEqualTo(2L);
    }

    // ---- helpers ------------------------------------------------------------
    /** A requester on three securities with an estimate in each, every arrival a list. */
    private RfqRequesterAgent lister(final int linesMin, final int linesMax, final long seed) {
        final RfqRequesterAgent a = new RfqRequesterAgent(new AgentId("LIST"), connector,
                List.of(BOND, OTHER_BOND, THIRD_BOND), new Random(seed), timing(),
                new RfqRequesterAgent.Lists(1.0, linesMin, linesMax, 20 * SECOND),
                Map.of(BOND, listParameters(), OTHER_BOND, listParameters(), THIRD_BOND, listParameters()));
        AgentDriver.wireKernel(a, kernel);
        for (final String s : List.of(BOND, OTHER_BOND, THIRD_BOND)) {
            a.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, s, VALUE));
        }
        return a;
    }

    private static RfqRequesterAgent.Parameters listParameters() {
        return new RfqRequesterAgent.Parameters(new ValueModel(VALUE, 0.0, 1.0, 0.0), SIZE, 10 * SIZE, MAX_COST,
                LINE_SIZE);
    }

    @SuppressWarnings("unchecked")
    private static List<RfqRequest> lines(final FakeConnector.RfqSent sent) {
        return (List<RfqRequest>) sent.payload();
    }

    private static Side sideOf(final FakeConnector.RfqSent sent, final String instrument) {
        return lines(sent).stream().filter(l -> l.instrument().equals(instrument)).findFirst().orElseThrow().side();
    }

    private QuoteEvent lineQuote(final QuoteReqId list, final String quote, final String instrument, final Side side,
                                 final long ticksWorse) {
        final long price = side == Side.BUY ? (long) VALUE + ticksWorse : (long) VALUE - ticksWorse;
        return new QuoteEvent(kernel.currentTime(), list, new QuoteId(quote), instrument,
                side == Side.SELL ? price : RfqEvent.NO_PRICE, side == Side.SELL ? LINE_SIZE : 0L,
                side == Side.BUY ? price : RfqEvent.NO_PRICE, side == Side.BUY ? LINE_SIZE : 0L, true, null);
    }

    private ExecutionReportEvent rejected(final ClOrdId id, final String instrument, final Side side) {
        return new ExecutionReportEvent(kernel.currentTime(), id, null, instrument, side, ExecType.REJECTED,
                0L, 0L, 0L, 0L, "refused", true);
    }

    private ExecutionReportEvent filled(final ClOrdId id, final String instrument, final Side side) {
        return new ExecutionReportEvent(kernel.currentTime(), id, null, instrument, side, ExecType.TRADE,
                0L, LINE_SIZE, LINE_SIZE, (long) VALUE + 1, null, true);
    }

    private static String askFor(final List<FakeConnector.RfqSent> asks, final String instrument) {
        return asks.stream().filter(s -> instrument.equals(s.payload())).findFirst().orElseThrow().id();
    }

    private QuoteStatusEvent lineAnswer(final String ask, final QuoteReqId list, final String instrument,
                                        final QuoteStatusEvent.Status s) {
        return new QuoteStatusEvent(kernel.currentTime(), list, null, instrument, s, s.code(), null,
                new QuoteStatusReqId(ask), RfqEvent.NO_PRICE, 0L, RfqEvent.NO_PRICE, 0L, true, null);
    }


    private RfqRequesterAgent requester(final long maxPosition, final long seed) {
        final RfqRequesterAgent a = new RfqRequesterAgent(new AgentId("REQ"), connector, List.of(BOND),
                new Random(seed), timing(), Map.of(BOND, parameters(maxPosition)));
        AgentDriver.wireKernel(a, kernel);
        return a;
    }

    private static RfqRequesterAgent.Timing timing() {
        return new RfqRequesterAgent.Timing(1.0, 3 * SECOND, 200_000_000L, 600 * SECOND, STATUS_WAIT);
    }

    private static RfqRequesterAgent.Parameters parameters(final long maxPosition) {
        return new RfqRequesterAgent.Parameters(new ValueModel(VALUE, 0.0, 1.0, 0.0), SIZE, maxPosition, MAX_COST);
    }

    private void observe(final double value) {
        agent.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND,
                value));
    }

    private QuoteReqId arrive() {
        final int before = connector.rfq("R").size();
        agent.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        final List<FakeConnector.RfqSent> requests = connector.rfq("R");
        assertThat(requests.size()).isGreaterThan(before);
        return new QuoteReqId(requests.get(requests.size() - 1).id());
    }

    private Side sideOf(final int instrument) {
        final List<FakeConnector.RfqSent> requests = connector.rfq("R");
        return ((RfqRequest) requests.get(requests.size() - 1).payload()).side();
    }

    /** A quote shown, {@code ticksWorse} from the value against the requester: above it to a buyer. */
    private void show(final QuoteReqId request, final String quote, final long ticksWorse) {
        agent.onRfq(quote(request, quote, sideOf(0), ticksWorse));
    }

    private QuoteEvent quote(final QuoteReqId request, final String quote, final Side side, final long ticksWorse) {
        final long price = side == Side.BUY ? (long) VALUE + ticksWorse : (long) VALUE - ticksWorse;
        return new QuoteEvent(kernel.currentTime(), request, new QuoteId(quote), BOND,
                side == Side.SELL ? price : RfqEvent.NO_PRICE, side == Side.SELL ? SIZE : 0L,
                side == Side.BUY ? price : RfqEvent.NO_PRICE, side == Side.BUY ? SIZE : 0L, true, null);
    }

    private QuoteStatusEvent status(final QuoteReqId request, final String quote, final QuoteStatusEvent.Status s) {
        return new QuoteStatusEvent(kernel.currentTime(), request, new QuoteId(quote), BOND, s, s.code(), null);
    }

    /** A drop of order entry: {@code DEGRADED}, then {@code READY} with order entry logged on again. */
    private void dropOrderEntry(final RfqRequesterAgent a) {
        a.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.DEGRADED.name()));
        a.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.READY.name(), true));
    }

    private void dropMarketData() {
        agent.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.DEGRADED.name()));
        agent.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.READY.name(), false));
    }

    private String lastAsk() {
        final List<FakeConnector.RfqSent> asks = connector.rfq("a");
        assertThat(asks).isNotEmpty();
        return asks.get(asks.size() - 1).id();
    }

    /** An answer to the status request {@code ask}, with no prices. */
    private QuoteStatusEvent answer(final String ask, final @Nullable QuoteReqId request,
                                    final @Nullable String quote,
                                    final QuoteStatusEvent.Status s) {
        return new QuoteStatusEvent(kernel.currentTime(), request, quote == null ? null : new QuoteId(quote), BOND,
                s, s.code(), null, new QuoteStatusReqId(ask), RfqEvent.NO_PRICE, 0L, RfqEvent.NO_PRICE, 0L, true,
                null);
    }

    /** An answer about a quote with a price on the request's side, {@code ticksWorse} from the value. */
    private QuoteStatusEvent pricedAnswer(final String ask, final QuoteReqId request, final String quote,
                                          final Side side, final long ticksWorse, final QuoteStatusEvent.Status s) {
        final long price = side == Side.BUY ? (long) VALUE + ticksWorse : (long) VALUE - ticksWorse;
        return new QuoteStatusEvent(kernel.currentTime(), request, new QuoteId(quote), BOND, s, s.code(), null,
                new QuoteStatusReqId(ask), side == Side.SELL ? price : RfqEvent.NO_PRICE,
                side == Side.SELL ? SIZE : 0L, side == Side.BUY ? price : RfqEvent.NO_PRICE,
                side == Side.BUY ? SIZE : 0L, true, null);
    }

    private void endWait() {
        kernel.advanceSeconds(STATUS_WAIT / 1e9);
        agent.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRecovery.STATUS_TAG));
    }

    private void chooseAfter(final double seconds) {
        kernel.advanceSeconds(seconds);
        agent.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.CHOOSE_TAG));
    }

    private QuoteAcceptance accepted() {
        final List<FakeConnector.RfqSent> acceptances = connector.rfq("ACCEPT");
        assertThat(acceptances).isNotEmpty();
        return (QuoteAcceptance) acceptances.get(acceptances.size() - 1).payload();
    }

    private static ExecutionReportEvent rfqReport(final ClOrdId id, final Side side, final ExecType type,
                                                  final long quantity) {
        return new ExecutionReportEvent(0L, id, null, BOND, side, type, 0L, quantity, quantity,
                (long) VALUE, null, true);
    }
}

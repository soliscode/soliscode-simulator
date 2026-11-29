/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.report;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteCounter;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.within;

/**
 * The RFQ tape's less common paths (#116, T-0119, T-0121, T-0123, T-0131):
 * reports and rejects it ignores, ids recorded twice, quotes not counted as
 * shown, counters with no improvement to measure, covers among several
 * quotes, a dealer's quote ended or filled before the recorder told of it,
 * and a drop during a reconnect's wait. {@link RfqTapeTest} has the common
 * ones.
 */
final class RfqTapeEdgeCasesTest {

    private static final long SECOND = 1_000_000_000L;
    private static final String SYMBOL = "BOND";
    private static final String SECOND_SYMBOL = "BOND2";
    private static final String THIRD_SYMBOL = "BOND3";
    /** No instrument the tape reports. */
    private static final String UNKNOWN = "ELSEWHERE";
    /** The value, in ticks: 1,000, so a tick off it is 10 bp. */
    private static final double VALUE = 1_000.0;
    private static final AgentId CLIENT = new AgentId("C1");
    private static final AgentId DEALER = new AgentId("D1");

    private final MarketTape tape = new MarketTape((target, event) -> { },
            List.of(SYMBOL, SECOND_SYMBOL, THIRD_SYMBOL), List.of(1.0, 1.0, 1.0), 0L, 10 * SECOND,
            ReportSettings.DEFAULT_SESSION_NANOS);
    private final RfqTape rfq = tape.rfq();
    private long clock;
    /** The value each instrument is read at; NaN for none. */
    private double value = VALUE;
    private final StubConnector clientStub = new StubConnector(CLIENT);
    private final MarketConnector client = rfq.record(clientStub, RfqTape.Role.CLIENT, () -> clock);
    private final MarketConnector dealer = rfq.record(new StubConnector(DEALER), RfqTape.Role.DEALER,
            () -> clock);

    RfqTapeEdgeCasesTest() {
        rfq.valueFrom(instrument -> value);
    }

    // ---- reports unasked to a client ------------------------------------------

    @Test
    void aQuoteRemovedAfterItsRequestEndedStillCountsAsDrawn() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_010L, SECOND / 10);
        requestStatus(id, QuoteStatusEvent.Status.EXPIRED, SECOND);
        quoteStatus(id, "Q1", QuoteStatusEvent.Status.REMOVED_FROM_MARKET, SECOND + SECOND / 2);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.expired()).isEqualTo(1L);
        assertThat(line.drawnQuotes()).as("removed only after the end").isEqualTo(1L);
        assertThat(line.drew()).containsExactly(0L, 1L, 0L, 0L, 0L, 0L);
    }

    @Test
    void aReportAboutAQuoteShownThatNeitherRemovesNorExpiresItLeavesItACover() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_010L, SECOND / 10);
        quote(id, "Q2", 1_012L, SECOND / 10);
        quoteStatus(id, "Q2", QuoteStatusEvent.Status.ACCEPTED, SECOND / 5);
        assertThat(line(SECOND / 2).open()).as("nor ends the request").isEqualTo(1L);
        clock = SECOND / 2;
        fill(accept("Q1"), 1_010L, SECOND);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.covers().trades()).isEqualTo(1L);
        assertThat(line.covers().distanceBps()).isCloseTo(20.0, within(1e-9));
    }

    @Test
    void aReportNamingNoRequestAndNoQuoteShownIsIgnored() {
        request(Side.BUY);
        inbound(CLIENT, new QuoteStatusEvent(SECOND, null, new QuoteId("QX"), SYMBOL,
                QuoteStatusEvent.Status.EXPIRED, 7, null));

        final RfqLine line = line(10 * SECOND);
        assertThat(line.open()).isEqualTo(1L);
        assertThat(line.expired()).isZero();
    }

    @Test
    void aReportAboutASettledRequestOpensNoRecord() {
        final QuoteReqId id = request(Side.BUY);
        requestStatus(id, QuoteStatusEvent.Status.EXPIRED, SECOND);
        assertThat(line(SECOND + RfqTape.SETTLE_NANOS).expired()).isEqualTo(1L);
        requestStatus(id, QuoteStatusEvent.Status.EXPIRED, 5 * SECOND);

        final Report report = tape.report(5 * SECOND + RfqTape.UNMATCHED_NANOS, false);
        assertThat(report.rfqRun().get(0).expired()).isEqualTo(1L);
        assertThat(report.unmatchedRequests()).as("no record left to go unconfirmed").isZero();
    }

    @Test
    void aReportBeforeItsRequestWasRecordedIsHeldForIt() {
        clientStub.nextRequest = "R1";
        requestStatus(new QuoteReqId("R1"), QuoteStatusEvent.Status.EXPIRED, 0L);
        assertThat(line(0L).expired()).isZero();
        assertThat(request(Side.BUY).value()).isEqualTo("R1");

        final RfqLine line = line(10 * SECOND);
        assertThat(line.sent()).isEqualTo(1L);
        assertThat(line.expired()).isEqualTo(1L);
    }

    @Test
    void aReportAboutARequestThatDoesNotEndItLeavesItOpen() {
        final QuoteReqId id = request(Side.BUY);
        requestStatus(id, QuoteStatusEvent.Status.ACCEPTED, SECOND);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.open()).isEqualTo(1L);
        assertThat(line.expired()).isZero();
    }

    // ---- reports unasked under a list's id ------------------------------------

    @Test
    void aListReportNamingNoLineEndsEveryLineOnlyWithAStatusThatEndsARequest() {
        final QuoteReqId list = list(SYMBOL, SECOND_SYMBOL);
        listStatus(list, null, null, QuoteStatusEvent.Status.ACCEPTED, SECOND);
        assertThat(tape.report(5 * SECOND, false).rfqRun()).extracting(l -> l.lists().linesExpired())
                .containsOnly(0L);
        listStatus(list, null, null, QuoteStatusEvent.Status.EXPIRED, 6 * SECOND);

        final Report report = tape.report(10 * SECOND, false);
        assertThat(line(report, SYMBOL).lists().linesExpired()).isEqualTo(1L);
        assertThat(line(report, SECOND_SYMBOL).lists().linesExpired()).isEqualTo(1L);
    }

    @Test
    void aListReportNamingAnInstrumentNotOnTheListEndsNoLine() {
        final QuoteReqId list = list(SYMBOL);
        listStatus(list, null, THIRD_SYMBOL, QuoteStatusEvent.Status.EXPIRED, SECOND);

        final Report report = tape.report(10 * SECOND, false);
        assertThat(line(report, SYMBOL).lists().linesExpired()).isZero();
        assertThat(line(report, THIRD_SYMBOL).lists().linesExpired()).isZero();
    }

    @Test
    void aLinesAcknowledgementWithoutAQuoteIdEndsNothing() {
        final QuoteReqId list = list(SYMBOL);
        listStatus(list, null, SYMBOL, QuoteStatusEvent.Status.ACCEPTED, SECOND);

        assertThat(line(tape.report(10 * SECOND, false), SYMBOL).lists().linesExpired()).isZero();
    }

    @Test
    void aReportAboutASettledLineOfAnOpenListIsIgnored() {
        final QuoteReqId list = list(SYMBOL, SECOND_SYMBOL);
        listStatus(list, null, SYMBOL, QuoteStatusEvent.Status.EXPIRED, SECOND);
        assertThat(line(tape.report(SECOND + RfqTape.SETTLE_NANOS, false), SYMBOL).lists().linesExpired())
                .isEqualTo(1L);
        // An acknowledgement of the settled line is not taken: a later report under its id names no line known...
        listStatus(list, "ACK1", SYMBOL, QuoteStatusEvent.Status.ACCEPTED, 5 * SECOND);
        // ...so it is about every line, and ends the one still open.
        listStatus(list, "ACK1", null, QuoteStatusEvent.Status.EXPIRED, 6 * SECOND);

        final Report report = tape.report(10 * SECOND, false);
        assertThat(line(report, SYMBOL).lists().linesExpired()).isEqualTo(1L);
        assertThat(line(report, SECOND_SYMBOL).lists().linesExpired()).isEqualTo(1L);
    }

    // ---- business rejects to a client -----------------------------------------

    @Test
    void aBusinessRejectNamingNoMessageIsIgnored() {
        request(Side.BUY);
        inbound(CLIENT, new BusinessRejectEvent(SECOND, "R", null, 0, null));

        final RfqLine line = line(10 * SECOND);
        assertThat(line.refused()).isZero();
        assertThat(line.open()).isEqualTo(1L);
        rfq.settleAll();
        assertThat(rfq.unmatched()).containsExactly(0L, 0L);
    }

    @Test
    void aBusinessRejectAfterAQuoteButBeforeItsRequestWasRecordedRefusesItOnceRecorded() {
        clientStub.nextRequest = "R1";
        quote(new QuoteReqId("R1"), "Q1", 1_010L, 0L);
        inbound(CLIENT, new BusinessRejectEvent(0L, "R", "R1", 0, null));
        assertThat(line(0L).refused()).isZero();
        request(Side.BUY);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.refused()).isEqualTo(1L);
        assertThat(line.quotesShown()).isEqualTo(1L);
        assertThat(tape.report(10 * SECOND, false).unmatchedFills()).isZero();
    }

    @Test
    void aLinesAcceptanceRefusedByBusinessRejectIsCountedAsTheLists() {
        final QuoteReqId list = list(SYMBOL);
        listQuote(list, "Q1", SYMBOL, 1_010L, SECOND / 10);
        clock = SECOND / 5;
        final ClOrdId acceptance = accept("Q1");
        inbound(CLIENT, new BusinessRejectEvent(SECOND / 2, "D", acceptance.value(), 0, null));

        final RfqLine line = line(10 * SECOND);
        assertThat(line.lists().acceptancesRefused()).isEqualTo(1L);
        assertThat(line.lists().linesRefused()).isEqualTo(1L);
        assertThat(line.acceptancesRefused()).as("not a single request's").isZero();
    }

    @Test
    void aBusinessRejectAboutASettledRequestIsNotHeld() {
        final QuoteReqId id = request(Side.BUY);
        requestStatus(id, QuoteStatusEvent.Status.EXPIRED, SECOND);
        assertThat(line(SECOND + RfqTape.SETTLE_NANOS).expired()).isEqualTo(1L);
        inbound(CLIENT, new BusinessRejectEvent(5 * SECOND, "R", id.value(), 0, null));

        rfq.settleAll();
        assertThat(rfq.unmatched()).containsExactly(0L, 0L);
        assertThat(line(10 * SECOND).refused()).isZero();
    }

    // ---- counters (T-0121) ----------------------------------------------------

    @Test
    void withoutAValueACountersFillAddsNoImprovement() {
        value = Double.NaN;
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_020L, SECOND / 10);
        fill(counter("Q1", Side.BUY, 1_012L), 1_012L, SECOND);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.traded()).isEqualTo(1L);
        assertThat(line.counters().improvementBps()).isNaN();
    }

    @Test
    void aFillOnAQuoteNeitherCounteredNorAnsweringTheCounterAddsNoImprovement() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_020L, SECOND / 10);
        quote(id, "Q2", 1_015L, SECOND / 10);
        counter("Q1", Side.BUY, 1_012L);
        fill(accept("Q2"), 1_015L, SECOND);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.traded()).isEqualTo(1L);
        assertThat(line.counters().improvementBps()).isNaN();
        assertThat(line.counters().requoteImprovementBps()).isNaN();
    }

    @Test
    void aCountersFillOnTheSideTheCounteredQuoteHadNoPriceForAddsNoImprovement() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_020L, SECOND / 10);
        final ClOrdId counter = counter("Q1", Side.BUY, 1_012L);
        inbound(CLIENT, new ExecutionReportEvent(SECOND, counter, null, SYMBOL, Side.SELL, ExecType.TRADE, 0L, 5L,
                5L, 1_012L, null, true));

        final RfqLine line = line(10 * SECOND);
        assertThat(line.traded()).isEqualTo(1L);
        assertThat(line.counters().improvementBps()).isNaN();
    }

    // ---- covers (T-0123) ------------------------------------------------------

    @Test
    void aBuyersCoverIsTheLowestOfSeveralOtherOffers() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_010L, SECOND / 10);
        quote(id, "Q2", 1_014L, SECOND / 10);
        quote(id, "Q3", 1_012L, SECOND / 10);
        quote(id, "Q4", 1_016L, SECOND / 10);
        quote(id, "Q5", 1_013L, SECOND / 10);
        fill(accept("Q1"), 1_010L, SECOND);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.covers().trades()).isEqualTo(1L);
        assertThat(line.covers().distanceBps()).isCloseTo(20.0, within(1e-9));
    }

    @Test
    void aSellersCoverIsTheHighestOfSeveralOtherBids() {
        final QuoteReqId id = request(Side.SELL);
        bid(id, "B1", 995L);
        bid(id, "B2", 990L);
        bid(id, "B3", 993L);
        bid(id, "B4", 988L);
        bid(id, "B5", 992L);
        inbound(CLIENT, new ExecutionReportEvent(SECOND, accept("B1"), null, SYMBOL, Side.SELL, ExecType.TRADE, 0L,
                5L, 5L, 995L, null, true));

        final RfqLine line = line(10 * SECOND);
        assertThat(line.covers().trades()).isEqualTo(1L);
        assertThat(line.covers().distanceBps()).isCloseTo(20.0, within(1e-9));
    }

    // ---- quotes shown ---------------------------------------------------------

    @Test
    void aOneWayQuoteNotTradeableWithoutThePriceSoughtOrAfterTheEndIsNotShown() {
        final QuoteReqId id = request(Side.BUY);
        inbound(CLIENT, new QuoteEvent(SECOND / 10, id, new QuoteId("Q1"), SYMBOL, RfqEvent.NO_PRICE, 0L, 1_010L, 5L,
                false, null));
        bid(id, "Q2", 995L);
        assertThat(line(SECOND / 2).quotesShown()).as("indicative, or a bid to a buyer").isZero();
        requestStatus(id, QuoteStatusEvent.Status.EXPIRED, SECOND);
        quote(id, "Q3", 1_010L, SECOND + SECOND / 2);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.quotesShown()).isZero();
        assertThat(line.quoted()).isZero();
        assertThat(line.expired()).isEqualTo(1L);
    }

    @Test
    void aTwoWayQuoteNotTradeableWithOneSideOnlyOrAfterTheEndIsNotShown() {
        final QuoteReqId id = twoWayRequest();
        inbound(CLIENT, new QuoteEvent(SECOND / 10, id, new QuoteId("Q1"), SYMBOL, 995L, 5L, 1_005L, 5L, false,
                null));
        twoWayQuote(id, "Q2", RfqEvent.NO_PRICE, 1_005L, SECOND / 10);
        twoWayQuote(id, "Q3", 995L, RfqEvent.NO_PRICE, SECOND / 10);
        assertThat(line(SECOND / 2).twoWay().quotesShown()).isZero();
        requestStatus(id, QuoteStatusEvent.Status.EXPIRED, SECOND);
        twoWayQuote(id, "Q4", 995L, 1_005L, SECOND + SECOND / 2);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.quotesShown()).isZero();
        assertThat(line.twoWay().quotesShown()).isZero();
        assertThat(line.twoWay().quoted()).isZero();
    }

    @Test
    void withoutAValueATwoWayQuoteIsShownAndItsWidthNotMeasured() {
        value = Double.NaN;
        final QuoteReqId id = twoWayRequest();
        twoWayQuote(id, "Q1", 995L, 1_005L, SECOND / 10);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.twoWay().quotesShown()).isEqualTo(1L);
        assertThat(line.twoWay().widthBps()).isNaN();
    }

    // ---- the recorders' calls -------------------------------------------------

    @Test
    void aDealersRequestOrListIsNoClients() {
        dealer.requestQuote(new RfqRequest(SYMBOL, Side.BUY, 5L));
        dealer.requestQuoteList(List.of(new RfqRequest(SYMBOL, Side.BUY, 5L)));

        final Report report = tape.report(10 * SECOND, false);
        assertThat(report.rfqRun().get(0).sent()).isZero();
        assertThat(report.rfqLists().listsSent()).isZero();
        assertThat(report.rfqLists().linesSent()).isZero();
    }

    @Test
    void aRequestInAnInstrumentNotReportedIsNotCounted() {
        client.requestQuote(new RfqRequest(UNKNOWN, Side.BUY, 5L));

        assertThat(tape.report(10 * SECOND, false).rfqRun()).extracting(RfqLine::sent).containsOnly(0L);
    }

    @Test
    void aRequestsIdRecordedAgainWhileOpenOrAfterItSettledIsCountedOnce() {
        clientStub.nextRequest = "R1";
        final QuoteReqId id = request(Side.BUY);
        clientStub.nextRequest = "R1";
        request(Side.BUY);
        assertThat(line(SECOND / 2).sent()).isEqualTo(1L);
        requestStatus(id, QuoteStatusEvent.Status.EXPIRED, SECOND);
        assertThat(line(SECOND + RfqTape.SETTLE_NANOS).expired()).isEqualTo(1L);
        clock = 5 * SECOND;
        clientStub.nextRequest = "R1";
        request(Side.BUY);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.sent()).isEqualTo(1L);
        assertThat(line.open()).isZero();
    }

    @Test
    void aListsIdRecordedAgainWhileOpenOrAfterItSettledIsCountedOnce() {
        clientStub.nextRequest = "L1";
        final QuoteReqId list = list(SYMBOL);
        clientStub.nextRequest = "L1";
        list(SYMBOL);
        listStatus(list, null, SYMBOL, QuoteStatusEvent.Status.EXPIRED, SECOND);
        tape.report(SECOND + RfqTape.SETTLE_NANOS, false);
        clock = 5 * SECOND;
        clientStub.nextRequest = "L1";
        list(SYMBOL);

        final Report report = tape.report(10 * SECOND, false);
        assertThat(report.rfqLists().listsSent()).isEqualTo(1L);
        assertThat(report.rfqLists().linesSent()).isEqualTo(1L);
        assertThat(line(report, SYMBOL).lists().linesExpired()).isEqualTo(1L);
    }

    @Test
    void aListsLinesInAnInstrumentNotReportedOrRepeatedAreNoLines() {
        list(SYMBOL, UNKNOWN, SYMBOL);

        final Report report = tape.report(10 * SECOND, false);
        assertThat(report.rfqLists().listsSent()).isEqualTo(1L);
        assertThat(report.rfqLists().linesSent()).isEqualTo(1L);
        assertThat(line(report, SYMBOL).lists().linesSent()).isEqualTo(1L);
    }

    @Test
    void aListWithNoLineReportedIsCountedAndFollowsNothing() {
        final QuoteReqId empty = client.requestQuoteList(List.of());
        final QuoteReqId elsewhere = list(UNKNOWN);
        requestStatus(empty, QuoteStatusEvent.Status.EXPIRED, SECOND);
        requestStatus(elsewhere, QuoteStatusEvent.Status.EXPIRED, SECOND);

        final Report report = tape.report(SECOND + RfqTape.UNMATCHED_NANOS, false);
        assertThat(report.rfqLists().listsSent()).isEqualTo(2L);
        assertThat(report.rfqLists().linesSent()).isZero();
        assertThat(report.rfqDealers().listsSent()).isEqualTo(2L);
        assertThat(report.rfqDealers().listDealers()).isZero();
        assertThat(report.unmatchedRequests()).as("reports about a list settled at once").isZero();
    }

    @Test
    void aListUnderTheIdOfARequestAlreadyRecordedLeavesTheRequestOpen() {
        clientStub.nextRequest = "R1";
        request(Side.BUY);
        clientStub.nextRequest = "R1";
        list(SECOND_SYMBOL);

        final Report report = tape.report(10 * SECOND, false);
        assertThat(line(report, SYMBOL).sent()).isEqualTo(1L);
        assertThat(line(report, SYMBOL).open()).isEqualTo(1L);
        assertThat(report.rfqLists().linesSent()).isEqualTo(1L);
    }

    // ---- a dealer's quotes before the recorder told of them -------------------------

    @Test
    void aFillBeforeTheRecorderToldOfAListLinesQuoteCountsTheListsDealerAndTheQuoteIsNeverLive() {
        final QuoteReqId id = new QuoteReqId("ML1");
        inbound(DEALER, new QuoteRequestEvent(0L, id, SYMBOL, Side.BUY, 5L, true, null, "ML1"));
        inbound(DEALER, new ExecutionReportEvent(0L, new ClOrdId("D1-Q1"), null, SYMBOL, Side.SELL, ExecType.TRADE,
                0L, 5L, 5L, 1_010L, null, true));
        final QuoteId quote = dealer.sendQuote(new DealerQuote(id, SYMBOL, Side.BUY, 1_010L, 5L));
        assertThat(quote.value()).isEqualTo("D1-Q1");
        reconnect(DEALER, SECOND);

        final Report report = tape.report(SECOND + RfqTape.RECOVERY_NANOS, false);
        assertThat(report.rfqLists().tradedWithDealers(1)).isEqualTo(1L);
        assertThat(report.rfqRun().get(0).quotesLost()).as("not live at the reconnect").isZero();
    }

    @Test
    void aQuoteTheMarketEndedBeforeTheRecorderToldOfItIsNeverLive() {
        invite("M1");
        dealerStatus("D1-Q1", QuoteStatusEvent.Status.EXPIRED, 0L);
        sendQuote("M1");
        invite("M2");
        dealerStatus("D1-Q2", QuoteStatusEvent.Status.ACCEPTED, 0L);
        sendQuote("M2");
        reconnect(DEALER, SECOND);

        final RfqLine line = line(SECOND + RfqTape.RECOVERY_NANOS);
        assertThat(line.quotesLost()).as("the acknowledged one only").isEqualTo(1L);
    }

    @Test
    void anEarlyEndAfterAnEarlyAcknowledgementStandsAndAnEarlyAcknowledgementAfterAnEndDoesNot() {
        invite("M1");
        dealerStatus("D1-Q1", QuoteStatusEvent.Status.ACCEPTED, 0L);
        dealerStatus("D1-Q1", QuoteStatusEvent.Status.EXPIRED, 0L);
        sendQuote("M1");
        invite("M2");
        dealerStatus("D1-Q2", QuoteStatusEvent.Status.CANCELED_ALL, 0L);
        dealerStatus("D1-Q2", QuoteStatusEvent.Status.ACCEPTED, 0L);
        sendQuote("M2");
        invite("M3");
        dealerStatus("D1-Q3", QuoteStatusEvent.Status.ACCEPTED, 0L);
        sendQuote("M3");
        reconnect(DEALER, SECOND);

        final RfqLine line = line(SECOND + RfqTape.RECOVERY_NANOS);
        assertThat(line.quotesLost()).as("only M3's quote was live").isEqualTo(1L);
    }

    @Test
    void aDealersReportNamingNoQuoteOrNeitherAcknowledgingNorEndingLeavesItsQuoteLive() {
        invite("M1");
        final QuoteId quote = sendQuote("M1");
        inbound(DEALER, new QuoteStatusEvent(SECOND / 10, new QuoteReqId("M1"), null, SYMBOL,
                QuoteStatusEvent.Status.EXPIRED, 7, null));
        dealerStatus(quote.value(), QuoteStatusEvent.Status.PASS, SECOND / 5);
        reconnect(DEALER, SECOND);

        final RfqLine line = line(SECOND + RfqTape.RECOVERY_NANOS);
        assertThat(line.quotesLost()).as("still live at the reconnect, and not answered").isEqualTo(1L);
        assertThat(line.timers().quotesExpired()).isZero();
    }

    // ---- reconnects (T-0131) --------------------------------------------------

    @Test
    void aDropDuringTheWaitNotesAgainTheRequestsTheLastLeftUndecided() {
        final QuoteReqId first = request(Side.BUY);
        client.requestQuote(new RfqRequest(SECOND_SYMBOL, Side.BUY, 5L));
        reconnect(CLIENT, SECOND);
        answer(CLIENT, first, null, QuoteStatusEvent.Status.ACCEPTED, 2 * SECOND, RfqEvent.NO_PRICE, true);
        reconnect(CLIENT, 5 * SECOND);

        final Report report = tape.report(5 * SECOND + RfqTape.RECOVERY_NANOS, false);
        assertThat(line(report, SECOND_SYMBOL).requestsLost()).as("carried to the second wait").isEqualTo(1L);
        assertThat(line(report, SYMBOL).requestsRecovered()).isEqualTo(1L);
        assertThat(line(report, SYMBOL).requestsLost()).as("noted again at the second, and not answered")
                .isEqualTo(1L);
    }

    @Test
    void aDropDuringTheWaitNotesAgainTheQuotesTheLastLeftUndecided() {
        invite("M1");
        final QuoteId recovered = sendQuote("M1");
        invite("M2");
        sendQuote("M2");
        reconnect(DEALER, SECOND);
        answer(DEALER, new QuoteReqId("M1"), recovered.value(), QuoteStatusEvent.Status.ACCEPTED, 2 * SECOND,
                1_010L, true);
        reconnect(DEALER, 5 * SECOND);

        assertThat(line(5 * SECOND + RfqTape.RECOVERY_NANOS - 1).quotesLost()).isZero();
        final RfqLine line = line(5 * SECOND + RfqTape.RECOVERY_NANOS);
        assertThat(line.quotesRecovered()).isEqualTo(1L);
        assertThat(line.quotesLost()).as("M2's, carried, and M1's, noted again").isEqualTo(2L);
    }

    @Test
    void answersAfterARecoveryThatEndNothingAndAnIndicativeQuoteIsNotOneToTake() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_010L, SECOND / 10);
        reconnect(CLIENT, SECOND);
        answer(CLIENT, id, null, QuoteStatusEvent.Status.ACCEPTED, 2 * SECOND, RfqEvent.NO_PRICE, true);
        // A priced quote not shown, but indicative: not one the client may take.
        answer(CLIENT, id, "Q7", QuoteStatusEvent.Status.ACCEPTED, 3 * SECOND, 1_012L, false);
        // A priced quote not shown, no longer open; and the quote shown, expired: neither ends the request.
        answer(CLIENT, id, "Q8", QuoteStatusEvent.Status.REMOVED_FROM_MARKET, 3 * SECOND, 1_013L, true);
        answer(CLIENT, id, "Q1", QuoteStatusEvent.Status.EXPIRED, 3 * SECOND, 1_010L, true);
        clock = 4 * SECOND;
        accept("Q7");

        final RfqLine line = line(10 * SECOND);
        assertThat(line.requestsRecovered()).isEqualTo(1L);
        assertThat(line.open()).isEqualTo(1L);
        assertThat(line.expired()).isZero();
        assertThat(line.accepted()).as("Q7 was never the client's to take").isZero();
        assertThat(line.quotesShown()).isEqualTo(1L);
    }

    // ---- by dealer, over each interval (T-0123) -------------------------------------

    @Test
    void aDealerThatOnlyWonWasCoveredOrTradedAwayInAnIntervalHasItsRow() {
        rfq.describe(DEALER, "keen", "11");
        invite("I1");
        final QuoteId won = sendQuote("I1");
        invite("I2");
        final QuoteId covered = sendQuote("I2");
        invite("I3");
        final QuoteId tradedAway = sendQuote("I3");
        assertThat(tape.report(10 * SECOND, true).rfqDealers().interval()).extracting(RfqDealers.Dealer::quotes)
                .containsExactly(3L);

        inbound(DEALER, new ExecutionReportEvent(11 * SECOND, new ClOrdId(won.value()), null, SYMBOL, Side.SELL,
                ExecType.TRADE, 0L, 5L, 5L, 1_010L, null, true));
        final List<RfqDealers.Dealer> winning = tape.report(20 * SECOND, true).rfqDealers().interval();
        inbound(DEALER, outcome(covered, QuoteResponseEvent.ResponseType.COVER, 21 * SECOND));
        final List<RfqDealers.Dealer> covering = tape.report(30 * SECOND, true).rfqDealers().interval();
        inbound(DEALER, outcome(tradedAway, QuoteResponseEvent.ResponseType.DONE_AWAY, 31 * SECOND));
        final RfqDealers last = tape.report(40 * SECOND, true).rfqDealers();

        assertThat(winning).extracting(RfqDealers.Dealer::dealer, RfqDealers.Dealer::quotes, RfqDealers.Dealer::won)
                .containsExactly(tuple("D1", 0L, 1L));
        assertThat(covering).extracting(RfqDealers.Dealer::quotes, RfqDealers.Dealer::covered)
                .containsExactly(tuple(0L, 1L));
        assertThat(last.interval()).extracting(RfqDealers.Dealer::quotes, RfqDealers.Dealer::tradedAway)
                .containsExactly(tuple(0L, 1L));
        assertThat(last.quotedInterval()).as("the last interval with a quote").extracting(RfqDealers.Dealer::quotes)
                .containsExactly(3L);
        assertThat(tape.report(50 * SECOND, true).rfqDealers().interval()).as("nothing in the interval").isEmpty();
    }

    // ---- helpers ----------------------------------------------------------------

    private QuoteReqId request(final Side side) {
        return client.requestQuote(new RfqRequest(SYMBOL, side, 5L));
    }

    private QuoteReqId twoWayRequest() {
        return client.requestQuote(RfqRequest.twoWay(SYMBOL, 5L, List.of()));
    }

    /** A client's list, a line in each security, each buying 5. */
    private QuoteReqId list(final String... securities) {
        final List<RfqRequest> lines = new ArrayList<>();
        for (final String security : securities) {
            lines.add(new RfqRequest(security, Side.BUY, 5L));
        }
        return client.requestQuoteList(lines);
    }

    private ClOrdId accept(final String quote) {
        return client.acceptQuote(new QuoteAcceptance(new QuoteId(quote), SYMBOL, Side.BUY, 5L));
    }

    private ClOrdId counter(final String quote, final Side side, final long price) {
        return client.counterQuote(new QuoteCounter(new QuoteId(quote), SYMBOL, side, 5L, price));
    }

    private void quote(final QuoteReqId request, final String quote, final long offer, final long at) {
        inbound(CLIENT, new QuoteEvent(at, request, new QuoteId(quote), SYMBOL, RfqEvent.NO_PRICE, 0L, offer, 5L,
                true, null));
    }

    private void bid(final QuoteReqId request, final String quote, final long bid) {
        inbound(CLIENT, new QuoteEvent(SECOND / 10, request, new QuoteId(quote), SYMBOL, bid, 5L, RfqEvent.NO_PRICE,
                0L, true, null));
    }

    private void twoWayQuote(final QuoteReqId request, final String quote, final long bid, final long offer,
                             final long at) {
        inbound(CLIENT, new QuoteEvent(at, request, new QuoteId(quote), SYMBOL, bid, 5L, offer, 5L, true, null));
    }

    private void listQuote(final QuoteReqId list, final String quote, final String security, final long offer,
                           final long at) {
        inbound(CLIENT, new QuoteEvent(at, list, new QuoteId(quote), security, RfqEvent.NO_PRICE, 0L, offer, 5L,
                true, null));
    }

    private void fill(final ClOrdId acceptance, final long price, final long at) {
        inbound(CLIENT, new ExecutionReportEvent(at, acceptance, null, SYMBOL, Side.BUY, ExecType.TRADE, 0L, 5L, 5L,
                price, null, true));
    }

    private void requestStatus(final QuoteReqId request, final QuoteStatusEvent.Status status, final long at) {
        inbound(CLIENT, new QuoteStatusEvent(at, request, null, SYMBOL, status, status.code(), null));
    }

    private void quoteStatus(final QuoteReqId request, final String quote, final QuoteStatusEvent.Status status,
                             final long at) {
        inbound(CLIENT, new QuoteStatusEvent(at, request, new QuoteId(quote), SYMBOL, status, status.code(), null));
    }

    /** A report unasked under a list's id, naming a quote and an instrument or not. */
    private void listStatus(final QuoteReqId list, final @Nullable String quote, final @Nullable String instrument,
                            final QuoteStatusEvent.Status status, final long at) {
        inbound(CLIENT, new QuoteStatusEvent(at, list, quote == null ? null : new QuoteId(quote), instrument, status,
                status.code(), null));
    }

    private void reconnect(final AgentId agent, final long at) {
        inbound(agent, new SessionStateEvent(at, MarketConnectorState.READY.name(), true));
    }

    /** A status report answering a status request, with the price on the side a client buying sees. */
    private void answer(final AgentId agent, final QuoteReqId request, final @Nullable String quote,
                        final QuoteStatusEvent.Status status, final long at, final long offer,
                        final boolean tradeable) {
        inbound(agent, new QuoteStatusEvent(at, request, quote == null ? null : new QuoteId(quote), SYMBOL, status,
                status.code(), null, new QuoteStatusReqId("S-" + agent.value()), RfqEvent.NO_PRICE, 0L, offer,
                offer == RfqEvent.NO_PRICE ? 0L : 5L, tradeable, null));
    }

    private void invite(final String invitation) {
        inbound(DEALER, new QuoteRequestEvent(0L, new QuoteReqId(invitation), SYMBOL, Side.BUY, 5L, true, null));
    }

    private QuoteId sendQuote(final String invitation) {
        return dealer.sendQuote(new DealerQuote(new QuoteReqId(invitation), SYMBOL, Side.BUY, 1_010L, 5L));
    }

    private void dealerStatus(final String quote, final QuoteStatusEvent.Status status, final long at) {
        inbound(DEALER, new QuoteStatusEvent(at, null, new QuoteId(quote), SYMBOL, status, status.code(), null));
    }

    private static QuoteResponseEvent outcome(final QuoteId quote, final QuoteResponseEvent.ResponseType type,
                                              final long at) {
        return new QuoteResponseEvent(at, quote, SYMBOL, type, type.code(), RfqEvent.NO_PRICE, null);
    }

    private void inbound(final AgentId target, final Event event) {
        tape.enqueue(target, event);
    }

    private RfqLine line(final long at) {
        return tape.report(at, false).rfqRun().get(0);
    }

    private static RfqLine line(final Report report, final String security) {
        return report.rfqRun().stream().filter(l -> l.symbol().equals(security)).findFirst().orElseThrow();
    }
}

package com.soliscode.simulator.report;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteCounter;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteRequestRejectEvent;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.within;

/**
 * The RFQ part of the report (#116, F-010 AC-17): its counts, quotes per
 * request and spreads to value against hand computations over recorded
 * sequences, with the two feeds in either order; the requests and
 * dealers' quotes recovered and lost at reconnects (T-0131, AC-18); and
 * lists, each line a request of its own (T-0119, AC-19).
 */
final class RfqTapeTest {

    private static final long SECOND = 1_000_000_000L;
    private static final String SYMBOL = "BOND";
    /** The other securities a list's lines are in. */
    private static final String SECOND_SYMBOL = "BOND2";
    private static final String THIRD_SYMBOL = "BOND3";
    /** The value, in ticks: 1,000, so a tick off it is 10 bp. */
    private static final double VALUE = 1_000.0;
    private static final AgentId CLIENT = new AgentId("C1");
    private static final AgentId DEALER = new AgentId("D1");
    private static final AgentId OTHER_DEALER = new AgentId("D2");

    private final List<Object> delivered = new ArrayList<>();
    private final MarketTape tape = new MarketTape((target, event) -> delivered.add(event),
            List.of(SYMBOL, SECOND_SYMBOL, THIRD_SYMBOL), List.of(1.0, 1.0, 1.0), 0L, 10 * SECOND,
            ReportSettings.DEFAULT_SESSION_NANOS);
    private final RfqTape rfq = tape.rfq();
    private long clock;
    private final StubConnector clientStub = new StubConnector(CLIENT);
    private final StubConnector dealerStub = new StubConnector(DEALER);
    private final MarketConnector client = rfq.record(clientStub, RfqTape.Role.CLIENT, () -> clock);
    private final MarketConnector dealer = rfq.record(dealerStub, RfqTape.Role.DEALER, () -> clock);
    private final MarketConnector otherDealer = rfq.record(new StubConnector(OTHER_DEALER), RfqTape.Role.DEALER,
            () -> clock);

    RfqTapeTest() {
        rfq.valueFrom(instrument -> VALUE);
    }

    @Test
    void aRequestTradedOnTheBetterOfTwoQuotes() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_010L, SECOND / 10);
        quote(id, "Q2", 1_020L, SECOND / 10);
        final ClOrdId acceptance = accept("Q1");
        fill(acceptance, 1_010L, SECOND);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.sent()).isEqualTo(1L);
        assertThat(line.traded()).isEqualTo(1L);
        assertThat(line.quoted()).isEqualTo(1L);
        assertThat(line.quotesShown()).isEqualTo(2L);
        assertThat(line.drew()).containsExactly(0L, 0L, 1L, 0L, 0L, 0L);
        assertThat(line.quotesPerRequest()).isEqualTo(2.0);
        assertThat(line.hitRatio()).isEqualTo(1.0);
        assertThat(line.accepted()).isEqualTo(1L);
        assertThat(line.rfqVolume()).isEqualTo(5L);
        // A client buying: the offer above value is the dealer's gain, 1 and 2 ticks of 1,000.
        assertThat(line.quotedToValueBps()).isCloseTo(150.0, within(1e-9));
        assertThat(line.tradedToValueBps()).isCloseTo(100.0, within(1e-9));
        assertThat(line.open()).isZero();
        assertThat(delivered).as("every event passed on").hasSize(3);
    }

    @Test
    void aClientSellingCountsTheBidBelowValueAsTheDealersGain() {
        final QuoteReqId id = request(Side.SELL);
        inbound(CLIENT, new QuoteEvent(SECOND / 10, id, new QuoteId("Q1"), SYMBOL, 995L, 5L, RfqEvent.NO_PRICE,
                0L, true, null));
        fill(accept("Q1"), 995L, SECOND);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.quotedToValueBps()).isCloseTo(50.0, within(1e-9));
        assertThat(line.tradedToValueBps()).isCloseTo(50.0, within(1e-9));
    }

    @Test
    void quotesThatCameBeforeTheRequestWasRecordedCountTheSame() {
        // The market's quotes reach the tape on the poll thread before the client's call has returned.
        clientStub.nextRequest = "R1";
        quote(new QuoteReqId("R1"), "Q1", 1_010L, 0L);
        quote(new QuoteReqId("R1"), "Q2", 1_030L, 0L);
        assertThat(line(0L).sent()).as("not yet told of the request").isZero();
        final QuoteReqId id = request(Side.BUY);
        assertThat(id.value()).isEqualTo("R1");
        fill(accept("Q2"), 1_030L, SECOND);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.sent()).isEqualTo(1L);
        assertThat(line.quotesShown()).isEqualTo(2L);
        assertThat(line.quotedToValueBps()).isCloseTo(200.0, within(1e-9));
        assertThat(line.traded()).isEqualTo(1L);
    }

    @Test
    void aFillBeforeItsAcceptanceWasRecordedIsHeldForIt() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_010L, SECOND / 10);
        clientStub.nextAcceptance = "A1";
        fill(new ClOrdId("A1"), 1_010L, SECOND / 2);
        assertThat(line(SECOND).traded()).isZero();
        accept("Q1");

        final RfqLine line = line(10 * SECOND);
        assertThat(line.traded()).isEqualTo(1L);
        assertThat(line.tradedToValueBps()).isCloseTo(100.0, within(1e-9));
        assertThat(tape.report(10 * SECOND, false).unmatchedFills()).isZero();
    }

    @Test
    void aPassTheClientSentAfterTheMarketEndedTheRequestCountsAsPassed() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_050L, SECOND / 10);
        requestStatus(id, QuoteStatusEvent.Status.EXPIRED, SECOND);
        clock = SECOND + SECOND / 2;
        client.passQuote(new QuoteId("Q1"), SYMBOL);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.passed()).isEqualTo(1L);
        assertThat(line.expired()).isZero();
        assertThat(line.quoted()).isEqualTo(1L);
        assertThat(line.hitRatio()).isZero();
    }

    @Test
    void aRequestTheMarketEndsIsExpiredOnceSettled() {
        final QuoteReqId id = request(Side.BUY);
        requestStatus(id, QuoteStatusEvent.Status.EXPIRED, SECOND);

        assertThat(line(SECOND + RfqTape.SETTLE_NANOS - 1).open()).as("not settled yet").isEqualTo(1L);
        final RfqLine line = line(SECOND + RfqTape.SETTLE_NANOS);
        assertThat(line.expired()).isEqualTo(1L);
        assertThat(line.open()).isZero();
        assertThat(line.quoted()).isZero();
        assertThat(line.drew()).containsExactly(1L, 0L, 0L, 0L, 0L, 0L);
        assertThat(line.hitRatio()).isNaN();
    }

    @Test
    void aRevisedQuoteCountsOnceAndAWithdrawnOneNotAtAll() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_020L, SECOND / 10);
        quote(id, "Q2", 1_030L, SECOND / 10);
        // Q1 revised: the market says it was removed and shows the new one. Q2 withdrawn.
        quoteStatus(id, "Q1", QuoteStatusEvent.Status.REMOVED_FROM_MARKET, SECOND / 5);
        quote(id, "Q3", 1_015L, SECOND / 5);
        quoteStatus(id, "Q2", QuoteStatusEvent.Status.REMOVED_FROM_MARKET, SECOND / 4);
        // A quote-level 7 is about the quote, not the request: the request goes on, and the quote still counts.
        quoteStatus(id, "Q3", QuoteStatusEvent.Status.EXPIRED, SECOND / 2);
        assertThat(line(5 * SECOND).open()).isEqualTo(1L);
        clock = 5 * SECOND;
        client.passQuote(new QuoteId("Q3"), SYMBOL);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.quotesShown()).isEqualTo(3L);
        assertThat(line.drew()).containsExactly(0L, 1L, 0L, 0L, 0L, 0L);
        assertThat(line.passed()).isEqualTo(1L);
    }

    @Test
    void aRefusedRequestIsNotCountedAmongThoseThatDrewQuotes() {
        final QuoteReqId id = request(Side.BUY);
        inbound(CLIENT, new QuoteRequestRejectEvent(SECOND / 10, id, SYMBOL, 2, "closed"));

        final RfqLine line = line(10 * SECOND);
        assertThat(line.refused()).isEqualTo(1L);
        assertThat(line.settledAnswered()).isZero();
        assertThat(line.quotesPerRequest()).isNaN();
        assertThat(line.drew()).containsOnly(0L);
    }

    @Test
    void aBusinessRejectEndsTheRequestOrRefusesTheAcceptance() {
        final QuoteReqId first = request(Side.BUY);
        inbound(CLIENT, new BusinessRejectEvent(SECOND / 10, "R", first.value(), 3, "no"));
        clock = 5 * SECOND;
        final QuoteReqId second = request(Side.BUY);
        quote(second, "Q1", 1_010L, 5 * SECOND);
        final ClOrdId acceptance = accept("Q1");
        inbound(CLIENT, new BusinessRejectEvent(6 * SECOND, "AJ", acceptance.value(), 3, "no"));

        final RfqLine line = line(20 * SECOND);
        assertThat(line.refused()).isEqualTo(2L);
        assertThat(line.acceptancesRefused()).isEqualTo(1L);
    }

    @Test
    void anAcceptanceTheMarketRefusesLeavesTheRequestOpen() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_010L, SECOND / 10);
        final ClOrdId acceptance = accept("Q1");
        inbound(CLIENT, report(acceptance, ExecType.REJECTED, 0L, 0L, SECOND));

        final RfqLine line = line(10 * SECOND);
        assertThat(line.acceptancesRefused()).isEqualTo(1L);
        assertThat(line.open()).isEqualTo(1L);
        assertThat(line.traded()).isZero();
    }

    @Test
    void aRequestStillOpenWhenTheClientAsksAgainIsForgotten() {
        request(Side.BUY);
        clock = SECOND;
        request(Side.SELL);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.sent()).isEqualTo(2L);
        assertThat(line.forgotten()).isEqualTo(1L);
        assertThat(line.open()).isEqualTo(1L);
    }

    // ---- two-way (T-0124, F-010 AC-21) --------------------------------------

    @Test
    void twoWayRequestsAreCountedApartAndTheSpreadsToValueStayTheOneWayRequests() {
        // A one-way request bought at 1,010: 100 bp quoted and traded.
        final QuoteReqId oneWay = request(Side.BUY);
        quote(oneWay, "Q0", 1_010L, SECOND / 10);
        fill(accept("Q0"), 1_010L, SECOND / 5);
        // Refused.
        final QuoteReqId refused = twoWayRequest(SECOND);
        inbound(CLIENT, new QuoteRequestRejectEvent(SECOND + 1, refused, SYMBOL, 2, "closed"));
        // Quoted, a one-sided answer not counted, and passed.
        final QuoteReqId passed = twoWayRequest(2 * SECOND);
        twoWayQuote(passed, "Q1", 990L, 1_010L, 2 * SECOND + 1);
        inbound(CLIENT, new QuoteEvent(2 * SECOND + 2, passed, new QuoteId("Q1B"), SYMBOL, RfqEvent.NO_PRICE, 0L,
                1_005L, 5L, true, null));
        client.passQuote(new QuoteId("Q1"), SYMBOL);
        // Sold at the bid, 990: 100 bp to the dealer, the side the fill reports.
        final QuoteReqId sold = twoWayRequest(3 * SECOND);
        twoWayQuote(sold, "Q2", 990L, 1_010L, 3 * SECOND + 1);
        twoWayFill(client.acceptQuote(new QuoteAcceptance(new QuoteId("Q2"), SYMBOL, Side.SELL, 5L)), Side.SELL,
                990L, 3 * SECOND + 2);
        // Bought at the offer, 1,012: 120 bp.
        final QuoteReqId bought = twoWayRequest(4 * SECOND);
        twoWayQuote(bought, "Q3", 988L, 1_012L, 4 * SECOND + 1);
        twoWayFill(client.acceptQuote(new QuoteAcceptance(new QuoteId("Q3"), SYMBOL, Side.BUY, 5L)), Side.BUY,
                1_012L, 4 * SECOND + 2);

        final RfqLine line = line(20 * SECOND);
        assertThat(line.sent()).isEqualTo(5L);
        assertThat(line.refused()).isEqualTo(1L);
        assertThat(line.traded()).isEqualTo(3L);
        assertThat(line.quoted()).isEqualTo(4L);
        assertThat(line.quotesShown()).as("the one-sided answer not among them").isEqualTo(4L);
        final RfqLine.TwoWay two = line.twoWay();
        assertThat(two.sent()).isEqualTo(4L);
        assertThat(two.refused()).isEqualTo(1L);
        assertThat(two.quoted()).isEqualTo(3L);
        assertThat(two.traded()).isEqualTo(2L);
        assertThat(two.hitRatio()).isCloseTo(2.0 / 3.0, within(1e-12));
        assertThat(two.quotesShown()).isEqualTo(3L);
        // Widths of 200, 200 and 240 bp.
        assertThat(two.widthBps()).isCloseTo(640.0 / 3.0, within(1e-9));
        assertThat(two.tradedToValueBps()).isCloseTo(110.0, within(1e-9));
        assertThat(line.quotedToValueBps()).as("the one-way quote alone").isCloseTo(100.0, within(1e-9));
        assertThat(line.tradedToValueBps()).as("the one-way fill alone").isCloseTo(100.0, within(1e-9));
    }

    @Test
    void anAnswerAfterAReconnectShowsATwoWayRequestsQuoteAgainOnlyWithBothPrices() {
        final QuoteReqId id = twoWayRequest(0L);
        reconnect(CLIENT, SECOND);
        // One-sided: not a quote of a two-way request, so its acceptance is not one either.
        answer(CLIENT, id, "Q8", QuoteStatusEvent.Status.ACCEPTED, 2 * SECOND, 1_020L);
        clock = 3 * SECOND;
        client.acceptQuote(new QuoteAcceptance(new QuoteId("Q8"), SYMBOL, Side.BUY, 5L));
        // Both prices: taken as the market showing it again.
        inbound(CLIENT, new QuoteStatusEvent(4 * SECOND, id, new QuoteId("Q9"), SYMBOL,
                QuoteStatusEvent.Status.ACCEPTED, QuoteStatusEvent.Status.ACCEPTED.code(), null,
                new QuoteStatusReqId("S-" + CLIENT.value()), 1_000L, 5L, 1_020L, 5L, true, null));
        clock = 5 * SECOND;
        twoWayFill(client.acceptQuote(new QuoteAcceptance(new QuoteId("Q9"), SYMBOL, Side.BUY, 5L)), Side.BUY,
                1_020L, 5 * SECOND);

        final RfqLine line = line(60 * SECOND);
        assertThat(line.requestsRecovered()).isEqualTo(1L);
        assertThat(line.quotesShown()).isZero();
        assertThat(line.accepted()).as("the one-sided quote's acceptance not counted").isEqualTo(1L);
        assertThat(line.twoWay().traded()).isEqualTo(1L);
    }

    @Test
    void aDealersFirstTwoWayQuoteIsCountedOnceAndNothingTwoWayLeavesTheMeansEmpty() {
        final QuoteReqId invitation = new QuoteReqId("M9");
        inbound(DEALER, new QuoteRequestEvent(SECOND / 10, invitation, SYMBOL, null, 5L, true, null));
        dealer.sendQuote(DealerQuote.twoWay(invitation, SYMBOL, 990L, 1_010L, 5L));
        dealer.sendQuote(DealerQuote.twoWay(invitation, SYMBOL, 991L, 1_011L, 5L));
        dealer.sendQuote(new DealerQuote(new QuoteReqId("M10"), SYMBOL, Side.BUY, 1_010L, 5L));

        final RfqLine line = line(10 * SECOND);
        assertThat(line.dealerQuoted()).isEqualTo(2L);
        assertThat(line.revisions()).isEqualTo(1L);
        assertThat(line.twoWay().dealerQuoted()).isEqualTo(1L);
        assertThat(line.twoWay().sent()).isZero();
        assertThat(line.twoWay().hitRatio()).isNaN();
        assertThat(line.twoWay().widthBps()).isNaN();
        assertThat(line.twoWay().tradedToValueBps()).isNaN();
    }

    // ---- F-010 AC-23: counters (T-0121) ------------------------------------

    @Test
    void aCounterAcceptedOnABuyEndsTheRequestTradedAndAddsItsImprovement() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_020L, SECOND / 10);
        final ClOrdId counter = client.counterQuote(new QuoteCounter(new QuoteId("Q1"), SYMBOL, Side.BUY, 5L,
                1_012L));
        fill(counter, 1_012L, SECOND);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.traded()).as("the fill under the counter's id is the request's trade").isEqualTo(1L);
        assertThat(line.rfqVolume()).isEqualTo(5L);
        assertThat(line.counters().sent()).isEqualTo(1L);
        // 8 ticks below the quote of 1,020, a value of 1,000: 80 bp in the client's favour.
        assertThat(line.counters().improvementBps()).isCloseTo(80.0, within(1e-9));
        assertThat(line.counters().requoteImprovementBps()).isNaN();
        assertThat(line.counteredShare()).isEqualTo(1.0);
    }

    @Test
    void aCounterRefusedByBusinessRejectOrExecutionReportEndsNothingAndTheClientsPassCounts() {
        // A venue without counters refuses them by business reject: the client chooses again, and passes.
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_020L, SECOND / 10);
        final ClOrdId counter = client.counterQuote(new QuoteCounter(new QuoteId("Q1"), SYMBOL, Side.BUY, 5L,
                1_012L));
        inbound(CLIENT, new BusinessRejectEvent(SECOND / 5, "AJ", counter.value(), 0,
                "Negotiation is not enabled for this venue"));
        client.passQuote(new QuoteId("Q1"), SYMBOL);

        // One refused as an acceptance would be, by execution report: the same.
        final QuoteReqId second = request(Side.BUY);
        quote(second, "Q2", 1_020L, SECOND);
        final ClOrdId counter2 = client.counterQuote(new QuoteCounter(new QuoteId("Q2"), SYMBOL, Side.BUY, 5L,
                1_012L));
        inbound(CLIENT, new ExecutionReportEvent(SECOND, counter2, null, SYMBOL, Side.BUY, ExecType.REJECTED, 0L,
                0L, 0L, 0L, "refused", true));
        client.passQuote(new QuoteId("Q2"), SYMBOL);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.passed()).as("the client's passes, not refusals").isEqualTo(2L);
        assertThat(line.refused()).isZero();
        assertThat(line.acceptancesRefused()).isZero();
        assertThat(line.counters().sent()).isEqualTo(2L);
        assertThat(line.counters().unanswered()).isEqualTo(2L);
    }

    @Test
    void aCounterAcceptedOnASellImprovesUpward() {
        final QuoteReqId id = request(Side.SELL);
        inbound(CLIENT, new QuoteEvent(SECOND / 10, id, new QuoteId("Q1"), SYMBOL, 990L, 5L, RfqEvent.NO_PRICE,
                0L, true, null));
        final ClOrdId counter = client.counterQuote(new QuoteCounter(new QuoteId("Q1"), SYMBOL, Side.SELL, 5L,
                996L));
        inbound(CLIENT, new ExecutionReportEvent(SECOND, counter, null, SYMBOL, Side.SELL, ExecType.TRADE, 0L, 5L,
                5L, 996L, null, true));

        final RfqLine line = line(10 * SECOND);
        assertThat(line.traded()).isEqualTo(1L);
        assertThat(line.counters().improvementBps()).isCloseTo(60.0, within(1e-9));
    }

    @Test
    void aFillOnAReQuoteNamingTheCounterAddsToTheReQuotesImprovement() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_020L, SECOND / 10);
        final ClOrdId counter = client.counterQuote(new QuoteCounter(new QuoteId("Q1"), SYMBOL, Side.BUY, 5L,
                1_010L));
        quoteStatus(id, "Q1", QuoteStatusEvent.Status.REMOVED_FROM_MARKET, SECOND / 2);
        inbound(CLIENT, new QuoteEvent(SECOND / 2, id, new QuoteId("Q2"), SYMBOL, RfqEvent.NO_PRICE, 0L, 1_015L, 5L,
                true, null, null, counter.value()));
        fill(accept("Q2"), 1_015L, SECOND);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.traded()).isEqualTo(1L);
        assertThat(line.counters().requoteImprovementBps()).isCloseTo(50.0, within(1e-9));
        assertThat(line.counters().improvementBps()).as("not filled at the counter").isNaN();
    }

    @Test
    void theDealersAnswersAreCountedByTheInstrumentTheyName() {
        final QuoteReqId invitation = new QuoteReqId("M7");
        inbound(DEALER, new QuoteRequestEvent(SECOND / 10, invitation, SYMBOL, Side.BUY, 5L, true, null));
        dealer.sendQuote(new DealerQuote(invitation, SYMBOL, Side.BUY, 1_020L, 5L));
        dealer.acceptCounter(new QuoteId("D1-Q1"), SYMBOL, 1_012L);
        dealer.declineCounter(new QuoteId("D1-Q1"), SECOND_SYMBOL);
        dealer.sendQuote(new DealerQuote(invitation, SYMBOL, Side.BUY, 1_015L, 5L).answering("V1"));
        // A client's call to answer a counter is no dealer's answer.
        client.declineCounter(new QuoteId("X"), SYMBOL);

        final Report report = tape.report(10 * SECOND, false);
        final RfqLine first = line(report, SYMBOL);
        assertThat(first.counters().accepted()).isEqualTo(1L);
        assertThat(first.counters().requoted()).isEqualTo(1L);
        assertThat(first.counters().declined()).isZero();
        assertThat(first.revisions()).as("a re-quote is a revision too").isEqualTo(1L);
        assertThat(line(report, SECOND_SYMBOL).counters().declined()).isEqualTo(1L);
        assertThat(first.counters().unanswered()).as("never below 0").isZero();
    }

    @Test
    void aListsLinesCounterIsCountedForItsSecurityAndTheShareTakesInLines() {
        request(Side.BUY);
        request(Side.BUY);
        final QuoteReqId list = list(SYMBOL, SECOND_SYMBOL);
        listQuote(list, "QL2", SECOND_SYMBOL, 1_020L, SECOND / 10);
        client.counterQuote(new QuoteCounter(new QuoteId("QL2"), SECOND_SYMBOL, Side.BUY, 5L, 1_012L));
        listQuote(list, "QL1", SYMBOL, 1_020L, SECOND / 10);
        client.counterQuote(new QuoteCounter(new QuoteId("QL1"), SYMBOL, Side.BUY, 5L, 1_012L));

        final Report report = tape.report(10 * SECOND, false);
        final RfqLine first = line(report, SYMBOL);
        assertThat(first.counters().sent()).isEqualTo(1L);
        // One counter over two single requests and one line.
        assertThat(first.counteredShare()).isCloseTo(1.0 / 3.0, within(1e-12));
        assertThat(first.counters().unanswered()).isEqualTo(1L);
        assertThat(line(report, SECOND_SYMBOL).counters().sent()).isEqualTo(1L);
        assertThat(line(report, SECOND_SYMBOL).counteredShare()).isEqualTo(1.0);
        assertThat(line(report, THIRD_SYMBOL).counteredShare()).as("nothing sent").isNaN();
        assertThat(line(report, THIRD_SYMBOL).counters().improvementBps()).isNaN();
    }

    @Test
    void theDealersSideIsCountedFromTheirInvitationsAndCalls() {
        final QuoteReqId invitation = new QuoteReqId("M1");
        inbound(DEALER, new QuoteRequestEvent(SECOND / 10, invitation, SYMBOL, Side.BUY, 5L, true, null));
        inbound(DEALER, new QuoteRequestEvent(SECOND / 10, new QuoteReqId("M2"), SYMBOL, Side.SELL, 5L, true,
                null));
        // An invitation to a client is not a dealer's.
        inbound(CLIENT, new QuoteRequestEvent(SECOND / 10, new QuoteReqId("M3"), SYMBOL, Side.SELL, 5L, true,
                null));
        dealer.sendQuote(new DealerQuote(invitation, SYMBOL, Side.BUY, 1_010L, 5L));
        dealer.sendQuote(new DealerQuote(invitation, SYMBOL, Side.BUY, 1_011L, 5L));
        dealer.withdrawQuote(invitation, new QuoteId("D-Q2"), SYMBOL);
        dealer.declineRequest(new QuoteReqId("M2"), SYMBOL);
        client.declineRequest(new QuoteReqId("M3"), SYMBOL);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.invitations()).isEqualTo(2L);
        assertThat(line.dealerQuoted()).isEqualTo(1L);
        assertThat(line.revisions()).isEqualTo(1L);
        assertThat(line.withdrawals()).isEqualTo(1L);
        assertThat(line.dealerDeclined()).isEqualTo(1L);
    }

    @Test
    void aFillNotMarkedPreviouslyQuotedIsStillTheClientsRfqFill() {
        // FIX 4.4 makes OrdType optional: a market may leave the mark off an RFQ trade's report.
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_010L, SECOND / 10);
        final ClOrdId acceptance = accept("Q1");
        inbound(CLIENT, new ExecutionReportEvent(SECOND, acceptance, null, SYMBOL, Side.BUY, ExecType.TRADE, 0L, 5L,
                5L, 1_010L, null, false));

        final RfqLine line = line(10 * SECOND);
        assertThat(line.traded()).isEqualTo(1L);
        assertThat(line.rfqVolume()).isEqualTo(5L);
    }

    @Test
    void aBusinessRejectBeforeItsRequestWasRecordedIsHeldForIt() {
        clientStub.nextRequest = "R1";
        inbound(CLIENT, new BusinessRejectEvent(0L, "R", "R1", 3, "no"));
        request(Side.BUY);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.refused()).isEqualTo(1L);
        assertThat(line.open()).isZero();
    }

    @Test
    void everyReportBeforeItsAcceptanceWasRecordedIsHeld() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_010L, SECOND / 10);
        clientStub.nextAcceptance = "A1";
        inbound(CLIENT, new ExecutionReportEvent(SECOND / 2, new ClOrdId("A1"), null, SYMBOL, Side.BUY,
                ExecType.PARTIAL_FILL, 3L, 2L, 2L, 1_010L, null, true));
        inbound(CLIENT, new ExecutionReportEvent(SECOND / 2, new ClOrdId("A1"), null, SYMBOL, Side.BUY,
                ExecType.FILL, 0L, 5L, 3L, 1_010L, null, true));
        accept("Q1");

        final RfqLine line = line(10 * SECOND);
        assertThat(line.traded()).isEqualTo(1L);
        assertThat(line.rfqVolume()).isEqualTo(5L);
    }

    @Test
    void theLastSettlementCountsEverythingStillUnmatchedHoweverYoung() {
        fill(new ClOrdId("NOBODY"), 1_000L, 0L);
        quote(new QuoteReqId("GHOST"), "Q1", 1_010L, 0L);
        rfq.settleAll();

        final Report report = tape.report(SECOND, false);
        assertThat(report.unmatchedFills()).isEqualTo(1L);
        assertThat(report.unmatchedRequests()).isEqualTo(1L);
    }

    @Test
    void aFillNoAcceptanceClaimsIsDroppedAndCountedAfterAMinute() {
        fill(new ClOrdId("NOBODY"), 1_000L, 0L);

        assertThat(tape.report(RfqTape.UNMATCHED_NANOS - 1, false).unmatchedFills()).isZero();
        assertThat(tape.report(RfqTape.UNMATCHED_NANOS, false).unmatchedFills()).isEqualTo(1L);
    }

    @Test
    void anEventAboutARequestNoCallConfirmsIsDroppedAndCountedAfterAMinute() {
        quote(new QuoteReqId("GHOST"), "Q1", 1_010L, 0L);

        final Report report = tape.report(RfqTape.UNMATCHED_NANOS, false);
        assertThat(report.unmatchedRequests()).isEqualTo(1L);
        assertThat(report.rfqRun().get(0).quotesShown()).isZero();
    }

    @Test
    void withoutAValueNoSpreadToValueIsMeasured() {
        final MarketTape bare = new MarketTape((target, event) -> { }, List.of(SYMBOL), List.of(1.0), 0L,
                10 * SECOND, ReportSettings.DEFAULT_SESSION_NANOS);
        final MarketConnector c = bare.rfq().record(new StubConnector(CLIENT), RfqTape.Role.CLIENT, () -> 0L);
        final QuoteReqId id = c.requestQuote(new RfqRequest(SYMBOL, Side.BUY, 5L));
        bare.enqueue(CLIENT, new QuoteEvent(1L, id, new QuoteId("Q1"), SYMBOL, RfqEvent.NO_PRICE, 0L, 1_010L, 5L,
                true, null));

        final RfqLine line = bare.report(SECOND, false).rfqRun().get(0);
        assertThat(line.quotesShown()).isEqualTo(1L);
        assertThat(line.quotedToValueBps()).isNaN();
    }

    @Test
    void theIntervalCountsOnlyWhatSettledInIt() {
        final QuoteReqId first = request(Side.BUY);
        inbound(CLIENT, new QuoteRequestRejectEvent(SECOND, first, SYMBOL, 2, null));
        tape.report(10 * SECOND, true);
        clock = 11 * SECOND;
        request(Side.BUY);

        final Report report = tape.report(20 * SECOND, true);
        assertThat(report.rfqRun().get(0).sent()).isEqualTo(2L);
        assertThat(report.rfqInterval().get(0).sent()).isEqualTo(1L);
        assertThat(report.rfqInterval().get(0).refused()).isZero();
        assertThat(report.rfqInterval().get(0).open()).isEqualTo(1L);
    }

    @Test
    void aScenarioWithoutRfqReportsNone() {
        final MarketTape plain = new MarketTape((target, event) -> { }, List.of(SYMBOL), List.of(1.0), 0L,
                10 * SECOND, ReportSettings.DEFAULT_SESSION_NANOS);
        assertThat(plain.report(SECOND, false).rfqRun()).isEmpty();
    }

    // ---- reconnects (T-0131, F-010 AC-18) -------------------------------------

    @Test
    void aRequestOpenAtAReconnectIsRecoveredByAnAnswer0AboutItAndGoesOn() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_010L, SECOND / 10);
        reconnect(CLIENT, SECOND);
        answer(CLIENT, id, null, QuoteStatusEvent.Status.ACCEPTED, 2 * SECOND, RfqEvent.NO_PRICE);
        clock = 3 * SECOND;
        fill(accept("Q1"), 1_010L, 3 * SECOND);

        final RfqLine line = line(60 * SECOND);
        assertThat(line.requestsRecovered()).isEqualTo(1L);
        assertThat(line.requestsLost()).isZero();
        assertThat(line.traded()).isEqualTo(1L);
        assertThat(line.expired()).isZero();
    }

    @Test
    void aRequestIsRecoveredByAnAnswer0AboutAQuoteShownForIt() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_010L, SECOND / 10);
        reconnect(CLIENT, SECOND);
        answer(CLIENT, id, "Q1", QuoteStatusEvent.Status.ACCEPTED, 2 * SECOND, 1_010L);

        final RfqLine line = line(60 * SECOND);
        assertThat(line.requestsRecovered()).isEqualTo(1L);
        assertThat(line.requestsLost()).isZero();
        assertThat(line.quotesShown()).as("a quote in an answer is not shown again").isEqualTo(1L);
        assertThat(line.open()).isEqualTo(1L);
    }

    @Test
    void aRequestWithoutAnAnswer0Within30sIsLostAndExpiredOnceThoughAnAnswerSaid6() {
        final QuoteReqId id = request(Side.BUY);
        reconnect(CLIENT, SECOND);
        // A 6 in an answer does not end it: a later 0 could still take it up.
        answer(CLIENT, id, null, QuoteStatusEvent.Status.REMOVED_FROM_MARKET, 2 * SECOND, RfqEvent.NO_PRICE);

        final RfqLine before = line(SECOND + RfqTape.RECOVERY_NANOS - 1);
        assertThat(before.requestsLost()).isZero();
        assertThat(before.expired()).isZero();
        assertThat(before.open()).isEqualTo(1L);
        assertThat(line(SECOND + RfqTape.RECOVERY_NANOS).requestsLost()).isEqualTo(1L);
        // Ended as expired at the moment of its loss, and settled 2 s later.
        assertThat(line(SECOND + RfqTape.RECOVERY_NANOS + RfqTape.SETTLE_NANOS - 1).expired()).isZero();
        final RfqLine after = line(SECOND + RfqTape.RECOVERY_NANOS + RfqTape.SETTLE_NANOS);
        assertThat(after.expired()).isEqualTo(1L);
        assertThat(after.open()).isZero();
        assertThat(after.requestsLost()).isEqualTo(1L);
        assertThat(after.requestsRecovered()).isZero();
    }

    /**
     * The client's wait (status_wait) ends long before the tape's 30 s, and
     * it asks again in the same security: the request it lost is lost and
     * expired on the tape too, not forgotten (T-0131, RfqReconnectSmokeTest).
     */
    @Test
    void aRequestNotTakenUpIsLostWhenTheClientAsksAgainBeforeThe30sEnd() {
        request(Side.BUY);
        reconnect(CLIENT, SECOND);
        clock = 2 * SECOND;
        request(Side.SELL);

        final RfqLine line = line(2 * SECOND + RfqTape.SETTLE_NANOS);
        assertThat(line.requestsLost()).isEqualTo(1L);
        assertThat(line.expired()).isEqualTo(1L);
        assertThat(line.forgotten()).isZero();
        assertThat(line.open()).as("the second").isEqualTo(1L);
        assertThat(line(SECOND + RfqTape.RECOVERY_NANOS + RfqTape.SETTLE_NANOS).requestsLost())
                .as("once").isEqualTo(1L);
    }

    @Test
    void anAnswer0JustInsideThe30sRecoversAndOneAtItsEndDoesNot() {
        final QuoteReqId first = request(Side.BUY);
        reconnect(CLIENT, SECOND);
        answer(CLIENT, first, null, QuoteStatusEvent.Status.ACCEPTED, SECOND + RfqTape.RECOVERY_NANOS - 1,
                RfqEvent.NO_PRICE);
        assertThat(line(SECOND + RfqTape.RECOVERY_NANOS).requestsRecovered()).isEqualTo(1L);

        clock = 100 * SECOND;
        final QuoteReqId second = request(Side.SELL);
        reconnect(CLIENT, 101 * SECOND);
        answer(CLIENT, second, null, QuoteStatusEvent.Status.ACCEPTED, 101 * SECOND + RfqTape.RECOVERY_NANOS,
                RfqEvent.NO_PRICE);

        final RfqLine line = line(200 * SECOND);
        assertThat(line.requestsRecovered()).isEqualTo(1L);
        assertThat(line.requestsLost()).isEqualTo(1L);
        assertThat(line.forgotten()).as("the first, still open, when the client asked again").isEqualTo(1L);
    }

    @Test
    void aNotedRequestThatEndsOtherwiseBeforeItIsDecidedCountsNeitherWay() {
        final QuoteReqId traded = request(Side.BUY);
        quote(traded, "Q1", 1_010L, SECOND / 10);
        final ClOrdId acceptance = accept("Q1");
        reconnect(CLIENT, SECOND);
        // The acceptance in flight at the drop is filled before any answer.
        fill(acceptance, 1_010L, 2 * SECOND);
        answer(CLIENT, traded, "Q1", QuoteStatusEvent.Status.ACCEPTED, 3 * SECOND, 1_010L);

        final RfqLine line = line(60 * SECOND);
        assertThat(line.traded()).isEqualTo(1L);
        assertThat(line.requestsRecovered()).isZero();
        assertThat(line.requestsLost()).isZero();
    }

    @Test
    void aReportUnaskedThatEndsANotedRequestEndsItOnceAndCountsNeitherWay() {
        final QuoteReqId id = request(Side.BUY);
        reconnect(CLIENT, SECOND);
        requestStatus(id, QuoteStatusEvent.Status.EXPIRED, 2 * SECOND);

        final RfqLine line = line(60 * SECOND);
        assertThat(line.expired()).isEqualTo(1L);
        assertThat(line.requestsRecovered()).isZero();
        assertThat(line.requestsLost()).isZero();
    }

    @Test
    void aRequestEndedAndStillSettlingAtTheReconnectIsNotNoted() {
        final QuoteReqId id = request(Side.BUY);
        requestStatus(id, QuoteStatusEvent.Status.EXPIRED, SECOND / 2);
        reconnect(CLIENT, SECOND);

        final RfqLine line = line(60 * SECOND);
        assertThat(line.expired()).isEqualTo(1L);
        assertThat(line.requestsLost()).isZero();
    }

    @Test
    void aReadyWithoutAReconnectOfOrderEntryNotesNothing() {
        request(Side.BUY);
        inbound(CLIENT, new SessionStateEvent(SECOND, MarketConnectorState.READY.name(), false));

        final RfqLine line = line(60 * SECOND);
        assertThat(line.requestsLost()).isZero();
        assertThat(line.open()).isEqualTo(1L);
        assertThat(delivered).as("passed on").anyMatch(e -> e instanceof SessionStateEvent);
    }

    @Test
    void anAnswerIsNotAlsoTakenAsAReportUnasked() {
        final QuoteReqId noted = request(Side.BUY);
        quote(noted, "Q1", 1_010L, SECOND / 10);
        reconnect(CLIENT, SECOND);
        // Recovered by its quote; then a 6 about the request, in an answer, ends it once, as the agent ends it.
        answer(CLIENT, noted, "Q1", QuoteStatusEvent.Status.ACCEPTED, 2 * SECOND, 1_010L);
        answer(CLIENT, noted, "Q1", QuoteStatusEvent.Status.REMOVED_FROM_MARKET, 2 * SECOND, RfqEvent.NO_PRICE);
        answer(CLIENT, noted, null, QuoteStatusEvent.Status.REMOVED_FROM_MARKET, 3 * SECOND, RfqEvent.NO_PRICE);
        answer(CLIENT, noted, null, QuoteStatusEvent.Status.EXPIRED, 3 * SECOND, RfqEvent.NO_PRICE);
        // A request made since the reconnect is not an item: an answer about it changes nothing.
        clock = 4 * SECOND;
        final QuoteReqId later = request(Side.SELL);
        answer(CLIENT, later, null, QuoteStatusEvent.Status.EXPIRED, 5 * SECOND, RfqEvent.NO_PRICE);

        final RfqLine line = line(60 * SECOND);
        assertThat(line.requestsRecovered()).isEqualTo(1L);
        assertThat(line.expired()).isEqualTo(1L);
        assertThat(line.drew()).as("a 6 in an answer removes no quote").containsExactly(0L, 1L, 0L, 0L, 0L, 0L);
        assertThat(line.open()).isEqualTo(1L);
        assertThat(line.requestsLost()).as("the later one was not noted").isZero();
    }

    @Test
    void aQuoteAnAnswerShowsAgainCanBeTakenWithoutCountingAsShown() {
        final QuoteReqId id = request(Side.BUY);
        reconnect(CLIENT, SECOND);
        answer(CLIENT, id, "Q9", QuoteStatusEvent.Status.ACCEPTED, 2 * SECOND, 1_020L);
        clock = 3 * SECOND;
        fill(accept("Q9"), 1_020L, 3 * SECOND);

        final RfqLine line = line(60 * SECOND);
        assertThat(line.requestsRecovered()).isEqualTo(1L);
        assertThat(line.quotesShown()).isZero();
        assertThat(line.accepted()).isEqualTo(1L);
        assertThat(line.traded()).isEqualTo(1L);
    }

    @Test
    void aRefusedAsksFallbackPassCountsAsPassedAndTheRequestAsLost() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_010L, SECOND / 10);
        reconnect(CLIENT, SECOND);
        clock = SECOND;
        final QuoteStatusReqId ask = client.requestQuoteStatus(SYMBOL);
        inbound(CLIENT, new BusinessRejectEvent(SECOND + 1, "a", ask.value(), 3, "no"));
        clock = 2 * SECOND;
        client.passQuote(new QuoteId("Q1"), SYMBOL);

        final Report report = tape.report(60 * SECOND, false);
        final RfqLine line = report.rfqRun().get(0);
        assertThat(line.passed()).isEqualTo(1L);
        assertThat(line.expired()).isZero();
        assertThat(line.requestsLost()).isEqualTo(1L);
        assertThat(line.refused()).as("the reject was the ask's, not a request's").isZero();
        rfq.settleAll();
        assertThat(tape.report(60 * SECOND, false).unmatchedFills()).isZero();
    }

    @Test
    void aDealersQuoteLiveAtAReconnectIsRecoveredByAnAnswer0NamingIt() {
        final QuoteId q = dealerQuote("M1", 0L);
        reconnect(DEALER, SECOND);
        answer(DEALER, new QuoteReqId("M1"), q.value(), QuoteStatusEvent.Status.ACCEPTED, 2 * SECOND, 1_010L);

        final RfqLine line = line(60 * SECOND);
        assertThat(line.quotesRecovered()).isEqualTo(1L);
        assertThat(line.quotesLost()).isZero();
    }

    @Test
    void aDealersQuoteIsLostAtAnyOtherAnswerNamingIt() {
        final QuoteId q = dealerQuote("M1", 0L);
        reconnect(DEALER, SECOND);
        answer(DEALER, new QuoteReqId("M1"), q.value(), QuoteStatusEvent.Status.REMOVED_FROM_MARKET, 2 * SECOND,
                RfqEvent.NO_PRICE);
        answer(DEALER, new QuoteReqId("M1"), q.value(), QuoteStatusEvent.Status.ACCEPTED, 3 * SECOND, 1_010L);

        final RfqLine line = line(60 * SECOND);
        assertThat(line.quotesLost()).isEqualTo(1L);
        assertThat(line.quotesRecovered()).as("decided by the first").isZero();
    }

    @Test
    void aDealersQuoteIsLostAtItsWithdrawalOrAtTheEndOf30s() {
        final QuoteId withdrawn = dealerQuote("M1", 0L);
        dealerQuote("M2", 0L);
        reconnect(DEALER, SECOND);
        clock = 2 * SECOND;
        dealer.withdrawQuote(new QuoteReqId("M1"), withdrawn, SYMBOL);
        assertThat(line(2 * SECOND).quotesLost()).isEqualTo(1L);
        assertThat(line(SECOND + RfqTape.RECOVERY_NANOS - 1).quotesLost()).isEqualTo(1L);

        final RfqLine line = line(SECOND + RfqTape.RECOVERY_NANOS);
        assertThat(line.quotesLost()).isEqualTo(2L);
        assertThat(line.withdrawals()).isEqualTo(1L);
        assertThat(line.quotesRecovered()).isZero();
    }

    @Test
    void aDealersNotedQuoteEndedByAnOutcomeOrAFillCountsNeitherWay() {
        final QuoteId done = dealerQuote("M1", 0L);
        final QuoteId filled = dealerQuote("M2", 0L);
        reconnect(DEALER, SECOND);
        inbound(DEALER, new QuoteResponseEvent(2 * SECOND, done, SYMBOL, QuoteResponseEvent.ResponseType.DONE_AWAY,
                5, RfqEvent.NO_PRICE, null));
        inbound(DEALER, new ExecutionReportEvent(2 * SECOND, new ClOrdId(filled.value()), null, SYMBOL, Side.SELL,
                ExecType.TRADE, 0L, 5L, 5L, 1_010L, null, true));
        answer(DEALER, new QuoteReqId("M1"), done.value(), QuoteStatusEvent.Status.ACCEPTED, 3 * SECOND, 1_010L);

        final RfqLine line = line(60 * SECOND);
        assertThat(line.quotesRecovered()).isZero();
        assertThat(line.quotesLost()).isZero();
    }

    @Test
    void anAcknowledgedRevisionEndsTheEarlierQuoteAndARefusedOneLeavesItLive() {
        // M1: revised, the revision acknowledged: only the revision is live at the reconnect.
        final QuoteId replaced = dealerQuote("M1", 0L);
        final QuoteId revision = dealerQuote("M1", 0L);
        dealerStatus(revision, QuoteStatusEvent.Status.ACCEPTED, SECOND / 10);
        // M2: revised, the revision refused: the earlier quote stays live, as R-17 has it.
        final QuoteId kept = dealerQuote("M2", 0L);
        final QuoteId refused = dealerQuote("M2", 0L);
        dealerStatus(refused, QuoteStatusEvent.Status.REJECTED, SECOND / 10);
        // M3: ended by a report unasked: not live.
        final QuoteId expired = dealerQuote("M3", 0L);
        dealerStatus(expired, QuoteStatusEvent.Status.EXPIRED, SECOND / 10);
        reconnect(DEALER, SECOND);
        for (final QuoteId q : List.of(replaced, revision, kept, refused, expired)) {
            answer(DEALER, null, q.value(), QuoteStatusEvent.Status.ACCEPTED, 2 * SECOND, 1_010L);
        }

        final RfqLine line = line(60 * SECOND);
        assertThat(line.quotesRecovered()).as("the revision on M1 and the earlier quote on M2").isEqualTo(2L);
        assertThat(line.quotesLost()).isZero();
        assertThat(line.revisions()).isEqualTo(2L);
    }

    @Test
    void anAcknowledgementBeforeTheRecorderToldOfTheRevisionStillEndsTheEarlierQuote() {
        final QuoteId first = dealerQuote("M1", 0L);
        // The stub numbers the dealer's quotes D1-Q1, D1-Q2: the market's 0 for the second comes first.
        dealerStatus(new QuoteId("D1-Q2"), QuoteStatusEvent.Status.ACCEPTED, SECOND / 10);
        final QuoteId second = dealerQuote("M1", SECOND / 5);
        assertThat(second.value()).isEqualTo("D1-Q2");
        reconnect(DEALER, SECOND);
        answer(DEALER, null, first.value(), QuoteStatusEvent.Status.ACCEPTED, 2 * SECOND, 1_010L);

        final RfqLine line = line(60 * SECOND);
        assertThat(line.quotesRecovered()).as("the first was no longer live").isZero();
        assertThat(line.quotesLost()).as("the second, never answered").isEqualTo(1L);
    }

    @Test
    void aDealersAnswerAgainToAnInvitationTakenUpCountsAsARevision() {
        final QuoteId gone = dealerQuote("M1", 0L);
        reconnect(DEALER, SECOND);
        answer(DEALER, new QuoteReqId("M1"), null, QuoteStatusEvent.Status.ACCEPTED, 2 * SECOND, RfqEvent.NO_PRICE);
        answer(DEALER, new QuoteReqId("M1"), gone.value(), QuoteStatusEvent.Status.REMOVED_FROM_MARKET, 2 * SECOND,
                RfqEvent.NO_PRICE);
        dealerQuote("M1", 7 * SECOND);

        final RfqLine line = line(60 * SECOND);
        assertThat(line.dealerQuoted()).isEqualTo(1L);
        assertThat(line.revisions()).isEqualTo(1L);
        assertThat(line.quotesLost()).isEqualTo(1L);
        assertThat(line.quotesRecovered()).as("the new quote was not noted").isZero();
    }

    @Test
    void aNotedQuoteIsLostWhenTheDealersReAnswerOnItsInvitationIsAcknowledged() {
        // The venue answers the invitation 0 and never names the quote; the dealer, its wait over, answers again.
        final QuoteId gone = dealerQuote("M1", 0L);
        reconnect(DEALER, SECOND);
        answer(DEALER, new QuoteReqId("M1"), null, QuoteStatusEvent.Status.ACCEPTED, 2 * SECOND, RfqEvent.NO_PRICE);
        final QuoteId again = dealerQuote("M1", 7 * SECOND);
        assertThat(again).isNotEqualTo(gone);
        dealerStatus(again, QuoteStatusEvent.Status.ACCEPTED, 8 * SECOND);

        assertThat(line(9 * SECOND).quotesLost()).as("lost at the acknowledgement, before the 30 s end")
                .isEqualTo(1L);
        final RfqLine line = line(60 * SECOND);
        assertThat(line.quotesLost()).as("once").isEqualTo(1L);
        assertThat(line.quotesRecovered()).isZero();
        assertThat(line.revisions()).isEqualTo(1L);
    }

    @Test
    void aQuoteWhoseInvitationIsForgottenIsNotNotedAtALaterReconnect() {
        final QuoteId q = dealerQuote("M1", 0L);
        // The invitation ages out: a market that never tells a dealer it lost.
        line(RfqTape.REMEMBER_NANOS + SECOND);
        final long later = RfqTape.REMEMBER_NANOS + 2 * SECOND;
        reconnect(DEALER, later);
        answer(DEALER, new QuoteReqId("M1"), q.value(), QuoteStatusEvent.Status.ACCEPTED, later + SECOND, 1_010L);

        final RfqLine line = line(later + 2 * RfqTape.RECOVERY_NANOS);
        assertThat(line.quotesRecovered()).as("no longer live, so not noted").isZero();
        assertThat(line.quotesLost()).isZero();
    }

    @Test
    void recoveriesAreCountedInTheIntervalTheyAreDecidedIn() {
        final QuoteReqId id = request(Side.BUY);
        dealerQuote("M1", 0L);
        reconnect(CLIENT, 5 * SECOND);
        reconnect(DEALER, 5 * SECOND);
        tape.report(10 * SECOND, true);
        answer(CLIENT, id, null, QuoteStatusEvent.Status.ACCEPTED, 11 * SECOND, RfqEvent.NO_PRICE);

        final Report report = tape.report(40 * SECOND, true);
        final RfqLine interval = report.rfqInterval().get(0);
        assertThat(interval.requestsRecovered()).isEqualTo(1L);
        assertThat(interval.quotesLost()).as("lost at 35 s").isEqualTo(1L);
        assertThat(report.rfqRun().get(0).quotesLost()).isEqualTo(1L);
        assertThat(tape.report(50 * SECOND, true).rfqInterval().get(0).quotesLost()).isZero();
    }

    @Test
    void theRunsEndDecidesNothingNoted() {
        request(Side.BUY);
        dealerQuote("M1", 0L);
        reconnect(CLIENT, SECOND);
        reconnect(DEALER, SECOND);
        rfq.settleAll();

        final RfqLine line = line(60 * SECOND);
        assertThat(line.requestsLost()).isZero();
        assertThat(line.quotesLost()).isZero();
    }

    // ---- lists (T-0119, F-010 AC-19) ------------------------------------------

    @Test
    void aListsLinesEachEndOnTheirOwnAndAreCountedApartFromSingleRequests() {
        // A quote for the second line comes before the call is told of: held under the id, placed by instrument.
        clientStub.nextRequest = "L1";
        inbound(CLIENT, new QuoteEvent(0L, new QuoteReqId("L1"), new QuoteId("Q2"), SECOND_SYMBOL, RfqEvent.NO_PRICE,
                0L, 1_030L, 5L, true, null));
        final QuoteReqId list = list(SYMBOL, SECOND_SYMBOL, THIRD_SYMBOL);
        assertThat(list.value()).isEqualTo("L1");
        // The first line: two quotes, and traded on the better.
        listQuote(list, "Q1", SYMBOL, 1_010L, SECOND / 10);
        listQuote(list, "Q3", SYMBOL, 1_020L, SECOND / 10);
        // A quote under the list's id in a security not on it is no line's.
        listQuote(list, "Q9", "ELSEWHERE", 1_010L, SECOND / 10);
        clock = SECOND / 2;
        fill(accept("Q1"), 1_010L, SECOND);
        // The second: passed. The third: acknowledged with a quote id of its own, then ended by a report under that
        // id naming no instrument, which is about that line alone.
        clock = 2 * SECOND;
        client.passQuote(new QuoteId("Q2"), SECOND_SYMBOL);
        inbound(CLIENT, new QuoteStatusEvent(SECOND / 10, list, new QuoteId("ACK3"), THIRD_SYMBOL,
                QuoteStatusEvent.Status.ACCEPTED, 0, null));
        inbound(CLIENT, new QuoteStatusEvent(3 * SECOND, list, new QuoteId("ACK3"), null,
                QuoteStatusEvent.Status.EXPIRED, 7, null));

        final Report report = tape.report(10 * SECOND, false);
        final RfqLine traded = line(report, SYMBOL);
        assertThat(traded.lists().linesSent()).isEqualTo(1L);
        assertThat(traded.lists().linesTraded()).isEqualTo(1L);
        assertThat(traded.lists().linesQuoted()).isEqualTo(1L);
        assertThat(traded.lists().quotesShown()).isEqualTo(2L);
        assertThat(traded.lists().quotesPerLine()).isEqualTo(2.0);
        assertThat(traded.lists().hitRatio()).isEqualTo(1.0);
        assertThat(traded.lists().accepted()).isEqualTo(1L);
        // A client buying: 1 and 2 ticks above value quoted, 1 traded.
        assertThat(traded.lists().quotedToValueBps()).isCloseTo(150.0, within(1e-9));
        assertThat(traded.lists().tradedToValueBps()).isCloseTo(100.0, within(1e-9));
        assertThat(traded.rfqVolume()).as("every RFQ trade, lines included").isEqualTo(5L);
        assertThat(traded.sent()).as("the single requests' columns count none of it").isZero();
        assertThat(traded.traded()).isZero();
        assertThat(traded.quotesShown()).isZero();
        assertThat(traded.accepted()).isZero();
        assertThat(traded.quotedToValueBps()).isNaN();
        assertThat(traded.open()).isZero();
        final RfqLine passed = line(report, SECOND_SYMBOL);
        assertThat(passed.lists().linesPassed()).isEqualTo(1L);
        assertThat(passed.lists().quotesShown()).as("the quote held before the call").isEqualTo(1L);
        assertThat(passed.lists().hitRatio()).isZero();
        assertThat(passed.lists().quotedToValueBps()).isCloseTo(300.0, within(1e-9));
        final RfqLine expired = line(report, THIRD_SYMBOL);
        assertThat(expired.lists().linesExpired()).isEqualTo(1L);
        assertThat(expired.lists().linesQuoted()).isZero();
        assertThat(expired.lists().quotesPerLine()).isZero();
        assertThat(expired.lists().hitRatio()).isNaN();
        assertThat(report.rfqLists().listsSent()).isEqualTo(1L);
        assertThat(report.rfqLists().meanLength()).isEqualTo(3.0);
        assertThat(report.rfqLists().invitedWhole()).as("no dealer invited to it whole").isZero();
        rfq.settleAll();
        assertThat(tape.report(10 * SECOND, false).unmatchedRequests()).as("the held record went to the lines")
                .isZero();
    }

    @Test
    void aRefusalNamingNoLineEndsEveryLineAndOneNamingLinesEndsThose() {
        final QuoteReqId whole = list(SYMBOL, SECOND_SYMBOL, THIRD_SYMBOL);
        inbound(CLIENT, new QuoteRequestRejectEvent(SECOND / 10, whole, List.of(), 2, "too long"));
        clock = 10 * SECOND;
        final QuoteReqId some = list(SYMBOL, SECOND_SYMBOL, THIRD_SYMBOL);
        inbound(CLIENT, new QuoteRequestRejectEvent(10 * SECOND, some, List.of(SYMBOL, SECOND_SYMBOL), 2, null));
        clock = 20 * SECOND;
        final QuoteReqId rejected = list(SYMBOL, SECOND_SYMBOL);
        inbound(CLIENT, new BusinessRejectEvent(20 * SECOND, "R", rejected.value(), 3, "no"));

        final Report report = tape.report(30 * SECOND, false);
        assertThat(line(report, SYMBOL).lists().linesRefused()).isEqualTo(3L);
        assertThat(line(report, SECOND_SYMBOL).lists().linesRefused()).isEqualTo(3L);
        assertThat(line(report, THIRD_SYMBOL).lists().linesRefused()).as("the third list's line still open")
                .isEqualTo(1L);
        assertThat(line(report, THIRD_SYMBOL).lists().linesSent()).isEqualTo(2L);
        assertThat(line(report, SYMBOL).lists().quotesPerLine()).as("refused lines drew nothing").isNaN();
        assertThat(line(report, SYMBOL).refused()).as("no single request").isZero();
        assertThat(report.rfqLists().listsSent()).isEqualTo(3L);
        assertThat(report.rfqLists().meanLength()).isCloseTo(8.0 / 3, within(1e-9));
    }

    @Test
    void aLineIsForgottenWhenTheClientAsksAgainInItsSecurityAndAFillUnderTheListsIdEndsItsInstrumentsLine() {
        final QuoteReqId first = list(SYMBOL, SECOND_SYMBOL);
        clock = SECOND;
        request(Side.BUY);
        final QuoteReqId second = list(SECOND_SYMBOL, THIRD_SYMBOL);
        // A market that executes the best quote itself: the fill comes under the list's id, in its line's instrument.
        inbound(CLIENT, new ExecutionReportEvent(2 * SECOND, new ClOrdId(second.value()), null, THIRD_SYMBOL,
                Side.BUY, ExecType.TRADE, 0L, 5L, 5L, 1_010L, null, true));

        final Report report = tape.report(10 * SECOND, false);
        assertThat(first.value()).isNotEqualTo(second.value());
        assertThat(line(report, SYMBOL).lists().linesForgotten()).as("asked again by a single request").isEqualTo(1L);
        assertThat(line(report, SYMBOL).sent()).isEqualTo(1L);
        assertThat(line(report, SYMBOL).open()).isEqualTo(1L);
        assertThat(line(report, SECOND_SYMBOL).lists().linesForgotten()).as("asked again by a list").isEqualTo(1L);
        assertThat(line(report, THIRD_SYMBOL).lists().linesTraded()).isEqualTo(1L);
        assertThat(line(report, THIRD_SYMBOL).rfqVolume()).isEqualTo(5L);
        assertThat(line(report, SECOND_SYMBOL).lists().linesTraded()).as("the other line goes on").isZero();
    }

    @Test
    void aDealerQuotingTwoLinesOfAListInvitedWholeQuotesTwoInvitationsEachFollowedToItsEnd() {
        final QuoteReqId invitation = new QuoteReqId("ML1");
        inbound(DEALER, new QuoteRequestEvent(0L, invitation, SYMBOL, Side.BUY, 5L, true, null, "ML1"));
        inbound(DEALER, new QuoteRequestEvent(0L, invitation, SECOND_SYMBOL, Side.BUY, 5L, true, null, "ML1"));
        // The same line again is the same invitation.
        inbound(DEALER, new QuoteRequestEvent(0L, invitation, SYMBOL, Side.BUY, 5L, true, null, "ML1"));
        clock = SECOND / 10;
        final QuoteId first = dealer.sendQuote(new DealerQuote(invitation, SYMBOL, Side.BUY, 1_010L, 5L));
        final QuoteId second = dealer.sendQuote(new DealerQuote(invitation, SECOND_SYMBOL, Side.BUY, 1_010L, 5L));
        // The second's acknowledgement leaves the first live: it is no revision of it.
        dealerStatus(second, QuoteStatusEvent.Status.ACCEPTED, SECOND / 5);
        reconnect(DEALER, SECOND);
        answer(DEALER, invitation, first.value(), QuoteStatusEvent.Status.ACCEPTED, 2 * SECOND, 1_010L);
        answer(DEALER, invitation, second.value(), QuoteStatusEvent.Status.ACCEPTED, 2 * SECOND, 1_010L);
        dealerFill(DEALER, first, SYMBOL, 3 * SECOND);
        dealerFill(DEALER, second, SECOND_SYMBOL, 3 * SECOND);
        // Both ended by their fills: nothing is live at a later reconnect, so nothing is lost when its wait ends.
        reconnect(DEALER, 40 * SECOND);

        final Report report = tape.report(40 * SECOND + 2 * RfqTape.RECOVERY_NANOS, false);
        for (final String symbol : List.of(SYMBOL, SECOND_SYMBOL)) {
            final RfqLine line = line(report, symbol);
            assertThat(line.invitations()).as(symbol).isEqualTo(1L);
            assertThat(line.dealerQuoted()).as(symbol).isEqualTo(1L);
            assertThat(line.revisions()).as(symbol).isZero();
            assertThat(line.lists().dealerListLines()).as(symbol).isEqualTo(1L);
            assertThat(line.quotesRecovered()).as(symbol + ": live at the reconnect").isEqualTo(1L);
            assertThat(line.quotesLost()).as(symbol).isZero();
        }
        assertThat(report.rfqLists().invitedWhole()).isEqualTo(1L);
        assertThat(report.rfqLists().tradedWithDealers(1)).isEqualTo(1L);
    }

    @Test
    void listsAreCountedByTheDealersTheyTradedWith() {
        // ML2: two dealers, each the one filled on a line.
        final QuoteId d1OnFirst = invitedWhole(dealer, DEALER, "ML2", SYMBOL);
        invitedWhole(dealer, DEALER, "ML2", SECOND_SYMBOL);
        invitedWhole(otherDealer, OTHER_DEALER, "ML2", SYMBOL);
        final QuoteId d2OnSecond = invitedWhole(otherDealer, OTHER_DEALER, "ML2", SECOND_SYMBOL);
        dealerFill(DEALER, d1OnFirst, SYMBOL, SECOND);
        dealerFill(OTHER_DEALER, d2OnSecond, SECOND_SYMBOL, SECOND);
        // ML3: one dealer filled on both lines; the other quoted and not filled.
        final QuoteId both1 = invitedWhole(dealer, DEALER, "ML3", SYMBOL);
        final QuoteId both2 = invitedWhole(dealer, DEALER, "ML3", SECOND_SYMBOL);
        invitedWhole(otherDealer, OTHER_DEALER, "ML3", SYMBOL);
        dealerFill(DEALER, both1, SYMBOL, 2 * SECOND);
        dealerFill(DEALER, both2, SECOND_SYMBOL, 2 * SECOND);
        // ML4: quoted, never filled. And a single invitation, which is no list.
        invitedWhole(dealer, DEALER, "ML4", THIRD_SYMBOL);
        final QuoteReqId single = new QuoteReqId("M9");
        inbound(DEALER, new QuoteRequestEvent(3 * SECOND, single, THIRD_SYMBOL, Side.BUY, 5L, true, null));
        clock = 3 * SECOND;
        final QuoteId alone = dealer.sendQuote(new DealerQuote(single, THIRD_SYMBOL, Side.BUY, 1_010L, 5L));
        dealerFill(DEALER, alone, THIRD_SYMBOL, 4 * SECOND);

        final Report report = tape.report(10 * SECOND, false);
        final RfqLists lists = report.rfqLists();
        assertThat(lists.invitedWhole()).isEqualTo(3L);
        assertThat(lists.tradedWithDealers(1)).as("ML3").isEqualTo(1L);
        assertThat(lists.tradedWithDealers(2)).as("ML2").isEqualTo(1L);
        assertThat(lists.tradedWithDealers(3)).isZero();
        assertThat(lists.tradedWithDealers(5)).isZero();
        assertThat(line(report, THIRD_SYMBOL).invitations()).isEqualTo(2L);
        assertThat(line(report, THIRD_SYMBOL).lists().dealerListLines()).isEqualTo(1L);
        assertThat(line(report, SYMBOL).lists().dealerListLines()).isEqualTo(4L);
    }

    // ---- by dealer and by client (T-0122, F-010 R-08) ----------------------------

    @Test
    void eachDealersInvitationsQuotesDeclinesAndWinsAndEachClientsDealersAreCounted(@TempDir final Path out)
            throws IOException {
        rfq.describe(CLIENT, "clients", null);
        rfq.describe(DEALER, "keen", "11");
        rfq.describe(OTHER_DEALER, "steady", "12");
        // A single request naming both dealers: D1 quotes and wins, filled in two parts; D2 declines.
        final QuoteReqId single = client.requestQuote(new RfqRequest(SYMBOL, Side.BUY, 5L, List.of("11", "12")));
        final QuoteReqId market = new QuoteReqId("M1");
        inbound(DEALER, new QuoteRequestEvent(0L, market, SYMBOL, Side.BUY, 5L, true, null));
        inbound(OTHER_DEALER, new QuoteRequestEvent(0L, market, SYMBOL, Side.BUY, 5L, true, null));
        final QuoteId won = dealer.sendQuote(new DealerQuote(market, SYMBOL, Side.BUY, 1_010L, 5L));
        otherDealer.declineRequest(market, SYMBOL);
        inbound(DEALER, new ExecutionReportEvent(SECOND, new ClOrdId(won.value()), null, SYMBOL, Side.SELL,
                ExecType.PARTIAL_FILL, 3L, 2L, 2L, 1_010L, null, true));
        inbound(DEALER, new ExecutionReportEvent(SECOND, new ClOrdId(won.value()), null, SYMBOL, Side.SELL,
                ExecType.TRADE, 0L, 5L, 3L, 1_010L, null, true));
        assertThat(single).isNotNull();
        // A list of two lines naming D1 and a dealer no agent is, D1 invited to one line whole.
        client.requestQuoteList(List.of(new RfqRequest(SECOND_SYMBOL, Side.BUY, 5L, List.of("11", "99")),
                new RfqRequest(THIRD_SYMBOL, Side.BUY, 5L, List.of("11", "99"))));
        invitedWhole(dealer, DEALER, "L1", SECOND_SYMBOL);

        final RfqDealers dealers = tape.report(10 * SECOND, false).rfqDealers();

        // T-0122's fields; T-0123's are checked by the cover tests.
        assertThat(dealers.dealers()).extracting(RfqDealers.Dealer::dealer, RfqDealers.Dealer::population,
                RfqDealers.Dealer::partyId, RfqDealers.Dealer::invitations, RfqDealers.Dealer::listLines,
                RfqDealers.Dealer::quoted, RfqDealers.Dealer::declined, RfqDealers.Dealer::won).containsExactly(
                tuple("D1", "keen", "11", 2L, 1L, 2L, 0L, 1L), tuple("D2", "steady", "12", 1L, 0L, 0L, 1L, 0L));
        assertThat(dealers.dealers().get(0).hitRatio()).isEqualTo(0.5);
        assertThat(dealers.dealers().get(0).quoteRatio()).isEqualTo(1.0);
        assertThat(dealers.panels()).containsExactly(
                new RfqDealers.Panel("C1", "clients", "D1", 3L, 3L),
                new RfqDealers.Panel("C1", "clients", "D2", 1L, 3L),
                new RfqDealers.Panel("C1", "clients", "99", 2L, 3L));
        assertThat(dealers.meanRequestDealers()).isEqualTo(2.0);
        assertThat(dealers.meanListDealers()).isEqualTo(2.0);

        final ReportWriter writer = new ReportWriter(out, Map.of());
        assertThat(writer.write(tape.report(10 * SECOND, false), false)).isTrue();
        assertThat(Files.readAllLines(out.resolve(ReportWriter.RFQ_DEALERS))).containsExactly(
                "dealer,population,party_id,invitations,list_lines,quoted,declined,won,quote_ratio,hit_ratio,"
                        + "covered,traded_away,spread_to_value_bps",
                // From T-0123 its covers, traded-aways and spread: D1's quotes 10 ticks over value, 100 bp.
                "D1,keen,11,2,1,2,0,1,1.000,0.500,0,0,100.000", "D2,steady,12,1,0,0,1,0,0.000,,0,0,");
        assertThat(Files.readAllLines(out.resolve(ReportWriter.RFQ_PANELS))).containsExactly(
                "client,client_population,dealer,named,client_requests,share", "C1,clients,D1,3,3,1.000",
                "C1,clients,D2,1,3,0.333", "C1,clients,99,2,3,0.667");
        assertThat(Files.readString(out.resolve(ReportWriter.SUMMARY)))
                .contains("dealers named: 2.00 a request, 2.00 a list; invitations by dealer 1 to 2.");
    }

    // ---- covers and the dealers' spreads (T-0123, F-010 AC-25) ------------------

    @Test
    void aBuyersCoverIsTheBestOtherLiveOfferAndItsDistanceIsInBpOfTheValue() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_010L, SECOND / 10);
        quote(id, "Q2", 1_012L, SECOND / 10);
        quote(id, "Q3", 1_011L, SECOND / 10);
        quote(id, "Q4", 1_011L, SECOND / 10);
        // Q3 removed and Q4 expired: no longer covers.
        quoteStatus(id, "Q3", QuoteStatusEvent.Status.REMOVED_FROM_MARKET, SECOND / 5);
        quoteStatus(id, "Q4", QuoteStatusEvent.Status.EXPIRED, SECOND / 5);
        final ClOrdId acceptance = accept("Q1");
        // In two parts: the cover counted once.
        inbound(CLIENT, report(acceptance, ExecType.PARTIAL_FILL, 2L, 1_010L, SECOND));
        fill(acceptance, 1_010L, SECOND);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.covers().trades()).isEqualTo(1L);
        // Two ticks of 1,000.
        assertThat(line.covers().distanceBps()).isCloseTo(20.0, within(1e-9));
    }

    @Test
    void aSellersCoverIsTheBestOtherBidAndAWorseQuoteTakenGivesANegativeDistance() {
        final QuoteReqId sold = request(Side.SELL);
        bid(sold, "B1", 995L);
        bid(sold, "B2", 990L);
        inbound(CLIENT, new ExecutionReportEvent(SECOND, accept("B1"), null, SYMBOL, Side.SELL, ExecType.TRADE, 0L,
                5L, 5L, 995L, null, true));
        assertThat(line(2 * SECOND).covers().distanceBps()).isCloseTo(50.0, within(1e-9));

        // A buyer taking the worse of two: the better is its cover, a tick behind it.
        final QuoteReqId bought = request(Side.BUY);
        quote(bought, "Q1", 1_010L, 3 * SECOND);
        quote(bought, "Q2", 1_011L, 3 * SECOND);
        fill(accept("Q2"), 1_011L, 4 * SECOND);
        final RfqLine line = line(10 * SECOND);
        assertThat(line.covers().trades()).isEqualTo(2L);
        assertThat(line.covers().distanceBps()).isCloseTo((50.0 - 10.0) / 2.0, within(1e-9));
    }

    @Test
    void aTradeWithNoOtherLiveQuoteHasNoCover() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_010L, SECOND / 10);
        quote(id, "Q2", 1_012L, SECOND / 10);
        quoteStatus(id, "Q2", QuoteStatusEvent.Status.REMOVED_FROM_MARKET, SECOND / 5);
        fill(accept("Q1"), 1_010L, SECOND);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.traded()).isEqualTo(1L);
        assertThat(line.covers().trades()).isZero();
        assertThat(line.covers().distanceBps()).isNaN();
    }

    @Test
    void aTwoWayRequestsCoverIsOnTheSideTraded() {
        final QuoteReqId id = twoWayRequest(0L);
        twoWayQuote(id, "T1", 990L, 1_010L, SECOND / 10);
        twoWayQuote(id, "T2", 988L, 1_008L, SECOND / 10);
        // Sold at T1's bid: T2's bid, 988, is the cover, though its offer is the better.
        twoWayFill(client.acceptQuote(new QuoteAcceptance(new QuoteId("T1"), SYMBOL, Side.SELL, 5L)), Side.SELL,
                990L, SECOND);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.covers().trades()).isEqualTo(1L);
        assertThat(line.covers().distanceBps()).isCloseTo(20.0, within(1e-9));
    }

    @Test
    void aCounterFillsCoverIsTheBestQuoteOtherThanTheOneCountered() {
        final QuoteReqId id = request(Side.BUY);
        quote(id, "Q1", 1_012L, SECOND / 10);
        quote(id, "Q2", 1_014L, SECOND / 10);
        final ClOrdId counter = client.counterQuote(new QuoteCounter(new QuoteId("Q1"), SYMBOL, Side.BUY, 5L,
                1_011L));
        fill(counter, 1_011L, SECOND);

        final RfqLine line = line(10 * SECOND);
        assertThat(line.covers().trades()).isEqualTo(1L);
        assertThat(line.covers().distanceBps()).isCloseTo(30.0, within(1e-9));
    }

    @Test
    void aListLinesCoverIsTheBestOtherQuoteOnItsLineAndAFillUnderTheListsIdIsTakenForTheQuoteAtItsPrice() {
        final QuoteReqId id = list(SYMBOL, SECOND_SYMBOL);
        listQuote(id, "L1", SYMBOL, 1_010L, SECOND / 10);
        listQuote(id, "L2", SYMBOL, 1_013L, SECOND / 10);
        // A better quote on the other line is not this line's cover.
        listQuote(id, "L3", SECOND_SYMBOL, 1_001L, SECOND / 10);
        // A market that executes the best quote itself: the fill under the list's id, at L1's price.
        inbound(CLIENT, new ExecutionReportEvent(SECOND, new ClOrdId(id.value()), null, SYMBOL, Side.BUY,
                ExecType.TRADE, 0L, 5L, 5L, 1_010L, null, true));

        final Report report = tape.report(10 * SECOND, false);
        assertThat(line(report, SYMBOL).lists().linesTraded()).isEqualTo(1L);
        assertThat(line(report, SYMBOL).covers().trades()).isEqualTo(1L);
        // L2, three ticks behind: the traded quote is not taken for its own cover.
        assertThat(line(report, SYMBOL).covers().distanceBps()).isCloseTo(30.0, within(1e-9));
        assertThat(line(report, SECOND_SYMBOL).covers().trades()).isZero();
    }

    @Test
    void aCoverNamingTheEarlierQuoteWhileItsRevisionIsUnacknowledgedIsCounted() {
        rfq.describe(DEALER, "keen", "11");
        final QuoteId first = dealerQuote("I1", SECOND);
        dealerStatus(first, QuoteStatusEvent.Status.ACCEPTED, SECOND);
        // Revised; the revision not yet acknowledged when the request trades on the first.
        final QuoteId revision = dealerQuote("I1", 2 * SECOND);
        inbound(DEALER, outcome(first, QuoteResponseEvent.ResponseType.COVER, 2 * SECOND));

        final RfqDealers.Dealer row = tape.report(3 * SECOND, false).rfqDealers().dealers().get(0);
        assertThat(revision).isNotEqualTo(first);
        assertThat(row.covered()).isEqualTo(1L);
        assertThat(row.quotes()).isEqualTo(2L);
    }

    @Test
    void eachDealersCoversTradedAwaysAndSpreadAreCountedOverTheRunAndTheInterval() {
        rfq.describe(DEALER, "keen", "11");
        rfq.describe(OTHER_DEALER, "steady", "12");
        // Covered, on a quote 10 ticks over value: 100 bp.
        final QuoteId covered = dealerQuote("I1", SECOND);
        inbound(DEALER, outcome(covered, QuoteResponseEvent.ResponseType.COVER, 2 * SECOND));
        // Countered, which leaves the quote live, then traded away.
        final QuoteId countered = dealerQuote("I2", 2 * SECOND);
        inbound(DEALER, outcome(countered, QuoteResponseEvent.ResponseType.COUNTER, 3 * SECOND));
        inbound(DEALER, outcome(countered, QuoteResponseEvent.ResponseType.DONE_AWAY, 3 * SECOND));
        // Withdrawn, then traded away: not counted, as the agent does not.
        final QuoteId withdrawn = dealerQuote("I3", 3 * SECOND);
        dealer.withdrawQuote(new QuoteReqId("I3"), withdrawn, SYMBOL);
        inbound(DEALER, outcome(withdrawn, QuoteResponseEvent.ResponseType.DONE_AWAY, 4 * SECOND));
        // The other dealer: a two-way quote, 15 ticks under and 5 over value, then a win.
        final QuoteReqId two = new QuoteReqId("I4");
        inbound(OTHER_DEALER, new QuoteRequestEvent(4 * SECOND, two, SYMBOL, null, 5L, true, null));
        clock = 4 * SECOND;
        final QuoteId both = otherDealer.sendQuote(new DealerQuote(two, SYMBOL, null, 985L, 1_005L, 5L, null));
        inbound(OTHER_DEALER, new ExecutionReportEvent(5 * SECOND, new ClOrdId(both.value()), null, SYMBOL,
                Side.BUY, ExecType.TRADE, 0L, 5L, 5L, 985L, null, true));

        final RfqDealers first = tape.report(6 * SECOND, true).rfqDealers();
        assertThat(first.dealers()).extracting(RfqDealers.Dealer::dealer, RfqDealers.Dealer::covered,
                RfqDealers.Dealer::tradedAway, RfqDealers.Dealer::quotes, RfqDealers.Dealer::won)
                .containsExactly(tuple("D1", 1L, 1L, 3L, 0L), tuple("D2", 0L, 0L, 1L, 1L));
        assertThat(first.dealers().get(0).spreadToValueBps()).isCloseTo(100.0, within(1e-9));
        assertThat(first.dealers().get(1).spreadToValueBps()).isCloseTo(100.0, within(1e-9));
        assertThat(first.interval()).extracting(RfqDealers.Dealer::dealer, RfqDealers.Dealer::covered,
                RfqDealers.Dealer::tradedAway, RfqDealers.Dealer::quotes, RfqDealers.Dealer::won)
                .containsExactly(tuple("D1", 1L, 1L, 3L, 0L), tuple("D2", 0L, 0L, 1L, 1L));

        // A quiet interval: no row; the run's stand.
        final QuoteId later = dealerQuote("I5", 7 * SECOND);
        final RfqDealers second = tape.report(8 * SECOND, true).rfqDealers();
        assertThat(second.interval()).extracting(RfqDealers.Dealer::dealer, RfqDealers.Dealer::quotes)
                .containsExactly(tuple("D1", 1L));
        assertThat(later).isNotNull();
        final RfqDealers quiet = tape.report(9 * SECOND, true).rfqDealers();
        assertThat(quiet.interval()).isEmpty();
        assertThat(quiet.quotedInterval()).as("the last interval quoted in, for the summary")
                .extracting(RfqDealers.Dealer::dealer, RfqDealers.Dealer::quotes).containsExactly(tuple("D1", 1L));
        assertThat(tape.report(9 * SECOND, false).rfqDealers().dealers().get(0).quotes()).isEqualTo(4L);
    }

    // ---- AC-27: timers (T-0129) -------------------------------------------

    @Test
    void aTimedRequestEndedWithNoQuoteIsCountedWithItsWindow() {
        final QuoteReqId id = client.requestQuote(new RfqRequest(SYMBOL, Side.BUY, 5L).withWindow(5 * SECOND));
        requestStatus(id, QuoteStatusEvent.Status.EXPIRED, 5 * SECOND);

        final RfqLine.Timers timers = line(10 * SECOND).timers();
        assertThat(timers.requests()).isEqualTo(1L);
        assertThat(timers.windowSeconds()).isCloseTo(5.0, within(1e-9));
        assertThat(timers.endedUnquoted()).isEqualTo(1L);
        assertThat(timers.endedQuotesExpired()).isZero();
        assertThat(timers.any()).isTrue();
    }

    @Test
    void aTimedRequestEndedAfterEveryQuoteShownExpiredIsCountedAndOneWithAQuoteLeftIsNot() {
        final QuoteReqId lapsed = client.requestQuote(new RfqRequest(SYMBOL, Side.BUY, 5L).withWindow(4 * SECOND));
        quote(lapsed, "Q1", 1_010L, SECOND / 10);
        quote(lapsed, "Q2", 1_020L, SECOND / 10);
        quoteStatus(lapsed, "Q1", QuoteStatusEvent.Status.EXPIRED, 6 * SECOND);
        quoteStatus(lapsed, "Q2", QuoteStatusEvent.Status.EXPIRED, 6 * SECOND);
        requestStatus(lapsed, QuoteStatusEvent.Status.EXPIRED, 6 * SECOND);
        final QuoteReqId left = client.requestQuote(new RfqRequest(SYMBOL, Side.BUY, 5L).withWindow(6 * SECOND));
        quote(left, "Q3", 1_010L, 7 * SECOND);
        quote(left, "Q4", 1_020L, 7 * SECOND);
        quoteStatus(left, "Q3", QuoteStatusEvent.Status.EXPIRED, 8 * SECOND);
        requestStatus(left, QuoteStatusEvent.Status.EXPIRED, 9 * SECOND);

        final RfqLine.Timers timers = line(20 * SECOND).timers();
        assertThat(timers.requests()).isEqualTo(2L);
        assertThat(timers.windowSeconds()).isCloseTo(5.0, within(1e-9));
        assertThat(timers.endedQuotesExpired()).isEqualTo(1L);
        assertThat(timers.endedUnquoted()).isZero();
    }

    @Test
    void aTimedRequestWhoseQuoteWasRevisedAndTheRevisionExpiredIsCountedEndedByItsQuotesLives() {
        final QuoteReqId id = client.requestQuote(new RfqRequest(SYMBOL, Side.BUY, 5L).withWindow(SECOND));
        quote(id, "Q1", 1_010L, SECOND / 10);
        quoteStatus(id, "Q1", QuoteStatusEvent.Status.REMOVED_FROM_MARKET, SECOND / 5);
        quote(id, "Q2", 1_011L, SECOND / 5);
        quoteStatus(id, "Q2", QuoteStatusEvent.Status.EXPIRED, 2 * SECOND);
        requestStatus(id, QuoteStatusEvent.Status.EXPIRED, 2 * SECOND);

        assertThat(line(10 * SECOND).timers().endedQuotesExpired()).isEqualTo(1L);
    }

    @Test
    void aListsTimedLinesCountEachAndAnUntimedRequestNothing() {
        final List<RfqRequest> lines = List.of(new RfqRequest(SYMBOL, Side.BUY, 5L).withWindow(30 * SECOND),
                new RfqRequest(SECOND_SYMBOL, Side.BUY, 5L).withWindow(30 * SECOND));
        client.requestQuoteList(lines);
        request(Side.SELL);

        final Report report = tape.report(SECOND, false);
        assertThat(line(report, SYMBOL).timers().requests()).as("the line, not the untimed request").isEqualTo(1L);
        assertThat(line(report, SYMBOL).timers().windowSeconds()).isCloseTo(30.0, within(1e-9));
        assertThat(line(report, SECOND_SYMBOL).timers().requests()).isEqualTo(1L);
        assertThat(line(report, THIRD_SYMBOL).timers().any()).isFalse();
    }

    @Test
    void aDealersTimedQuotesAreCountedAndAnExpiryOnlyOfItsLatestLiveQuote() {
        final QuoteReqId invitation = new QuoteReqId("M1");
        inbound(DEALER, new QuoteRequestEvent(0L, invitation, SYMBOL, Side.BUY, 5L, true, null));
        final QuoteId first = dealer.sendQuote(new DealerQuote(invitation, SYMBOL, Side.BUY, 1_010L, 5L)
                .withLife(3 * SECOND));
        final QuoteId revision = dealer.sendQuote(new DealerQuote(invitation, SYMBOL, Side.BUY, 1_011L, 5L)
                .withLife(2 * SECOND));
        dealer.sendQuote(new DealerQuote(new QuoteReqId("M2"), SYMBOL, Side.BUY, 1_010L, 5L));

        dealerStatus(first, QuoteStatusEvent.Status.EXPIRED, SECOND);
        assertThat(line(2 * SECOND).timers().quotesExpired()).as("revised: not the dealer's live quote").isZero();
        dealerStatus(revision, QuoteStatusEvent.Status.EXPIRED, 3 * SECOND);

        final RfqLine.Timers timers = line(4 * SECOND).timers();
        assertThat(timers.quotes()).as("the untimed quote not among them").isEqualTo(2L);
        assertThat(timers.quotesExpired()).isEqualTo(1L);
    }
    private void bid(final QuoteReqId request, final String quote, final long bid) {
        inbound(CLIENT, new QuoteEvent(SECOND / 10, request, new QuoteId(quote), SYMBOL, bid, 5L, RfqEvent.NO_PRICE,
                0L, true, null));
    }

    private static QuoteResponseEvent outcome(final QuoteId quote, final QuoteResponseEvent.ResponseType type,
                                              final long at) {
        return new QuoteResponseEvent(at, quote, SYMBOL, type, type.code(), RfqEvent.NO_PRICE, null);
    }

    // ---- helpers ------------------------------------------------------------

    /** A client's list, a line in each security, each buying 5. */
    private QuoteReqId list(final String... securities) {
        final List<RfqRequest> lines = new ArrayList<>();
        for (final String security : securities) {
            lines.add(new RfqRequest(security, Side.BUY, 5L));
        }
        return client.requestQuoteList(lines);
    }

    private void listQuote(final QuoteReqId list, final String quote, final String security, final long offer,
                           final long at) {
        inbound(CLIENT, new QuoteEvent(at, list, new QuoteId(quote), security, RfqEvent.NO_PRICE, 0L, offer, 5L,
                true, null));
    }

    /** A dealer invited to a list's line whole, quoting it at once. */
    private QuoteId invitedWhole(final MarketConnector connector, final AgentId dealerId, final String list,
                                 final String security) {
        final QuoteReqId id = new QuoteReqId(list);
        inbound(dealerId, new QuoteRequestEvent(0L, id, security, Side.BUY, 5L, true, null, list));
        return connector.sendQuote(new DealerQuote(id, security, Side.BUY, 1_010L, 5L));
    }

    private void dealerFill(final AgentId dealerId, final QuoteId quote, final String security, final long at) {
        inbound(dealerId, new ExecutionReportEvent(at, new ClOrdId(quote.value()), null, security, Side.SELL,
                ExecType.TRADE, 0L, 5L, 5L, 1_010L, null, true));
    }

    private static RfqLine line(final Report report, final String security) {
        return report.rfqRun().stream().filter(l -> l.symbol().equals(security)).findFirst().orElseThrow();
    }

    private QuoteReqId request(final Side side) {
        return client.requestQuote(new RfqRequest(SYMBOL, side, 5L));
    }

    private QuoteReqId twoWayRequest(final long at) {
        clock = at;
        return client.requestQuote(RfqRequest.twoWay(SYMBOL, 5L, List.of()));
    }

    private void twoWayQuote(final QuoteReqId request, final String quote, final long bid, final long offer,
                             final long at) {
        inbound(CLIENT, new QuoteEvent(at, request, new QuoteId(quote), SYMBOL, bid, 5L, offer, 5L, true, null));
    }

    private void twoWayFill(final ClOrdId acceptance, final Side side, final long price, final long at) {
        inbound(CLIENT, new ExecutionReportEvent(at, acceptance, null, SYMBOL, side, ExecType.TRADE, 0L, 5L, 5L,
                price, null, true));
    }

    private ClOrdId accept(final String quote) {
        return client.acceptQuote(new QuoteAcceptance(new QuoteId(quote), SYMBOL, Side.BUY, 5L));
    }

    private void quote(final QuoteReqId request, final String quote, final long offer, final long at) {
        inbound(CLIENT, new QuoteEvent(at, request, new QuoteId(quote), SYMBOL, RfqEvent.NO_PRICE, 0L, offer, 5L,
                true, null));
    }

    private void fill(final ClOrdId acceptance, final long price, final long at) {
        inbound(CLIENT, report(acceptance, ExecType.TRADE, 5L, price, at));
    }

    private static ExecutionReportEvent report(final ClOrdId id, final ExecType type, final long quantity,
                                               final long price, final long at) {
        return new ExecutionReportEvent(at, id, null, SYMBOL, Side.BUY, type, 0L, quantity, quantity, price, null,
                true);
    }

    private void requestStatus(final QuoteReqId request, final QuoteStatusEvent.Status status, final long at) {
        inbound(CLIENT, new QuoteStatusEvent(at, request, null, SYMBOL, status, status.code(), null));
    }

    private void quoteStatus(final QuoteReqId request, final String quote, final QuoteStatusEvent.Status status,
                             final long at) {
        inbound(CLIENT, new QuoteStatusEvent(at, request, new QuoteId(quote), SYMBOL, status, status.code(), null));
    }

    private void reconnect(final AgentId agent, final long at) {
        inbound(agent, new SessionStateEvent(at, MarketConnectorState.READY.name(), true));
    }

    /** A status report answering a status request, with the price on the side a client buying sees. */
    private void answer(final AgentId agent, final @Nullable QuoteReqId request, final @Nullable String quote,
                        final QuoteStatusEvent.Status status, final long at, final long offer) {
        inbound(agent, new QuoteStatusEvent(at, request, quote == null ? null : new QuoteId(quote), SYMBOL, status,
                status.code(), null, new QuoteStatusReqId("S-" + agent.value()), RfqEvent.NO_PRICE, 0L, offer,
                offer == RfqEvent.NO_PRICE ? 0L : 5L, true, null));
    }

    /** The dealer invited to {@code invitation}, if not yet, and quoting it at {@code at}. */
    private QuoteId dealerQuote(final String invitation, final long at) {
        final QuoteReqId id = new QuoteReqId(invitation);
        inbound(DEALER, new QuoteRequestEvent(at, id, SYMBOL, Side.BUY, 5L, true, null));
        clock = at;
        return dealer.sendQuote(new DealerQuote(id, SYMBOL, Side.BUY, 1_010L, 5L));
    }

    private void dealerStatus(final QuoteId quote, final QuoteStatusEvent.Status status, final long at) {
        inbound(DEALER, new QuoteStatusEvent(at, null, quote, SYMBOL, status, status.code(), null));
    }

    private void inbound(final AgentId target, final Event event) {
        tape.enqueue(target, event);
    }

    private RfqLine line(final long at) {
        return tape.report(at, false).rfqRun().get(0);
    }

    /** A connector that sends nothing and answers with ids of its own, or the ones a test sets. */
    private static final class StubConnector implements MarketConnector {

        private final AgentId id;
        private int next;
        private @Nullable String nextRequest;
        private @Nullable String nextAcceptance;

        StubConnector(final AgentId idArg) {
            this.id = idArg;
        }

        @Override
        public void connect() {
        }

        @Override
        public void disconnect() {
        }

        @Override
        public ClOrdId submit(final Order order) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ClOrdId cancel(final CancelRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ClOrdId replace(final ReplaceRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void subscribe(final MarketDataSubscriptionRequest request) {
        }

        @Override
        public QuoteReqId requestQuote(final RfqRequest request) {
            final String set = nextRequest;
            nextRequest = null;
            return new QuoteReqId(set != null ? set : id.value() + "-R" + ++next);
        }

        @Override
        public QuoteReqId requestQuoteList(final List<RfqRequest> lines) {
            final String set = nextRequest;
            nextRequest = null;
            return new QuoteReqId(set != null ? set : id.value() + "-L" + ++next);
        }

        @Override
        public ClOrdId acceptQuote(final QuoteAcceptance acceptance) {
            final String set = nextAcceptance;
            nextAcceptance = null;
            return new ClOrdId(set != null ? set : id.value() + "-A" + ++next);
        }

        @Override
        public void passQuote(final QuoteId quote, final String instrument) {
        }

        @Override
        public QuoteId sendQuote(final DealerQuote quote) {
            return new QuoteId(id.value() + "-Q" + ++next);
        }

        @Override
        public void withdrawQuote(final QuoteReqId request, final QuoteId quote, final String instrument) {
        }

        @Override
        public void declineRequest(final QuoteReqId request, final String instrument) {
        }

        @Override
        public ClOrdId counterQuote(final QuoteCounter counter) {
            return new ClOrdId(id.value() + "-K" + ++next);
        }

        @Override
        public ClOrdId acceptCounter(final QuoteId ownQuote, final String instrument, final long priceTicks) {
            return new ClOrdId(id.value() + "-KA" + ++next);
        }

        @Override
        public void declineCounter(final QuoteId ownQuote, final String instrument) {
        }

        @Override
        public MarketConnectorState state() {
            return MarketConnectorState.READY;
        }

        @Override
        public QuoteStatusReqId requestQuoteStatus(final String instrument) {
            return new QuoteStatusReqId("status-" + instrument);
        }

        @Override
        public AgentId agentId() {
            return id;
        }
    }
}

package com.soliscode.simulator.report;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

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
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteRequestRejectEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.Side;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The RFQ part of the report (#116, F-010 AC-17): its counts, quotes per
 * request and spreads to value against hand computations over recorded
 * sequences, with the two feeds in either order.
 */
final class RfqTapeTest {

    private static final long SECOND = 1_000_000_000L;
    private static final String SYMBOL = "BOND";
    /** The value, in ticks: 1,000, so a tick off it is 10 bp. */
    private static final double VALUE = 1_000.0;
    private static final AgentId CLIENT = new AgentId("C1");
    private static final AgentId DEALER = new AgentId("D1");

    private final List<Object> delivered = new ArrayList<>();
    private final MarketTape tape = new MarketTape((target, event) -> delivered.add(event), List.of(SYMBOL),
            List.of(1.0), 0L, 10 * SECOND, ReportSettings.DEFAULT_SESSION_NANOS);
    private final RfqTape rfq = tape.rfq();
    private long clock;
    private final StubConnector clientStub = new StubConnector(CLIENT);
    private final StubConnector dealerStub = new StubConnector(DEALER);
    private final MarketConnector client = rfq.record(clientStub, RfqTape.Role.CLIENT, () -> clock);
    private final MarketConnector dealer = rfq.record(dealerStub, RfqTape.Role.DEALER, () -> clock);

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

    // ---- helpers ------------------------------------------------------------

    private QuoteReqId request(final Side side) {
        return client.requestQuote(new RfqRequest(SYMBOL, side, 5L));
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
        public MarketConnectorState state() {
            return MarketConnectorState.READY;
        }

        @Override
        public AgentId agentId() {
            return id;
        }
    }
}

package com.soliscode.simulator.integration.test.topologya;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

import org.awaitility.Awaitility;
import org.awaitility.core.ConditionFactory;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteRequestRejectEvent;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.connector.ArtioMarketConnector;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RFQ over FIX 4.4 against the embedded market (T-0087, F-003 R-23,
 * AC-52): a requester's request reaches the dealers, their quotes are
 * shown to it under the market's ids, revised and withdrawn, a dealer
 * declines, a request no dealer answers expires, an unknown symbol is
 * refused, an acceptance sent as FIX 4.4 has it trades, and a pass ends
 * the request (release 0.1.27, soliscode/soliscode-market#351, #352).
 */
final class RfqConnectorSmokeTest {

    private static final String BOND = TopologyAFixture.RFQ_INSTRUMENT;
    private static final long SIZE = 5_000_000L;
    /** 99.5 on a tick of 1/256. */
    private static final long OFFER = 25_472L;
    /** The market's window, long enough to quote and answer in, short enough for an expiry to come soon. */
    private static final String WINDOW_SECONDS = "4";

    private @Nullable TopologyAFixture fixture;
    private RfqProbeAgent requester;
    private RfqProbeAgent dealerA;
    private RfqProbeAgent dealerB;
    private ArtioMarketConnector requesterConnector;
    private ArtioMarketConnector dealerAConnector;
    private ArtioMarketConnector dealerBConnector;

    @BeforeEach
    void setUp() {
        fixture = TopologyAFixture.start(
                "--market.rfq.enabled=true",
                "--market.rfq.quote-window.timer-seconds=" + WINDOW_SECONDS,
                "--market.rfq.execution-mode=EXPLICIT",
                "--market.rfq.anonymization.strategy=ANONYMOUS",
                "--market.rfq.quote-type.default-value=TRADEABLE",
                // With quotes, a request outlives its window until the requester chooses, or this passes.
                "--market.rfq.selection-timeout-seconds=2",
                "--market.rfq.done-away-notification=true");
        requesterConnector = fixture().connector(1);
        dealerAConnector = fixture().connector(2);
        dealerBConnector = fixture().connector(3);
        requester = probe(1);
        dealerA = probe(2);
        dealerB = probe(3);
    }

    @AfterEach
    void tearDown() {
        final TopologyAFixture f = fixture;
        if (f == null) {
            return;
        }
        try {
            assertThat(f.inboundDecodeFailures()).as("inbound messages that failed to decode").isZero();
        } finally {
            f.close();
        }
    }

    @Test
    void aRequestReachesTheDealersAndTheirQuotesAreShownRevisedAndWithdrawn() {
        final QuoteReqId request = requesterConnector.requestQuote(new RfqRequest(BOND, Side.BUY, SIZE));

        await("the request acknowledged").until(() -> requester.first(QuoteStatusEvent.class,
                s -> request.equals(s.request()) && s.status() == QuoteStatusEvent.Status.ACCEPTED).isPresent());
        final QuoteRequestEvent invitation = await("the invitation to dealer A").until(
                () -> dealerA.first(QuoteRequestEvent.class, q -> BOND.equals(q.instrument())).orElse(null),
                Objects::nonNull);
        await("the invitation to dealer B").until(
                () -> dealerB.first(QuoteRequestEvent.class, q -> BOND.equals(q.instrument())).isPresent());
        assertThat(invitation.side()).isEqualTo(Side.BUY);
        assertThat(invitation.quantity()).isEqualTo(SIZE);
        assertThat(invitation.request()).as("the market's own id, not the requester's").isNotEqualTo(request);

        final QuoteId first = dealerAConnector.sendQuote(new DealerQuote(invitation.request(), BOND, Side.BUY, OFFER,
                SIZE));
        await("dealer A's quote acknowledged").until(() -> dealerA.first(QuoteStatusEvent.class,
                s -> first.equals(s.quote()) && s.status() == QuoteStatusEvent.Status.ACCEPTED).isPresent());
        final QuoteEvent shown = await("dealer A's quote shown").until(
                () -> requester.first(QuoteEvent.class, q -> request.equals(q.request())).orElse(null),
                Objects::nonNull);
        assertThat(shown.offerPriceTicks()).isEqualTo(OFFER);
        assertThat(shown.quote()).as("the market's own id, not the dealer's").isNotEqualTo(first);

        final QuoteId revision = dealerAConnector.sendQuote(new DealerQuote(invitation.request(), BOND, Side.BUY,
                OFFER - 1, SIZE));
        final QuoteEvent revised = await("the revision shown").until(() -> requester.first(QuoteEvent.class,
                q -> q.offerPriceTicks() == OFFER - 1).orElse(null), Objects::nonNull);
        assertThat(revised.quote()).as("a new id for the revision").isNotEqualTo(shown.quote());
        assertThat(revision).isNotEqualTo(first);
        await("the first quote reported removed").until(() -> requester.first(QuoteStatusEvent.class,
                s -> shown.quote().equals(s.quote())
                        && s.status() == QuoteStatusEvent.Status.REMOVED_FROM_MARKET).isPresent());

        final QuoteRequestEvent invitationB = dealerB.first(QuoteRequestEvent.class, q -> true).orElseThrow();
        final QuoteId quoteB = dealerBConnector.sendQuote(new DealerQuote(invitationB.request(), BOND, Side.BUY,
                OFFER + 2, SIZE));
        final QuoteEvent shownB = await("dealer B's quote shown").until(() -> requester.first(QuoteEvent.class,
                q -> q.offerPriceTicks() == OFFER + 2).orElse(null), Objects::nonNull);
        dealerBConnector.withdrawQuote(invitationB.request(), quoteB, BOND);
        await("the withdrawal confirmed to dealer B").until(() -> dealerB.first(QuoteStatusEvent.class,
                s -> quoteB.equals(s.quote()) && s.status() == QuoteStatusEvent.Status.CANCELED_FOR_SYMBOL)
                .isPresent());
        await("the withdrawal reported to the requester").until(() -> requester.first(QuoteStatusEvent.class,
                s -> shownB.quote().equals(s.quote())
                        && s.status() == QuoteStatusEvent.Status.REMOVED_FROM_MARKET).isPresent());
        assertThat(businessRejects()).isEmpty();
    }

    @Test
    void aRequestNoDealerAnswersExpiresAndOneEveryDealerDeclinesEnds() {
        final QuoteReqId unanswered = requesterConnector.requestQuote(new RfqRequest(BOND, Side.SELL, SIZE));
        await("the unanswered request ended").atMost(Duration.ofSeconds(20)).until(() -> requester.first(
                QuoteStatusEvent.class, s -> unanswered.equals(s.request())
                        && s.status() == QuoteStatusEvent.Status.EXPIRED).isPresent());

        final QuoteReqId declined = requesterConnector.requestQuote(new RfqRequest(BOND, Side.SELL, SIZE));
        final QuoteRequestEvent toA = await("the second invitation to A").until(() -> dealerA.first(
                QuoteRequestEvent.class, q -> !q.request().equals(firstInvitation(dealerA))).orElse(null),
                Objects::nonNull);
        final QuoteRequestEvent toB = await("the second invitation to B").until(() -> dealerB.first(
                QuoteRequestEvent.class, q -> !q.request().equals(firstInvitation(dealerB))).orElse(null),
                Objects::nonNull);
        final long declinedAt = System.nanoTime();
        dealerAConnector.declineRequest(toA.request(), BOND);
        dealerBConnector.declineRequest(toB.request(), BOND);
        await("the declined request ended").atMost(Duration.ofSeconds(20)).until(() -> requester.first(
                QuoteStatusEvent.class, s -> declined.equals(s.request())
                        && s.status() == QuoteStatusEvent.Status.EXPIRED).isPresent());
        // Ended by the declines, not by its window, which would take the whole of it.
        assertThat(Duration.ofNanos(System.nanoTime() - declinedAt))
                .isLessThan(Duration.ofSeconds(Long.parseLong(WINDOW_SECONDS)).dividedBy(2));
        assertThat(businessRejects()).isEmpty();
    }

    @Test
    void aRequestForAnUnknownSymbolIsRefused() {
        final QuoteReqId request = requesterConnector.requestQuote(new RfqRequest("NOSUCH", Side.BUY, SIZE));

        final QuoteRequestRejectEvent refused = await("the refusal").until(() -> requester.first(
                QuoteRequestRejectEvent.class, r -> request.equals(r.request())).orElse(null), Objects::nonNull);
        assertThat(refused.reason()).as("Unknown Symbol").isEqualTo(1);
    }

    /** An acceptance sent as FIX 4.4 has it, naming the market's quote and no QuoteReqID (release 0.1.27). */
    @Test
    void anAcceptanceTradesBothSidesAtTheQuotedPriceAndTheOtherDealerIsToldDoneAway() {
        final QuoteReqId request = requesterConnector.requestQuote(new RfqRequest(BOND, Side.BUY, SIZE));
        final QuoteRequestEvent toA = await("the invitation to A").until(() -> dealerA.first(
                QuoteRequestEvent.class, q -> true).orElse(null), Objects::nonNull);
        final QuoteRequestEvent toB = await("the invitation to B").until(() -> dealerB.first(
                QuoteRequestEvent.class, q -> true).orElse(null), Objects::nonNull);
        final QuoteId quoteA = dealerAConnector.sendQuote(new DealerQuote(toA.request(), BOND, Side.BUY, OFFER, SIZE));
        final QuoteId quoteB = dealerBConnector.sendQuote(new DealerQuote(toB.request(), BOND, Side.BUY, OFFER + 3,
                SIZE));
        final QuoteEvent best = await("dealer A's quote shown").until(() -> requester.first(QuoteEvent.class,
                q -> request.equals(q.request()) && q.offerPriceTicks() == OFFER).orElse(null), Objects::nonNull);
        await("dealer B's quote shown").until(() -> requester.first(QuoteEvent.class,
                q -> q.offerPriceTicks() == OFFER + 3).isPresent());

        final String acceptance = requesterConnector.acceptQuote(
                new QuoteAcceptance(best.quote(), BOND, Side.BUY, SIZE)).value();

        final ExecutionReportEvent bought = await("the requester's fill").until(() -> requester.first(
                ExecutionReportEvent.class, r -> r.execType() == ExecType.TRADE).orElse(null), Objects::nonNull);
        assertThat(bought.clOrdId().value()).as("under its QuoteRespID").isEqualTo(acceptance);
        assertThat(bought.previouslyQuoted()).isTrue();
        assertThat(bought.side()).isEqualTo(Side.BUY);
        assertThat(bought.cumQty()).isEqualTo(SIZE);
        assertThat(bought.lastPriceTicks()).isEqualTo(OFFER);
        final ExecutionReportEvent sold = await("dealer A's fill").until(() -> dealerA.first(
                ExecutionReportEvent.class, r -> r.execType() == ExecType.TRADE).orElse(null), Objects::nonNull);
        assertThat(sold.clOrdId().value()).as("under its QuoteID").isEqualTo(quoteA.value());
        assertThat(sold.previouslyQuoted()).isTrue();
        assertThat(sold.side()).isEqualTo(Side.SELL);
        assertThat(sold.lastPriceTicks()).isEqualTo(OFFER);
        final QuoteResponseEvent doneAway = await("dealer B told done away").until(() -> dealerB.first(
                QuoteResponseEvent.class, r -> quoteB.equals(r.quote())).orElse(null), Objects::nonNull);
        assertThat(doneAway.responseType()).isEqualTo(QuoteResponseEvent.ResponseType.DONE_AWAY);
        assertThat(businessRejects()).isEmpty();
    }

    /** A pass sent as FIX 4.4 has it, naming a quote shown (release 0.1.27). */
    @Test
    void aPassEndsTheRequestAndTheDealerIsToldSo() {
        final QuoteReqId request = requesterConnector.requestQuote(new RfqRequest(BOND, Side.SELL, SIZE));
        final QuoteRequestEvent toA = await("the invitation to A").until(() -> dealerA.first(
                QuoteRequestEvent.class, q -> true).orElse(null), Objects::nonNull);
        final QuoteId bid = dealerAConnector.sendQuote(new DealerQuote(toA.request(), BOND, Side.SELL, OFFER, SIZE));
        final QuoteEvent shown = await("the quote shown").until(() -> requester.first(QuoteEvent.class,
                q -> request.equals(q.request())).orElse(null), Objects::nonNull);

        requesterConnector.passQuote(shown.quote(), BOND);

        await("the request ended, passed").until(() -> requester.first(QuoteStatusEvent.class,
                s -> request.equals(s.request()) && s.status() == QuoteStatusEvent.Status.CANCELED_ALL).isPresent());
        final QuoteResponseEvent told = await("dealer A told").until(() -> dealerA.first(QuoteResponseEvent.class,
                r -> bid.equals(r.quote())).orElse(null), Objects::nonNull);
        assertThat(told.responseType()).isEqualTo(QuoteResponseEvent.ResponseType.PASS);
        assertThat(requester.all(ExecutionReportEvent.class)).noneMatch(r -> r.execType() == ExecType.TRADE);
        assertThat(businessRejects()).isEmpty();
    }

    // ---- helpers ------------------------------------------------------------

    private RfqProbeAgent probe(final int n) {
        final RfqProbeAgent agent = new RfqProbeAgent(new AgentId("SIM_AGENT" + n));
        fixture().register(agent);
        return agent;
    }

    private static QuoteReqId firstInvitation(final RfqProbeAgent dealer) {
        return dealer.first(QuoteRequestEvent.class, q -> true).orElseThrow().request();
    }

    private List<Event> businessRejects() {
        return List.of(requester, dealerA, dealerB).stream()
                .flatMap(a -> a.all(BusinessRejectEvent.class).stream())
                .map(Event.class::cast)
                .toList();
    }

    private static ConditionFactory await(final String what) {
        return Awaitility.await(what).atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(50));
    }

    private TopologyAFixture fixture() {
        return Objects.requireNonNull(fixture, "fixture not started");
    }
}

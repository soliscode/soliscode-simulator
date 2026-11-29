/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.awaitility.Awaitility;
import org.awaitility.core.ConditionFactory;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteRequestRejectEvent;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.SessionStateEvent;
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
 * A status request is answered with what is open, and after a drop of a
 * dealer's sessions with its withdrawn quote (T-0131, F-003 AC-55,
 * release 0.1.28).
 */
final class RfqConnectorSmokeTest {

    private static final String BOND = TopologyAFixture.RFQ_INSTRUMENT;
    private static final String SECOND = TopologyAFixture.RFQ_SECOND_INSTRUMENT;
    private static final String THIRD = TopologyAFixture.RFQ_THIRD_INSTRUMENT;
    /** 99.25 on a tick of 1/256, a dealer's bid. */
    private static final long BID = 25_408L;
    private static final long SIZE = 5_000_000L;
    /** 99.5 on a tick of 1/256. */
    private static final long OFFER = 25_472L;
    /** The market's window, long enough to quote and answer in, short enough for an expiry to come soon. */
    private static final String WINDOW_SECONDS = "4";
    /** A window far longer than a reconnect's back-off and an answer (T-0131). */
    private static final String LONG_WINDOW_SECONDS = "30";

    private @Nullable TopologyAFixture fixture;
    private RfqProbeAgent requester;
    private RfqProbeAgent dealerA;
    private RfqProbeAgent dealerB;
    private ArtioMarketConnector requesterConnector;
    private ArtioMarketConnector dealerAConnector;
    private ArtioMarketConnector dealerBConnector;

    /** Start the market with a quote window of the given length, and the three probes on it. */
    private void start(final String windowSeconds, final String... extra) {
        final List<String> args = new ArrayList<>(List.of(
                "--market.rfq.enabled=true",
                // Release 0.1.29 checks RFQ trades against the risk limits (its T-0308): the fixture's position
                // and quantity limits, sized for the stock smokes, would refuse a bond trade of millions.
                "--market.risk.max-net-long-position=0",
                "--market.risk.max-net-short-position=0",
                "--market.risk.max-gross-position=0",
                "--market.risk.max-daily-qty=0",
                "--market.rfq.quote-window.timer-seconds=" + windowSeconds,
                "--market.rfq.execution-mode=EXPLICIT",
                "--market.rfq.anonymization.strategy=ANONYMOUS",
                "--market.rfq.quote-type.default-value=TRADEABLE",
                // With quotes, a request outlives its window until the requester chooses, or this passes.
                "--market.rfq.selection-timeout-seconds=2",
                "--market.rfq.dealer-feedback=TRADED_AWAY"));
        // A test's own disclosure model replaces the default: Spring would join two values of one option.
        for (final String e : extra) {
            if (e.startsWith("--market.rfq.anonymization.strategy=")) {
                args.remove("--market.rfq.anonymization.strategy=ANONYMOUS");
            }
        }
        args.addAll(List.of(extra));
        fixture = TopologyAFixture.start(args.toArray(String[]::new));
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
        start(WINDOW_SECONDS);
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

        final QuoteRequestEvent invitationB = dealerB.first(QuoteRequestEvent.class, _ -> true).orElseThrow();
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
        start(WINDOW_SECONDS);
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
        start(WINDOW_SECONDS);
        final QuoteReqId request = requesterConnector.requestQuote(new RfqRequest("NOSUCH", Side.BUY, SIZE));

        final QuoteRequestRejectEvent refused = await("the refusal").until(() -> requester.first(
                QuoteRequestRejectEvent.class, r -> request.equals(r.request())).orElse(null), Objects::nonNull);
        assertThat(refused.reason()).as("Unknown Symbol").isEqualTo(1);
    }

    /** An acceptance sent as FIX 4.4 has it, naming the market's quote and no QuoteReqID (release 0.1.27). */
    @Test
    void anAcceptanceTradesBothSidesAtTheQuotedPriceAndTheOtherDealerIsToldDoneAway() {
        start(WINDOW_SECONDS);
        final QuoteReqId request = requesterConnector.requestQuote(new RfqRequest(BOND, Side.BUY, SIZE));
        final QuoteRequestEvent toA = await("the invitation to A").until(() -> dealerA.first(
                QuoteRequestEvent.class, q -> true).orElse(null), Objects::nonNull);
        final QuoteRequestEvent toB = await("the invitation to B").until(() -> dealerB.first(
                QuoteRequestEvent.class, _ -> true).orElse(null), Objects::nonNull);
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

    /**
     * AC-66 (T-0124, F-003 R-28): against release 0.1.32, a request without a side reaches the dealers without
     * one; a two-way quote is shown with both prices, a one-way quote to it refused; a hit trades at the bid as
     * a sell, and a second request lifted trades at the offer as a buy, each side's fill its own.
     */
    @Test
    void aTwoWayRequestIsQuotedOnBothSidesAndTradesOnTheSideTheRequesterTakes() {
        start(WINDOW_SECONDS);
        final QuoteReqId request = requesterConnector.requestQuote(RfqRequest.twoWay(BOND, SIZE, List.of()));
        final QuoteRequestEvent toA = await("the invitation to A").until(() -> dealerA.first(
                QuoteRequestEvent.class, q -> true).orElse(null), Objects::nonNull);
        final QuoteRequestEvent toB = await("the invitation to B").until(() -> dealerB.first(
                QuoteRequestEvent.class, _ -> true).orElse(null), Objects::nonNull);
        assertThat(toA.side()).as("a two-way invitation has no side").isNull();
        assertThat(toA.quantity()).isEqualTo(SIZE);

        final QuoteId quoteA = dealerAConnector.sendQuote(DealerQuote.twoWay(toA.request(), BOND, BID, OFFER, SIZE));
        final QuoteId oneSided = dealerBConnector.sendQuote(new DealerQuote(toB.request(), BOND, Side.BUY, OFFER - 1,
                SIZE));
        await("dealer B's one-way quote refused").until(() -> dealerB.first(QuoteStatusEvent.class,
                s -> oneSided.equals(s.quote()) && s.status() == QuoteStatusEvent.Status.REJECTED).isPresent());
        final QuoteEvent shown = await("dealer A's quote shown").until(() -> requester.first(QuoteEvent.class,
                q -> request.equals(q.request())).orElse(null), Objects::nonNull);
        assertThat(shown.bidPriceTicks()).isEqualTo(BID);
        assertThat(shown.offerPriceTicks()).isEqualTo(OFFER);

        final String hit = requesterConnector.acceptQuote(new QuoteAcceptance(shown.quote(), BOND, Side.SELL, SIZE))
                .value();
        final ExecutionReportEvent sold = await("the requester's fill").until(() -> requester.first(
                ExecutionReportEvent.class, r -> hit.equals(r.clOrdId().value()) && r.execType() == ExecType.TRADE)
                .orElse(null), Objects::nonNull);
        assertThat(sold.side()).isEqualTo(Side.SELL);
        assertThat(sold.lastPriceTicks()).as("hitting the bid").isEqualTo(BID);
        final ExecutionReportEvent bought = await("dealer A's fill").until(() -> dealerA.first(
                ExecutionReportEvent.class, r -> quoteA.value().equals(r.clOrdId().value())
                        && r.execType() == ExecType.TRADE).orElse(null), Objects::nonNull);
        assertThat(bought.side()).isEqualTo(Side.BUY);
        assertThat(bought.lastPriceTicks()).isEqualTo(BID);

        // A second request, lifted.
        final QuoteReqId again = await("the next request").until(() -> {
            try {
                return requesterConnector.requestQuote(RfqRequest.twoWay(BOND, SIZE, List.of()));
            } catch (final RuntimeException _) {
                return null;
            }
        }, Objects::nonNull);
        final QuoteRequestEvent next = await("the second invitation to A").until(() -> dealerA.all(
                QuoteRequestEvent.class).stream().filter(q -> !q.request().equals(toA.request())).findFirst()
                .orElse(null), Objects::nonNull);
        final QuoteId quoteA2 = dealerAConnector.sendQuote(DealerQuote.twoWay(next.request(), BOND, BID, OFFER,
                SIZE));
        final QuoteEvent shownAgain = await("the second quote shown").until(() -> requester.first(QuoteEvent.class,
                q -> again.equals(q.request())).orElse(null), Objects::nonNull);
        final String lift = requesterConnector.acceptQuote(new QuoteAcceptance(shownAgain.quote(), BOND, Side.BUY,
                SIZE)).value();
        final ExecutionReportEvent lifted = await("the requester's second fill").until(() -> requester.first(
                ExecutionReportEvent.class, r -> lift.equals(r.clOrdId().value()) && r.execType() == ExecType.TRADE)
                .orElse(null), Objects::nonNull);
        assertThat(lifted.side()).isEqualTo(Side.BUY);
        assertThat(lifted.lastPriceTicks()).as("lifting the offer").isEqualTo(OFFER);
        final ExecutionReportEvent soldByA = await("dealer A's second fill").until(() -> dealerA.first(
                ExecutionReportEvent.class, r -> quoteA2.value().equals(r.clOrdId().value())
                        && r.execType() == ExecType.TRADE).orElse(null), Objects::nonNull);
        assertThat(soldByA.side()).isEqualTo(Side.SELL);
        assertThat(businessRejects()).isEmpty();
    }

    /** A pass sent as FIX 4.4 has it, naming a quote shown (release 0.1.27). */
    @Test
    void aPassEndsTheRequestAndTheDealerIsToldSo() {
        start(WINDOW_SECONDS);
        final QuoteReqId request = requesterConnector.requestQuote(new RfqRequest(BOND, Side.SELL, SIZE));
        final QuoteRequestEvent toA = await("the invitation to A").until(() -> dealerA.first(
                QuoteRequestEvent.class, _ -> true).orElse(null), Objects::nonNull);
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

    /**
     * F-003 AC-55 (T-0131, release 0.1.28): a requester asking where its
     * request stands is told of the request (0, no price) and of each live
     * quote with its price, under its own QuoteStatusReqID; an instrument
     * with nothing of the session's open answers 9.
     */
    @Test
    void aStatusRequestReportsTheOpenRequestAndEachLiveQuoteAndNothingOpenIsNotFound() {
        start(LONG_WINDOW_SECONDS);
        final QuoteStatusReqId nothing = requesterConnector.requestQuoteStatus(BOND);
        final QuoteStatusEvent notFound = await("the answer about nothing open").until(() -> requester.first(
                QuoteStatusEvent.class, s -> nothing.equals(s.statusRequest())).orElse(null), Objects::nonNull);
        assertThat(notFound.status()).as("%s", notFound).isEqualTo(QuoteStatusEvent.Status.QUOTE_NOT_FOUND);
        assertThat(notFound.hasPrice()).isFalse();

        final QuoteReqId request = requesterConnector.requestQuote(new RfqRequest(BOND, Side.BUY, SIZE));
        final QuoteRequestEvent toA = await("the invitation to A").until(() -> dealerA.first(
                QuoteRequestEvent.class, q -> true).orElse(null), Objects::nonNull);
        await("the invitation to B").until(() -> dealerB.first(QuoteRequestEvent.class, _ -> true).isPresent());
        final QuoteId quoteA = dealerAConnector.sendQuote(new DealerQuote(toA.request(), BOND, Side.BUY, OFFER,
                SIZE));
        final QuoteEvent shown = await("dealer A's quote shown").until(() -> requester.first(QuoteEvent.class,
                q -> request.equals(q.request())).orElse(null), Objects::nonNull);

        final QuoteStatusReqId asked = requesterConnector.requestQuoteStatus(BOND);
        final QuoteStatusEvent aboutRequest = await("the answer about the request").until(() -> requester.first(
                QuoteStatusEvent.class, s -> asked.equals(s.statusRequest())
                        && !shown.quote().equals(s.quote())).orElse(null), Objects::nonNull);
        final QuoteStatusEvent aboutQuote = await("the answer about the quote").until(() -> requester.first(
                QuoteStatusEvent.class, s -> asked.equals(s.statusRequest())
                        && shown.quote().equals(s.quote())).orElse(null), Objects::nonNull);
        assertThat(aboutRequest.request()).as("%s", aboutRequest).isEqualTo(request);
        assertThat(aboutRequest.status()).isEqualTo(QuoteStatusEvent.Status.ACCEPTED);
        assertThat(aboutRequest.hasPrice()).as("the request has no price").isFalse();
        assertThat(aboutQuote.request()).as("%s", aboutQuote).isEqualTo(request);
        assertThat(aboutQuote.status()).isEqualTo(QuoteStatusEvent.Status.ACCEPTED);
        assertThat(aboutQuote.offerPriceTicks()).isEqualTo(OFFER);
        assertThat(aboutQuote.offerSize()).isEqualTo(SIZE);
        assertThat(answersTo(requester, asked)).as("one report each, the request and the quote").hasSize(2);
        assertThat(shown.quote()).as("the market's id, not the dealer's").isNotEqualTo(quoteA);
        assertThat(businessRejects()).isEmpty();
    }

    /**
     * F-003 AC-55 (T-0131, release 0.1.28): {@code dropConnection()} drops
     * a dealer's sessions with its quote live and dealer B still in the
     * request; the connector reconnects to READY with {@code
     * orderEntryReconnected}, and the dealer asking is told of the
     * invitation (0) and of its withdrawn quote (6).
     */
    @Test
    void afterADropTheDealerIsToldItsInvitationIsOpenAndItsQuoteWithdrawn() {
        start(LONG_WINDOW_SECONDS);
        final QuoteReqId request = requesterConnector.requestQuote(new RfqRequest(BOND, Side.BUY, SIZE));
        final QuoteRequestEvent toA = await("the invitation to A").until(() -> dealerA.first(
                QuoteRequestEvent.class, q -> true).orElse(null), Objects::nonNull);
        await("the invitation to B").until(() -> dealerB.first(QuoteRequestEvent.class, _ -> true).isPresent());
        final QuoteId quoteA = dealerAConnector.sendQuote(new DealerQuote(toA.request(), BOND, Side.BUY, OFFER,
                SIZE));
        final QuoteEvent shown = await("dealer A's quote shown").until(() -> requester.first(QuoteEvent.class,
                q -> request.equals(q.request())).orElse(null), Objects::nonNull);
        assertThat(dealerA.all(SessionStateEvent.class)).as("no reconnect before the drop")
                .noneMatch(SessionStateEvent::orderEntryReconnected);

        assertThat(dealerAConnector.dropConnection()).as("dropped while READY").isTrue();

        await("the requester told the quote is withdrawn").until(() -> requester.first(QuoteStatusEvent.class,
                s -> shown.quote().equals(s.quote())
                        && s.status() == QuoteStatusEvent.Status.REMOVED_FROM_MARKET).isPresent());
        final SessionStateEvent back = Awaitility.await("dealer A READY again, order entry reconnected")
                .atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(50))
                .until(() -> dealerA.first(SessionStateEvent.class, SessionStateEvent::orderEntryReconnected)
                        .orElse(null), Objects::nonNull);
        assertThat(back.newState()).isEqualTo(MarketConnectorState.READY.name());
        assertThat(dealerA.all(SessionStateEvent.class)).extracting(SessionStateEvent::newState)
                .as("the states dealer A was told").contains(MarketConnectorState.DEGRADED.name());
        assertThat(dealerAConnector.state()).isEqualTo(MarketConnectorState.READY);

        final QuoteStatusReqId asked = dealerAConnector.requestQuoteStatus(BOND);
        final QuoteStatusEvent aboutInvitation = await("the answer about the invitation").until(() -> dealerA
                .first(QuoteStatusEvent.class, s -> asked.equals(s.statusRequest())
                        && !quoteA.equals(s.quote())).orElse(null), Objects::nonNull);
        final QuoteStatusEvent aboutQuote = await("the answer about its quote").until(() -> dealerA.first(
                QuoteStatusEvent.class, s -> asked.equals(s.statusRequest()) && quoteA.equals(s.quote()))
                .orElse(null), Objects::nonNull);
        assertThat(aboutInvitation.request()).as("%s", aboutInvitation).isEqualTo(toA.request());
        assertThat(aboutInvitation.status()).isEqualTo(QuoteStatusEvent.Status.ACCEPTED);
        assertThat(aboutQuote.request()).as("%s", aboutQuote).isEqualTo(toA.request());
        assertThat(aboutQuote.status()).isEqualTo(QuoteStatusEvent.Status.REMOVED_FROM_MARKET);
        assertThat(aboutQuote.offerPriceTicks()).as("the withdrawn quote's price").isEqualTo(OFFER);
        assertThat(answersTo(dealerA, asked)).as("one report each, the invitation and the quote").hasSize(2);
        assertThat(businessRejects()).isEmpty();
    }

    // ---- named dealers (T-0122, F-003 R-27, AC-63) -----------------------------

    @Test
    void aRequestInvitesOnlyTheDealersItNamesAndEachQuoteNamesItsDealer() {
        start(WINDOW_SECONDS, "--market.rfq.anonymization.strategy=FULL_DISCLOSURE",
                "--market.rfq.list.invitation=WHOLE_LIST", "--market.rfq.list.max-lines=40");
        fixture().connector(4);
        final RfqProbeAgent dealerC = probe(4);
        // The fixture's firms: SIM_AGENTn is firm 9 + n, so dealers A and B are 11 and 12, dealer C 13.
        final String firmA = Integer.toString(TopologyAFixture.AGENT1_FIRM_ID + 1);
        final String firmB = Integer.toString(TopologyAFixture.AGENT1_FIRM_ID + 2);

        final QuoteReqId request = requesterConnector.requestQuote(new RfqRequest(BOND, Side.BUY, SIZE,
                List.of(firmA, firmB)));
        await("the request acknowledged").until(() -> requester.first(QuoteStatusEvent.class,
                s -> request.equals(s.request()) && s.status() == QuoteStatusEvent.Status.ACCEPTED).isPresent());
        final QuoteReqId invitation = await("the invitation to dealer A").until(
                () -> dealerA.first(QuoteRequestEvent.class, q -> BOND.equals(q.instrument())).orElse(null),
                Objects::nonNull).request();
        final QuoteReqId toB = await("the invitation to dealer B").until(
                () -> dealerB.first(QuoteRequestEvent.class, q -> BOND.equals(q.instrument())).orElse(null),
                Objects::nonNull).request();
        dealerAConnector.sendQuote(new DealerQuote(invitation, BOND, Side.BUY, OFFER, SIZE));
        dealerBConnector.sendQuote(new DealerQuote(toB, BOND, Side.BUY, OFFER + 1, SIZE));
        await("both quotes shown").until(() -> requester.all(QuoteEvent.class).stream()
                .filter(q -> request.equals(q.request())).count() == 2);
        assertThat(requester.all(QuoteEvent.class)).filteredOn(q -> request.equals(q.request()))
                .extracting(QuoteEvent::dealer).containsExactlyInAnyOrder(firmA, firmB);
        assertThat(dealerC.all(QuoteRequestEvent.class)).as("dealer C, not named, is not invited").isEmpty();

        // A list naming dealer A alone invites only it.
        final int beforeB = dealerB.all(QuoteRequestEvent.class).size();
        final QuoteReqId list = requesterConnector.requestQuoteList(List.of(
                new RfqRequest(SECOND, Side.BUY, SIZE, List.of(firmA)),
                new RfqRequest(THIRD, Side.SELL, SIZE, List.of(firmA))));
        await("the list's lines acknowledged").until(() -> requester.all(QuoteStatusEvent.class).stream()
                .filter(s -> list.equals(s.request()) && s.status() == QuoteStatusEvent.Status.ACCEPTED).count() == 2);
        await("dealer A invited to the list").until(() -> dealerA.all(QuoteRequestEvent.class).stream()
                .filter(q -> SECOND.equals(q.instrument()) || THIRD.equals(q.instrument())).count() == 2);
        assertThat(dealerB.all(QuoteRequestEvent.class)).as("dealer B, not named on the list").hasSize(beforeB);
        assertThat(dealerC.all(QuoteRequestEvent.class)).isEmpty();
    }

    // ---- lists (T-0119, F-003 R-26, AC-60) -------------------------------------

    @Test
    void aListIsInvitedWholeQuotedLineByLineAndEachLineTradesPassesOrExpiresOnItsOwn() {
        start(WINDOW_SECONDS, "--market.rfq.list.invitation=WHOLE_LIST", "--market.rfq.list.max-lines=40");
        final QuoteReqId list = requesterConnector.requestQuoteList(List.of(new RfqRequest(BOND, Side.BUY, SIZE),
                new RfqRequest(SECOND, Side.SELL, SIZE), new RfqRequest(THIRD, Side.BUY, SIZE)));

        // Each line acknowledged under the list's id and its instrument.
        await("every line acknowledged").until(() -> Set.of(BOND, SECOND, THIRD).equals(
                requester.all(QuoteStatusEvent.class).stream()
                        .filter(s -> list.equals(s.request()) && s.status() == QuoteStatusEvent.Status.ACCEPTED)
                        .map(QuoteStatusEvent::instrument).collect(Collectors.toSet())));
        // One invitation to each dealer, delivered as three lines on one list.
        final List<QuoteRequestEvent> toA = await("the list to A").until(
                () -> dealerA.all(QuoteRequestEvent.class), lines -> lines.size() == 3);
        await("the list to B").until(() -> dealerB.all(QuoteRequestEvent.class), lines -> lines.size() == 3);
        assertThat(toA).extracting(QuoteRequestEvent::instrument).containsExactly(BOND, SECOND, THIRD);
        assertThat(toA).extracting(QuoteRequestEvent::list).containsOnly(toA.get(0).request().value());
        final QuoteReqId invitedA = toA.get(0).request();
        final QuoteReqId invitedB = firstInvitation(dealerB);

        // Both dealers quote BOND and SECOND; nobody quotes THIRD; each passes on THIRD.
        final QuoteId bondA = dealerAConnector.sendQuote(new DealerQuote(invitedA, BOND, Side.BUY, OFFER, SIZE));
        dealerBConnector.sendQuote(new DealerQuote(invitedB, BOND, Side.BUY, OFFER + 2, SIZE));
        dealerAConnector.sendQuote(new DealerQuote(invitedA, SECOND, Side.SELL, BID, SIZE));
        dealerBConnector.sendQuote(new DealerQuote(invitedB, SECOND, Side.SELL, BID - 2, SIZE));
        dealerAConnector.declineRequest(invitedA, THIRD);
        dealerBConnector.declineRequest(invitedB, THIRD);

        final QuoteEvent bestBond = await("BOND's best quote shown").until(() -> requester.first(QuoteEvent.class,
                q -> list.equals(q.request()) && BOND.equals(q.instrument()) && q.offerPriceTicks() == OFFER)
                .orElse(null), Objects::nonNull);
        final QuoteEvent secondShown = await("a quote on SECOND shown").until(() -> requester.first(QuoteEvent.class,
                q -> list.equals(q.request()) && SECOND.equals(q.instrument())).orElse(null), Objects::nonNull);

        // BOND's line traded with A; SECOND's passed on; THIRD's, quoted by nobody, ends.
        final ClOrdId acceptance = requesterConnector.acceptQuote(new QuoteAcceptance(bestBond.quote(), BOND,
                Side.BUY, SIZE));
        requesterConnector.passQuote(secondShown.quote(), SECOND);
        final ExecutionReportEvent bought = await("BOND's fill").until(() -> requester.first(
                ExecutionReportEvent.class, r -> r.execType() == ExecType.TRADE).orElse(null), Objects::nonNull);
        assertThat(bought.clOrdId()).isEqualTo(acceptance);
        assertThat(bought.instrument()).isEqualTo(BOND);
        assertThat(bought.lastPriceTicks()).isEqualTo(OFFER);
        final ExecutionReportEvent sold = await("A's fill").until(() -> dealerA.first(ExecutionReportEvent.class,
                r -> r.execType() == ExecType.TRADE).orElse(null), Objects::nonNull);
        assertThat(sold.clOrdId().value()).isEqualTo(bondA.value());
        await("THIRD's line ended").atMost(Duration.ofSeconds(20)).until(() -> requester.first(
                QuoteStatusEvent.class, s -> list.equals(s.request()) && THIRD.equals(s.instrument())
                        && endsALine(s.status())).isPresent());
        await("SECOND's line ended").until(() -> requester.first(QuoteStatusEvent.class,
                s -> list.equals(s.request()) && SECOND.equals(s.instrument()) && endsALine(s.status()))
                .isPresent());
        assertThat(requester.all(ExecutionReportEvent.class).stream().filter(r -> r.execType() == ExecType.TRADE))
                .as("only BOND's line traded").hasSize(1);
        assertThat(businessRejects()).isEmpty();
    }

    @Test
    void aListLongerThanTheMarketTakesIsRefusedWholeNamingEveryLine() {
        start(WINDOW_SECONDS, "--market.rfq.list.max-lines=2");
        final QuoteReqId list = requesterConnector.requestQuoteList(List.of(new RfqRequest(BOND, Side.BUY, SIZE),
                new RfqRequest(SECOND, Side.SELL, SIZE), new RfqRequest(THIRD, Side.BUY, SIZE)));

        final QuoteRequestRejectEvent refused = await("the refusal").until(() -> requester.first(
                QuoteRequestRejectEvent.class, r -> list.equals(r.request())).orElse(null), Objects::nonNull);
        assertThat(refused.instruments()).containsExactly(BOND, SECOND, THIRD);
        assertThat(requester.all(QuoteRequestRejectEvent.class)).as("one message for the whole list").hasSize(1);
        assertThat(dealerA.all(QuoteRequestEvent.class)).isEmpty();
    }

    @Test
    void invitedLineByLineEachLineReachesADealerAsASingleRequest() {
        start(WINDOW_SECONDS, "--market.rfq.list.invitation=PER_LINE");
        requesterConnector.requestQuoteList(List.of(new RfqRequest(BOND, Side.BUY, SIZE),
                new RfqRequest(SECOND, Side.SELL, SIZE)));

        final List<QuoteRequestEvent> toA = await("each line to A").until(
                () -> dealerA.all(QuoteRequestEvent.class), lines -> lines.size() == 2);
        assertThat(toA).extracting(QuoteRequestEvent::instrument).containsExactlyInAnyOrder(BOND, SECOND);
        assertThat(toA).extracting(QuoteRequestEvent::list).as("644 is not read").containsOnlyNulls();
        assertThat(toA.get(0).request()).isNotEqualTo(toA.get(1).request());
    }

    private static boolean endsALine(final QuoteStatusEvent.Status status) {
        return status == QuoteStatusEvent.Status.CANCELED_ALL || status == QuoteStatusEvent.Status.REMOVED_FROM_MARKET
                || status == QuoteStatusEvent.Status.EXPIRED;
    }

    /**
     * AC-74 (T-0129, F-003 R-31): against release 0.1.33, a request's window reaches the dealer as an {@code
     * ExpireTime} at its {@code TransactTime} plus the window, and as the time left of it; a quote's life is shown
     * to the requester as its {@code ValidUntilTime}, and when it passes both are told 297=7; a request no dealer
     * answers in its window is ended by the market.
     */
    @Test
    void aRequestsWindowAndAQuotesLifeAreTheMarketsTimers() {
        // The market's own window, 30 s, is far beyond the request's: what closes it is the request's.
        start(LONG_WINDOW_SECONDS);
        final long window = 2_000_000_000L;
        final QuoteReqId request = requesterConnector.requestQuote(
                new RfqRequest(BOND, Side.BUY, SIZE).withWindow(window));
        final QuoteRequestEvent invitation = await("the invitation to A").until(() -> dealerA.first(
                QuoteRequestEvent.class, q -> BOND.equals(q.instrument())).orElse(null), Objects::nonNull);
        final Instant expireTime = invitation.expireTime();
        assertThat(expireTime).isNotNull();
        // The close the market set, read on its clock: the request's window, not its own 30 s or the 120 s cap that a
        // time on another clock would have met.
        assertThat(invitation.windowNanos()).as("the time left of the window").isBetween(1L, window);

        final QuoteId quote = dealerAConnector.sendQuote(new DealerQuote(invitation.request(), BOND, Side.BUY, OFFER,
                SIZE).withLife(500_000_000L));
        final QuoteEvent shown = await("the quote shown").until(() -> requester.first(QuoteEvent.class,
                q -> request.equals(q.request())).orElse(null), Objects::nonNull);
        // Sent half a second after the request at most, on the market's clock: 500 ms on, before the window's end.
        assertThat(shown.validUntil()).as("its ValidUntilTime, half a second on").isNotNull()
                .isBetween(expireTime.minusMillis(window / 1_000_000L - 500L), expireTime);
        await("the dealer told its quote expired").until(() -> dealerA.first(QuoteStatusEvent.class,
                s -> quote.equals(s.quote()) && s.status() == QuoteStatusEvent.Status.EXPIRED).isPresent());
        await("the requester told the quote it was shown expired").until(() -> requester.first(
                QuoteStatusEvent.class, s -> shown.quote().equals(s.quote())
                        && s.status() == QuoteStatusEvent.Status.EXPIRED).isPresent());

        // A request no dealer answers: ended by the market at its window's end, not the market's 30 s.
        final QuoteReqId unanswered = await("the next request").until(() -> {
            try {
                return requesterConnector.requestQuote(new RfqRequest(SECOND, Side.SELL, SIZE).withWindow(window));
            } catch (final RuntimeException _) {
                return null;
            }
        }, Objects::nonNull);
        await("the unanswered request ended, well before the market's 30 s").atMost(Duration.ofSeconds(15))
                .until(() -> requester.first(QuoteStatusEvent.class, s -> unanswered.equals(s.request())
                        && s.status() == QuoteStatusEvent.Status.EXPIRED).isPresent());
        assertThat(businessRejects()).isEmpty();
    }
    // ---- helpers ------------------------------------------------------------

    private RfqProbeAgent probe(final int n) {
        final RfqProbeAgent agent = new RfqProbeAgent(new AgentId("SIM_AGENT" + n));
        fixture().register(agent);
        return agent;
    }

    private static List<QuoteStatusEvent> answersTo(final RfqProbeAgent agent, final QuoteStatusReqId asked) {
        return agent.all(QuoteStatusEvent.class).stream().filter(s -> asked.equals(s.statusRequest())).toList();
    }

    private static QuoteReqId firstInvitation(final RfqProbeAgent dealer) {
        return dealer.first(QuoteRequestEvent.class, _ -> true).orElseThrow().request();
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

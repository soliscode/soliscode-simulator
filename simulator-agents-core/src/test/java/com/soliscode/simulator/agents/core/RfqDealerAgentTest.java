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
import com.soliscode.simulator.agent.api.LifecycleState;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StopContext;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * {@link RfqDealerAgent} (T-0087, F-005 R-17, AC-20): how it answers an
 * invitation, prices it, revises and withdraws, and learns the outcome;
 * and after a reconnect of order entry, how it asks where its invitations
 * stand and settles each by the answers, in R-18's order (T-0131, F-005
 * R-18, AC-24). No market: the market's messages are fed in directly.
 */
final class RfqDealerAgentTest {

    private static final String BOND = "UST10Y";
    private static final String OTHER = "UST30Y";
    private static final double VALUE = 25_600.0;
    private static final long SIZE = 1_000L;
    private static final long LIMIT = 3_000L;
    private static final long SECOND = 1_000_000_000L;
    private static final long STATUS_WAIT = 5 * SECOND;

    private FakeConnector connector;
    private FakeKernel kernel;
    private RfqDealerAgent dealer;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        kernel = new FakeKernel();
        dealer = dealer(0.0, VALUE);
        observe(VALUE);
    }

    // ---- answering and pricing ---------------------------------------------

    @Test
    void itQuotesTheRequestersSideAfterItsDelayAtTheEstimateAndItsHalfSpread() {
        invite("R1", Side.BUY, SIZE);
        assertThat(connector.rfq("S")).isEmpty();
        assertThat(kernel.wakeupTags()).contains(RfqDealerAgent.quoteTag(new QuoteReqId("R1"), BOND));

        quoteDue("R1");

        final DealerQuote offer = lastQuote();
        assertThat(offer.request()).isEqualTo(new QuoteReqId("R1"));
        assertThat(offer.requesterSide()).isEqualTo(Side.BUY);
        assertThat(offer.priceTicks()).isEqualTo(25_602L);
        assertThat(offer.quantity()).isEqualTo(SIZE);
        assertThat(dealer.quoted()).isEqualTo(1L);

        invite("R2", Side.SELL, SIZE);
        quoteDue("R2");
        assertThat(lastQuote().priceTicks()).isEqualTo(25_598L);
    }

    @Test
    void aLargerRequestIsQuotedWider() {
        // Half spread 2 x (1 + 0.5 x (3 - 1)) = 4.
        assertThat(dealer.priceFor(0, Side.BUY, 3 * SIZE)).isEqualTo(25_604L);
        assertThat(dealer.priceFor(0, Side.SELL, 3 * SIZE)).isEqualTo(25_596L);
    }

    @Test
    void itsQuotesAreSkewedAgainstItsInventory() {
        // Long 2,000: a skew of 2 lots x 0.5 = 1 tick, lowering both prices to sell what it holds.
        dealer.onExecutionReport(rfqReport("EARLIER", Side.BUY, ExecType.TRADE, 2 * SIZE));

        assertThat(dealer.priceFor(0, Side.BUY, SIZE)).isEqualTo(25_601L);
        assertThat(dealer.priceFor(0, Side.SELL, SIZE)).isEqualTo(25_597L);
    }

    @Test
    void thePriceIsRoundedInItsFavourAndIsAtLeastOneTick() {
        observe(25_600.4);
        assertThat(dealer.priceFor(0, Side.BUY, SIZE)).isEqualTo(25_603L);
        assertThat(dealer.priceFor(0, Side.SELL, SIZE)).isEqualTo(25_598L);

        final RfqDealerAgent cheap = dealer(0.0, 0.5);
        cheap.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND, 0.5));
        assertThat(cheap.priceFor(0, Side.SELL, SIZE)).isEqualTo(1L);
    }

    @Test
    void itPassesAtItsProbabilityEndingItsPart() {
        final RfqDealerAgent passer = dealer(1.0, VALUE);
        passer.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND, VALUE));

        passer.onRfq(invitation("R1", Side.BUY, SIZE));

        assertThat(connector.rfq("AG")).hasSize(1);
        assertThat(passer.passed()).isEqualTo(1L);
        assertThat(passer.openResponses()).isZero();
    }

    @Test
    void itPassesWhenTheTradeWouldTakeItPastItsLimit() {
        // Short 2,500: selling 1,000 more to a buyer would make it 3,500.
        dealer.onExecutionReport(rfqReport("EARLIER", Side.SELL, ExecType.TRADE, 2_500L));

        invite("R1", Side.BUY, SIZE);

        assertThat(connector.rfq("AG")).hasSize(1);
        assertThat(dealer.passed()).isEqualTo(1L);
        // Buying from a seller would reduce it: that one it answers.
        invite("R2", Side.SELL, SIZE);
        assertThat(dealer.openResponses()).isEqualTo(1);
    }

    @Test
    void itDeclinesATwoWayAnIndicativeOrAnUnknownInstrumentsRequestAndIgnoresARepeat() {
        dealer.onRfq(new QuoteRequestEvent(0L, new QuoteReqId("R1"), BOND, null, SIZE, true, null));
        dealer.onRfq(new QuoteRequestEvent(0L, new QuoteReqId("R2"), BOND, Side.BUY, SIZE, false, null));
        dealer.onRfq(new QuoteRequestEvent(0L, new QuoteReqId("R3"), "UST30Y", Side.BUY, SIZE, true, null));
        assertThat(connector.rfq("AG")).hasSize(3);
        assertThat(dealer.declined()).isEqualTo(3L);

        invite("R4", Side.BUY, SIZE);
        final int wakeups = kernel.wakeupTags().size();
        invite("R4", Side.BUY, SIZE);
        assertThat(kernel.wakeupTags()).hasSize(wakeups);
        assertThat(dealer.invited()).isEqualTo(1L);
    }

    @Test
    void aHiddenSizeIsTakenAsTheReferenceSize() {
        invite("R1", Side.BUY, 0L);
        quoteDue("R1");

        assertThat(lastQuote().quantity()).isEqualTo(SIZE);
    }

    // ---- revising and withdrawing -------------------------------------------

    @Test
    void itRevisesALiveQuoteWhenTheValueMovesItsPriceByTheThreshold() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");

        // 25,599.9 + 2 rounds up to the same offer: nothing to revise.
        observe(25_599.9);
        assertThat(connector.rfq("S")).hasSize(1);

        observe(25_601.4);
        assertThat(connector.rfq("S")).hasSize(2);
        assertThat(lastQuote().priceTicks()).isEqualTo(25_604L);
        assertThat(dealer.revised()).isEqualTo(1L);
    }

    @Test
    void aRefusedRevisionLeavesTheEarlierQuoteLive() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        final QuoteId first = lastQuoteId();
        observe(25_602.0);
        final QuoteId revision = lastQuoteId();

        dealer.onRfq(status(revision, QuoteStatusEvent.Status.REJECTED));
        assertThat(dealer.openResponses()).isEqualTo(1);
        assertThat(dealer.quotesRefused()).isEqualTo(1L);

        // The earlier quote is the live one again: its removal ends the response.
        dealer.onRfq(status(first, QuoteStatusEvent.Status.REMOVED_FROM_MARKET));
        assertThat(dealer.openResponses()).isZero();
    }

    @Test
    void afterARefusedRevisionItRevisesThatRequestNoMore() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        observe(25_602.0);
        dealer.onRfq(status(lastQuoteId(), QuoteStatusEvent.Status.REJECTED));
        final int sent = connector.rfq("S").size();

        observe(25_604.0);
        observe(25_598.0);

        assertThat(connector.rfq("S")).hasSize(sent);
        assertThat(dealer.openResponses()).isEqualTo(1);
    }

    @Test
    void theRemovalOfAQuoteItHasRevisedIsIgnored() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        final QuoteId first = lastQuoteId();
        observe(25_602.0);

        dealer.onRfq(status(first, QuoteStatusEvent.Status.REMOVED_FROM_MARKET));

        assertThat(dealer.openResponses()).isEqualTo(1);
    }

    @Test
    void aQuoteATradeHasMadeTooLargeIsWithdrawnAndEndsAtTheConfirmation() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        final QuoteId quote = lastQuoteId();
        dealer.onExecutionReport(rfqReport("OTHER", Side.SELL, ExecType.TRADE, 2_500L));

        observe(VALUE);

        assertThat(connector.rfq("Z")).extracting(FakeConnector.RfqSent::payload).containsExactly(quote);
        assertThat(dealer.withdrawn()).isEqualTo(1L);
        assertThat(dealer.rfqAnswersDue()).containsExactly(new ClOrdId(quote.value()));

        dealer.onRfq(status(quote, QuoteStatusEvent.Status.CANCELED_FOR_SYMBOL));
        assertThat(dealer.openResponses()).isZero();
        assertThat(dealer.rfqAnswersDue()).isEmpty();
    }

    // ---- outcomes and learning ----------------------------------------------

    @Test
    void aWinWidensItsSpreadAndALossNarrowsItWithinItsBounds() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        dealer.onExecutionReport(rfqReport(lastQuoteId().value(), Side.SELL, ExecType.TRADE, SIZE));
        assertThat(dealer.won()).isEqualTo(1L);
        assertThat(dealer.spreadMultiplier(0)).isCloseTo(1.1, within(1e-12));

        invite("R2", Side.SELL, SIZE);
        quoteDue("R2");
        dealer.onRfq(outcome(lastQuoteId(), QuoteResponseEvent.ResponseType.DONE_AWAY));
        assertThat(dealer.lost()).isEqualTo(1L);
        assertThat(dealer.spreadMultiplier(0)).isCloseTo(1.1 * 0.9, within(1e-12));

        for (int k = 0; k < 20; k++) {
            invite("W" + k, Side.SELL, SIZE);
            quoteDue("W" + k);
            dealer.onExecutionReport(rfqReport(lastQuoteId().value(), Side.BUY, ExecType.TRADE, SIZE));
            dealer.onExecutionReport(rfqReport("BACK" + k, Side.SELL, ExecType.TRADE, SIZE));
        }
        assertThat(dealer.spreadMultiplier(0)).isEqualTo(2.0);
    }

    @Test
    void aRepeatOrALaterPartOfTheFillAfterTheWinIsMeasuredNotAddedAgain() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        final String quote = lastQuoteId().value();

        dealer.onExecutionReport(rfqReport(quote, Side.SELL, ExecType.TRADE, 400L));
        dealer.onExecutionReport(rfqReport(quote, Side.SELL, ExecType.TRADE, 400L));
        dealer.onExecutionReport(rfqReport(quote, Side.SELL, ExecType.TRADE, SIZE));

        assertThat(dealer.position(0)).isEqualTo(-SIZE);
        assertThat(dealer.won()).isEqualTo(1L);
        assertThat(dealer.duplicateFillReports()).isEqualTo(1L);
    }

    @Test
    void anExpiryOrAPassOrADoneAwayForARequestItHadNotQuotedChangesNothing() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        dealer.onRfq(outcome(lastQuoteId(), QuoteResponseEvent.ResponseType.EXPIRED));
        invite("R2", Side.BUY, SIZE);
        quoteDue("R2");
        dealer.onRfq(outcome(lastQuoteId(), QuoteResponseEvent.ResponseType.PASS));
        invite("R3", Side.BUY, SIZE);
        dealer.onRfq(new QuoteResponseEvent(0L, null, BOND, QuoteResponseEvent.ResponseType.DONE_AWAY, 5,
                RfqEvent.NO_PRICE, null));

        assertThat(dealer.spreadMultiplier(0)).isEqualTo(1.0);
        assertThat(dealer.lost()).isZero();
        assertThat(dealer.endedWithoutOutcome()).isEqualTo(2L);
        assertThat(dealer.openResponses()).isEqualTo(1);
    }

    // ---- reconnect, timeout, stop -------------------------------------------

    // ---- after a reconnect (T-0131, F-005 R-18, AC-24) ----------------------

    @Test
    void aReconnectOfMarketDataAloneDoesNothingOfRfqs() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");

        dealer.onSessionState(new SessionStateEvent(0L, MarketConnectorState.DEGRADED.name()));
        dealer.onSessionState(new SessionStateEvent(0L, MarketConnectorState.READY.name(), false));

        assertThat(connector.rfq("a")).isEmpty();
        assertThat(connector.rfq("Z")).isEmpty();
        assertThat(dealer.openResponses()).isEqualTo(1);
        assertThat(kernel.wakeupTags()).doesNotContain(RfqRecovery.STATUS_TAG);
    }

    @Test
    void aReconnectOfOrderEntryAsksOnceForEachInstrumentWithAnInvitationAndNothingWithNone() {
        dropOrderEntry();
        assertThat(connector.rfq("a")).isEmpty();

        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        invite("R2", Side.SELL, SIZE);
        dropOrderEntry();

        assertThat(connector.rfq("a")).extracting(FakeConnector.RfqSent::payload).containsExactly(BOND);
        assertThat(dealer.statusRequests()).isEqualTo(1L);
        assertThat(kernel.wakeupDelays().get(kernel.wakeupDelays().size() - 1)).isEqualTo(STATUS_WAIT);
        assertThat(kernel.wakeupTags()).contains(RfqRecovery.STATUS_TAG);
    }

    @Test
    void aQuoteOfItsAnsweredZeroIsKeptAndCountedRecovered() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        final QuoteId quote = lastQuoteId();
        dropOrderEntry();

        dealer.onRfq(answer(lastAsk(), "R1", quote, QuoteStatusEvent.Status.ACCEPTED));
        // A later answer about the invitation changes nothing: it is settled.
        dealer.onRfq(answer(lastAsk(), "R1", null, QuoteStatusEvent.Status.ACCEPTED));
        endWait();

        assertThat(dealer.quotesRecovered()).isEqualTo(1L);
        assertThat(dealer.invitationsRecovered()).isEqualTo(1L);
        assertThat(dealer.quotesLost()).isZero();
        assertThat(connector.rfq("Z")).isEmpty();
        assertThat(dealer.openResponses()).isEqualTo(1);
        // Settled, it goes on as usual: it revises at the next move of the value.
        observe(25_602.0);
        assertThat(connector.rfq("S")).hasSize(2);
        assertThat(dealer.revised()).isEqualTo(1L);
    }

    @Test
    void anInvitationAnsweredPassIsEndedCountedNeitherWayAndItsLiveQuoteLost() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        // R2: waiting for its first quote at the drop.
        invite("R2", Side.SELL, SIZE);
        dropOrderEntry();

        dealer.onRfq(answer(lastAsk(), "R1", null, QuoteStatusEvent.Status.PASS));
        dealer.onRfq(answer(lastAsk(), "R2", null, QuoteStatusEvent.Status.PASS));

        assertThat(dealer.openResponses()).isZero();
        assertThat(dealer.invitationsRecovered()).isZero();
        assertThat(dealer.invitationsLost()).isZero();
        assertThat(dealer.quotesLost()).as("only R1 had a live quote").isEqualTo(1L);
        assertThat(dealer.quotesRecovered()).isZero();
        assertThat(connector.rfq("Z")).isEmpty();
    }

    @Test
    void anInvitationAnsweredFourSixOrSevenIsLostWithItsQuote() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        invite("R2", Side.BUY, SIZE);
        dropOrderEntry();

        dealer.onRfq(answer(lastAsk(), "R1", null, QuoteStatusEvent.Status.REMOVED_FROM_MARKET));
        dealer.onRfq(answer(lastAsk(), "R2", null, QuoteStatusEvent.Status.EXPIRED));

        assertThat(dealer.openResponses()).isZero();
        assertThat(dealer.invitationsLost()).isEqualTo(2L);
        assertThat(dealer.quotesLost()).as("only R1 had a live quote").isEqualTo(1L);
        assertThat(connector.rfq("Z")).isEmpty();
    }

    @Test
    void anInvitationAnsweredZeroWithNoQuoteLiveIsAnsweredAgainAfterItsDelayAsARevision() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        final QuoteId old = lastQuoteId();
        dropOrderEntry();
        final String ask = lastAsk();

        // The two reports come in either order; neither decides until the wait is over.
        dealer.onRfq(answer(ask, "R1", old, QuoteStatusEvent.Status.REMOVED_FROM_MARKET));
        dealer.onRfq(answer(ask, "R1", null, QuoteStatusEvent.Status.ACCEPTED));
        assertThat(dealer.invitationsRecovered()).isZero();
        endWait();

        assertThat(dealer.invitationsRecovered()).isEqualTo(1L);
        assertThat(dealer.quotesLost()).isEqualTo(1L);
        assertThat(connector.rfq("Z")).isEmpty();
        assertThat(connector.rfq("S")).as("after its delay, not at once").hasSize(1);
        assertThat(kernel.wakeupTags().get(kernel.wakeupTags().size() - 1))
                .isEqualTo(RfqDealerAgent.quoteTag(new QuoteReqId("R1"), BOND));
        assertThat(dealer.rfqAnswersDue()).as("nothing owed for a quote gone").isEmpty();

        quoteDue("R1");

        assertThat(connector.rfq("S")).hasSize(2);
        assertThat(lastQuoteId()).isNotEqualTo(old);
        assertThat(dealer.revised()).isEqualTo(1L);
        assertThat(dealer.quoted()).isEqualTo(1L);
        assertThat(dealer.openResponses()).isEqualTo(1);
    }

    @Test
    void anInvitationWaitingForItsDelayAtTheDropIsQuotedAtOnceIfItsTimeHasPassed() {
        invite("R1", Side.BUY, SIZE);
        kernel.advanceSeconds(10.0);
        dropOrderEntry();
        // Its wakeup came while it was held: nothing sent.
        quoteDue("R1");
        assertThat(connector.rfq("S")).isEmpty();

        dealer.onRfq(answer(lastAsk(), "R1", null, QuoteStatusEvent.Status.ACCEPTED));
        endWait();

        assertThat(connector.rfq("S")).hasSize(1);
        assertThat(dealer.quoted()).isEqualTo(1L);
        assertThat(dealer.revised()).isZero();
        assertThat(dealer.invitationsRecovered()).isEqualTo(1L);
        assertThat(dealer.quotesLost()).isZero();
    }

    @Test
    void anythingElseByTheEndOfTheWaitIsLostItsLiveQuoteWithdrawn() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        final QuoteId quote = lastQuoteId();
        invite("R2", Side.SELL, SIZE);
        quoteDue("R2");
        dropOrderEntry();
        // R1: only its quote answered, other than 0; R2: nothing at all.
        dealer.onRfq(answer(lastAsk(), "R1", quote, QuoteStatusEvent.Status.REMOVED_FROM_MARKET));

        endWait();

        assertThat(connector.rfq("Z")).hasSize(2);
        assertThat(dealer.openResponses()).isZero();
        assertThat(dealer.invitationsLost()).isEqualTo(2L);
        assertThat(dealer.quotesLost()).isEqualTo(2L);
        assertThat(dealer.withdrawn()).as("every withdrawal sent is counted").isEqualTo(2L);
        assertThat(dealer.rfqAnswersDue()).isEmpty();
    }

    @Test
    void aWithdrawalRefusedAtTheEndOfTheWaitKeepsTheInvitationForTheNextRecovery() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        final QuoteId quote = lastQuoteId();
        dropOrderEntry();
        // A second drop before the wait is over: the withdrawal is refused.
        connector.setState(MarketConnectorState.DEGRADED);

        endWait();

        assertThat(connector.rfq("Z")).isEmpty();
        assertThat(dealer.openResponses()).as("kept, its quote still taken as live").isEqualTo(1);
        assertThat(dealer.withdrawn()).isZero();
        assertThat(dealer.quotesLost()).isZero();
        assertThat(dealer.invitationsLost()).isZero();
        assertThat(dealer.rfqAnswersDue()).as("no withdrawal sent, so none owed").isEmpty();

        // The next recovery asks about it, and an answer 0 naming the quote keeps it.
        connector.setState(MarketConnectorState.READY);
        dropOrderEntry();
        assertThat(connector.rfq("a")).hasSize(2);
        dealer.onRfq(answer(lastAsk(), "R1", quote, QuoteStatusEvent.Status.ACCEPTED));
        endWait();

        assertThat(dealer.quotesRecovered()).isEqualTo(1L);
        assertThat(dealer.quotesLost()).isZero();
        assertThat(dealer.openResponses()).isEqualTo(1);
    }

    @Test
    void nothingIsSentAboutAnInvitationBeforeItIsSettled() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        dropOrderEntry();

        // No revision at a move of the value, no withdrawal of a quote a trade has made too large.
        observe(25_602.0);
        dealer.onExecutionReport(rfqReport("OTHER", Side.SELL, ExecType.TRADE, 2_500L));
        observe(VALUE);
        assertThat(connector.rfq("S")).hasSize(1);
        assertThat(connector.rfq("Z")).isEmpty();

        // Nor is it forgotten past its timeout.
        kernel.advanceSeconds(601.0);
        dealer.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqDealerAgent.SWEEP_TAG));
        assertThat(dealer.forgotten()).isZero();
        assertThat(dealer.openResponses()).isEqualTo(1);
    }

    @Test
    void aRefusedAskGivesTheBehaviourBeforeTheRecoveryByAnyOfItsThreeRefusals() {
        // 5 Rejected.
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        dropOrderEntry();
        dealer.onRfq(answer(lastAsk(), null, null, QuoteStatusEvent.Status.REJECTED));
        assertThat(connector.rfq("Z")).hasSize(1);
        assertThat(dealer.withdrawn()).isEqualTo(1L);
        assertThat(dealer.invitationsLost()).isEqualTo(1L);
        assertThat(dealer.statusRefused()).isEqualTo(1L);
        assertThat(dealer.openResponses()).isZero();

        // A business reject of the status request.
        invite("R2", Side.BUY, SIZE);
        quoteDue("R2");
        dropOrderEntry();
        dealer.onBusinessReject(new BusinessRejectEvent(0L, "a", lastAsk(), 3, null));
        assertThat(connector.rfq("Z")).hasSize(2);
        assertThat(dealer.withdrawn()).isEqualTo(2L);
        assertThat(dealer.invitationsLost()).isEqualTo(2L);
        assertThat(dealer.statusRefused()).isEqualTo(2L);

        // The connector's refusal.
        invite("R3", Side.BUY, SIZE);
        quoteDue("R3");
        dealer.onSessionState(new SessionStateEvent(0L, MarketConnectorState.DEGRADED.name()));
        connector.setState(MarketConnectorState.DEGRADED);
        dealer.onSessionState(new SessionStateEvent(0L, MarketConnectorState.READY.name(), true));
        assertThat(dealer.statusRefused()).isEqualTo(3L);
        assertThat(dealer.invitationsLost()).isEqualTo(3L);
        assertThat(dealer.openResponses()).isZero();
        assertThat(dealer.statusRequests()).isEqualTo(2L);
        assertThat(dealer.sendFailures()).isPositive();
    }

    @Test
    void aQuoteNotFoundForTheAskSettlesItsInvitationsAsNotReported() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        dropOrderEntry();

        dealer.onRfq(answer(lastAsk(), null, null, QuoteStatusEvent.Status.QUOTE_NOT_FOUND));

        assertThat(dealer.openResponses()).isZero();
        assertThat(dealer.invitationsLost()).isEqualTo(1L);
        assertThat(connector.rfq("Z")).hasSize(1);
    }

    @Test
    void aDropOfOrderEntryDuringTheWaitAsksAgainAndTheOldAnswersAreIgnored() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        final QuoteId quote = lastQuoteId();
        dropOrderEntry();
        final String first = lastAsk();

        kernel.advanceSeconds(1.0);
        dropOrderEntry();
        assertThat(connector.rfq("a")).hasSize(2);
        // An answer to the replaced recovery is no answer.
        dealer.onRfq(answer(first, "R1", quote, QuoteStatusEvent.Status.ACCEPTED));
        assertThat(dealer.quotesRecovered()).isZero();

        // The first recovery's wakeup does not end the second.
        kernel.advanceSeconds(4.0);
        dealer.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRecovery.STATUS_TAG));
        assertThat(connector.rfq("Z")).isEmpty();
        dealer.onRfq(answer(lastAsk(), "R1", quote, QuoteStatusEvent.Status.ACCEPTED));
        assertThat(dealer.quotesRecovered()).isEqualTo(1L);
    }

    @Test
    void aDropOfMarketDataAloneDuringTheWaitLeavesTheRecoveryToFinish() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        final QuoteId quote = lastQuoteId();
        invite("R2", Side.SELL, SIZE);
        quoteDue("R2");
        dropOrderEntry();
        final String ask = lastAsk();

        dealer.onSessionState(new SessionStateEvent(0L, MarketConnectorState.DEGRADED.name()));
        // An answer that comes while degraded still settles.
        dealer.onRfq(answer(ask, "R1", quote, QuoteStatusEvent.Status.ACCEPTED));
        dealer.onSessionState(new SessionStateEvent(0L, MarketConnectorState.READY.name(), false));
        assertThat(connector.rfq("a")).hasSize(1);
        assertThat(dealer.quotesRecovered()).isEqualTo(1L);

        // The same recovery's wait ends it: R2, never reported, is lost and its quote withdrawn.
        endWait();
        assertThat(dealer.openResponses()).isEqualTo(1);
        assertThat(dealer.invitationsLost()).isEqualTo(1L);
        assertThat(connector.rfq("Z")).hasSize(1);
        assertThat(dealer.statusRequests()).isEqualTo(1L);
    }

    @Test
    void aStopDuringTheWaitWithdrawsEveryLiveQuoteAndLeavesTheCounts() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        final QuoteId quote = lastQuoteId();
        dropOrderEntry();

        AgentDriver.setLifecycleState(dealer, LifecycleState.STOPPING);
        dealer.onStop(new StopContext(kernel, "test"));
        dealer.onRfq(answer(lastAsk(), "R1", quote, QuoteStatusEvent.Status.ACCEPTED));
        endWait();

        assertThat(connector.rfq("Z")).extracting(FakeConnector.RfqSent::payload).containsExactly(quote);
        assertThat(dealer.withdrawn()).isEqualTo(1L);
        assertThat(dealer.quotesRecovered()).isZero();
        assertThat(dealer.invitationsLost()).isZero();
    }

    @Test
    void anInvitationEndedOtherwiseWhileHeldIsCountedNeitherWay() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        final QuoteId won = lastQuoteId();
        invite("R2", Side.BUY, SIZE);
        quoteDue("R2");
        final QuoteId removed = lastQuoteId();
        dropOrderEntry();

        dealer.onExecutionReport(rfqReport(won.value(), Side.SELL, ExecType.TRADE, SIZE));
        // A report without a status request's id is no answer: taken as usual.
        dealer.onRfq(status(removed, QuoteStatusEvent.Status.REMOVED_FROM_MARKET));
        endWait();

        assertThat(dealer.won()).isEqualTo(1L);
        assertThat(dealer.endedWithoutOutcome()).isEqualTo(1L);
        assertThat(dealer.openResponses()).isZero();
        assertThat(dealer.invitationsRecovered()).isZero();
        assertThat(dealer.invitationsLost()).isZero();
        assertThat(dealer.quotesLost()).isZero();
        assertThat(connector.rfq("Z")).isEmpty();
    }

    @Test
    void anInvitationTheMarketHasNotEndedIsForgottenAtTheSweepAfterItsTimeout() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        kernel.advanceSeconds(601.0);

        dealer.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqDealerAgent.SWEEP_TAG));

        assertThat(dealer.forgotten()).isEqualTo(1L);
        assertThat(dealer.openResponses()).isZero();
        assertThat(kernel.wakeupTags()).contains(RfqDealerAgent.SWEEP_TAG);
    }

    @Test
    void atStopItWithdrawsItsLiveQuotesAndOwesAnAnswerForEach() {
        invite("R1", Side.BUY, SIZE);
        quoteDue("R1");
        final QuoteId quote = lastQuoteId();

        AgentDriver.setLifecycleState(dealer, LifecycleState.STOPPING);
        dealer.onStop(new StopContext(kernel, "test"));

        assertThat(connector.rfq("Z")).extracting(FakeConnector.RfqSent::payload).containsExactly(quote);
        assertThat(dealer.rfqAnswersDue()).containsExactly(new ClOrdId(quote.value()));
    }

    // ---- helpers ------------------------------------------------------------

    // ---- lists (T-0119, F-005 R-19, AC-27) -------------------------------------

    @Test
    void aLinesPriceCountsTheListsOtherLinesItIsAnswering() {
        final RfqDealerAgent d = listDealer(0.0);
        // Alone: the estimate plus the half spread of 2, no position: 25,602.
        d.onRfq(lineInvitation("S1", BOND, Side.BUY, SIZE, null));
        due(d, "S1", BOND);
        assertThat(lastQuote().priceTicks()).isEqualTo(25_602L);

        // The list's other line bought from it too: a lot short, 0.5 tick of skew, raising its offer to 25,603.
        d.onRfq(lineInvitation("L1", BOND, Side.BUY, SIZE, "L1"));
        d.onRfq(lineInvitation("L1", OTHER, Side.BUY, SIZE, "L1"));
        due(d, "L1", BOND);
        assertThat(lastQuote().priceTicks()).isEqualTo(25_603L);

        // A list whose other line it buys back, two lots: 1 tick of skew the other way, 25,601.
        d.onRfq(lineInvitation("L2", BOND, Side.BUY, SIZE, "L2"));
        d.onRfq(lineInvitation("L2", OTHER, Side.SELL, 2 * SIZE, "L2"));
        due(d, "L2", BOND);
        assertThat(lastQuote().priceTicks()).isEqualTo(25_601L);

        // Ten lots short on the other line: the skew is capped at 2 ticks, 25,604.
        d.onRfq(lineInvitation("L3", BOND, Side.BUY, SIZE, "L3"));
        d.onRfq(lineInvitation("L3", OTHER, Side.BUY, 10 * SIZE, "L3"));
        due(d, "L3", BOND);
        assertThat(lastQuote().priceTicks()).isEqualTo(25_604L);
        assertThat(d.listLinesInvited()).isEqualTo(6L);
        assertThat(d.invited()).as("every invitation, lines included").isEqualTo(7L);
    }

    @Test
    void aLineThatEndsNoLongerCountsAndItsListsOtherLineIsRepricedWithout() {
        final RfqDealerAgent d = listDealer(0.0);
        d.onRfq(lineInvitation("L1", BOND, Side.BUY, SIZE, "L1"));
        d.onRfq(lineInvitation("L1", OTHER, Side.BUY, SIZE, "L1"));
        due(d, "L1", OTHER);
        final QuoteId other = lastQuoteId();
        due(d, "L1", BOND);
        assertThat(lastQuote().priceTicks()).isEqualTo(25_603L);
        assertThat(lastQuote().request()).isEqualTo(new QuoteReqId("L1"));
        assertThat(lastQuote().instrument()).isEqualTo(BOND);

        // OTHER's quote expires: its line ends, and BOND's, repriced at the next observation, is alone again.
        d.onRfq(new QuoteStatusEvent(0L, new QuoteReqId("L1"), other, OTHER, QuoteStatusEvent.Status.EXPIRED, 7,
                null));
        assertThat(d.openResponses()).isEqualTo(1);
        observe(d, BOND, VALUE);
        assertThat(lastQuote().priceTicks()).as("revised without the ended line").isEqualTo(25_602L);
    }

    @Test
    void aListsLinesAreHeldOneByOne() {
        final RfqDealerAgent d = listDealer(0.0);
        d.onRfq(lineInvitation("L1", BOND, Side.BUY, SIZE, "L1"));
        d.onRfq(lineInvitation("L1", OTHER, Side.SELL, SIZE, "L1"));
        // The same line again is ignored; the list's other line was not.
        d.onRfq(lineInvitation("L1", BOND, Side.BUY, SIZE, "L1"));
        assertThat(d.invited()).isEqualTo(2L);
        assertThat(d.openResponses()).isEqualTo(2);
        due(d, "L1", BOND);
        final QuoteId bond = lastQuoteId();
        due(d, "L1", OTHER);
        final QuoteId other = lastQuoteId();
        assertThat(d.listLinesQuoted()).isEqualTo(2L);

        // A loss on BOND's line ends it alone; a fill on OTHER's ends the other.
        d.onRfq(new QuoteResponseEvent(0L, bond, BOND, QuoteResponseEvent.ResponseType.DONE_AWAY,
                QuoteResponseEvent.ResponseType.DONE_AWAY.code(), RfqEvent.NO_PRICE, null));
        assertThat(d.openResponses()).isEqualTo(1);
        assertThat(d.lost()).isEqualTo(1L);
        d.onExecutionReport(new ExecutionReportEvent(0L, new ClOrdId(other.value()), null, OTHER, Side.BUY,
                ExecType.TRADE, 0L, SIZE, SIZE, (long) VALUE, null, true));
        assertThat(d.openResponses()).isZero();
        assertThat(d.listLinesWon()).isEqualTo(1L);
    }

    @Test
    void itPassesOnALinesByItsListPassProbabilityAndAnInvitationOfOneLineIsASingleRequest() {
        final RfqDealerAgent d = listDealer(1.0);
        d.onRfq(lineInvitation("L1", BOND, Side.BUY, SIZE, "L1"));
        d.onRfq(lineInvitation("L1", OTHER, Side.BUY, SIZE, "L1"));
        assertThat(d.listLinesPassed()).isEqualTo(2L);
        assertThat(connector.rfq("AG")).hasSize(2);

        // A single request: its pass probability is 0, so it is quoted.
        d.onRfq(lineInvitation("R5", BOND, Side.BUY, SIZE, null));
        assertThat(d.listLinesInvited()).isEqualTo(2L);
        assertThat(d.openResponses()).isEqualTo(1);
    }

    @Test
    void aListOpenAtAReconnectIsAskedAboutAndSettledLineByLine() {
        final RfqDealerAgent d = listDealer(0.0);
        d.onRfq(lineInvitation("L1", BOND, Side.BUY, SIZE, "L1"));
        d.onRfq(lineInvitation("L1", OTHER, Side.BUY, SIZE, "L1"));
        due(d, "L1", BOND);
        due(d, "L1", OTHER);

        d.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.DEGRADED.name()));
        d.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.READY.name(), true));

        final List<FakeConnector.RfqSent> asks = connector.rfq("a");
        assertThat(asks).extracting(FakeConnector.RfqSent::payload).containsExactlyInAnyOrder(BOND, OTHER);
        // OTHER's line reported over; BOND's quote reported live.
        d.onRfq(new QuoteStatusEvent(kernel.currentTime(), new QuoteReqId("L1"), null, OTHER,
                QuoteStatusEvent.Status.EXPIRED, 7, null, new QuoteStatusReqId(askFor(asks, OTHER)),
                RfqEvent.NO_PRICE, 0L, RfqEvent.NO_PRICE, 0L, true, null));
        assertThat(d.openResponses()).isEqualTo(1);
        assertThat(d.invitationsLost()).isEqualTo(1L);
        final QuoteId bond = new QuoteId(connector.rfq("S").get(0).id());
        d.onRfq(new QuoteStatusEvent(kernel.currentTime(), new QuoteReqId("L1"), bond, BOND,
                QuoteStatusEvent.Status.ACCEPTED, 0, null, new QuoteStatusReqId(askFor(asks, BOND)),
                RfqEvent.NO_PRICE, 0L, RfqEvent.NO_PRICE, 0L, true, null));
        assertThat(d.quotesRecovered()).isEqualTo(1L);
        assertThat(d.openResponses()).isEqualTo(1);
    }

    /** A dealer in two securities, room for ten lots, that passes on a list's lines with {@code listPass}. */
    private RfqDealerAgent listDealer(final double listPass) {
        final RfqDealerAgent.Parameters each = new RfqDealerAgent.Parameters(new ValueModel(VALUE, 0.0, 1.0, 0.0),
                2.0, SIZE, 100 * SIZE, SIZE, 0.5, 2.0, 1.0);
        final RfqDealerAgent d = new RfqDealerAgent(new AgentId("LISTS"), connector, List.of(BOND, OTHER),
                new Random(1L), new RfqDealerAgent.Settings(0.0, 0.0, 500_000_000L, 0.0, 0.5, 2.0, 600 * SECOND,
                        STATUS_WAIT, listPass, 3 * SECOND),
                Map.of(BOND, each, OTHER, each));
        AgentDriver.wireKernel(d, kernel);
        observe(d, BOND, VALUE);
        observe(d, OTHER, VALUE);
        return d;
    }

    private void observe(final RfqDealerAgent d, final String instrument, final double value) {
        d.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, instrument,
                value));
    }

    private static QuoteRequestEvent lineInvitation(final String id, final String instrument, final Side side,
                                                    final long size, final @Nullable String list) {
        return new QuoteRequestEvent(0L, new QuoteReqId(id), instrument, side, size, true, null, list);
    }

    private void due(final RfqDealerAgent d, final String id, final String instrument) {
        d.onWakeup(new WakeupContext(kernel, kernel.currentTime(),
                RfqDealerAgent.quoteTag(new QuoteReqId(id), instrument)));
    }

    private static String askFor(final List<FakeConnector.RfqSent> asks, final String instrument) {
        return asks.stream().filter(s -> instrument.equals(s.payload())).findFirst().orElseThrow().id();
    }

    private RfqDealerAgent dealer(final double passProbability, final double mean) {
        final RfqDealerAgent d = new RfqDealerAgent(new AgentId("DEALER"), connector, List.of(BOND), new Random(1L),
                new RfqDealerAgent.Settings(0.5, passProbability, 500_000_000L, 0.1, 0.5, 2.0, 600 * SECOND,
                        STATUS_WAIT),
                Map.of(BOND, new RfqDealerAgent.Parameters(new ValueModel(mean, 0.0, 1.0, 0.0), 2.0, SIZE, LIMIT,
                        SIZE, 0.5, 2.0, 1.0)));
        AgentDriver.wireKernel(d, kernel);
        return d;
    }

    /** A drop of order entry: {@code DEGRADED}, then {@code READY} with order entry logged on again. */
    private void dropOrderEntry() {
        dealer.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.DEGRADED.name()));
        dealer.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.READY.name(), true));
    }

    private String lastAsk() {
        final List<FakeConnector.RfqSent> asks = connector.rfq("a");
        assertThat(asks).isNotEmpty();
        return asks.get(asks.size() - 1).id();
    }

    /** An answer to the status request {@code ask}. */
    private QuoteStatusEvent answer(final String ask, final @Nullable String request, final @Nullable QuoteId quote,
                                    final QuoteStatusEvent.Status s) {
        return new QuoteStatusEvent(kernel.currentTime(), request == null ? null : new QuoteReqId(request), quote,
                BOND, s, s.code(), null, new QuoteStatusReqId(ask), RfqEvent.NO_PRICE, 0L, RfqEvent.NO_PRICE, 0L,
                true, null);
    }

    private void endWait() {
        kernel.advanceSeconds(STATUS_WAIT / 1e9);
        dealer.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRecovery.STATUS_TAG));
    }

    private void observe(final double value) {
        dealer.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND,
                value));
    }

    private static QuoteRequestEvent invitation(final String id, final Side side, final long size) {
        return new QuoteRequestEvent(0L, new QuoteReqId(id), BOND, side, size, true, null);
    }

    private void invite(final String id, final Side side, final long size) {
        dealer.onRfq(invitation(id, side, size));
    }

    private void quoteDue(final String id) {
        dealer.onWakeup(new WakeupContext(kernel, kernel.currentTime(),
                RfqDealerAgent.quoteTag(new QuoteReqId(id), BOND)));
    }

    private DealerQuote lastQuote() {
        final List<FakeConnector.RfqSent> quotes = connector.rfq("S");
        return (DealerQuote) quotes.get(quotes.size() - 1).payload();
    }

    private QuoteId lastQuoteId() {
        final List<FakeConnector.RfqSent> quotes = connector.rfq("S");
        return new QuoteId(quotes.get(quotes.size() - 1).id());
    }

    private static QuoteStatusEvent status(final QuoteId quote, final QuoteStatusEvent.Status s) {
        return new QuoteStatusEvent(0L, null, quote, BOND, s, s.code(), null);
    }

    private static QuoteResponseEvent outcome(final QuoteId quote, final QuoteResponseEvent.ResponseType type) {
        return new QuoteResponseEvent(0L, quote, BOND, type, type.code(), RfqEvent.NO_PRICE, null);
    }

    private static ExecutionReportEvent rfqReport(final String id, final Side side, final ExecType type,
                                                  final long quantity) {
        return new ExecutionReportEvent(0L, new ClOrdId(id), null, BOND, side, type, 0L, quantity, quantity,
                (long) VALUE, null, true);
    }
}

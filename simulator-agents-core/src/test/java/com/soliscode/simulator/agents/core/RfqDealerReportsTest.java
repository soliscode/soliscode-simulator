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
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What {@link RfqDealerAgent} makes of the reports and wakeups {@link RfqDealerAgentTest} leaves out: wakeups for
 * nothing it holds, business rejects by quote and by request, revisions and withdrawals the connector refuses,
 * statuses about no quote of its or about a withdrawal, and, after a reconnect, answers naming no instrument and
 * invitations not yet due. No market: the market's messages are fed in directly.
 */
final class RfqDealerReportsTest {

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
        dealer = dealer(500_000_000L);
    }

    // ---- wakeups ---------------------------------------------------------------

    @Test
    void aWakeupForNothingItHoldsDoesNothing() {
        invite("R1", Side.BUY, BOND);

        wake(RfqDealerAgent.quoteTag(new QuoteReqId("R9"), BOND));
        wake(RfqDealerAgent.counterTag(new QuoteReqId("R9"), BOND));
        wake("something-else");

        assertThat(connector.rfq()).isEmpty();
        assertThat(kernel.wakeupTags()).as("only R1's quote").hasSize(1);
        assertThat(dealer.openResponses()).isEqualTo(1);
    }

    @Test
    void aQuoteWakeupThatComesAgainQuotesOnce() {
        invite("R1", Side.BUY, BOND);

        quoteDue("R1", BOND);
        quoteDue("R1", BOND);

        assertThat(connector.rfq("S")).hasSize(1);
        assertThat(dealer.quoted()).isEqualTo(1L);
    }

    @Test
    void theSweepForgetsWhatTheMarketHasNotEndedAndSchedulesTheNext() {
        invite("R1", Side.BUY, BOND);
        quoteDue("R1", BOND);
        kernel.advanceSeconds(601.0);

        wake(RfqDealerAgent.SWEEP_TAG);

        assertThat(dealer.forgotten()).isEqualTo(1L);
        assertThat(dealer.openResponses()).isZero();
        assertThat(kernel.wakeupTags()).last().isEqualTo(RfqDealerAgent.SWEEP_TAG);
    }

    // ---- business rejects --------------------------------------------------

    @Test
    void aBusinessRejectNamingNothingOrNothingOfItsChangesNothing() {
        invite("R1", Side.BUY, BOND);
        quoteDue("R1", BOND);

        dealer.onBusinessReject(new BusinessRejectEvent(0L, "S", null, 0, "no id"));
        dealer.onBusinessReject(new BusinessRejectEvent(0L, "S", "UNKNOWN", 0, "not its"));

        assertThat(dealer.businessRejects()).isEqualTo(2L);
        assertThat(dealer.quotesRefused()).isZero();
        assertThat(dealer.openResponses()).isEqualTo(1);
    }

    @Test
    void aBusinessRejectOfItsQuoteIsARefusalOfIt() {
        invite("R1", Side.BUY, BOND);
        quoteDue("R1", BOND);

        dealer.onBusinessReject(new BusinessRejectEvent(0L, "S", lastQuoteId().value(), 0, "refused"));

        assertThat(dealer.quotesRefused()).isEqualTo(1L);
        assertThat(dealer.openResponses()).isZero();
    }

    @Test
    void aBusinessRejectOfARequestEndsEveryLineHeldUnderIt() {
        dealer.onRfq(line("L1", BOND, "L1"));
        dealer.onRfq(line("L1", OTHER, "L1"));
        invite("R2", Side.BUY, BOND);
        assertThat(dealer.openResponses()).isEqualTo(3);

        dealer.onBusinessReject(new BusinessRejectEvent(0L, "AJ", "L1", 0, "refused"));

        assertThat(dealer.openResponses()).as("R2 is not the list's").isEqualTo(1);
    }

    // ---- revisions and withdrawals -----------------------------------------

    @Test
    void aQuoteWithdrawnAndAwaitingConfirmationIsNotRevisedOrWithdrawnAgain() {
        invite("R1", Side.BUY, BOND);
        quoteDue("R1", BOND);
        invite("R2", Side.BUY, BOND);
        quoteDue("R2", BOND);
        dealer.onExecutionReport(fill(lastQuoteId(), 2_500L));
        observe(BOND, VALUE);
        assertThat(connector.rfq("Z")).hasSize(1);

        observe(BOND, VALUE + 5.0);

        assertThat(connector.rfq("Z")).hasSize(1);
        assertThat(connector.rfq("S")).hasSize(2);
        assertThat(dealer.withdrawn()).isEqualTo(1L);
    }

    @Test
    void aWithdrawalTheConnectorRefusesLeavesTheQuoteLive() {
        invite("R1", Side.BUY, BOND);
        quoteDue("R1", BOND);
        invite("R2", Side.BUY, BOND);
        quoteDue("R2", BOND);
        dealer.onExecutionReport(fill(lastQuoteId(), 2_500L));

        connector.refuseSends();
        observe(BOND, VALUE);

        assertThat(dealer.withdrawn()).isZero();
        assertThat(dealer.sendFailures()).isEqualTo(1L);
        assertThat(dealer.openResponses()).isEqualTo(1);
    }

    @Test
    void aRevisionTheConnectorRefusesLeavesTheQuoteAsItWas() {
        invite("R1", Side.BUY, BOND);
        quoteDue("R1", BOND);

        connector.refuseSends();
        observe(BOND, VALUE + 5.0);

        assertThat(dealer.revised()).isZero();
        assertThat(dealer.sendFailures()).isEqualTo(1L);
        assertThat(dealer.openResponses()).isEqualTo(1);
    }

    // ---- statuses ------------------------------------------------------------

    @Test
    void aStatusNamingNoQuoteOrNoQuoteOfItsChangesNothing() {
        invite("R1", Side.BUY, BOND);
        quoteDue("R1", BOND);

        dealer.onRfq(new QuoteStatusEvent(0L, new QuoteReqId("R1"), null, BOND, QuoteStatusEvent.Status.REJECTED, 5,
                null));
        dealer.onRfq(status(new QuoteId("UNKNOWN"), QuoteStatusEvent.Status.REJECTED));
        dealer.onRfq(status(lastQuoteId(), QuoteStatusEvent.Status.ACCEPTED));

        assertThat(dealer.quotesRefused()).isZero();
        assertThat(dealer.openResponses()).isEqualTo(1);
    }

    @Test
    void aCancelOfAQuoteItDidNotWithdrawLeavesItLiveAndOfOneItDidEndsItsPart() {
        invite("R1", Side.BUY, BOND);
        quoteDue("R1", BOND);
        final QuoteId first = lastQuoteId();
        dealer.onRfq(status(first, QuoteStatusEvent.Status.CANCELED_FOR_SYMBOL));
        assertThat(dealer.openResponses()).isEqualTo(1);

        invite("R2", Side.BUY, BOND);
        quoteDue("R2", BOND);
        dealer.onExecutionReport(fill(lastQuoteId(), 2_500L));
        observe(BOND, VALUE);
        assertThat(connector.rfq("Z")).hasSize(1);

        dealer.onRfq(status(first, QuoteStatusEvent.Status.QUOTE_NOT_FOUND));

        assertThat(dealer.openResponses()).isZero();
    }

    // ---- after a reconnect -----------------------------------------------------

    @Test
    void anAnswerNamingNoInstrumentSettlesTheOneInvitationUnderItsId() {
        invite("R1", Side.BUY, BOND);
        quoteDue("R1", BOND);
        dropOrderEntry();

        dealer.onRfq(answer(askFor(BOND), "R1", null, QuoteStatusEvent.Status.PASS));

        assertThat(dealer.openResponses()).isZero();
        assertThat(dealer.quotesLost()).isEqualTo(1L);
    }

    @Test
    void anAnswerNamingNoInstrumentForAListOrNothingOfItsSettlesNothing() {
        dealer.onRfq(line("L1", BOND, "L1"));
        dealer.onRfq(line("L1", OTHER, "L1"));
        dropOrderEntry();

        dealer.onRfq(answer(askFor(BOND), "L1", null, QuoteStatusEvent.Status.PASS));
        dealer.onRfq(answer(askFor(BOND), "R9", null, QuoteStatusEvent.Status.PASS));

        assertThat(dealer.openResponses()).isEqualTo(2);
        assertThat(dealer.invitationsLost()).isZero();
    }

    @Test
    void anInvitationReportedOpenAndNotYetDueIsQuotedAtItsTimeNotAtTheEndOfTheWait() {
        dealer = dealer(100 * SECOND);
        invite("R1", Side.BUY, BOND);
        dropOrderEntry();
        dealer.onRfq(answer(askFor(BOND), "R1", BOND, QuoteStatusEvent.Status.ACCEPTED));

        endWait();

        assertThat(dealer.invitationsRecovered()).isEqualTo(1L);
        assertThat(connector.rfq("S")).as("not yet due").isEmpty();
        quoteDue("R1", BOND);
        assertThat(connector.rfq("S")).hasSize(1);
    }

    @Test
    void anInvitationNotYetQuotedAndNotReportedIsLostWithNothingToWithdraw() {
        invite("R1", Side.BUY, BOND);
        dropOrderEntry();

        endWait();

        assertThat(dealer.invitationsLost()).isEqualTo(1L);
        assertThat(dealer.quotesLost()).isZero();
        assertThat(connector.rfq("Z")).isEmpty();
        assertThat(dealer.openResponses()).isZero();
    }

    // ---- helpers -------------------------------------------------------------

    private RfqDealerAgent dealer(final long responseTime) {
        final RfqDealerAgent.Parameters each = new RfqDealerAgent.Parameters(new ValueModel(VALUE, 0.0, 1.0, 0.0),
                2.0, SIZE, LIMIT, SIZE, 0.5, 2.0, 1.0);
        final RfqDealerAgent d = new RfqDealerAgent(new AgentId("DEALER"), connector, List.of(BOND, OTHER),
                new Random(1L), new RfqDealerAgent.Settings(0.5, 0.0, responseTime, 0.0, 0.5, 2.0, 600 * SECOND,
                        STATUS_WAIT, 0.0, 500_000_000L),
                Map.of(BOND, each, OTHER, each));
        AgentDriver.wireKernel(d, kernel);
        observe(d, BOND, VALUE);
        observe(d, OTHER, VALUE);
        return d;
    }

    private void observe(final String instrument, final double value) {
        observe(dealer, instrument, value);
    }

    private void observe(final RfqDealerAgent d, final String instrument, final double value) {
        d.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, instrument,
                value));
    }

    private void invite(final String id, final Side side, final String instrument) {
        dealer.onRfq(new QuoteRequestEvent(0L, new QuoteReqId(id), instrument, side, SIZE, true, null));
    }

    private static QuoteRequestEvent line(final String id, final String instrument, final String list) {
        return new QuoteRequestEvent(0L, new QuoteReqId(id), instrument, Side.BUY, SIZE, true, null, list);
    }

    private void quoteDue(final String id, final String instrument) {
        wake(RfqDealerAgent.quoteTag(new QuoteReqId(id), instrument));
    }

    private void wake(final String tag) {
        dealer.onWakeup(new WakeupContext(kernel, kernel.currentTime(), tag));
    }

    private QuoteId lastQuoteId() {
        final List<FakeConnector.RfqSent> quotes = connector.rfq("S");
        return new QuoteId(quotes.get(quotes.size() - 1).id());
    }

    private static QuoteStatusEvent status(final QuoteId quote, final QuoteStatusEvent.Status s) {
        return new QuoteStatusEvent(0L, null, quote, BOND, s, s.code(), null);
    }

    /** The dealer's fill, selling {@code quantity} to a buyer on its quote. */
    private static ExecutionReportEvent fill(final QuoteId quote, final long quantity) {
        return new ExecutionReportEvent(0L, new ClOrdId(quote.value()), null, BOND, Side.SELL, ExecType.TRADE, 0L,
                quantity, quantity, (long) VALUE, null, true);
    }

    /** A drop of order entry: {@code DEGRADED}, then {@code READY} with order entry logged on again. */
    private void dropOrderEntry() {
        dealer.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.DEGRADED.name()));
        dealer.onSessionState(new SessionStateEvent(kernel.currentTime(), MarketConnectorState.READY.name(), true));
    }

    private String askFor(final String instrument) {
        return connector.rfq("a").stream().filter(s -> instrument.equals(s.payload())).reduce((a, b) -> b)
                .orElseThrow().id();
    }

    /** An answer to the status request {@code ask}, naming {@code instrument} or, null, none. */
    private QuoteStatusEvent answer(final String ask, final String request, final @Nullable String instrument,
                                    final QuoteStatusEvent.Status s) {
        return new QuoteStatusEvent(kernel.currentTime(), new QuoteReqId(request), null, instrument, s, s.code(),
                null, new QuoteStatusReqId(ask), RfqEvent.NO_PRICE, 0L, RfqEvent.NO_PRICE, 0L, true, null);
    }

    private void endWait() {
        kernel.advanceSeconds(STATUS_WAIT / 1e9);
        wake(RfqRecovery.STATUS_TAG);
    }
}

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
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * How {@link RfqDealerAgent} answers a counter (T-0121, F-005 R-22) in the cases {@link RfqCountersTest} leaves
 * out: a counter on a quote that is not its live one, on either side, sent from a list or a two-way request, one
 * that a trade or a refusal overtakes before its answer, and an answer the connector refuses. No market: the
 * market's messages are fed in directly.
 */
final class RfqDealerCounterPathsTest {

    private static final String BOND = "UST10Y";
    private static final double VALUE = 25_600.0;
    private static final long PRICE = (long) VALUE;
    private static final long SIZE = 1_000L;
    private static final long LIMIT = 3_000L;
    private static final long SECOND = 1_000_000_000L;

    private FakeConnector connector;
    private FakeKernel kernel;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        kernel = new FakeKernel();
    }

    // ---- when it declines at once --------------------------------------------

    @Test
    void aSecondCounterOnOneResponseIsIgnoredAndTheFirstAnswered() {
        final RfqDealerAgent d = dealer(1.0, 0.0, false);
        final QuoteId quote = quoted(d, "R1", Side.BUY);

        d.onRfq(counter(quote, PRICE + 1, Side.BUY, SIZE));
        d.onRfq(counter(quote, PRICE + 5, Side.BUY, SIZE));
        answer(d, "R1");

        assertThat(d.countersReceived()).isEqualTo(2L);
        assertThat(accepted().priceTicks()).as("the first counter's price").isEqualTo(PRICE + 1);
        assertThat(connector.rfq("DECLINE_COUNTER")).isEmpty();
    }

    @Test
    void aCounterNamingNoSideOrSizeIsTakenAtTheRequestsSideAndSize() {
        final RfqDealerAgent d = dealer(1.0, 0.0, false);
        final QuoteId quote = quoted(d, "R1", Side.BUY);

        d.onRfq(counter(quote, PRICE + 1, null, 0L));
        answer(d, "R1");

        assertThat(accepted().priceTicks()).isEqualTo(PRICE + 1);
        assertThat(d.countersAccepted()).isEqualTo(1L);
    }

    @Test
    void aCounterOnAQuoteItHasSinceRevisedIsDeclinedAtOnce() {
        final RfqDealerAgent d = dealer(1.0, 0.0, false);
        final QuoteId first = quoted(d, "R1", Side.BUY);
        observe(d, VALUE + 3.0);
        assertThat(connector.rfq("S")).as("revised").hasSize(2);

        d.onRfq(counter(first, PRICE + 1, Side.BUY, SIZE));

        assertThat(connector.rfq("DECLINE_COUNTER")).singleElement()
                .satisfies(sent -> assertThat(sent.payload()).isEqualTo(first));
        answer(d, "R1");
        assertThat(connector.rfq("ACCEPT_COUNTER")).isEmpty();
    }

    @Test
    void aCounterOnAWithdrawnQuoteIsDeclinedAtOnce() {
        final RfqDealerAgent d = dealer(1.0, 0.0, false);
        final QuoteId mine = quoted(d, "R1", Side.BUY);
        final QuoteId other = quoted(d, "R2", Side.BUY);
        // A win on R2 leaves it short: R1's quote would now take it past its limit, and is withdrawn.
        d.onExecutionReport(fill(other, Side.SELL, 2_500L));
        observe(d, VALUE);
        assertThat(connector.rfq("Z")).hasSize(1);

        d.onRfq(counter(mine, PRICE + 1, Side.BUY, SIZE));

        assertThat(connector.rfq("DECLINE_COUNTER")).hasSize(1);
        assertThat(d.countersDeclined()).isEqualTo(1L);
    }

    @Test
    void aCounterNamingNoSideOnATwoWayRequestIsDeclinedAtOnce() {
        final RfqDealerAgent d = dealer(1.0, 1.0, true);
        final QuoteId quote = quoted(d, "R1", null);

        d.onRfq(counter(quote, PRICE + 1, null, SIZE));

        assertThat(connector.rfq("DECLINE_COUNTER")).hasSize(1);
    }

    // ---- its answer ----------------------------------------------------------

    @Test
    void aCounterOnAListsLineIsAnsweredAfterItsDelay() {
        final RfqDealerAgent d = dealer(1.0, 0.0, false);
        d.onRfq(new QuoteRequestEvent(0L, new QuoteReqId("L1"), BOND, Side.BUY, SIZE, true, null, "L1"));
        due(d, "L1");
        final QuoteId quote = lastQuoteId();

        d.onRfq(counter(quote, PRICE + 1, Side.BUY, SIZE));
        assertThat(connector.rfq("ACCEPT_COUNTER")).isEmpty();
        assertThat(kernel.wakeupTags()).contains(RfqDealerAgent.counterTag(new QuoteReqId("L1"), BOND));
        answer(d, "L1");

        assertThat(accepted().quote()).isEqualTo(quote);
    }

    @Test
    void aCounterIsAnsweredOnceThoughItsWakeupComesAgain() {
        final RfqDealerAgent d = dealer(1.0, 0.0, false);
        final QuoteId quote = quoted(d, "R1", Side.BUY);
        d.onRfq(counter(quote, PRICE + 1, Side.BUY, SIZE));

        answer(d, "R1");
        answer(d, "R1");

        assertThat(connector.rfq("ACCEPT_COUNTER")).hasSize(1);
        assertThat(d.countersAccepted()).isEqualTo(1L);
    }

    @Test
    void aCounterWhoseQuoteIsRefusedBeforeItsAnswerGoesWithIt() {
        final RfqDealerAgent d = dealer(1.0, 0.0, false);
        final QuoteId first = quoted(d, "R1", Side.BUY);
        observe(d, VALUE + 3.0);
        final QuoteId revision = lastQuoteId();
        d.onRfq(counter(revision, PRICE + 4, Side.BUY, SIZE));

        // The revision refused: the first quote is live again, and the counter on the revision is over.
        d.onRfq(status(revision, QuoteStatusEvent.Status.REJECTED));
        answer(d, "R1");

        assertThat(d.quotesRefused()).isEqualTo(1L);
        assertThat(d.openResponses()).isEqualTo(1);
        assertThat(connector.rfq("ACCEPT_COUNTER")).isEmpty();
        assertThat(connector.rfq("DECLINE_COUNTER")).isEmpty();
        assertThat(first).isNotEqualTo(revision);
    }

    @Test
    void aTradeSinceTheCounterThatWouldTakeItPastItsLimitHasItDecline() {
        final RfqDealerAgent d = dealer(1.0, 0.0, false);
        final QuoteId mine = quoted(d, "R1", Side.BUY);
        final QuoteId other = quoted(d, "R2", Side.BUY);
        d.onRfq(counter(mine, PRICE + 1, Side.BUY, 2_500L));

        d.onExecutionReport(fill(other, Side.SELL, SIZE));
        answer(d, "R1");

        assertThat(connector.rfq("ACCEPT_COUNTER")).isEmpty();
        assertThat(connector.rfq("DECLINE_COUNTER")).singleElement()
                .satisfies(sent -> assertThat(sent.payload()).isEqualTo(mine));
    }

    @Test
    void anAcceptTheConnectorRefusesLeavesTheMarketsWindowToEndTheCounter() {
        final RfqDealerAgent d = dealer(1.0, 0.0, false);
        final QuoteId quote = quoted(d, "R1", Side.BUY);
        d.onRfq(counter(quote, PRICE + 1, Side.BUY, SIZE));

        connector.refuseSends();
        answer(d, "R1");

        assertThat(d.countersAccepted()).isZero();
        assertThat(d.sendFailures()).isEqualTo(1L);
        // The counter is over: the market's window ending it is no longer about a counter of its.
        d.onRfq(status(quote, QuoteStatusEvent.Status.ACCEPTED));
        assertThat(d.countersExpired()).isZero();
    }

    @Test
    void aSellersCounterIsAcceptedAtOrBelowItsLimitAndReQuotedAboveIt() {
        RfqDealerAgent d = dealer(1.0, 1.0, false);
        QuoteId quote = quoted(d, "R1", Side.SELL);
        assertThat(lastQuote().priceFor(Side.SELL)).isEqualTo(PRICE - 2);

        d.onRfq(counter(quote, PRICE - 1, Side.SELL, SIZE));
        answer(d, "R1");
        assertThat(accepted().priceTicks()).isEqualTo(PRICE - 1);

        connector.clearRfq();
        d = dealer(1.0, 1.0, false);
        quote = quoted(d, "R2", Side.SELL);
        d.onRfq(counter(quote, PRICE, Side.SELL, SIZE));
        answer(d, "R2");
        final DealerQuote requote = lastQuote();
        assertThat(requote.counter()).isEqualTo("V1");
        assertThat(requote.priceFor(Side.SELL)).as("its limit, a tick better than its bid").isEqualTo(PRICE - 1);
        assertThat(d.countersRequoted()).isEqualTo(1L);
    }

    @Test
    void aCounterOnTheSideItDidNotQuoteIsDeclined() {
        final RfqDealerAgent d = dealer(1.0, 1.0, false);
        final QuoteId quote = quoted(d, "R1", Side.BUY);

        // It offered to a buyer; a counter to sell to it has no bid of its to improve on.
        d.onRfq(counter(quote, PRICE + 5, Side.SELL, SIZE));
        answer(d, "R1");

        assertThat(connector.rfq("S")).hasSize(1);
        assertThat(connector.rfq("DECLINE_COUNTER")).hasSize(1);
    }

    @Test
    void aTwoWayReQuoteToASellerKeepsTheOfferAboveTheBid() {
        final RfqDealerAgent d = dealer(1.0, 1.0, true);
        final QuoteId quote = quoted(d, "R1", null);
        final DealerQuote first = lastQuote();

        d.onRfq(counter(quote, PRICE, Side.SELL, SIZE));
        answer(d, "R1");

        final DealerQuote requote = lastQuote();
        assertThat(requote.twoWay()).isTrue();
        assertThat(requote.bidPriceTicks()).isEqualTo(PRICE - 1);
        assertThat(requote.offerPriceTicks()).isEqualTo(first.offerPriceTicks());
        assertThat(requote.counter()).isEqualTo("V1");
    }

    @Test
    void aReQuoteTheConnectorRefusesLeavesTheMarketsWindowToEndTheCounter() {
        final RfqDealerAgent d = dealer(1.0, 1.0, false);
        final QuoteId quote = quoted(d, "R1", Side.BUY);
        d.onRfq(counter(quote, PRICE, Side.BUY, SIZE));

        connector.refuseSends();
        answer(d, "R1");

        assertThat(d.countersRequoted()).isZero();
        assertThat(d.countersDeclined()).as("not a decline").isZero();
        assertThat(d.sendFailures()).isEqualTo(1L);
    }

    // ---- reports on a countered quote ----------------------------------------

    @Test
    void aZeroAfterItsAnswerIsNotTakenForTheEndOfTheCounter() {
        final RfqDealerAgent d = dealer(1.0, 0.0, false);
        final QuoteId quote = quoted(d, "R1", Side.BUY);
        d.onRfq(counter(quote, PRICE + 1, Side.BUY, SIZE));
        answer(d, "R1");

        d.onRfq(status(quote, QuoteStatusEvent.Status.ACCEPTED));

        assertThat(d.countersExpired()).isZero();
        assertThat(d.openResponses()).isEqualTo(1);
    }

    @Test
    void itsCounteredQuoteRefusedBeforeItsAnswerIsARefusalOfTheQuote() {
        final RfqDealerAgent d = dealer(1.0, 0.0, false);
        final QuoteId quote = quoted(d, "R1", Side.BUY);
        d.onRfq(counter(quote, PRICE + 1, Side.BUY, SIZE));

        d.onRfq(status(quote, QuoteStatusEvent.Status.REJECTED));

        assertThat(d.quotesRefused()).isEqualTo(1L);
        assertThat(d.counterAnswersRefused()).isZero();
        assertThat(d.openResponses()).isZero();
    }

    @Test
    void itsCounteredQuoteExpiringEndsItsPart() {
        final RfqDealerAgent d = dealer(1.0, 0.0, false);
        final QuoteId quote = quoted(d, "R1", Side.BUY);
        d.onRfq(counter(quote, PRICE + 1, Side.BUY, SIZE));

        d.onRfq(status(quote, QuoteStatusEvent.Status.EXPIRED));

        assertThat(d.quotesExpired()).isEqualTo(1L);
        assertThat(d.countersExpired()).isZero();
        assertThat(d.openResponses()).isZero();
    }

    @Test
    void aReportOnAnEarlierQuoteIsNotAboutTheCounterOnItsRevision() {
        final RfqDealerAgent d = dealer(1.0, 0.0, false);
        final QuoteId first = quoted(d, "R1", Side.BUY);
        observe(d, VALUE + 3.0);
        final QuoteId revision = lastQuoteId();
        d.onRfq(counter(revision, PRICE + 4, Side.BUY, SIZE));

        // The earlier quote removed as a matter of course, the revision replacing it.
        d.onRfq(status(first, QuoteStatusEvent.Status.REMOVED_FROM_MARKET));
        answer(d, "R1");

        assertThat(d.openResponses()).isEqualTo(1);
        assertThat(accepted().quote()).isEqualTo(revision);
    }

    // ---- helpers -------------------------------------------------------------

    /** A dealer with a least edge of {@code edge}, a re-quote chance of {@code requote}, two-way if asked. */
    private RfqDealerAgent dealer(final double edge, final double requote, final boolean twoWay) {
        final RfqDealerAgent d = new RfqDealerAgent(new AgentId("DEALER"), connector, List.of(BOND), new Random(1L),
                new RfqDealerAgent.Settings(0.5, 0.0, 500_000_000L, 0.0, 0.5, 2.0, 600 * SECOND, 5 * SECOND, 0.0,
                        500_000_000L, twoWay, 0.25, requote),
                Map.of(BOND, new RfqDealerAgent.Parameters(new ValueModel(VALUE, 0.0, 1.0, 0.0), 2.0, SIZE, LIMIT,
                        SIZE, 0.5, 2.0, 1.0, edge)));
        AgentDriver.wireKernel(d, kernel);
        observe(d, VALUE);
        return d;
    }

    /** Invited under {@code request} by a requester on {@code side} (null: two-way) and quoted; the quote's id. */
    private QuoteId quoted(final RfqDealerAgent d, final String request, final @Nullable Side side) {
        d.onRfq(new QuoteRequestEvent(0L, new QuoteReqId(request), BOND, side, SIZE, true, null));
        due(d, request);
        return lastQuoteId();
    }

    private void due(final RfqDealerAgent d, final String request) {
        d.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqDealerAgent.quoteTag(new QuoteReqId(request),
                BOND)));
    }

    private void answer(final RfqDealerAgent d, final String request) {
        d.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqDealerAgent.counterTag(new QuoteReqId(request),
                BOND)));
    }

    private void observe(final RfqDealerAgent d, final double value) {
        d.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND, value));
    }

    private static QuoteResponseEvent counter(final QuoteId quote, final long price, final @Nullable Side side,
                                              final long size) {
        return new QuoteResponseEvent(0L, quote, BOND, QuoteResponseEvent.ResponseType.COUNTER, 2, price, "Counter",
                side, size, "V1");
    }

    private static QuoteStatusEvent status(final QuoteId quote, final QuoteStatusEvent.Status s) {
        return new QuoteStatusEvent(0L, null, quote, BOND, s, s.code(), null);
    }

    /** The dealer's fill of {@code quantity} on its quote, trading on {@code side}. */
    private static ExecutionReportEvent fill(final QuoteId quote, final Side side, final long quantity) {
        return new ExecutionReportEvent(0L, new ClOrdId(quote.value()), null, BOND, side, ExecType.TRADE, 0L,
                quantity, quantity, PRICE, null, true);
    }

    private FakeConnector.AcceptedCounter accepted() {
        final List<FakeConnector.RfqSent> accepts = connector.rfq("ACCEPT_COUNTER");
        assertThat(accepts).hasSize(1);
        return (FakeConnector.AcceptedCounter) accepts.get(0).payload();
    }

    private DealerQuote lastQuote() {
        final List<FakeConnector.RfqSent> quotes = connector.rfq("S");
        return (DealerQuote) quotes.get(quotes.size() - 1).payload();
    }

    private QuoteId lastQuoteId() {
        final List<FakeConnector.RfqSent> quotes = connector.rfq("S");
        return new QuoteId(quotes.get(quotes.size() - 1).id());
    }
}

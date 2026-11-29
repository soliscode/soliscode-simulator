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
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RFQ timers (T-0129, F-005 R-24, AC-39 and AC-40): the window a
 * requester gives dealers and its choosing at the window's end, and a
 * dealer's quote life, the window it cannot make, and its quote's expiry.
 * No market: the messages are fed in directly.
 */
final class RfqTimersTest {

    private static final String BOND = "UST10Y";
    private static final String OTHER = "UST30Y";
    private static final double VALUE = 25_600.0;
    private static final long SIZE = 1_000L;
    private static final long LIMIT = 3_000L;
    private static final double MAX_COST = 4.0;
    private static final long SECOND = 1_000_000_000L;
    private static final long WINDOW = 5 * SECOND;
    private static final long LIFE = 3 * SECOND;
    private static final long LIST_LIFE = 15 * SECOND;

    private FakeConnector connector;
    private FakeKernel kernel;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        kernel = new FakeKernel();
    }

    // ---- AC-39: the requester ----------------------------------------------

    @Test
    void aRequestCarriesItsInstrumentsWindowAndIsChosenOnAtItsEnd() {
        final RfqRequesterAgent a = requester(WINDOW, 7L);

        arrive(a);

        final RfqRequest sent = (RfqRequest) connector.rfq("R").get(0).payload();
        assertThat(sent.windowNanos()).isEqualTo(WINDOW);
        assertThat(a.windowsAsked()).isEqualTo(1L);
        assertThat(lastWakeup(RfqRequesterAgent.CHOOSE_TAG)).as("at the window's end, not quote_wait's 3 s")
                .isEqualTo(WINDOW);
    }

    @Test
    void withoutAWindowItSendsNoneChoosesAtQuoteWaitAndDrawsAsWithOne() {
        final RfqRequesterAgent timed = requester(WINDOW, 11L);
        arrive(timed);
        final RfqRequest withWindow = (RfqRequest) connector.rfq("R").get(0).payload();

        connector.clearRfq();
        final RfqRequesterAgent plain = requester(0L, 11L);
        arrive(plain);
        final RfqRequest without = (RfqRequest) connector.rfq("R").get(0).payload();

        assertThat(without.windowNanos()).isZero();
        assertThat(plain.windowsAsked()).isZero();
        assertThat(lastWakeup(RfqRequesterAgent.CHOOSE_TAG)).isEqualTo(3 * SECOND);
        assertThat(without.side()).as("the window draws nothing: the same side from the same seed")
                .isEqualTo(withWindow.side());
        assertThat(without.instrument()).isEqualTo(withWindow.instrument());
    }

    @Test
    void atTheWindowsEndItChoosesAmongTheQuotesStillLiveAnExpiredOneCounted() {
        final RfqRequesterAgent a = requester(WINDOW, 7L);
        final QuoteReqId id = arrive(a);
        final Side side = ((RfqRequest) connector.rfq("R").get(0).payload()).side();
        final boolean buying = side == Side.BUY;
        // The better quote, then the worse; the better one's life passes before the window's end.
        a.onRfq(quote(id, "Q1", 25_600L, side));
        a.onRfq(quote(id, "Q2", buying ? 25_602L : 25_598L, side));
        a.onRfq(status(id, "Q1", QuoteStatusEvent.Status.EXPIRED));
        a.onRfq(status(id, "Q1", QuoteStatusEvent.Status.EXPIRED));

        kernel.advanceSeconds(5.0);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.CHOOSE_TAG));

        final List<FakeConnector.RfqSent> acceptances = connector.rfq("ACCEPT");
        assertThat(acceptances).hasSize(1);
        assertThat(((QuoteAcceptance) acceptances.get(0).payload()).quote()).isEqualTo(new QuoteId("Q2"));
        assertThat(a.quotesExpired()).as("once, while it was live").isEqualTo(1L);
    }

    @Test
    void aListWithAWindowCarriesItOnEveryLineAndIsChosenOnAtItsEnd() {
        final RfqRequesterAgent a = new RfqRequesterAgent(new AgentId("REQ"), connector, List.of(BOND, OTHER),
                new Random(3L), timing(), new RfqRequesterAgent.Lists(1.0, 2, 2, SECOND, 30 * SECOND),
                RfqRequesterAgent.Panel.NONE, RfqRequesterAgent.TwoWay.NONE,
                Map.of(BOND, parameters(0L), OTHER, parameters(0L)));
        AgentDriver.wireKernel(a, kernel);
        observe(a, BOND);
        observe(a, OTHER);

        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));

        @SuppressWarnings("unchecked")
        final List<RfqRequest> lines = (List<RfqRequest>) connector.rfq("RL").get(0).payload();
        assertThat(lines).extracting(RfqRequest::windowNanos).containsExactly(30 * SECOND, 30 * SECOND);
        assertThat(a.windowsAsked()).isEqualTo(2L);
        assertThat(lastWakeup(RfqRequesterAgent.CHOOSE_TAG)).isEqualTo(30 * SECOND);
    }

    @Test
    void aWindowNotShorterThanTheTimeoutIsRefused() {
        assertThatThrownBy(() -> requester(600 * SECOND, 1L)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(BOND);
        assertThatThrownBy(() -> new RfqRequesterAgent.Parameters(new ValueModel(VALUE, 0.0, 1.0, 0.0), SIZE,
                5 * SIZE, MAX_COST, SIZE, 3, 5, 0.0, 0.0, -1L)).isInstanceOf(IllegalArgumentException.class);
    }

    // ---- AC-40: the dealer -------------------------------------------------

    @Test
    void aQuoteIsGoodItsLifeAfterTheWindowsEndARevisionLikewiseAndOnceItHasPassedTheLifeAlone() {
        final RfqDealerAgent d = dealer(LIFE, LIST_LIFE);
        d.onRfq(invitation("R1", null, WINDOW));
        kernel.advanceSeconds(1.0);
        due(d, "R1");

        assertThat(lastQuote().lifeNanos()).as("3 s after the window, 4 s of which are left")
                .isEqualTo(LIFE + 4 * SECOND);
        assertThat(d.quotesTimed()).isEqualTo(1L);

        kernel.advanceSeconds(1.0);
        observe(d, VALUE + 10.0);
        assertThat(d.revised()).isEqualTo(1L);
        assertThat(lastQuote().lifeNanos()).as("a revision: to the same end").isEqualTo(LIFE + 3 * SECOND);

        kernel.advanceSeconds(10.0);
        observe(d, VALUE + 20.0);
        assertThat(d.revised()).isEqualTo(2L);
        assertThat(lastQuote().lifeNanos()).as("past the window: the life from the quote").isEqualTo(LIFE);
        assertThat(d.quotesTimed()).isEqualTo(3L);
    }

    @Test
    void withoutAWindowTheLifeIsFromTheQuoteAndAListsLineHasItsOwn() {
        final RfqDealerAgent d = dealer(LIFE, LIST_LIFE);
        d.onRfq(invitation("R1", null, RfqEvent.NO_WINDOW));
        due(d, "R1");
        assertThat(lastQuote().lifeNanos()).isEqualTo(LIFE);

        d.onRfq(new QuoteRequestEvent(kernel.currentTime(), new QuoteReqId("L1"), OTHER, Side.BUY, SIZE, true,
                null, "L1", WINDOW));
        d.onWakeup(new WakeupContext(kernel, kernel.currentTime(),
                RfqDealerAgent.quoteTag(new QuoteReqId("L1"), OTHER)));
        assertThat(lastQuote().lifeNanos()).isEqualTo(LIST_LIFE + WINDOW);
    }

    @Test
    void withoutAQuoteLifeItSendsNone() {
        final RfqDealerAgent d = dealer(0L, 0L);
        d.onRfq(invitation("R1", null, WINDOW));
        due(d, "R1");

        assertThat(lastQuote().lifeNanos()).isZero();
        assertThat(d.quotesTimed()).isZero();
    }

    @Test
    void aWindowItCannotMakeIsDeclinedAtOnceWithOrWithoutAQuoteLife() {
        for (final long life : new long[] {LIFE, 0L}) {
            connector.clearRfq();
            final RfqDealerAgent d = dealer(life, life);
            // A window of a nanosecond: any delay drawn ends at or after it.
            d.onRfq(invitation("R1", null, 1L));

            assertThat(connector.rfq("AG")).hasSize(1);
            assertThat(d.windowsMissed()).isEqualTo(1L);
            assertThat(d.passed()).isEqualTo(1L);
            assertThat(d.openResponses()).isZero();
        }
    }

    @Test
    void anExpiryOfItsLiveQuoteEndsItsPartAndOneOfARevisedQuoteDoesNot() {
        final RfqDealerAgent d = dealer(LIFE, LIST_LIFE);
        d.onRfq(invitation("R1", null, WINDOW));
        due(d, "R1");
        final String first = connector.rfq("S").get(0).id();
        observe(d, VALUE + 10.0);
        final String revision = connector.rfq("S").get(1).id();

        d.onRfq(status(new QuoteReqId("R1"), first, QuoteStatusEvent.Status.EXPIRED));
        assertThat(d.openResponses()).as("its revision is live").isEqualTo(1);
        assertThat(d.quotesExpired()).isZero();

        // The revision refused: the expired quote is not live again, and its part is over.
        d.onRfq(status(new QuoteReqId("R1"), revision, QuoteStatusEvent.Status.REJECTED));
        assertThat(d.openResponses()).isZero();

        d.onRfq(invitation("R2", null, WINDOW));
        due(d, "R2");
        final String live = connector.rfq("S").get(2).id();
        d.onRfq(status(new QuoteReqId("R2"), live, QuoteStatusEvent.Status.EXPIRED));
        assertThat(d.openResponses()).isZero();
        assertThat(d.quotesExpired()).isEqualTo(1L);
    }

    // ---- helpers -----------------------------------------------------------

    private RfqRequesterAgent requester(final long window, final long seed) {
        final RfqRequesterAgent a = new RfqRequesterAgent(new AgentId("REQ"), connector, List.of(BOND),
                new Random(seed), timing(), RfqRequesterAgent.Lists.NONE, RfqRequesterAgent.Panel.NONE,
                RfqRequesterAgent.TwoWay.NONE, Map.of(BOND, parameters(window)));
        AgentDriver.wireKernel(a, kernel);
        observe(a, BOND);
        return a;
    }

    private static RfqRequesterAgent.Timing timing() {
        return new RfqRequesterAgent.Timing(1.0, 3 * SECOND, 200_000_000L, 600 * SECOND, 5 * SECOND);
    }

    private static RfqRequesterAgent.Parameters parameters(final long window) {
        return new RfqRequesterAgent.Parameters(new ValueModel(VALUE, 0.0, 1.0, 0.0), SIZE, 5 * SIZE, MAX_COST,
                SIZE, RfqRequesterAgent.DEFAULT_DEALERS_MIN, RfqRequesterAgent.DEFAULT_DEALERS_MAX, 0.0, 0.0, window);
    }

    private void observe(final RfqRequesterAgent a, final String instrument) {
        a.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, instrument,
                VALUE));
    }

    private QuoteReqId arrive(final RfqRequesterAgent a) {
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        final List<FakeConnector.RfqSent> requests = connector.rfq("R");
        return new QuoteReqId(requests.get(requests.size() - 1).id());
    }

    private QuoteEvent quote(final QuoteReqId request, final String id, final long price, final Side side) {
        final boolean buying = side == Side.BUY;
        return new QuoteEvent(kernel.currentTime(), request, new QuoteId(id), BOND,
                buying ? RfqEvent.NO_PRICE : price, buying ? 0L : SIZE, buying ? price : RfqEvent.NO_PRICE,
                buying ? SIZE : 0L, true, null);
    }

    private QuoteStatusEvent status(final QuoteReqId request, final String quote, final QuoteStatusEvent.Status s) {
        return new QuoteStatusEvent(kernel.currentTime(), request, new QuoteId(quote), BOND, s, s.code(), null);
    }

    private long lastWakeup(final String tag) {
        final List<String> tags = kernel.wakeupTags();
        for (int k = tags.size() - 1; k >= 0; k--) {
            if (tags.get(k).equals(tag)) {
                return kernel.wakeupDelays().get(k);
            }
        }
        throw new AssertionError("no wakeup " + tag);
    }

    private RfqDealerAgent dealer(final long life, final long listLife) {
        final RfqDealerAgent.Parameters dealing = new RfqDealerAgent.Parameters(new ValueModel(VALUE, 0.0, 1.0, 0.0),
                2.0, SIZE, LIMIT, SIZE, 0.5, 2.0, 1.0);
        final RfqDealerAgent d = new RfqDealerAgent(new AgentId("DEALER"), connector, List.of(BOND, OTHER),
                new Random(1L), new RfqDealerAgent.Settings(0.5, 0.0, 500_000_000L, 0.0, 0.5, 2.0, 600 * SECOND,
                        5 * SECOND, 0.0, 500_000_000L, false, 0.0, 0.5, 1.0, 0.0, life, listLife),
                Map.of(BOND, dealing, OTHER, dealing));
        AgentDriver.wireKernel(d, kernel);
        observe(d, VALUE);
        d.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, OTHER,
                VALUE));
        return d;
    }

    private void observe(final RfqDealerAgent d, final double value) {
        d.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND, value));
    }

    private QuoteRequestEvent invitation(final String id, final @Nullable String list, final long window) {
        return new QuoteRequestEvent(kernel.currentTime(), new QuoteReqId(id), BOND, Side.BUY, SIZE, true, null,
                list, window);
    }

    private void due(final RfqDealerAgent d, final String id) {
        d.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqDealerAgent.quoteTag(new QuoteReqId(id), BOND)));
    }

    private DealerQuote lastQuote() {
        final List<FakeConnector.RfqSent> quotes = connector.rfq("S");
        return (DealerQuote) quotes.get(quotes.size() - 1).payload();
    }
}

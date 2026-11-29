/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestRejectEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * F-005 R-20, AC-29 (T-0122): a requester with a panel names the dealers
 * it asks, by relationship and by each dealer's record with it.
 */
final class RfqDealerSelectionTest {

    private static final String BOND = "UST10Y";
    private static final String OTHER_BOND = "UST30Y";
    private static final String THIRD_BOND = "UST2Y";
    private static final double VALUE = 25_600.0;
    private static final long SIZE = 1_000L;
    private static final double MAX_COST = 4.0;
    private static final long SECOND = 1_000_000_000L;
    private static final List<String> PANEL = List.of("A", "B", "C");
    private static final int MANY = 3_000;

    private FakeConnector connector;
    private FakeKernel kernel;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        kernel = new FakeKernel();
    }

    // ---- how many, and from where -------------------------------------------

    @Test
    void eachRequestNamesWithinItsBoundsWithoutRepeatsAndOnlyFromItsPanel() {
        final List<String> panel = List.of("A", "B", "C", "D", "E", "F");
        final RfqRequesterAgent a = requester(new RfqRequesterAgent.Panel(panel, 1.0, 1.0), 3, 5, 7L, List.of(BOND));
        final Set<Integer> counts = new HashSet<>();
        for (int k = 0; k < 200; k++) {
            final List<String> named = askAndExpire(a);
            assertThat(named).hasSizeBetween(3, 5).doesNotHaveDuplicates();
            assertThat(panel).containsAll(named);
            counts.add(named.size());
        }
        assertThat(counts).as("every count in the bounds is drawn").containsExactlyInAnyOrder(3, 4, 5);
        assertThat(a.dealersNamed()).isEqualTo(connector.rfq("R").stream()
                .mapToLong(s -> ((RfqRequest) s.payload()).dealers().size()).sum());
    }

    @Test
    void aRequestNamesAtMostItsPanel() {
        final RfqRequesterAgent a = requester(new RfqRequesterAgent.Panel(List.of("A", "B"), 0.0, 1.0), 3, 5, 3L,
                List.of(BOND));
        assertThat(askAndExpire(a)).containsExactlyInAnyOrder("A", "B");
    }

    @Test
    void aListNamesOneSetOnEveryLineWithinTheLowestBoundsOfItsLines() {
        final List<String> panel = List.of("A", "B", "C", "D", "E", "F");
        final Map<String, RfqRequesterAgent.Parameters> each = new HashMap<>();
        each.put(BOND, parameters(2, 5));
        each.put(OTHER_BOND, parameters(3, 3));
        each.put(THIRD_BOND, parameters(4, 6));
        final RfqRequesterAgent a = new RfqRequesterAgent(new AgentId("LIST"), connector,
                List.of(BOND, OTHER_BOND, THIRD_BOND), new Random(11L), timing(),
                new RfqRequesterAgent.Lists(1.0, 3, 3, 20 * SECOND), new RfqRequesterAgent.Panel(panel, 0.0, 1.0),
                each);
        AgentDriver.wireKernel(a, kernel);
        for (final String s : List.of(BOND, OTHER_BOND, THIRD_BOND)) {
            a.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, s, VALUE));
        }

        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));

        @SuppressWarnings("unchecked")
        final List<RfqRequest> lines = (List<RfqRequest>) connector.rfq("RL").get(0).payload();
        assertThat(lines).hasSize(3);
        final List<String> dealers = lines.get(0).dealers();
        // The lowest minimum is 2, the lowest maximum 3.
        assertThat(dealers).hasSizeBetween(2, 3).doesNotHaveDuplicates();
        assertThat(lines).allSatisfy(line -> assertThat(line.dealers()).isEqualTo(dealers));
        assertThat(a.listDealersNamed()).isEqualTo(dealers.size());
        for (final String dealer : dealers) {
            assertThat(record(a, dealer).named()).as("each line counted for %s", dealer).isEqualTo(3L);
        }
    }

    @Test
    void withoutAPanelItNamesNoneAndAsksAsBefore() {
        final RfqRequesterAgent before = new RfqRequesterAgent(new AgentId("OLD"), connector, List.of(BOND),
                new Random(5L), timing(), Map.of(BOND, parameters(3, 5)));
        AgentDriver.wireKernel(before, kernel);
        observe(before);
        final List<RfqRequest> old = askMany(before, 50);
        connector.clearRfq();
        final RfqRequesterAgent now = requester(RfqRequesterAgent.Panel.NONE, 3, 5, 5L, List.of(BOND));
        final List<RfqRequest> none = askMany(now, 50);

        assertThat(none).isEqualTo(old);
        assertThat(none).allSatisfy(r -> assertThat(r.dealers()).isEmpty());
        assertThat(now.dealersNamed()).isZero();
    }

    // ---- which ----------------------------------------------------------------

    @Test
    void theFirstOfThePanelIsNamedMoreOftenUnderConcentrationAndAsOftenWithout() {
        final Map<String, Integer> ranked = tally(requester(new RfqRequesterAgent.Panel(PANEL, 1.0, 0.0), 1, 1,
                21L, List.of(BOND)));
        assertThat(ranked.get("A")).isGreaterThan(ranked.get("C") * 2);
        assertThat(ranked.get("A") / (double) MANY).isCloseTo(6.0 / 11.0, within(0.04));

        final Map<String, Integer> even = tally(requester(new RfqRequesterAgent.Panel(PANEL, 0.0, 0.0), 1, 1,
                22L, List.of(BOND)));
        for (final String d : PANEL) {
            assertThat(even.get(d) / (double) MANY).as(d).isCloseTo(1.0 / 3.0, within(0.04));
        }
    }

    @Test
    void aDealerThatNeverAnswersIsNamedLessOftenThanOneThatAlwaysGivesTheBest() {
        final RfqRequesterAgent a = requester(new RfqRequesterAgent.Panel(List.of("GOOD", "SILENT"), 0.0, 1.0), 1,
                1, 31L, List.of(BOND));
        final Map<String, Integer> named = new HashMap<>();
        for (int k = 0; k < 1_000; k++) {
            final QuoteReqId id = arrive(a);
            final String dealer = lastDealers().get(0);
            named.merge(dealer, 1, Integer::sum);
            if ("GOOD".equals(dealer)) {
                a.onRfq(quote(id, "Q" + k, lastSide(), 0L, "GOOD"));
            }
            expire(a, id);
        }
        assertThat(named.get("GOOD")).isGreaterThan(named.getOrDefault("SILENT", 0) * 5);
        assertThat(record(a, "GOOD").score()).isGreaterThan(0.95);
        assertThat(record(a, "SILENT").score()).isLessThan(0.2);
    }

    // ---- the record ----------------------------------------------------------

    @Test
    void theBestPriceEarnsOneAWorseOneAFractionAndNoQuoteNothing() {
        final RfqRequesterAgent a = requester(new RfqRequesterAgent.Panel(PANEL, 0.0, 1.0), 3, 3, 41L,
                List.of(BOND));
        final QuoteReqId id = arrive(a);
        a.onRfq(quote(id, "Q1", lastSide(), 0L, "A"));
        a.onRfq(quote(id, "Q2", lastSide(), 2L, "B"));
        expire(a, id);

        assertThat(record(a, "A").invitations()).isEqualTo(1L);
        assertThat(record(a, "A").credit()).isCloseTo(1.0, within(1e-9));
        assertThat(record(a, "B").credit()).isCloseTo(1.0 - 2.0 / MAX_COST, within(1e-9));
        assertThat(record(a, "C").invitations()).isEqualTo(1L);
        assertThat(record(a, "C").credit()).isZero();
    }

    @Test
    void aWholeMaxCostWorseEarnsNothingAndAQuoteNamingNoPanelDealerSetsTheBestAndCreditsNoOne() {
        final RfqRequesterAgent a = requester(new RfqRequesterAgent.Panel(PANEL, 0.0, 1.0), 3, 3, 42L,
                List.of(BOND));
        final QuoteReqId id = arrive(a);
        a.onRfq(quote(id, "Q1", lastSide(), 1L, "A"));
        a.onRfq(quote(id, "Q2", lastSide(), 0L, null));
        a.onRfq(quote(id, "Q3", lastSide(), 0L, "OUTSIDE"));
        a.onRfq(quote(id, "Q4", lastSide(), (long) MAX_COST + 3L, "B"));
        expire(a, id);

        assertThat(record(a, "A").credit()).isCloseTo(1.0 - 1.0 / MAX_COST, within(1e-9));
        assertThat(record(a, "B").credit()).isZero();
        assertThat(a.record("OUTSIDE")).isNull();
    }

    @Test
    void aRefusedRequestChangesNoRecordAndOthersCountOnce() {
        final RfqRequesterAgent a = requester(new RfqRequesterAgent.Panel(PANEL, 0.0, 1.0), 3, 3, 43L,
                List.of(BOND));
        final QuoteReqId refused = arrive(a);
        a.onRfq(new QuoteRequestRejectEvent(kernel.currentTime(), refused, BOND, 6, "may not be asked"));
        assertThat(record(a, "A").invitations()).isZero();
        assertThat(record(a, "A").named()).isEqualTo(1L);

        // Passed: chosen at its wait, the quote too dear.
        final QuoteReqId passed = arrive(a);
        a.onRfq(quote(passed, "P1", lastSide(), (long) MAX_COST + 10L, "A"));
        choose(a, 3 * SECOND);
        assertThat(connector.rfq("PASS")).hasSize(1);
        assertThat(record(a, "A").invitations()).isEqualTo(1L);

        // Traded: accepted, then filled.
        final QuoteReqId traded = arrive(a);
        final Side side = lastSide();
        a.onRfq(quote(traded, "T1", side, 0L, "B"));
        choose(a, 3 * SECOND);
        final List<FakeConnector.RfqSent> accepts = connector.rfq("ACCEPT");
        final QuoteAcceptance acceptance = (QuoteAcceptance) accepts.get(accepts.size() - 1).payload();
        a.onExecutionReport(new ExecutionReportEvent(kernel.currentTime(), new ClOrdId(accepts.get(0).id()), null,
                BOND, acceptance.side(), ExecType.TRADE, 0L, SIZE, SIZE, (long) VALUE, null, true));
        assertThat(a.traded()).isEqualTo(1L);
        assertThat(record(a, "B").invitations()).isEqualTo(2L);
        assertThat(record(a, "B").credit()).isCloseTo(1.0, within(1e-9));

        // Ended by the market.
        final QuoteReqId ended = arrive(a);
        expire(a, ended);
        assertThat(record(a, "C").invitations()).isEqualTo(3L);

        // Forgotten past its timeout.
        arrive(a);
        kernel.advanceSeconds(700.0);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        assertThat(a.forgotten()).isEqualTo(1L);
        assertThat(record(a, "C").invitations()).isEqualTo(4L);
        assertThat(record(a, "C").named()).isEqualTo(5L + (a.hasOpenRequest(0) ? 1L : 0L));
    }

    @Test
    void aBusinessRejectOfTheRequestChangesNoRecordAndOneOfItsAcceptanceCounts() {
        final RfqRequesterAgent a = requester(new RfqRequesterAgent.Panel(PANEL, 0.0, 1.0), 3, 3, 44L,
                List.of(BOND));
        final QuoteReqId refused = arrive(a);
        a.onBusinessReject(new BusinessRejectEvent(kernel.currentTime(), "R", refused.value(), 0, "refused"));
        assertThat(a.hasOpenRequest(0)).isFalse();
        assertThat(record(a, "A").invitations()).as("a request refused by business reject").isZero();

        final QuoteReqId id = arrive(a);
        a.onRfq(quote(id, "Q1", lastSide(), 0L, "A"));
        choose(a, 3 * SECOND);
        final List<FakeConnector.RfqSent> accepts = connector.rfq("ACCEPT");
        a.onBusinessReject(new BusinessRejectEvent(kernel.currentTime(), "AJ",
                accepts.get(accepts.size() - 1).id(), 0, "refused"));
        assertThat(a.hasOpenRequest(0)).isFalse();
        assertThat(record(a, "A").invitations()).as("an acceptance refused: the request was asked").isEqualTo(1L);
        assertThat(record(a, "A").credit()).isCloseTo(1.0, within(1e-9));
        assertThat(record(a, "B").invitations()).isEqualTo(1L);
        assertThat(record(a, "B").credit()).isZero();
    }

    // ---- helpers ------------------------------------------------------------

    private RfqRequesterAgent requester(final RfqRequesterAgent.Panel panel, final int min, final int max,
                                        final long seed, final List<String> instruments) {
        final Map<String, RfqRequesterAgent.Parameters> each = new HashMap<>();
        for (final String s : instruments) {
            each.put(s, parameters(min, max));
        }
        final RfqRequesterAgent a = new RfqRequesterAgent(new AgentId("REQ"), connector, instruments,
                new Random(seed), timing(), RfqRequesterAgent.Lists.NONE, panel, each);
        AgentDriver.wireKernel(a, kernel);
        observe(a);
        return a;
    }

    private static RfqRequesterAgent.Parameters parameters(final int min, final int max) {
        return new RfqRequesterAgent.Parameters(new ValueModel(VALUE, 0.0, 1.0, 0.0), SIZE, 1_000_000L * SIZE,
                MAX_COST, SIZE, min, max);
    }

    private static RfqRequesterAgent.Timing timing() {
        return new RfqRequesterAgent.Timing(1.0, 3 * SECOND, 200_000_000L, 600 * SECOND, 5 * SECOND);
    }

    private void observe(final RfqRequesterAgent a) {
        a.onPrivateSignal(new PrivateSignal(kernel.currentTime(), PrivateSignal.FUNDAMENTAL_OBSERVATION, BOND, VALUE));
    }

    private QuoteReqId arrive(final RfqRequesterAgent a) {
        final int before = connector.rfq("R").size();
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.ARRIVAL_TAG));
        final List<FakeConnector.RfqSent> requests = connector.rfq("R");
        assertThat(requests.size()).isGreaterThan(before);
        return new QuoteReqId(requests.get(requests.size() - 1).id());
    }

    private RfqRequest lastRequest() {
        final List<FakeConnector.RfqSent> requests = connector.rfq("R");
        return (RfqRequest) requests.get(requests.size() - 1).payload();
    }

    private List<String> lastDealers() {
        return lastRequest().dealers();
    }

    private Side lastSide() {
        return lastRequest().side();
    }

    private void expire(final RfqRequesterAgent a, final QuoteReqId id) {
        a.onRfq(new QuoteStatusEvent(kernel.currentTime(), id, null, BOND, QuoteStatusEvent.Status.EXPIRED, 7,
                null));
    }

    private List<String> askAndExpire(final RfqRequesterAgent a) {
        final QuoteReqId id = arrive(a);
        final List<String> named = lastDealers();
        expire(a, id);
        return named;
    }

    private List<RfqRequest> askMany(final RfqRequesterAgent a, final int n) {
        for (int k = 0; k < n; k++) {
            final QuoteReqId id = arrive(a);
            expire(a, id);
        }
        return connector.rfq("R").stream().map(s -> (RfqRequest) s.payload()).toList();
    }

    private Map<String, Integer> tally(final RfqRequesterAgent a) {
        final Map<String, Integer> named = new HashMap<>();
        for (int k = 0; k < MANY; k++) {
            for (final String d : askAndExpire(a)) {
                named.merge(d, 1, Integer::sum);
            }
        }
        return named;
    }

    private void choose(final RfqRequesterAgent a, final long afterNanos) {
        kernel.advanceSeconds(afterNanos / 1e9);
        a.onWakeup(new WakeupContext(kernel, kernel.currentTime(), RfqRequesterAgent.CHOOSE_TAG));
    }

    /** A quote {@code ticksWorse} from the value against a requester on {@code side}, from {@code dealer}. */
    private QuoteEvent quote(final QuoteReqId request, final String quote, final Side side, final long ticksWorse,
                             final @Nullable String dealer) {
        final long price = side == Side.BUY ? (long) VALUE + ticksWorse : (long) VALUE - ticksWorse;
        return new QuoteEvent(kernel.currentTime(), request, new QuoteId(quote), BOND,
                side == Side.SELL ? price : RfqEvent.NO_PRICE, side == Side.SELL ? SIZE : 0L,
                side == Side.BUY ? price : RfqEvent.NO_PRICE, side == Side.BUY ? SIZE : 0L, true, null, dealer);
    }

    private static RfqRequesterAgent.DealerRecord record(final RfqRequesterAgent a, final String dealer) {
        final RfqRequesterAgent.DealerRecord r = a.record(dealer);
        assertThat(r).as("%s is on the panel", dealer).isNotNull();
        return r;
    }
}

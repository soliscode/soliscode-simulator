/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.report;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataEvent.DepthLevel;
import com.soliscode.simulator.agent.api.Side;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Unit tests for {@link MarketTape} (F-010 R-08, AC-09): the time-weighted
 * spread and size against an independent computation over a recorded
 * sequence of books, a book delivered to several agents counted once,
 * trades counted once, an unobserved instrument, volatility from known
 * returns, intervals, and no allocation per event.
 */
final class MarketTapeTest {

    private static final long SECOND = 1_000_000_000L;
    private static final AgentId MAKER = new AgentId("MAKER");
    private static final AgentId TAKER = new AgentId("TAKER");
    private final List<Event> delivered = new ArrayList<>();

    private MarketTape tape(final String... symbols) {
        final List<Double> ticks = new ArrayList<>();
        for (int i = 0; i < symbols.length; i++) {
            ticks.add(0.01);
        }
        return new MarketTape((target, event) -> delivered.add(event), List.of(symbols), ticks, 0L, 10 * SECOND,
                ReportSettings.DEFAULT_SESSION_NANOS);
    }

    @Test
    void theSpreadAndSizeShouldBeWeightedByTimeAsAnIndependentComputationGives() {
        final MarketTape tape = tape("AAA");
        final Random random = new Random(58);
        // A recorded sequence of books: (time, bid, bid size, ask, ask size), some one-sided.
        final List<long[]> books = new ArrayList<>();
        long t = 0L;
        for (int i = 0; i < 500; i++) {
            t += 1 + random.nextInt(3 * (int) (SECOND / 1_000_000)) * 1_000_000L;
            final long bid = 10_000 + random.nextInt(20);
            final boolean oneSided = random.nextInt(10) == 0;
            books.add(new long[] {t, bid, 100 + random.nextInt(50), oneSided ? 0 : bid + 1 + random.nextInt(5),
                    oneSided ? 0 : 100 + random.nextInt(50)});
        }
        final long end = t + SECOND;
        for (final long[] book : books) {
            tape.enqueue(MAKER, book("AAA", book[0], book[1], book[2], book[3], book[4]));
        }

        final InstrumentLine line = tape.report(end, false).run().get(0);

        // Independently: each book holds until the next, and counts only while it has both sides.
        double quoted = 0.0;
        double spreadTime = 0.0;
        double bpsTime = 0.0;
        double sizeTime = 0.0;
        for (int i = 0; i < books.size(); i++) {
            final long[] book = books.get(i);
            final long until = i + 1 < books.size() ? books.get(i + 1)[0] : end;
            if (book[3] > 0) {
                final double dt = until - book[0];
                quoted += dt;
                spreadTime += (book[3] - book[1]) * dt;
                bpsTime += (book[3] - book[1]) / ((book[3] + book[1]) / 2.0) * 10_000 * dt;
                sizeTime += (book[2] + book[4]) / 2.0 * dt;
            }
        }
        assertThat(line.spreadTicks()).isCloseTo(spreadTime / quoted, within(1e-9));
        assertThat(line.spreadBps()).isCloseTo(bpsTime / quoted, within(1e-9));
        assertThat(line.topSize()).isCloseTo(sizeTime / quoted, within(1e-9));
        assertThat(line.quotedFraction()).isCloseTo(quoted / end, within(1e-9));
        assertThat(delivered).hasSize(500);
    }

    @Test
    void aBookDeliveredToSeveralAgentsShouldCountOnce() {
        final MarketTape once = tape("AAA");
        final MarketTape thrice = tape("AAA");
        for (int i = 0; i < 10; i++) {
            final long t = i * SECOND;
            once.enqueue(MAKER, book("AAA", t, 100, 10, 102 + i % 3, 10));
            for (final AgentId agent : List.of(MAKER, TAKER, new AgentId("OTHER"))) {
                thrice.enqueue(agent, book("AAA", t + 1_000, 100, 10, 102 + i % 3, 10));
            }
        }

        assertThat(thrice.report(20 * SECOND, false).run().get(0).spreadTicks())
                .isCloseTo(once.report(20 * SECOND, false).run().get(0).spreadTicks(), within(1e-3));
    }

    /** F-009 AC-18 (T-0136): the books given to each described agent's mailbox, in the order described. */
    @Test
    void eachDescribedAgentsBookUpdatesShouldBeCountedWithItsProtocols() {
        final MarketTape tape = tape("AAA");
        tape.describe(TAKER, "takers", 0, "NoiseAgent", "fix-4.4", "fix-5.0sp2");
        tape.describe(MAKER, "makers", 0, "MarketMakerAgent", "fix-4.4", "fix-4.4");
        for (int i = 0; i < 3; i++) {
            tape.enqueue(TAKER, book("AAA", i * SECOND, 100, 10, 102, 10));
        }
        tape.enqueue(MAKER, book("AAA", 4 * SECOND, 100, 10, 102, 10));
        tape.enqueue(new AgentId("UNDESCRIBED"), book("AAA", 5 * SECOND, 100, 10, 102, 10));

        assertThat(tape.report(10 * SECOND, false).agents()).containsExactly(
                new AgentRow("TAKER", "takers", 0, "NoiseAgent", "fix-4.4", "fix-5.0sp2", 3),
                new AgentRow("MAKER", "makers", 0, "MarketMakerAgent", "fix-4.4", "fix-4.4", 1));
        assertThat(delivered).as("every event still goes on").hasSize(5);
    }

    @Test
    void aTradeShouldCountOnceFromTheBuyersFill() {
        final MarketTape tape = tape("AAA");
        tape.enqueue(TAKER, fill("AAA", Side.BUY, ExecType.PARTIAL_FILL, 30, 10_001));
        tape.enqueue(MAKER, fill("AAA", Side.SELL, ExecType.PARTIAL_FILL, 30, 10_001));
        tape.enqueue(TAKER, fill("AAA", Side.BUY, ExecType.FILL, 10, 10_005));
        tape.enqueue(MAKER, fill("AAA", Side.SELL, ExecType.FILL, 10, 10_005));
        tape.enqueue(TAKER, fill("AAA", Side.BUY, ExecType.NEW, 0, 0));

        final InstrumentLine line = tape.report(SECOND, false).run().get(0);

        assertThat(line.trades()).isEqualTo(2L);
        assertThat(line.volume()).isEqualTo(40L);
        assertThat(line.lastPrice()).isCloseTo(100.05, within(1e-9));
        assertThat(line.vwap()).isCloseTo((30 * 100.01 + 10 * 100.05) / 40, within(1e-9));
    }

    @Test
    void anInstrumentNobodyMentionedShouldBeUnobserved() {
        final MarketTape tape = tape("AAA", "BBB");
        tape.enqueue(MAKER, book("AAA", SECOND, 100, 10, 101, 10));

        final List<InstrumentLine> lines = tape.report(2 * SECOND, false).run();

        assertThat(lines.get(0).observed()).isTrue();
        assertThat(lines.get(1).observed()).isFalse();
        assertThat(lines.get(1).trades()).isZero();
        assertThat(lines.get(1).spreadTicks()).isNaN();
    }

    @Test
    void volatilityShouldComeFromTheMidAtEachReturnInterval() {
        final MarketTape tape = tape("AAA");
        // The mid alternates 100 and 101 at every 10 s sample: returns of +ln(1.01) and -ln(1.01).
        final List<Double> returns = new ArrayList<>();
        for (int k = 0; k < 20; k++) {
            final long bid = k % 2 == 0 ? 9_999 : 10_099;
            tape.enqueue(MAKER, book("AAA", k * 10 * SECOND + 1, bid, 10, bid + 2, 10));
        }
        double previous = Double.NaN;
        for (int k = 1; k <= 19; k++) {
            // The sample at k × 10 s sees the book set just after (k - 1) × 10 s.
            final double mid = (k - 1) % 2 == 0 ? 10_000.0 : 10_100.0;
            if (!Double.isNaN(previous)) {
                returns.add(Math.log(mid / previous));
            }
            previous = mid;
        }
        final double mean = returns.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
        final double variance = returns.stream().mapToDouble(r -> (r - mean) * (r - mean)).sum()
                / (returns.size() - 1);

        final InstrumentLine line = tape.report(19 * 10 * SECOND + 5, false).run().get(0);

        assertThat(line.returns()).isEqualTo(returns.size());
        assertThat(line.volatilityDailyPct()).isCloseTo(
                Math.sqrt(variance * ReportSettings.DEFAULT_SESSION_NANOS / (10.0 * SECOND)) * 100, within(1e-9));
    }

    @Test
    void anIntervalShouldStartWhereTheLastEnded() {
        final MarketTape tape = tape("AAA");
        tape.enqueue(TAKER, fill("AAA", Side.BUY, ExecType.FILL, 5, 10_000));
        final Report first = tape.report(SECOND, true);
        tape.enqueue(TAKER, fill("AAA", Side.BUY, ExecType.FILL, 7, 10_000));

        final Report second = tape.report(2 * SECOND, true);

        assertThat(first.interval().get(0).volume()).isEqualTo(5L);
        assertThat(second.interval().get(0).volume()).isEqualTo(7L);
        assertThat(second.run().get(0).volume()).isEqualTo(12L);
        assertThat(second.intervalStartNanos()).isEqualTo(SECOND);
    }

    @Test
    void anEventShouldAllocateNothing() {
        final MarketTape tape = new MarketTape((target, event) -> { }, List.of("AAA", "BBB"), List.of(0.01, 0.01),
                0L, 10 * SECOND, ReportSettings.DEFAULT_SESSION_NANOS);
        final MarketDataEvent[] books = new MarketDataEvent[64];
        for (int i = 0; i < books.length; i++) {
            books[i] = book(i % 2 == 0 ? "AAA" : "BBB", i * SECOND, 100 + i % 5, 10, 106 + i % 3, 10);
        }
        final ExecutionReportEvent trade = fill("AAA", Side.BUY, ExecType.FILL, 1, 101);
        final com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        for (int i = 0; i < 100_000; i++) {
            tape.enqueue(MAKER, books[i % books.length]);
        }
        final long thread = Thread.currentThread().threadId();
        final long before = threads.getThreadAllocatedBytes(thread);
        final int events = 1_000_000;
        for (int i = 0; i < events; i++) {
            tape.enqueue(MAKER, i % 10 == 0 ? trade : books[i % books.length]);
        }
        final long allocated = threads.getThreadAllocatedBytes(thread) - before;

        assertThat((double) allocated / events).as("bytes allocated per event").isLessThan(0.1);
    }

    private static MarketDataEvent book(final String symbol, final long at, final long bid, final long bidSize,
                                        final long ask, final long askSize) {
        return new MarketDataEvent(at, symbol, bid == 0 ? List.of() : List.of(new DepthLevel(bid, bidSize)),
                ask == 0 ? List.of() : List.of(new DepthLevel(ask, askSize)), 0L, 0L);
    }

    private static ExecutionReportEvent fill(final String symbol, final Side side, final ExecType type,
                                             final long quantity, final long priceTicks) {
        return new ExecutionReportEvent(0L, new ClOrdId("C1"), null, symbol, side, type, 0L, quantity, quantity,
                priceTicks, null);
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.report;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Objects;

/**
 * The {@link RfqTape}'s running counts and sums for every instrument over one period (#116); guarded by the
 * tape's lock. Kept apart from the tape only for its size.
 */
final class RfqPeriodCounts {

    /** What is counted, by instrument. */
    enum Count {
        SENT, REFUSED, TRADED, PASSED, EXPIRED, FORGOTTEN, QUOTED, QUOTES_SHOWN, DRAWN_QUOTES, ACCEPTED,
        ACCEPTANCES_REFUSED, INVITATIONS, DEALER_QUOTED, DEALER_DECLINED, REVISIONS, WITHDRAWALS, RFQ_VOLUME,
        REQUESTS_RECOVERED, REQUESTS_LOST, QUOTES_RECOVERED, QUOTES_LOST,
        LIST_LINES_SENT, LIST_LINES_REFUSED, LIST_LINES_QUOTED, LIST_LINES_TRADED, LIST_LINES_PASSED,
        LIST_LINES_EXPIRED, LIST_LINES_FORGOTTEN, LIST_QUOTES_SHOWN, LIST_DRAWN_QUOTES, LIST_ACCEPTED,
        LIST_ACCEPTANCES_REFUSED, DEALER_LIST_LINES,
        TWO_WAY_SENT, TWO_WAY_REFUSED, TWO_WAY_QUOTED, TWO_WAY_TRADED, TWO_WAY_QUOTES_SHOWN, TWO_WAY_DEALER_QUOTED,
        COUNTERS_SENT, COUNTERS_ACCEPTED, COUNTERS_REQUOTED, COUNTERS_DECLINED,
        COVERED_TRADES,
        TIMED_REQUESTS, ENDED_UNQUOTED, ENDED_QUOTES_EXPIRED, TIMED_QUOTES, QUOTES_EXPIRED
    }

    /** What is summed, to a mean, by instrument. */
    enum Sum {
        QUOTED_EDGE, TRADED_EDGE, LIST_QUOTED_EDGE, LIST_TRADED_EDGE, TWO_WAY_WIDTH, TWO_WAY_TRADED_EDGE,
        COUNTER_IMPROVEMENT, REQUOTE_IMPROVEMENT, COVER_DISTANCE, WINDOW_SECONDS
    }

    /** The settled single requests by the quotes they drew: 0 to 4, and 5 or more; then by instrument. */
    final long[][] drew;
    private final EnumMap<Count, long[]> counts = new EnumMap<>(Count.class);
    private final EnumMap<Sum, double[]> sums = new EnumMap<>(Sum.class);
    private final EnumMap<Sum, long[]> sumCounts = new EnumMap<>(Sum.class);

    /**
     * Counts for {@code n} instruments, all zero.
     *
     * @param n how many instruments
     */
    RfqPeriodCounts(final int n) {
        for (final Count count : Count.values()) {
            counts.put(count, new long[n]);
        }
        drew = new long[RfqLine.DREW_BUCKETS][n];
        for (final Sum sum : Sum.values()) {
            sums.put(sum, new double[n]);
            sumCounts.put(sum, new long[n]);
        }
    }

    /** Instrument {@code i}'s figures over the period, with {@code open} requests as of its end. */
    RfqLine line(final String symbol, final int i, final long open) {
        final List<Long> byDrawn = new ArrayList<>(RfqLine.DREW_BUCKETS);
        for (final long[] bucket : drew) {
            byDrawn.add(bucket[i]);
        }
        return new RfqLine(symbol, c(Count.SENT, i), c(Count.REFUSED, i), c(Count.TRADED, i),
                c(Count.PASSED, i), c(Count.EXPIRED, i), c(Count.FORGOTTEN, i), open, c(Count.QUOTED, i),
                c(Count.QUOTES_SHOWN, i), byDrawn, c(Count.DRAWN_QUOTES, i), c(Count.ACCEPTED, i),
                c(Count.ACCEPTANCES_REFUSED, i), c(Count.INVITATIONS, i), c(Count.DEALER_QUOTED, i),
                c(Count.DEALER_DECLINED, i), c(Count.REVISIONS, i), c(Count.WITHDRAWALS, i),
                mean(Sum.QUOTED_EDGE, i), mean(Sum.TRADED_EDGE, i), c(Count.RFQ_VOLUME, i),
                c(Count.REQUESTS_RECOVERED, i), c(Count.REQUESTS_LOST, i), c(Count.QUOTES_RECOVERED, i),
                c(Count.QUOTES_LOST, i), new RfqLine.Lists(c(Count.LIST_LINES_SENT, i),
                c(Count.LIST_LINES_REFUSED, i), c(Count.LIST_LINES_QUOTED, i), c(Count.LIST_LINES_TRADED, i),
                c(Count.LIST_LINES_PASSED, i), c(Count.LIST_LINES_EXPIRED, i), c(Count.LIST_LINES_FORGOTTEN, i),
                c(Count.LIST_QUOTES_SHOWN, i), c(Count.LIST_DRAWN_QUOTES, i), c(Count.LIST_ACCEPTED, i),
                c(Count.LIST_ACCEPTANCES_REFUSED, i), mean(Sum.LIST_QUOTED_EDGE, i),
                mean(Sum.LIST_TRADED_EDGE, i), c(Count.DEALER_LIST_LINES, i)),
                new RfqLine.TwoWay(c(Count.TWO_WAY_SENT, i), c(Count.TWO_WAY_REFUSED, i),
                        c(Count.TWO_WAY_QUOTED, i), c(Count.TWO_WAY_TRADED, i), c(Count.TWO_WAY_QUOTES_SHOWN, i),
                        c(Count.TWO_WAY_DEALER_QUOTED, i), mean(Sum.TWO_WAY_WIDTH, i),
                        mean(Sum.TWO_WAY_TRADED_EDGE, i)),
                new RfqLine.Counters(c(Count.COUNTERS_SENT, i), c(Count.COUNTERS_ACCEPTED, i),
                        c(Count.COUNTERS_REQUOTED, i), c(Count.COUNTERS_DECLINED, i),
                        mean(Sum.COUNTER_IMPROVEMENT, i), mean(Sum.REQUOTE_IMPROVEMENT, i)),
                new RfqLine.Covers(c(Count.COVERED_TRADES, i), mean(Sum.COVER_DISTANCE, i)),
                new RfqLine.Timers(c(Count.TIMED_REQUESTS, i), mean(Sum.WINDOW_SECONDS, i),
                        c(Count.ENDED_UNQUOTED, i), c(Count.ENDED_QUOTES_EXPIRED, i), c(Count.TIMED_QUOTES, i),
                        c(Count.QUOTES_EXPIRED, i)));
    }

    /** The count's figures, by instrument; every count has them from the start. */
    long[] countRow(final Count count) {
        return Objects.requireNonNull(counts.get(count));
    }

    /** The sum's total, by instrument. */
    double[] sumRow(final Sum sum) {
        return Objects.requireNonNull(sums.get(sum));
    }

    /** How many the sum adds up, by instrument. */
    long[] sumCountRow(final Sum sum) {
        return Objects.requireNonNull(sumCounts.get(sum));
    }

    private long c(final Count count, final int i) {
        return countRow(count)[i];
    }

    private double mean(final Sum sum, final int i) {
        final long n = sumCountRow(sum)[i];
        return n == 0L ? Double.NaN : sumRow(sum)[i] / n;
    }

    /** Start a new period: every count and sum back to zero. */
    void clear() {
        for (final long[] row : counts.values()) {
            Arrays.fill(row, 0L);
        }
        for (final long[] row : drew) {
            Arrays.fill(row, 0L);
        }
        for (final double[] row : sums.values()) {
            Arrays.fill(row, 0.0);
        }
        for (final long[] row : sumCounts.values()) {
            Arrays.fill(row, 0L);
        }
    }
}

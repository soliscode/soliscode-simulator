/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import com.soliscode.simulator.agent.api.ClOrdId;

/**
 * Issues the ClOrdIDs (tag 11) of one connector (F-003 R-19, T-0078):
 * IDs that never repeat for a session name, and that sort, as text and
 * as numbers, after every ID sent before them, whatever market the
 * simulator runs against.
 *
 * <p>An ID is 18 decimal digits: a base of 12, then a counter of 6. The
 * base is the wall-clock time the source took it, in milliseconds since
 * 2020-01-01 UTC, and is later than every base taken before it in the
 * process: when the clock has not moved on since the last one, it is the
 * last one plus one. The counter runs from 1 to 999,999; the next ID
 * after that takes a new base and starts the counter again. So every ID
 * of a connector made later sorts after every ID of one made earlier,
 * and across processes the same holds while the wall clock does not go
 * back between them. Twelve digits of milliseconds last until 2051.
 *
 * <p>Digits only, and of a fixed width, so that a venue that wants a
 * number, or compares IDs as text, or allows no more than 20
 * characters, takes them. They carry no agent's name: the session they
 * are sent on says whose they are.
 *
 * <p>Safe to use from several threads.
 */
public final class ClOrdIdSource {

    /** 2020-01-01T00:00:00Z, in milliseconds since the epoch. */
    static final long BASE_EPOCH_MILLIS = 1_577_836_800_000L;
    static final int BASE_DIGITS = 12;
    static final int COUNTER_DIGITS = 6;
    static final long MAX_COUNTER = 999_999L;
    private static final long MAX_BASE = 999_999_999_999L;
    /** The latest base taken in this process, by any source. */
    private static final AtomicLong LAST_BASE = new AtomicLong();

    private final LongSupplier wallClockMillis;
    private final AtomicLong lastBase;
    private long base;
    private long counter;

    /** A source on the wall clock, sharing the process's latest base with every other. */
    public ClOrdIdSource() {
        this(System::currentTimeMillis, LAST_BASE);
    }

    /**
     * @param wallClockMillisArg the time, in milliseconds since the epoch
     * @param lastBaseArg        the latest base taken by any source this
     *                           one must sort after
     */
    ClOrdIdSource(final LongSupplier wallClockMillisArg, final AtomicLong lastBaseArg) {
        this.wallClockMillis = Objects.requireNonNull(wallClockMillisArg, "wallClockMillis");
        this.lastBase = Objects.requireNonNull(lastBaseArg, "lastBase");
        this.base = takeBase();
    }

    /**
     * The next ID.
     *
     * @return an id this source has not given before
     */
    public synchronized ClOrdId next() {
        if (counter == MAX_COUNTER) {
            base = takeBase();
            counter = 0L;
        }
        counter++;
        final char[] digits = new char[BASE_DIGITS + COUNTER_DIGITS];
        write(digits, 0, BASE_DIGITS, base);
        write(digits, BASE_DIGITS, COUNTER_DIGITS, counter);
        return new ClOrdId(new String(digits));
    }

    /** A base later than every base taken before it. */
    private long takeBase() {
        final long clock = wallClockMillis.getAsLong();
        final long now = clock - BASE_EPOCH_MILLIS;
        final long taken = lastBase.accumulateAndGet(now, (last, sinceEpoch) -> Math.max(sinceEpoch, last + 1L));
        if (now < 0L || taken > MAX_BASE) {
            throw new IllegalStateException("the wall clock, " + clock
                    + " ms since the epoch, is outside the years ClOrdIDs can be made for (2020 to 2051)");
        }
        return taken;
    }

    private static void write(final char[] into, final int at, final int width, final long value) {
        long rest = value;
        for (int i = at + width - 1; i >= at; i--) {
            into[i] = (char) ('0' + rest % 10L);
            rest /= 10L;
        }
    }
}

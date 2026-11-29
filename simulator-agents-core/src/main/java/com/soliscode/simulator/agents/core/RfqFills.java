/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.ArrayDeque;

import org.agrona.collections.Object2LongHashMap;

/**
 * The ids under which an agent's RFQ fills may come, each with the
 * {@code CumQty} applied so far (T-0087, F-005 R-15): an acceptance's
 * {@code QuoteRespID}, each quote the agent sent, each request. A fill is
 * applied by the rise in {@code CumQty} under its id, as an order's is,
 * so a repeat changes nothing and a quote filled in parts is followed.
 *
 * <p>The latest {@value #CAPACITY} ids are remembered, finished ones
 * among them, so that a repeat of a fill, or a later part of one, that
 * comes after the kind has ended its request is still measured against
 * what was applied (T-0087 review). Not thread-safe: an agent's handlers
 * run one at a time.
 */
final class RfqFills {

    /** How many ids are remembered at most. */
    static final int CAPACITY = 4096;

    private static final long MISSING = Long.MIN_VALUE;
    /** An id registered and not yet filled. */
    private static final long EXPECTED = -1L;

    private final Object2LongHashMap<String> cumQty = new Object2LongHashMap<>(MISSING);
    private final ArrayDeque<String> order = new ArrayDeque<>();

    /** Remember an id a fill may come under. */
    void expect(final String id) {
        if (cumQty.getValue(id) == MISSING) {
            remember(id, EXPECTED);
        }
    }

    /** Whether a fill may come under this id. */
    boolean knows(final String id) {
        return cumQty.getValue(id) != MISSING;
    }

    /**
     * Take a fill report under {@code id} with its cumulative quantity.
     *
     * @return the quantity it adds, 0 if it adds none (a repeat)
     */
    long take(final String id, final long reportedCumQty) {
        final long held = cumQty.getValue(id);
        final long applied = held == MISSING || held == EXPECTED ? 0L : held;
        final long rise = reportedCumQty - applied;
        if (rise <= 0L) {
            return 0L;
        }
        if (held == MISSING) {
            remember(id, reportedCumQty);
        } else {
            cumQty.put(id, reportedCumQty);
        }
        return rise;
    }

    /** How many ids are held. */
    int size() {
        return cumQty.size();
    }

    private void remember(final String id, final long value) {
        cumQty.put(id, value);
        order.addLast(id);
        while (order.size() > CAPACITY) {
            cumQty.removeKey(order.removeFirst());
        }
    }
}

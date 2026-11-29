/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.concurrent.atomic.AtomicLongArray;

import com.soliscode.simulator.agent.api.Side;

/**
 * An agent's position and P&amp;L per instrument, held in primitive
 * arrays indexed by the agent's instrument index, so applying a fill
 * allocates nothing (ADR-002).
 *
 * <p>Accounting is average-cost. For each instrument the book holds a
 * signed position and the cost of the open position: the sum of entry
 * price times quantity for the shares currently held or owed. A fill
 * that adds to the position adds to the cost. A fill that reduces it
 * releases a proportional share of the cost and books the difference
 * between that and the fill's value as realised P&amp;L. A fill larger
 * than the position closes it and opens the remainder on the other
 * side.
 *
 * <p>All amounts are in price ticks times shares. The proportional
 * cost release divides, so a partial close can round by less than one
 * tick-share; closing a position entirely releases its exact cost, so
 * the rounding never accumulates across a round trip.
 *
 * <p>Only the agent's handlers apply fills. Each figure is written
 * with release and read with acquire, so another thread reading it
 * sees each as the handlers last wrote it (T-0155); figures read one
 * after another are not a set taken at one moment. The unrealised
 * P&amp;L needs the position and its cost from the same fill: each
 * instrument has a version, odd while a fill is being applied, and a
 * reader takes the pair again if the version was odd or moved. The
 * handlers never wait; only a reader on another thread can retry.
 */
final class PositionBook {

    private final AtomicLongArray position;
    private final AtomicLongArray openCost;
    private final AtomicLongArray realisedPnl;
    private final AtomicLongArray boughtQuantity;
    private final AtomicLongArray soldQuantity;
    /** Each instrument's version: odd while a fill changes its position and cost, even otherwise. */
    private final AtomicLongArray version;

    PositionBook(final int instrumentCount) {
        this.position = new AtomicLongArray(instrumentCount);
        this.openCost = new AtomicLongArray(instrumentCount);
        this.realisedPnl = new AtomicLongArray(instrumentCount);
        this.boughtQuantity = new AtomicLongArray(instrumentCount);
        this.soldQuantity = new AtomicLongArray(instrumentCount);
        this.version = new AtomicLongArray(instrumentCount);
    }

    void applyFill(final int instrument, final Side side, final long quantity, final long priceTicks) {
        final long before = version.getAcquire(instrument);
        version.setRelease(instrument, before + 1L);
        try {
            apply(instrument, side, quantity, priceTicks);
        } finally {
            version.setRelease(instrument, before + 2L);
        }
    }

    private void apply(final int instrument, final Side side, final long quantity, final long priceTicks) {
        final boolean buy = isBuy(side);
        if (buy) {
            add(boughtQuantity, instrument, quantity);
        } else {
            add(soldQuantity, instrument, quantity);
        }
        final long held = position.getAcquire(instrument);
        final long cost = openCost.getAcquire(instrument);
        final boolean adds = held == 0L || (held > 0L) == buy;
        if (adds) {
            openCost.setRelease(instrument, cost + quantity * priceTicks);
            position.setRelease(instrument, held + (buy ? quantity : -quantity));
            return;
        }
        final long heldAbs = Math.abs(held);
        final long closing = Math.min(quantity, heldAbs);
        final long costReleased = closing == heldAbs ? cost : cost * closing / heldAbs;
        final long proceeds = closing * priceTicks;
        // Closing a long sells above cost for a gain; closing a short buys below cost for a gain.
        add(realisedPnl, instrument, held > 0L ? proceeds - costReleased : costReleased - proceeds);

        final long opening = quantity - closing;
        if (opening > 0L) {
            openCost.setRelease(instrument, opening * priceTicks);
            position.setRelease(instrument, buy ? opening : -opening);
        } else {
            openCost.setRelease(instrument, cost - costReleased);
            position.setRelease(instrument, held + (buy ? closing : -closing));
        }
    }

    /** Signed position: positive long, negative short. */
    long position(final int instrument) {
        return position.getAcquire(instrument);
    }

    long realisedPnl(final int instrument) {
        return realisedPnl.getAcquire(instrument);
    }

    /**
     * P&amp;L on the open position if it were closed at {@code markTicksTimesTwo / 2}. The mark is passed
     * doubled so that a mid between two integer prices needs no fraction.
     */
    long unrealisedPnl(final int instrument, final long markTicksTimesTwo) {
        long held;
        long cost;
        long seen;
        do {
            seen = version.getAcquire(instrument);
            held = position.getAcquire(instrument);
            cost = openCost.getAcquire(instrument);
        } while ((seen & 1L) != 0L || version.getAcquire(instrument) != seen);
        if (held == 0L) {
            return 0L;
        }
        final long value = Math.abs(held) * markTicksTimesTwo / 2L;
        return held > 0L ? value - cost : cost - value;
    }

    long boughtQuantity(final int instrument) {
        return boughtQuantity.getAcquire(instrument);
    }

    long soldQuantity(final int instrument) {
        return soldQuantity.getAcquire(instrument);
    }

    /** Sides that add to a long position. Short-sale variants reduce it, like a plain sell. */
    static boolean isBuy(final Side side) {
        return side == Side.BUY || side == Side.BUY_MINUS;
    }

    /** Adds to a figure only the handlers write: no read-modify-write is needed, only its publication. */
    private static void add(final AtomicLongArray figures, final int instrument, final long amount) {
        figures.setRelease(instrument, figures.getAcquire(instrument) + amount);
    }
}

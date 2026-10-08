package com.soliscode.simulator.agents.core;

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
 */
final class PositionBook {

    private final long[] position;
    private final long[] openCost;
    private final long[] realisedPnl;
    private final long[] boughtQuantity;
    private final long[] soldQuantity;

    PositionBook(final int instrumentCount) {
        this.position = new long[instrumentCount];
        this.openCost = new long[instrumentCount];
        this.realisedPnl = new long[instrumentCount];
        this.boughtQuantity = new long[instrumentCount];
        this.soldQuantity = new long[instrumentCount];
    }

    void applyFill(final int instrument, final Side side, final long quantity, final long priceTicks) {
        final boolean buy = isBuy(side);
        if (buy) {
            boughtQuantity[instrument] += quantity;
        } else {
            soldQuantity[instrument] += quantity;
        }
        final long held = position[instrument];
        final boolean adds = held == 0L || (held > 0L) == buy;
        if (adds) {
            position[instrument] = held + (buy ? quantity : -quantity);
            openCost[instrument] += quantity * priceTicks;
            return;
        }
        final long heldAbs = Math.abs(held);
        final long closing = Math.min(quantity, heldAbs);
        final long costReleased = closing == heldAbs
                ? openCost[instrument]
                : openCost[instrument] * closing / heldAbs;
        final long proceeds = closing * priceTicks;
        // Closing a long sells above cost for a gain; closing a short buys below cost for a gain.
        realisedPnl[instrument] += held > 0L ? proceeds - costReleased : costReleased - proceeds;
        openCost[instrument] -= costReleased;
        position[instrument] = held + (buy ? closing : -closing);

        final long opening = quantity - closing;
        if (opening > 0L) {
            position[instrument] = buy ? opening : -opening;
            openCost[instrument] = opening * priceTicks;
        }
    }

    /** Signed position: positive long, negative short. */
    long position(final int instrument) {
        return position[instrument];
    }

    long realisedPnl(final int instrument) {
        return realisedPnl[instrument];
    }

    /**
     * P&amp;L on the open position if it were closed at {@code markTicksTimesTwo / 2}. The mark is passed
     * doubled so that a mid between two integer prices needs no fraction.
     */
    long unrealisedPnl(final int instrument, final long markTicksTimesTwo) {
        final long held = position[instrument];
        if (held == 0L) {
            return 0L;
        }
        final long value = Math.abs(held) * markTicksTimesTwo / 2L;
        return held > 0L ? value - openCost[instrument] : openCost[instrument] - value;
    }

    long boughtQuantity(final int instrument) {
        return boughtQuantity[instrument];
    }

    long soldQuantity(final int instrument) {
        return soldQuantity[instrument];
    }

    /** Sides that add to a long position. Short-sale variants reduce it, like a plain sell. */
    static boolean isBuy(final Side side) {
        return side == Side.BUY || side == Side.BUY_MINUS;
    }
}

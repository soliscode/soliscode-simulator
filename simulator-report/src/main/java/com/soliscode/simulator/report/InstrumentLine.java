/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.report;

import java.util.Objects;

/**
 * One instrument's figures over one period (F-010 R-08). A figure that
 * the period gave nothing to measure is {@code NaN}: no trade, no
 * two-sided book, or fewer than two returns.
 *
 * @param symbol          the instrument
 * @param observed        whether any agent received anything about it
 *                        since the tape started; an unobserved
 *                        instrument is one nobody subscribed to
 * @param trades          trades, each counted once
 * @param volume          quantity traded
 * @param lastPrice       the last trade's price, in currency, since the
 *                        tape started
 * @param vwap            the volume-weighted average price, in currency
 * @param spreadTicks     the spread, in ticks, weighted by how long each
 *                        book stood while it had both sides
 * @param spreadBps       the same, in basis points of the mid
 * @param topSize         the mean of the best bid's and best offer's
 *                        sizes, weighted the same way
 * @param quotedFraction  the share of the period the book had both sides
 * @param volatilityDailyPct the standard deviation of the mid's log
 *                        returns, scaled to a trading day, in percent
 * @param returns         how many returns that is from
 */
public record InstrumentLine(String symbol, boolean observed, long trades, long volume, double lastPrice,
                             double vwap, double spreadTicks, double spreadBps, double topSize,
                             double quotedFraction, double volatilityDailyPct, long returns) {

    /** Checks that the symbol is given. */
    public InstrumentLine {
        Objects.requireNonNull(symbol, "symbol");
    }
}

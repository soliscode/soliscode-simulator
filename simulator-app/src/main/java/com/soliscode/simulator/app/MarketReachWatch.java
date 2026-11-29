/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.kernel.WallClockPacer;

/**
 * Notices a run whose market no longer answers (T-0071): one whose
 * process may be alive, but with which no agent holds its sessions. While
 * at least one connector is {@link MarketConnectorState#READY} the market
 * is reachable, however many others are reconnecting (F-003 R-10). Once
 * none has been for longer than the limit, of wall-clock time, {@link
 * #check} says so.
 *
 * <p>Checked from one thread; the connectors' states may change on others.
 */
final class MarketReachWatch {

    private final Supplier<List<MarketConnector>> connectors;
    private final long limitNanos;
    private final WallClockPacer.WallClock wallClock;
    private long lastReachedNanos;

    /**
     * @param connectorsArg the run's connectors, read at each check
     * @param limitNanosArg how long the run may go on with none of them
     *                      ready
     * @param wallClockArg  the clock the limit is measured on
     */
    MarketReachWatch(final Supplier<List<MarketConnector>> connectorsArg, final long limitNanosArg,
                     final WallClockPacer.WallClock wallClockArg) {
        this.connectors = Objects.requireNonNull(connectorsArg, "connectors");
        this.wallClock = Objects.requireNonNull(wallClockArg, "wallClock");
        if (limitNanosArg <= 0L) {
            throw new IllegalArgumentException("limitNanos must be positive, was: " + limitNanosArg);
        }
        this.limitNanos = limitNanosArg;
        this.lastReachedNanos = wallClock.nanoTime();
    }

    /**
     * Look at the connectors now.
     *
     * @return why the run cannot go on, for the person running it, once no
     *         connector has been ready for longer than the limit; {@code
     *         null} otherwise
     */
    @Nullable String check() {
        final long now = wallClock.nanoTime();
        final List<MarketConnector> all = connectors.get();
        for (final MarketConnector connector : all) {
            if (connector.state() == MarketConnectorState.READY) {
                lastReachedNanos = now;
                return null;
            }
        }
        if (all.isEmpty() || now - lastReachedNanos <= limitNanos) {
            return null;
        }
        return "no agent has held its sessions with the market for more than " + duration(limitNanos)
                + " (deployment.market.unreachable_limit): the market is not answering";
    }

    /** A limit as it would be written: whole seconds, or milliseconds. */
    private static String duration(final long nanos) {
        return nanos % TimeUnit.SECONDS.toNanos(1) == 0L ? TimeUnit.NANOSECONDS.toSeconds(nanos) + " s"
                : TimeUnit.NANOSECONDS.toMillis(nanos) + " ms";
    }
}

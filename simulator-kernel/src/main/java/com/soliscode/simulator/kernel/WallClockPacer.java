/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.kernel;

import java.util.Objects;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/**
 * Runs a {@link Scheduler} forward in step with the wall clock (ADR-001
 * {@code WALL_CLOCK} mode), or at a fixed multiple of it: at a rate of
 * 10, ten simulated seconds pass in each wall-clock second ({@code
 * ACCELERATED}, T-0081). A scheduler alone runs as fast as it can,
 * so agents that react to a live market would fire every wakeup before
 * a single report came back; pacing gives the market time to answer.
 *
 * <p>Time advances in steps. Each step runs every task due within it,
 * then waits until the wall clock has covered the same span since the
 * run began. Pacing is against deadlines, not a fixed wait per step, so
 * a step whose work overran is not waited for and the run catches up.
 *
 * <p>A run whose steps take longer than the wall clock allows falls
 * behind it (T-0062). The pacer keeps count: how far behind it is at
 * the end of each step, the most it has been, and how much of the run
 * was spent working through steps rather than waiting for the wall
 * clock ({@link #pacing}). A {@link Watcher} is told when the run first
 * falls further behind than a margin, and when it has caught up again.
 *
 * <p>Call {@link #run} from the scheduler's single driver thread.
 */
public final class WallClockPacer {

    /** The JVM's own clock and {@link LockSupport#parkNanos(long)}. */
    public static final WallClock SYSTEM = new WallClock() {
        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        @Override
        public void parkNanos(final long nanos) {
            LockSupport.parkNanos(nanos);
        }
    };

    /** A watcher that is told nothing. */
    public static final Watcher UNWATCHED = new Watcher() {
        @Override
        public void fellBehind(final long simulatedNanos, final long behindNanos) {
            // Nothing to tell.
        }

        @Override
        public void caughtUp(final long simulatedNanos, final long mostBehindNanos) {
            // Nothing to tell.
        }
    };

    private final Scheduler scheduler;
    private final long stepNanos;
    private final WallClock wallClock;
    private final long marginNanos;
    private final Watcher watcher;
    private final double rate;

    private volatile long simulatedNanos;
    private volatile long wallNanos;
    private volatile long workingNanos;
    private volatile long behindNanos;
    private volatile long mostBehindNanos;

    /**
     * A pacer on the system's wall clock, at one simulated second a wall-clock second, unwatched.
     *
     * @param schedulerArg the scheduler to drive
     * @param stepNanosArg simulated time per step; also the longest the
     *                     pacer goes without checking whether to stop
     */
    public WallClockPacer(final Scheduler schedulerArg, final long stepNanosArg) {
        this(schedulerArg, stepNanosArg, SYSTEM);
    }

    /**
     * As the two-argument constructor, on a wall clock the caller supplies; for tests.
     *
     * @param schedulerArg the scheduler to drive
     * @param stepNanosArg simulated time per step
     * @param wallClockArg the wall clock to keep step with
     */
    public WallClockPacer(final Scheduler schedulerArg, final long stepNanosArg, final WallClock wallClockArg) {
        this(schedulerArg, stepNanosArg, wallClockArg, Long.MAX_VALUE, UNWATCHED);
    }

    /**
     * A pacer at one simulated second a wall-clock second, whose watcher is told when the run falls behind.
     *
     * @param schedulerArg   the scheduler to drive
     * @param stepNanosArg   simulated time per step
     * @param wallClockArg   the wall clock to keep step with
     * @param marginNanosArg how far behind the wall clock the run may fall
     *                       before the watcher is told
     * @param watcherArg     told when the run falls behind by more than
     *                       the margin, and when it has caught up
     */
    public WallClockPacer(final Scheduler schedulerArg, final long stepNanosArg, final WallClock wallClockArg,
                          final long marginNanosArg, final Watcher watcherArg) {
        this(schedulerArg, stepNanosArg, wallClockArg, marginNanosArg, watcherArg, 1.0);
    }

    /**
     * As the five-argument constructor, with simulated time running at
     * {@code rateArg} times the wall clock. How far behind the run is, and
     * the margin, are in simulated time.
     *
     * @param schedulerArg   the scheduler to drive
     * @param stepNanosArg   simulated time per step
     * @param wallClockArg   the wall clock to keep step with
     * @param marginNanosArg how far behind the wall clock the run may fall
     *                       before the watcher is told
     * @param watcherArg     told when the run falls behind by more than
     *                       the margin, and when it has caught up
     * @param rateArg        simulated seconds a wall-clock second; positive
     */
    public WallClockPacer(final Scheduler schedulerArg, final long stepNanosArg, final WallClock wallClockArg,
                          final long marginNanosArg, final Watcher watcherArg, final double rateArg) {
        if (!(rateArg > 0.0) || Double.isInfinite(rateArg)) {
            throw new IllegalArgumentException("rate must be positive, was: " + rateArg);
        }
        this.rate = rateArg;
        this.scheduler = Objects.requireNonNull(schedulerArg, "scheduler");
        this.wallClock = Objects.requireNonNull(wallClockArg, "wallClock");
        this.watcher = Objects.requireNonNull(watcherArg, "watcher");
        if (stepNanosArg <= 0L) {
            throw new IllegalArgumentException("stepNanos must be positive, was: " + stepNanosArg);
        }
        if (marginNanosArg <= 0L) {
            throw new IllegalArgumentException("marginNanos must be positive, was: " + marginNanosArg);
        }
        this.stepNanos = stepNanosArg;
        this.marginNanos = marginNanosArg;
    }

    /**
     * Run simulated time forward from the scheduler's current time.
     *
     * @param durationNanos simulated time to cover; {@link Long#MAX_VALUE}
     *                      to run until stopped
     * @param stop          checked before each step; the run ends at the
     *                      first step boundary after it turns true
     * @return the simulated time covered, which is {@code durationNanos}
     *         unless the run was stopped
     */
    public long run(final long durationNanos, final BooleanSupplier stop) {
        Objects.requireNonNull(stop, "stop");
        if (durationNanos < 0L) {
            throw new IllegalArgumentException("durationNanos must not be negative, was: " + durationNanos);
        }
        final long simulatedStart = scheduler.currentTime();
        final long wallStart = wallClock.nanoTime();
        long elapsed = 0L;
        long working = 0L;
        long most = 0L;
        boolean behind = false;
        while (elapsed < durationNanos && !stop.getAsBoolean()) {
            elapsed += Math.min(stepNanos, durationNanos - elapsed);
            final long stepStart = wallClock.nanoTime();
            scheduler.runUntil(simulatedStart + elapsed);
            final long stepEnd = wallClock.nanoTime();
            working += stepEnd - stepStart;
            // Wait until the wall clock has covered the same span, divided by the rate. If the
            // step's own work took longer than that, there is nothing left to wait.
            final long ahead = wallStart + Math.round(elapsed / rate) - stepEnd;
            final long lag = Math.max(0L, Math.round(-ahead * rate));
            most = Math.max(most, lag);
            simulatedNanos = elapsed;
            wallNanos = stepEnd - wallStart;
            workingNanos = working;
            behindNanos = lag;
            mostBehindNanos = most;
            if (!behind && lag > marginNanos) {
                behind = true;
                watcher.fellBehind(elapsed, lag);
            } else if (behind && lag <= stepNanos) {
                behind = false;
                watcher.caughtUp(elapsed, most);
            }
            if (ahead > 0L) {
                wallClock.parkNanos(ahead);
            }
        }
        wallNanos = wallClock.nanoTime() - wallStart;
        return elapsed;
    }

    /**
     * How the run has kept pace so far; safe to call from any thread while it runs.
     *
     * @return the figures as of the latest step
     */
    public Pacing pacing() {
        return new Pacing(simulatedNanos, wallNanos, workingNanos, behindNanos, mostBehindNanos);
    }

    /**
     * How a run kept pace with the wall clock.
     *
     * @param simulatedNanos  simulated time covered
     * @param wallNanos       wall-clock time taken
     * @param workingNanos    wall-clock time spent running steps, the rest
     *                        having been spent waiting for the wall clock
     * @param behindNanos     how far behind the wall clock, in simulated time, the run was at
     *                        the end of its latest step
     * @param mostBehindNanos the furthest behind it has been at the end of
     *                        a step
     */
    public record Pacing(long simulatedNanos, long wallNanos, long workingNanos, long behindNanos,
                         long mostBehindNanos) {
    }

    /** Told when a run falls behind the wall clock, and when it catches up; called on the driver thread. */
    public interface Watcher {

        /**
         * The run is further behind the wall clock than the margin, for the
         * first time or for the first time since it caught up.
         *
         * @param simulatedNanos simulated time covered so far
         * @param behindNanos    how far behind it is
         */
        void fellBehind(long simulatedNanos, long behindNanos);

        /**
         * The run is back within a step of the wall clock.
         *
         * @param simulatedNanos  simulated time covered so far
         * @param mostBehindNanos the furthest behind it has been
         */
        void caughtUp(long simulatedNanos, long mostBehindNanos);
    }

    /** The wall clock a pacer keeps step with. */
    public interface WallClock {

        /**
         * A monotonic time in nanoseconds, as {@link System#nanoTime()}.
         *
         * @return the time now
         */
        long nanoTime();

        /**
         * Wait for about {@code nanos}; returning early is allowed.
         *
         * @param nanos how long to wait
         */
        void parkNanos(long nanos);
    }
}

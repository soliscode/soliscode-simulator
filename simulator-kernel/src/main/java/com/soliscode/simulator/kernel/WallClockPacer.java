package com.soliscode.simulator.kernel;

import java.util.Objects;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/**
 * Runs a {@link Scheduler} forward in step with the wall clock (ADR-001
 * {@code WALL_CLOCK} mode). A scheduler alone runs as fast as it can,
 * so agents that react to a live market would fire every wakeup before
 * a single report came back; pacing gives the market time to answer.
 *
 * <p>Time advances in steps. Each step runs every task due within it,
 * then waits until the wall clock has covered the same span since the
 * run began. Pacing is against deadlines, not a fixed wait per step, so
 * a step whose work overran is not waited for and the run catches up.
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

    private final Scheduler scheduler;
    private final long stepNanos;
    private final WallClock wallClock;

    /**
     * @param schedulerArg the scheduler to drive
     * @param stepNanosArg simulated time per step; also the longest the
     *                     pacer goes without checking whether to stop
     */
    public WallClockPacer(final Scheduler schedulerArg, final long stepNanosArg) {
        this(schedulerArg, stepNanosArg, SYSTEM);
    }

    /** As the two-argument constructor, on a wall clock the caller supplies; for tests. */
    public WallClockPacer(final Scheduler schedulerArg, final long stepNanosArg, final WallClock wallClockArg) {
        this.scheduler = Objects.requireNonNull(schedulerArg, "scheduler");
        this.wallClock = Objects.requireNonNull(wallClockArg, "wallClock");
        if (stepNanosArg <= 0L) {
            throw new IllegalArgumentException("stepNanos must be positive, was: " + stepNanosArg);
        }
        this.stepNanos = stepNanosArg;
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
        while (elapsed < durationNanos && !stop.getAsBoolean()) {
            elapsed += Math.min(stepNanos, durationNanos - elapsed);
            scheduler.runUntil(simulatedStart + elapsed);
            // Wait until the wall clock has covered the same span. If the step's
            // own work took longer than the step, there is nothing left to wait.
            final long ahead = wallStart + elapsed - wallClock.nanoTime();
            if (ahead > 0L) {
                wallClock.parkNanos(ahead);
            }
        }
        return elapsed;
    }

    /** The wall clock a pacer keeps step with. */
    public interface WallClock {

        /** A monotonic time in nanoseconds, as {@link System#nanoTime()}. */
        long nanoTime();

        /** Wait for about {@code nanos}; returning early is allowed. */
        void parkNanos(long nanos);
    }
}

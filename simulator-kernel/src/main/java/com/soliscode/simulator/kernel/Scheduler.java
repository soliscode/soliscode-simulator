/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.kernel;

/**
 * Discrete-event scheduler. See {@code docs/design/features/001-des-kernel}
 * for the requirements and design.
 *
 * <p>The scheduler exposes simulated time as a monotonically non-decreasing
 * {@code long} nanosecond counter, accepts {@link Runnable} tasks scheduled
 * to future simulated times, and offers two drivers: {@link
 * #runUntil(long)} for bounded scenarios and the pair {@link #runForever()}
 * + {@link #requestStop()} for ongoing scenarios.
 *
 * <p>The single-driver-thread invariant is the contract: {@code runUntil}
 * and {@code runForever} are called from one thread; {@code scheduleAt}
 * is callable from any thread.
 */
public interface Scheduler {

    /**
     * Returns the current simulated time in nanoseconds.
     *
     * @return the simulated time now
     */
    long currentTime();

    /**
     * Schedule a task to fire at simulated time {@code when}. If {@code
     * when ≤ currentTime()} the task is treated as due now and fires on
     * the next drain pass.
     *
     * @param when nanoseconds; absolute simulated-time deadline
     * @param task non-null runnable
     * @return a handle that can be used to cancel the scheduled task
     */
    ScheduleHandle scheduleAt(long when, Runnable task);

    /**
     * Advance simulated time to {@code deadline}, firing every scheduled
     * task whose {@code when ≤ deadline} in non-decreasing time order
     * with FIFO tie-break. After return, {@code currentTime() == deadline}.
     *
     * @param deadline absolute simulated time to advance to, in nanoseconds
     */
    void runUntil(long deadline);

    /**
     * Run until {@link #requestStop()} is observed. The driver returns
     * within one task of {@code requestStop()} being observed.
     */
    void runForever();

    /** Signal the {@link #runForever()} driver to exit. Safe from any thread. */
    void requestStop();
}

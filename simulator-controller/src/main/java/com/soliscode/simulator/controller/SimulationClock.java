package com.soliscode.simulator.controller;

/**
 * The controller's view of simulated time: what time it is, and a way
 * to be called back later. Implementations adapt the kernel's scheduler
 * in a single process, or the controller's own clock where it runs
 * apart from the agents.
 *
 * <p>Kept local to the controller module so that it does not depend on
 * {@code simulator-kernel}.
 */
public interface SimulationClock {

    /** Current simulated time in nanoseconds. */
    long currentTime();

    /**
     * Run {@code task} when simulated time reaches {@code whenNanos}.
     * Tasks run one at a time, on the thread that advances the clock.
     */
    void scheduleAt(long whenNanos, Runnable task);
}

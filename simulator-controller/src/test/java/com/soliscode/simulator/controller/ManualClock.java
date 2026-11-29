/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.controller;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/**
 * A {@link SimulationClock} a test moves by hand. Tasks run in time
 * order, with ties in the order scheduled, as {@link #advanceTo} passes
 * the time they are due.
 */
final class ManualClock implements SimulationClock {

    private final PriorityQueue<Task> tasks = new PriorityQueue<>(
            Comparator.comparingLong(Task::when).thenComparingLong(Task::sequence));
    private long now;
    private long nextSequence;

    @Override
    public long currentTime() {
        return now;
    }

    @Override
    public void scheduleAt(final long whenNanos, final Runnable task) {
        tasks.add(new Task(whenNanos, nextSequence++, task));
    }

    /** Move time forward to {@code nanos}, running every task that falls due on the way. */
    void advanceTo(final long nanos) {
        while (!tasks.isEmpty() && tasks.peek().when() <= nanos) {
            final Task task = tasks.poll();
            now = Math.max(now, task.when());
            task.run().run();
        }
        now = Math.max(now, nanos);
    }

    void advanceSeconds(final double seconds) {
        advanceTo(now + Math.round(seconds * 1_000_000_000.0));
    }

    List<Long> pendingTimes() {
        final List<Long> times = new ArrayList<>();
        for (final Task task : tasks) {
            times.add(task.when());
        }
        return times;
    }

    private record Task(long when, long sequence, Runnable run) { }
}

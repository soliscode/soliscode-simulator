/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic {@link ReconnectScheduler} test double. Holds scheduled
 * tasks in submission order; tests call {@link #fireNext} or {@link
 * #fireAll} to advance simulated time and run the scheduled tasks.
 */
final class DeterministicScheduler implements ReconnectScheduler {

    private final List<Scheduled> queue = new ArrayList<>();

    @Override
    public void scheduleIn(final long delayNanos, final Runnable task) {
        queue.add(new Scheduled(delayNanos, task));
    }

    /** Snapshot of currently-pending delays in submission order. */
    List<Long> pendingDelays() {
        final List<Long> out = new ArrayList<>(queue.size());
        for (final Scheduled s : queue) {
            out.add(s.delayNanos);
        }
        return out;
    }

    int pendingCount() {
        return queue.size();
    }

    /** Fire the next-submitted task. */
    void fireNext() {
        if (queue.isEmpty()) {
            throw new IllegalStateException("no scheduled task to fire");
        }
        final Scheduled head = queue.remove(0);
        head.task.run();
    }

    /** Fire all pending tasks repeatedly until the queue stays empty. */
    void fireAll() {
        while (!queue.isEmpty()) {
            fireNext();
        }
    }

    void clear() {
        queue.clear();
    }

    private record Scheduled(long delayNanos, Runnable task) { }
}

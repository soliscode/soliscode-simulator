/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.kernel;

import java.util.Objects;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Default {@link Scheduler} implementation backed by a
 * {@link PriorityBlockingQueue} ordered by {@code (when, sequence)}.
 * Single driver thread; {@code scheduleAt} is thread-safe.
 *
 * <p>Cancellation is implemented as a flag on the queued task — checking
 * it at dequeue time is O(1), whereas removal from a
 * {@code PriorityBlockingQueue} is O(n).
 */
public final class DefaultScheduler implements Scheduler {

    private static final Logger LOG = LoggerFactory.getLogger(DefaultScheduler.class);

    private final PriorityBlockingQueue<ScheduledTask> queue = new PriorityBlockingQueue<>();
    private final AtomicLong sequence = new AtomicLong();

    private volatile long currentTime;
    private volatile boolean stopRequested;

    /** A scheduler at simulated time zero, with nothing scheduled. */
    public DefaultScheduler() {
        // Nothing to set up: the fields start empty, at time zero.
    }

    @Override
    public long currentTime() {
        return currentTime;
    }

    @Override
    public ScheduleHandle scheduleAt(final long when, final Runnable task) {
        Objects.requireNonNull(task, "task");
        final ScheduledTask st = new ScheduledTask(when, sequence.incrementAndGet(), task);
        queue.offer(st);
        return st;
    }

    @Override
    public void runUntil(final long deadline) {
        while (true) {
            final ScheduledTask head = queue.peek();
            if (head == null || head.when() > deadline) {
                if (deadline > currentTime) {
                    currentTime = deadline;
                }
                return;
            }
            // Same head as peek under single-driver-thread invariant.
            final ScheduledTask polled = queue.poll();
            if (polled == null || polled.isCancelled()) {
                continue;
            }
            currentTime = polled.when();
            try {
                polled.task().run();
            } catch (final Throwable t) {
                LOG.error("Scheduler task threw at simulated time {} ns", polled.when(), t);
            }
        }
    }

    @Override
    public void runForever() {
        while (!stopRequested) {
            final ScheduledTask head = queue.peek();
            if (head == null) {
                // No events queued. In a real bus-driven kernel we'd
                // block on a condition; for the v1 smoke loop, spin
                // briefly. Stop checks are still observed each iteration.
                Thread.onSpinWait();
                continue;
            }
            final ScheduledTask polled = queue.poll();
            if (polled == null || polled.isCancelled()) {
                continue;
            }
            currentTime = polled.when();
            try {
                polled.task().run();
            } catch (final Throwable t) {
                LOG.error("Scheduler task threw at simulated time {} ns", polled.when(), t);
            }
        }
    }

    @Override
    public void requestStop() {
        this.stopRequested = true;
    }

    /** Internal scheduled-task record. */
    private static final class ScheduledTask
            implements Comparable<ScheduledTask>, ScheduleHandle {

        private final long when;
        private final long seq;
        private final Runnable task;
        private final AtomicBoolean cancelled = new AtomicBoolean();

        ScheduledTask(final long whenArg, final long seqArg, final Runnable taskArg) {
            this.when = whenArg;
            this.seq = seqArg;
            this.task = taskArg;
        }

        long when() {
            return when;
        }

        Runnable task() {
            return task;
        }

        @Override
        public void cancel() {
            cancelled.set(true);
        }

        @Override
        public boolean isCancelled() {
            return cancelled.get();
        }

        @Override
        public int compareTo(final ScheduledTask o) {
            final int byWhen = Long.compare(this.when, o.when);
            return byWhen != 0 ? byWhen : Long.compare(this.seq, o.seq);
        }
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Schedules reconnect attempts with exponential backoff. Per F-003 R-10.
 *
 * <p>Lifecycle:
 * <ul>
 *   <li>The owning {@link ArtioMarketConnector} calls {@link
 *       #sessionDropped()} when a session it relied on goes down
 *       unexpectedly while the connector was {@code READY}.</li>
 *   <li>The reconnector schedules the first attempt via {@link
 *       ReconnectScheduler#scheduleIn} at {@code
 *       ReconnectPolicy.initialBackoffNanos()}.</li>
 *   <li>When the scheduled attempt fires, the reconnector invokes the
 *       supplied {@code attemptCallback}. The callback is expected to
 *       initiate a fresh logon via the underlying transport
 *       (production: {@code FixLibrary.initiate(...)}).</li>
 *   <li>If logon succeeds, the connector notifies the reconnector via
 *       {@link #sessionRecovered()}; pending state is cleared and the
 *       attempt counter resets.</li>
 *   <li>If logon fails (no recovery notification before the next
 *       scheduled fire), the reconnector schedules another attempt at
 *       a doubled backoff, capped at {@code maxBackoffNanos}.</li>
 *   <li>After {@code maxAttempts} attempts (when {@code maxAttempts > 0})
 *       without recovery, the reconnector invokes {@code failureCallback}
 *       and stops. {@code maxAttempts == 0} means unlimited.</li>
 * </ul>
 *
 * <p>Thread model: {@link #sessionDropped} and {@link #sessionRecovered}
 * are called by the connector under its state lock, from whichever thread
 * changed the state (T-0132), so they only change atomics and queue the
 * next attempt; {@link
 * ReconnectScheduler} fires the scheduled task on whichever thread the
 * underlying scheduler dispatches on. State writes happen under an
 * {@link AtomicBoolean} guard for the same reason {@code AgentKernel}
 * uses one — exactly one drain in flight at a time.
 */
public final class Reconnector {

    private static final Logger LOG = LoggerFactory.getLogger(Reconnector.class);

    private final ReconnectScheduler scheduler;
    private final ReconnectPolicy policy;
    private final Runnable attemptCallback;
    private final Runnable failureCallback;
    private final AtomicBoolean active = new AtomicBoolean();

    // Touched by the thread that reports the drop and by the scheduler's thread.
    private final AtomicInteger attemptsTaken = new AtomicInteger();
    /** Identifies the current cycle; a task scheduled in an earlier cycle is stale. */
    private final AtomicInteger cycle = new AtomicInteger();

    /**
     * A reconnector, idle until a session drops.
     *
     * @param schedulerArg       defers each attempt by its backoff
     * @param policyArg          the backoffs and the number of attempts
     * @param attemptCallbackArg run for each attempt
     * @param failureCallbackArg run once the attempts are used up
     */
    public Reconnector(final ReconnectScheduler schedulerArg,
                       final ReconnectPolicy policyArg,
                       final Runnable attemptCallbackArg,
                       final Runnable failureCallbackArg) {
        this.scheduler = Objects.requireNonNull(schedulerArg, "scheduler");
        this.policy = Objects.requireNonNull(policyArg, "policy");
        this.attemptCallback = Objects.requireNonNull(attemptCallbackArg, "attemptCallback");
        this.failureCallback = Objects.requireNonNull(failureCallbackArg, "failureCallback");
    }

    /**
     * True iff a reconnect cycle is currently in progress.
     *
     * @return whether a cycle is in progress
     */
    public boolean isActive() {
        return active.get();
    }

    /**
     * Number of attempts taken in the current cycle (0 when not active).
     *
     * @return the attempts taken
     */
    public int attemptsTaken() {
        return attemptsTaken.get();
    }

    /**
     * Notify the reconnector that a session it relied on has dropped.
     * Idempotent — if a reconnect cycle is already active, this call
     * is ignored.
     */
    public void sessionDropped() {
        if (!active.compareAndSet(false, true)) {
            return;
        }
        attemptsTaken.set(0);
        cycle.incrementAndGet();
        scheduleNext();
    }

    /**
     * Notify the reconnector that the session has come back up. Cancels
     * any pending attempt and resets the cycle. Idempotent.
     */
    public void sessionRecovered() {
        if (!active.compareAndSet(true, false)) {
            return;
        }
        LOG.debug("Reconnector: session recovered after {} attempts", attemptsTaken.get());
        attemptsTaken.set(0);
    }

    /**
     * End the cycle without counting its attempt and without failing: a session is still open, as one the
     * market is finishing, and reports down when it closes, which starts a cycle afresh (T-0138).
     */
    public void pause() {
        if (active.compareAndSet(true, false)) {
            LOG.debug("Reconnector: cycle paused after {} attempts; a session is still open", attemptsTaken.get());
            attemptsTaken.set(0);
        }
    }

    private void scheduleNext() {
        final long backoff = policy.backoffForAttempt(attemptsTaken.get());
        final int scheduledIn = cycle.get();
        scheduler.scheduleIn(backoff, () -> fireAttempt(scheduledIn));
    }

    private void fireAttempt(final int scheduledIn) {
        // A task whose cycle was ended by sessionRecovered is a no-op, even
        // if a new cycle has started since: that cycle has its own task.
        if (!active.get() || scheduledIn != cycle.get()) {
            return;
        }
        final int attempt = attemptsTaken.incrementAndGet();
        LOG.debug("Reconnector: attempt {} firing", attempt);
        try {
            attemptCallback.run();
        } catch (final Throwable t) {
            LOG.warn("Reconnector: attemptCallback threw", t);
        }

        // If the callback synchronously recovered the session, the
        // recover hook will have flipped `active` to false.
        if (!active.get()) {
            return;
        }

        if (policy.maxAttempts() > 0 && attempt >= policy.maxAttempts()) {
            LOG.warn("Reconnector: max attempts ({}) exhausted, firing failureCallback",
                    policy.maxAttempts());
            active.set(false);
            attemptsTaken.set(0);
            try {
                failureCallback.run();
            } catch (final Throwable t) {
                LOG.error("Reconnector: failureCallback threw", t);
            }
            return;
        }

        scheduleNext();
    }
}

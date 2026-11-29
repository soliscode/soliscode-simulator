/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

/**
 * Narrow scheduling primitive the {@link Reconnector} uses to defer the
 * next reconnect attempt, and {@link ArtioMarketConnector} to time its
 * subscription-confirmation checks. Implementations adapt the simulator-kernel
 * {@code Scheduler} or a deterministic test driver.
 *
 * <p>Kept local to the connector module to avoid pulling {@code
 * simulator-kernel} into the connector's dependency graph.
 */
public interface ReconnectScheduler {

    /**
     * Execute {@code task} after {@code delayNanos} has elapsed, on the
     * implementation's clock: wall-clock time in production, since a
     * dropped session is a real-time event (F-003 R-10).
     *
     * <p>Only queues the task: it never runs it on the calling thread, and
     * takes no lock of a connector or a library. The {@link Reconnector}
     * calls this under the connector's state lock (T-0132).
     *
     * @param delayNanos how long to wait, in nanoseconds
     * @param task       what to run then
     */
    void scheduleIn(long delayNanos, Runnable task);
}

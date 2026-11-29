/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.kernel;

/**
 * Handle for a scheduled task. Cancellation is idempotent and best-effort;
 * a fired task is never un-fired.
 */
public interface ScheduleHandle {

    /**
     * Prevent the task from firing if it has not yet fired. No-op if the
     * task has already fired or has already been cancelled.
     */
    void cancel();

    /**
     * Whether {@link #cancel} has been called.
     *
     * @return true once cancelled
     */
    boolean isCancelled();
}

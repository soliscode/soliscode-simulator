/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

/** A request, from any thread, that a run end at its next step. Once made it stays made. */
public final class StopSignal {

    private volatile boolean requested;

    /** A signal not yet requested. */
    public StopSignal() {
    }

    /** Ask the run to end; asking again does nothing more. */
    public void request() {
        requested = true;
    }

    /**
     * Whether the run has been asked to end.
     *
     * @return true once {@link #request} has been called
     */
    public boolean isRequested() {
        return requested;
    }
}

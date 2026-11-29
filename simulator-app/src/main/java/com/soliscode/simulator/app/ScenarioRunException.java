/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import org.jspecify.annotations.Nullable;

/** A scenario that could not be run: the reason is the message, written for the person running it. */
public class ScenarioRunException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * A scenario that could not be run.
     *
     * @param message the reason, for the person running it
     */
    public ScenarioRunException(final String message) {
        super(message);
    }

    /**
     * A scenario that could not be run because of another failure.
     *
     * @param message the reason, for the person running it
     * @param cause   the failure behind it, or {@code null}
     */
    public ScenarioRunException(final String message, final @Nullable Throwable cause) {
        super(message, cause);
    }
}

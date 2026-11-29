/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import org.jspecify.annotations.Nullable;

/**
 * Context passed to {@link Agent#onStop}.
 *
 * @param kernel the agent's own kernel handle
 * @param reason why the agent is being stopped, or null if no reason was given
 */
public record StopContext(KernelHandle kernel, @Nullable String reason) {
    /**
     * The context for a stop event.
     *
     * @param kernel the agent's own kernel handle
     * @param e      the stop being delivered
     * @return the event's reason, with the handle
     */
    public static StopContext fromEvent(final KernelHandle kernel, final StopEvent e) {
        return new StopContext(kernel, e.reason());
    }
}

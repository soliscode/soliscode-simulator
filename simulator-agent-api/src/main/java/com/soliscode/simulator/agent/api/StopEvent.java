/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import org.jspecify.annotations.Nullable;

/**
 * Lifecycle stop signal. Must-deliver — losing a stop event would leak
 * an agent past scenario teardown.
 *
 * @param deliveredAt simulated time the stop was requested
 * @param reason      why the agent is being stopped, or null if no reason was given
 */
public record StopEvent(long deliveredAt, @Nullable String reason) implements Event {
    @Override
    public boolean isMustDeliver() {
        return true;
    }
}

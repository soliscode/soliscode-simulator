package com.soliscode.simulator.agent.api;

import org.jspecify.annotations.Nullable;

/**
 * Lifecycle stop signal. Must-deliver — losing a stop event would leak
 * an agent past scenario teardown.
 */
public record StopEvent(long deliveredAt, @Nullable String reason) implements Event {
    @Override
    public boolean isMustDeliver() {
        return true;
    }
}

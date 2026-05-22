package com.soliscode.simulator.agent.api;

/**
 * Connector aggregate session state change. Must-deliver.
 *
 * <p>v1 carries the new state as a string; a richer SessionState type
 * (READY / RECONNECTING / DEGRADED / DISCONNECTED) lands alongside the
 * F-003 connector.
 */
public record SessionStateEvent(long deliveredAt, String newState) implements Event {
    @Override
    public boolean isMustDeliver() {
        return true;
    }
}

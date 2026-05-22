package com.soliscode.simulator.agent.api;

/**
 * The kernel surface exposed to agent code. Passed inside contexts and
 * also stored on the {@link Agent} base class for convenience.
 *
 * <p>Intentionally narrow: agents may query simulated time and request
 * future wakeups. Outbound trading actions go through the
 * {@code MarketConnector} (a separate API not visible to this v1 stub).
 */
public interface KernelHandle {
    /** Current simulated nanosecond timestamp. */
    long currentTime();

    /**
     * Schedule a {@link WakeupEvent} for the calling agent at
     * {@code currentTime() + delayNanos}. The {@code reasonTag} is
     * passed through to the wakeup event unchanged.
     */
    void scheduleWakeup(AgentId target, long delayNanos, String reasonTag);
}

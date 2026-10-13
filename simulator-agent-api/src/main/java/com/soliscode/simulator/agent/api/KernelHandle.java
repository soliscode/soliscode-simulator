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
     * Schedule a {@link WakeupEvent} for the agent {@code target} at
     * {@code currentTime() + delayNanos}. The {@code reasonTag} is
     * passed through to the wakeup event unchanged.
     *
     * <p>An agent passes its own id. Nothing checks that today: the
     * handle is shared by every agent and takes any id, so one agent
     * could schedule a wakeup for another. That is not intended, since
     * agents are meant to affect each other only through the market,
     * and no agent does it. T-0049 is to make a wakeup self-only.
     */
    void scheduleWakeup(AgentId target, long delayNanos, String reasonTag);
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

/**
 * The kernel surface exposed to agent code. Each agent has a handle of
 * its own, passed inside contexts and also stored on the {@link Agent}
 * base class for convenience.
 *
 * <p>Intentionally narrow: agents may query simulated time and request
 * future wakeups. Outbound trading actions go through the
 * {@code MarketConnector} (a separate API not visible to this v1 stub).
 */
public interface KernelHandle {
    /**
     * Current simulated nanosecond timestamp.
     *
     * @return the simulated time now
     */
    long currentTime();

    /**
     * Schedule a {@link WakeupEvent} for the agent this handle belongs
     * to, at {@code currentTime() + delayNanos}. The {@code reasonTag}
     * is passed through to the wakeup event unchanged.
     *
     * <p>A wakeup is self-only. Each agent is given a handle of its
     * own, and the method takes no agent to wake, so agent code has no
     * way to schedule a wakeup for another agent: agents affect each
     * other only through the market (T-0049).
     *
     * @param delayNanos simulated nanoseconds from now to the wakeup
     * @param reasonTag  a short tag handed back on the wakeup
     */
    void scheduleWakeup(long delayNanos, String reasonTag);
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

/**
 * Internal kernel-side accessor for {@link Agent}'s package-private
 * driver hooks. Kernel implementations call these static methods to
 * wire the agent's kernel handle, transition the lifecycle state, and
 * dispatch events into the appropriate handler. Java without JPMS
 * cannot enforce kernel-only access; this class is the convention.
 *
 * <p><strong>Do not call from agent code.</strong> All methods here are
 * package-internal-by-intent and exposed publicly only because the
 * kernel lives in a separate module ({@code simulator-kernel}). User-
 * supplied agent kinds have no reason to touch this class.
 */
public final class AgentDriver {

    private AgentDriver() { }

    /**
     * Update the agent's lifecycle state. Kernel-only.
     *
     * @param agent    the agent
     * @param newState the state it is now in
     */
    public static void setLifecycleState(final Agent agent, final LifecycleState newState) {
        agent.setLifecycleState(newState);
    }

    /**
     * Update the agent's lifecycle state if it is still {@code expected}. Kernel-only.
     *
     * @param agent    the agent
     * @param expected the state it must be in for the change to happen
     * @param newState the state to move it to
     * @return whether the state was {@code expected} and is now {@code newState}
     */
    public static boolean compareAndSetLifecycleState(final Agent agent, final LifecycleState expected,
                                                      final LifecycleState newState) {
        return agent.compareAndSetLifecycleState(expected, newState);
    }

    /**
     * Bind the kernel handle the agent will use for time + wakeup access. Kernel-only.
     *
     * @param agent  the agent
     * @param kernel the agent's own kernel handle
     */
    public static void wireKernel(final Agent agent, final KernelHandle kernel) {
        agent.wireKernel(kernel);
    }

    /**
     * Dispatch an event to the agent's appropriate handler. Kernel-only.
     *
     * @param agent the agent
     * @param event the event to hand to it
     */
    public static void dispatch(final Agent agent, final Event event) {
        agent.accept(event);
    }
}

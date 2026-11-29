/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

/**
 * The narrow inbound-event surface external producers (connectors,
 * controllers) use to deliver an {@link Event} to a target agent's
 * mailbox. {@code AgentKernel} (in {@code simulator-kernel}) implements
 * this interface.
 *
 * <p>Defined in {@code simulator-agent-api} so external producer
 * modules ({@code simulator-connector}, {@code simulator-controller})
 * can depend on the narrow contract without pulling in the kernel
 * implementation module.
 */
public interface MailboxSink {

    /**
     * Enqueue an event for the agent identified by {@code target}. The
     * sink is responsible for routing to the correct mailbox + acquiring
     * the per-agent serialisation guard + scheduling a drain task.
     *
     * @param target the agent the event is for
     * @param event  the event to deliver
     */
    void enqueue(AgentId target, Event event);
}

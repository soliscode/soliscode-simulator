/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

/**
 * Context passed to {@link Agent#onWakeup}.
 *
 * @param kernel        the agent's own kernel handle
 * @param simulatedTime simulated nanosecond time the wakeup was delivered at
 * @param reasonTag     the tag the agent gave when it scheduled the wakeup
 */
public record WakeupContext(KernelHandle kernel, long simulatedTime, String reasonTag) {
    /**
     * The context for a wakeup event.
     *
     * @param kernel the agent's own kernel handle
     * @param e      the wakeup being delivered
     * @return the event's time and tag, with the handle
     */
    public static WakeupContext fromEvent(final KernelHandle kernel, final WakeupEvent e) {
        return new WakeupContext(kernel, e.deliveredAt(), e.reasonTag());
    }
}

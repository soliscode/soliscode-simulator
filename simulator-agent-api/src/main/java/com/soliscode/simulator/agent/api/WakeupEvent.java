/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

/**
 * Scheduled wakeup. Best-effort delivery (may be dropped on overflow per
 * ADR-004). {@code reasonTag} is an opaque short string the agent
 * supplies at {@code scheduleWakeup} time; the kernel passes it through
 * unchanged, useful for the agent to disambiguate why it was woken.
 *
 * @param deliveredAt simulated time the wakeup was due
 * @param reasonTag   the tag the agent gave when it scheduled the wakeup
 */
public record WakeupEvent(long deliveredAt, String reasonTag) implements Event {
    @Override
    public boolean isMustDeliver() {
        return false;
    }
}

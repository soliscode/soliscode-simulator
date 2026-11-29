/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import org.jspecify.annotations.Nullable;

/**
 * Exogenous controller-generated event (news, earnings, halts, etc.)
 * with explicit instrument scope. Must-deliver.
 *
 * <p>v1 carries the bare minimum (category + opaque payload). Full
 * payload schemas per category arrive with the F-005 EventTimeline
 * feature per ADR-007.
 *
 * @param deliveredAt simulated time the event was enqueued
 * @param category    what kind of event it is
 * @param payload     the event's content, opaque in v1, or null if it has none
 */
public record MarketEvent(long deliveredAt, String category, @Nullable String payload)
        implements Event {
    @Override
    public boolean isMustDeliver() {
        return true;
    }
}

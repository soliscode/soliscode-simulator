/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import org.jspecify.annotations.Nullable;

/**
 * Kernel-level controller message (clock advance, halt, resume,
 * reload-config). Must-deliver — the ControlEvent taxonomy is defined
 * by ADR-009.
 *
 * <p>{@code INJECT_MARKET_EVENT} is a controller-internal command that
 * produces a normal {@link MarketEvent} delivery; it never reaches
 * {@code onControl}.
 *
 * @param deliveredAt simulated time the event was enqueued
 * @param category    which command it is
 * @param payload     the command's argument, or null if it has none
 */
public record ControlEvent(long deliveredAt, String category, @Nullable String payload)
        implements Event {
    @Override
    public boolean isMustDeliver() {
        return true;
    }
}

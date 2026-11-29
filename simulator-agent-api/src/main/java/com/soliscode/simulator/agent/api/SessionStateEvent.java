/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

/**
 * Connector aggregate session state change. Must-deliver.
 *
 * <p>v1 carries the new state as a string; a richer SessionState type
 * (READY / RECONNECTING / DEGRADED / DISCONNECTED) lands alongside the
 * F-003 connector.
 *
 * @param deliveredAt           simulated time the event was enqueued
 * @param newState              the name of a {@link MarketConnectorState}
 * @param orderEntryReconnected on a {@code READY}, whether the order-entry session (in shared mode the
 *                              one session) logged on again since the previous {@code READY} (T-0131,
 *                              F-003 R-25); false on the first and on every other state
 */
public record SessionStateEvent(long deliveredAt, String newState, boolean orderEntryReconnected)
        implements Event {

    /**
     * A state change that is not a {@code READY} after a drop of order entry.
     *
     * @param deliveredAtArg simulated time the event was enqueued
     * @param newStateArg    the name of a {@link MarketConnectorState}
     */
    public SessionStateEvent(final long deliveredAtArg, final String newStateArg) {
        this(deliveredAtArg, newStateArg, false);
    }

    @Override
    public boolean isMustDeliver() {
        return true;
    }
}

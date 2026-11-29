/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.List;
import java.util.Objects;

/**
 * Market-data subscription request. Submitted via {@link
 * MarketConnector#subscribe}. Encodes to a FIX 4.4 {@code
 * MarketDataRequest} (35=V) on the agent's MD session.
 *
 * <p>{@code depth} {@code 0} subscribes to BBO (top-of-book) only;
 * positive values subscribe to depth-N. {@code includeTrades}, when
 * {@code true}, also requests trade-print updates ({@code MDEntryType=2}).
 *
 * <p>{@code incremental}, when {@code true}, requests {@code
 * MarketDataIncrementalRefresh} (35=X) updates via {@code MDUpdateType=1};
 * otherwise the market delivers {@code MarketDataSnapshotFullRefresh}
 * (35=W) on each change.
 *
 * @param instruments   the instruments' symbols; at least one
 * @param depth         0 for the top of book, or the number of levels
 * @param includeTrades whether to ask for trades as well
 * @param incremental   whether to ask for incremental refreshes rather than full snapshots
 */
public record MarketDataSubscriptionRequest(
        List<String> instruments,
        int depth,
        boolean includeTrades,
        boolean incremental
) {

    /**
     * Checks the request names an instrument and a depth of 0 or more, and copies the list.
     *
     * @param instruments   the instruments' symbols; at least one
     * @param depth         0 for the top of book, or the number of levels
     * @param includeTrades whether to ask for trades as well
     * @param incremental   whether to ask for incremental refreshes rather than full snapshots
     * @throws IllegalArgumentException if there are no instruments or the depth is negative
     */
    public MarketDataSubscriptionRequest {
        Objects.requireNonNull(instruments, "instruments");
        if (instruments.isEmpty()) {
            throw new IllegalArgumentException("instruments must not be empty");
        }
        if (depth < 0) {
            throw new IllegalArgumentException("depth must be non-negative, was: " + depth);
        }
        instruments = List.copyOf(instruments);
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.Objects;

/**
 * A quote's id, FIX tag 117 {@code QuoteID} (T-0087, F-003 R-23): a
 * dealer's own, which the connector chooses for each quote and revision
 * it sends, or the market's, on a quote shown to a requester. A fill of
 * a dealer's quote carries its id as the report's {@code ClOrdID}.
 * Opaque to agents: compare it, never read it.
 *
 * @param value the id as it goes on the wire; not empty
 */
public record QuoteId(String value) {

    /**
     * Checks the id is present and not empty.
     *
     * @param value the id as it goes on the wire
     * @throws IllegalArgumentException if it is empty
     */
    public QuoteId {
        Objects.requireNonNull(value, "value");
        if (value.isEmpty()) {
            throw new IllegalArgumentException("QuoteId must not be empty");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.Objects;

/**
 * A status request's id, FIX tag 649 {@code QuoteStatusReqID} (T-0131,
 * F-003 R-24): chosen by the connector when it sends a {@code
 * QuoteStatusRequest}, and carried back on each report of the answer.
 * Opaque to agents: compare it, never read it.
 *
 * @param value the id as it goes on the wire; not empty
 */
public record QuoteStatusReqId(String value) {

    /**
     * Checks the id is present and not empty.
     *
     * @param value the id as it goes on the wire
     * @throws IllegalArgumentException if it is empty
     */
    public QuoteStatusReqId {
        Objects.requireNonNull(value, "value");
        if (value.isEmpty()) {
            throw new IllegalArgumentException("QuoteStatusReqId must not be empty");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}

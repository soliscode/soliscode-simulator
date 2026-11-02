package com.soliscode.simulator.agent.api;

import java.util.Objects;

/**
 * An RFQ's id, FIX tag 131 {@code QuoteReqID} (T-0087, F-003 R-23):
 * the requester's own, which the connector chooses when it sends the
 * request, or the market's, on an invitation to a dealer. Opaque to
 * agents: compare it, never read it.
 */
public record QuoteReqId(String value) {

    public QuoteReqId {
        Objects.requireNonNull(value, "value");
        if (value.isEmpty()) {
            throw new IllegalArgumentException("QuoteReqId must not be empty");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}

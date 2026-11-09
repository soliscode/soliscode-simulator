package com.soliscode.simulator.agent.api;

import java.util.Objects;

/**
 * A status request's id, FIX tag 649 {@code QuoteStatusReqID} (T-0131,
 * F-003 R-24): chosen by the connector when it sends a {@code
 * QuoteStatusRequest}, and carried back on each report of the answer.
 * Opaque to agents: compare it, never read it.
 */
public record QuoteStatusReqId(String value) {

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

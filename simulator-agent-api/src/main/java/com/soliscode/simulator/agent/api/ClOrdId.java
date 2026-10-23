package com.soliscode.simulator.agent.api;

import java.util.Objects;

/**
 * Client order identifier (FIX tag 11). Chosen by the connector at
 * submit time and returned to the agent for correlation with subsequent
 * {@link ExecutionReportEvent} deliveries. Opaque to agents: compare it,
 * never read it. The connector's own form is described in F-003 R-19.
 */
public record ClOrdId(String value) {

    public ClOrdId {
        Objects.requireNonNull(value, "value");
        if (value.isEmpty()) {
            throw new IllegalArgumentException("ClOrdId must not be empty");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}

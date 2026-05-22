package com.soliscode.simulator.agent.api;

import java.util.Objects;

/**
 * Cancel request for a previously-submitted order. The {@code origClOrdId}
 * identifies the order to cancel; the connector generates a fresh
 * {@link ClOrdId} for the cancel request itself.
 */
public record CancelRequest(ClOrdId origClOrdId, String instrument, Side side, long quantity) {

    public CancelRequest {
        Objects.requireNonNull(origClOrdId, "origClOrdId");
        Objects.requireNonNull(instrument, "instrument");
        Objects.requireNonNull(side, "side");
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive, was: " + quantity);
        }
    }
}

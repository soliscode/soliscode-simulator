/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.Objects;

/**
 * Cancel request for a previously-submitted order. The {@code origClOrdId}
 * identifies the order to cancel; the connector generates a fresh
 * {@link ClOrdId} for the cancel request itself.
 *
 * @param origClOrdId the order to cancel
 * @param instrument  the order's instrument
 * @param side        the order's side
 * @param quantity    the order's quantity; positive
 */
public record CancelRequest(ClOrdId origClOrdId, String instrument, Side side, long quantity) {

    /**
     * Checks the request is complete and its quantity positive.
     *
     * @param origClOrdId the order to cancel
     * @param instrument  the order's instrument
     * @param side        the order's side
     * @param quantity    the order's quantity; positive
     * @throws IllegalArgumentException if the quantity is not positive
     */
    public CancelRequest {
        Objects.requireNonNull(origClOrdId, "origClOrdId");
        Objects.requireNonNull(instrument, "instrument");
        Objects.requireNonNull(side, "side");
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive, was: " + quantity);
        }
    }
}

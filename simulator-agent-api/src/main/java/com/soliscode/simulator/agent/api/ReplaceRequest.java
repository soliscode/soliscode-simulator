/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.Objects;

/**
 * Cancel-replace request for a previously-submitted order. Submitted
 * via {@link MarketConnector#replace}. The {@code origClOrdId}
 * identifies the order to amend; the connector generates a fresh
 * {@link ClOrdId} for the replacement, which identifies the order from
 * then on.
 *
 * <p>The request restates the order rather than describing a change:
 * {@code quantity} is the new total order quantity (not the remaining
 * quantity) and {@code limitPriceTicks} the new limit price, in the
 * same wire-level integer ticks as {@link Order}. {@code instrument}
 * and {@code side} must match the original order — neither can be
 * changed by a replace.
 *
 * <p>{@code limitPriceTicks} is ignored for {@link OrderType#MARKET}.
 *
 * @param origClOrdId     the order to amend
 * @param instrument      the order's instrument, unchanged
 * @param side            the order's side, unchanged
 * @param type            the order type
 * @param quantity        the new total order quantity; positive
 * @param limitPriceTicks the new limit price in whole ticks; ignored for a market order
 */
public record ReplaceRequest(
        ClOrdId origClOrdId,
        String instrument,
        Side side,
        OrderType type,
        long quantity,
        long limitPriceTicks
) {

    /**
     * Checks the request is complete and its quantity positive.
     *
     * @param origClOrdId     the order to amend
     * @param instrument      the order's instrument, unchanged
     * @param side            the order's side, unchanged
     * @param type            the order type
     * @param quantity        the new total order quantity; positive
     * @param limitPriceTicks the new limit price in whole ticks; ignored for a market order
     * @throws IllegalArgumentException if the quantity is not positive
     */
    public ReplaceRequest {
        Objects.requireNonNull(origClOrdId, "origClOrdId");
        Objects.requireNonNull(instrument, "instrument");
        Objects.requireNonNull(side, "side");
        Objects.requireNonNull(type, "type");
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive, was: " + quantity);
        }
    }
}

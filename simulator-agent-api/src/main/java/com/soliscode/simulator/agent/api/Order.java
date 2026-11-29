/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * Outbound order request. Submitted via {@link MarketConnector#submit}.
 *
 * <p>Prices are whole numbers of the instrument's ticks, to avoid
 * floating-point arithmetic on the trading path. The connector sends
 * FIX tag 44 (Price) as a market takes it, the decimal the ticks times
 * the instrument's tick make, exactly (T-0086).
 *
 * <p>{@code limitPriceTicks} is ignored for {@link OrderType#MARKET}.
 *
 * <p>{@code account} is optional FIX tag-1; null for accounts not tagged.
 *
 * @param instrument      the instrument's symbol
 * @param side            buy or sell
 * @param type            the order type
 * @param tif             the time in force
 * @param quantity        the order quantity; positive
 * @param limitPriceTicks the limit price in whole ticks; ignored for a market order
 * @param account         FIX tag 1, or null for no account
 */
public record Order(
        String instrument,
        Side side,
        OrderType type,
        TimeInForce tif,
        long quantity,
        long limitPriceTicks,
        @Nullable String account
) {

    /**
     * Checks the order is complete and its quantity positive.
     *
     * @param instrument      the instrument's symbol
     * @param side            buy or sell
     * @param type            the order type
     * @param tif             the time in force
     * @param quantity        the order quantity; positive
     * @param limitPriceTicks the limit price in whole ticks; ignored for a market order
     * @param account         FIX tag 1, or null for no account
     * @throws IllegalArgumentException if the quantity is not positive
     */
    public Order {
        Objects.requireNonNull(instrument, "instrument");
        Objects.requireNonNull(side, "side");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(tif, "tif");
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive, was: " + quantity);
        }
    }
}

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

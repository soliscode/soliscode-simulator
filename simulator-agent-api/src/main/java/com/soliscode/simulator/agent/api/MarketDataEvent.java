/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.List;
import java.util.Objects;

/**
 * Public market-data event delivered via the FIX connector. Best-effort
 * delivery; participates in {@code drop_oldest} per ADR-004.
 *
 * <p>v1 schema: one event per inbound {@code MarketDataSnapshotFullRefresh}
 * (35=W) or {@code MarketDataIncrementalRefresh} (35=X) message. Carries
 * a snapshot of bid + ask depth levels (top-N as configured by the
 * subscription) plus an optional last-trade record.
 *
 * <p>Prices are long-valued ticks; sizes are absolute share counts.
 * Empty {@code bids} / {@code asks} lists mean no levels on that side.
 *
 * @param deliveredAt         simulated time the event was enqueued
 * @param instrument          the instrument's symbol
 * @param bids                bid levels; empty for none
 * @param asks                ask levels; empty for none
 * @param lastTradePriceTicks the last trade's price in ticks, or 0 if none has been seen
 * @param lastTradeQty        the last trade's quantity, or 0 if none has been seen
 */
public record MarketDataEvent(
        long deliveredAt,
        String instrument,
        List<DepthLevel> bids,
        List<DepthLevel> asks,
        long lastTradePriceTicks,
        long lastTradeQty
) implements Event {

    /**
     * Checks the event is complete and copies the levels.
     *
     * @param deliveredAt         simulated time the event was enqueued
     * @param instrument          the instrument's symbol
     * @param bids                bid levels; empty for none
     * @param asks                ask levels; empty for none
     * @param lastTradePriceTicks the last trade's price in ticks, or 0 if none has been seen
     * @param lastTradeQty        the last trade's quantity, or 0 if none has been seen
     */
    public MarketDataEvent {
        Objects.requireNonNull(instrument, "instrument");
        Objects.requireNonNull(bids, "bids");
        Objects.requireNonNull(asks, "asks");
        bids = List.copyOf(bids);
        asks = List.copyOf(asks);
    }

    @Override
    public boolean isMustDeliver() {
        return false;
    }

    /**
     * A single depth-of-book level: price and aggregate size.
     *
     * @param priceTicks the level's price in ticks
     * @param quantity   the quantity resting at that price; not negative
     */
    public record DepthLevel(long priceTicks, long quantity) {
        /**
         * Checks the quantity is not negative.
         *
         * @param priceTicks the level's price in ticks
         * @param quantity   the quantity resting at that price
         * @throws IllegalArgumentException if the quantity is negative
         */
        public DepthLevel {
            if (quantity < 0) {
                throw new IllegalArgumentException("quantity must be non-negative, was: " + quantity);
            }
        }
    }
}

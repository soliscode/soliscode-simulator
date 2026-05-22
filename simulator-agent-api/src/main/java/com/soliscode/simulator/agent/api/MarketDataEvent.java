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
 */
public record MarketDataEvent(
        long deliveredAt,
        String instrument,
        List<DepthLevel> bids,
        List<DepthLevel> asks,
        long lastTradePriceTicks,
        long lastTradeQty
) implements Event {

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

    /** A single depth-of-book level: price and aggregate size. */
    public record DepthLevel(long priceTicks, long quantity) {
        public DepthLevel {
            if (quantity < 0) {
                throw new IllegalArgumentException("quantity must be non-negative, was: " + quantity);
            }
        }
    }
}

package com.soliscode.simulator.agent.api;

import org.jspecify.annotations.Nullable;

/**
 * Public market-data event delivered via the FIX connector. Best-effort
 * delivery; participates in {@code drop_oldest} per ADR-004.
 *
 * <p>v1 carries only the bare minimum fields. Real fields (level,
 * price-side flag, depth array, etc.) land alongside the F-003 connector
 * implementation in a later session.
 */
public record MarketDataEvent(long deliveredAt, String instrument, @Nullable String detail)
        implements Event {
    @Override
    public boolean isMustDeliver() {
        return false;
    }
}

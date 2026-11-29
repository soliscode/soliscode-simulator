/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

/**
 * Identifies the role a session plays in a {@code split}-mode
 * connector. {@link #ORDER_ENTRY} carries {@code NewOrderSingle} /
 * {@code OrderCancelRequest} / inbound {@code ExecutionReport}; {@link
 * #MARKET_DATA} carries {@code MarketDataRequest} / inbound {@code
 * MarketDataSnapshotFullRefresh} / {@code MarketDataIncrementalRefresh}.
 */
public enum SessionRole {
    /** The order-entry session: orders, cancels and replaces out, execution reports in. */
    ORDER_ENTRY,
    /** The market-data session: subscriptions out, market data in. */
    MARKET_DATA;

    /** {@code SenderCompID} suffix for the order-entry session in split mode. */
    public static final String OE_SUFFIX = ".OE";

    /** {@code SenderCompID} suffix for the market-data session in split mode. */
    public static final String MD_SUFFIX = ".MD";
}

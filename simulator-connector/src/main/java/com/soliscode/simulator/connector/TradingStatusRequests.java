/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

/**
 * Which of an agent's sessions carries the connector's {@code
 * SecurityStatusRequest}s (35=e), or none (F-003 R-22, T-0088). A
 * venue may take them on its order-entry session or with market data,
 * as FIX groups them; the choice is the deployment's, since it is
 * about where, not what. In shared mode the one session carries them
 * either way.
 */
public enum TradingStatusRequests {

    /** On the order-entry session. The default. */
    ORDER_ENTRY,

    /** On the market-data session. */
    MARKET_DATA,

    /**
     * None are sent: the agent hears only what the market sends unasked,
     * from the moment the connector is made.
     */
    NONE
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

/**
 * How a market-data subscription to several instruments is put on the
 * wire. To the agent it is one subscription either way: confirmed when
 * every instrument has market data, failed as a whole if the market
 * rejects any request. Per F-003 R-07.
 */
public enum SubscriptionRequestMode {

    /**
     * A FIX {@code MarketDataRequest} for each instrument, each under
     * its own {@code MDReqID}. Works with a market that serves one
     * symbol per request, and a re-send asks only for the instruments
     * still silent. The default.
     */
    PER_INSTRUMENT,

    /**
     * One {@code MarketDataRequest} naming every instrument, under one
     * {@code MDReqID}: fewer messages, for a market that serves every
     * symbol a request names.
     */
    COMBINED
}

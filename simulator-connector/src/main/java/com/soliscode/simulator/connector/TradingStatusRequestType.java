/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

/**
 * What the connector's {@code SecurityStatusRequest}s (35=e) ask for, as
 * their {@code SubscriptionRequestType} (263) says (F-003 R-22, T-0088).
 * The choice is the deployment's: it is about what a venue accepts, not
 * about what the scenario runs.
 */
public enum TradingStatusRequestType {

    /**
     * {@code 263=1}: where each instrument stands and every change after,
     * FIX's way to ask for changes. A request after the session carrying
     * them stayed up is a snapshot, the subscription being in place. The
     * default.
     */
    SUBSCRIBE,

    /**
     * {@code 263=0} always: where each instrument stands only, for a venue
     * that answers a snapshot but refuses a subscription. Changes are then
     * whatever the venue sends unasked.
     */
    SNAPSHOT
}

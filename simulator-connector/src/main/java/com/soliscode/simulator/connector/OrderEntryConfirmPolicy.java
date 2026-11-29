/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

/**
 * How the connector confirms that an order-entry session carries
 * orders after each logon (F-003 R-18, T-0076): how long it waits for
 * the market to answer its check before sending it again, and how many
 * times it sends it before giving the session up.
 *
 * @param timeoutNanos how long to wait for an answer to each check
 *                     before sending another
 * @param maxSends     total number of checks, the first included, before
 *                     the session is dropped for the reconnect cycle to
 *                     try again
 */
public record OrderEntryConfirmPolicy(long timeoutNanos, int maxSends) {

    /**
     * Checks the timeout is positive and at least one check is sent.
     *
     * @param timeoutNanos how long to wait for an answer to each check before sending another
     * @param maxSends     total number of checks, the first included, before the session is dropped for the
     *   reconnect cycle to try again
     * @throws IllegalArgumentException if either is out of range
     */
    public OrderEntryConfirmPolicy {
        if (timeoutNanos <= 0) {
            throw new IllegalArgumentException("timeoutNanos must be positive, was: " + timeoutNanos);
        }
        if (maxSends < 1) {
            throw new IllegalArgumentException("maxSends must be at least 1, was: " + maxSends);
        }
    }

    /**
     * Defaults: 500 ms per check, 20 checks in all. The market answers a
     * check in tens of milliseconds and loses one only in the instant
     * after a logon, so a second check is seldom needed; a check sent
     * again because the answer is slow costs one more reject.
     *
     * @return the default policy
     */
    public static OrderEntryConfirmPolicy defaults() {
        return new OrderEntryConfirmPolicy(500_000_000L, 20);
    }
}

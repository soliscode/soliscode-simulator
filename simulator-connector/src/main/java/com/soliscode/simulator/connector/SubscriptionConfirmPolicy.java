package com.soliscode.simulator.connector;

/**
 * How long the connector waits for market data to confirm a
 * subscription, and how many times it will send the request. Per F-003
 * R-14.
 *
 * @param timeoutNanos how long to wait for market data after each
 *                     request before sending it again
 * @param maxSends     total number of requests, the first included,
 *                     before the subscription is reported as failed
 */
public record SubscriptionConfirmPolicy(long timeoutNanos, int maxSends) {

    public SubscriptionConfirmPolicy {
        if (timeoutNanos <= 0) {
            throw new IllegalArgumentException("timeoutNanos must be positive, was: " + timeoutNanos);
        }
        if (maxSends < 1) {
            throw new IllegalArgumentException("maxSends must be at least 1, was: " + maxSends);
        }
    }

    /** Defaults: 2 s per request, 3 requests in all. */
    public static SubscriptionConfirmPolicy defaults() {
        return new SubscriptionConfirmPolicy(2_000_000_000L, 3);
    }
}

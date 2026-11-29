/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

/**
 * How long the connector waits for market data to confirm a
 * subscription, and how many times it will send the request. Per F-003
 * R-14.
 *
 * <p>The wait after the n-th request is {@code timeoutNanos} times
 * 2<sup>n-1</sup>: 2, 4 and 8 s with the defaults, so that a market slow
 * to serve many subscriptions is not sent more of them. A wait in which
 * some instruments were confirmed is begun again without a request; the
 * whole subscription is given up {@link #deadlineNanos} after its first
 * request, {@code timeoutNanos} times 2<sup>maxSends</sup>, 16 s with
 * the defaults.
 *
 * @param timeoutNanos the wait for market data after the first request;
 *                     each later request's is twice the one before
 * @param maxSends     total number of requests, the first included,
 *                     before the subscription is reported as failed
 */
public record SubscriptionConfirmPolicy(long timeoutNanos, int maxSends) {

    /**
     * Checks the timeout is positive and at least one request is sent.
     *
     * @param timeoutNanos the wait for market data after the first request; each later request's is twice the one
     *   before
     * @param maxSends     total number of requests, the first included, before the subscription is reported as
     *   failed
     * @throws IllegalArgumentException if either is out of range
     */
    public SubscriptionConfirmPolicy {
        if (timeoutNanos <= 0) {
            throw new IllegalArgumentException("timeoutNanos must be positive, was: " + timeoutNanos);
        }
        if (maxSends < 1) {
            throw new IllegalArgumentException("maxSends must be at least 1, was: " + maxSends);
        }
    }

    /**
     * The wait for market data after request {@code sendNumber}, counting from 1: the timeout doubled each time.
     *
     * @param sendNumber the request's number, from 1
     * @return the wait in nanoseconds, or {@link Long#MAX_VALUE} if it does not fit
     */
    public long waitAfterSend(final int sendNumber) {
        return doubled(timeoutNanos, Math.max(0, sendNumber - 1));
    }

    /**
     * How long after its first request a subscription still not confirmed is given up, whatever its progress.
     *
     * @return the deadline in nanoseconds after the first request, or {@link Long#MAX_VALUE} if it does not fit
     */
    public long deadlineNanos() {
        return doubled(timeoutNanos, maxSends);
    }

    /** {@code nanos} times 2<sup>times</sup>, or {@link Long#MAX_VALUE} if that does not fit. */
    private static long doubled(final long nanos, final int times) {
        // A positive long shifted left by fewer places than its leading zeros stays positive.
        return times >= Long.numberOfLeadingZeros(nanos) ? Long.MAX_VALUE : nanos << times;
    }

    /**
     * Defaults: 2 s after the first request, then 4 s and 8 s; 3 requests in all; given up after 16 s.
     *
     * @return the default policy
     */
    public static SubscriptionConfirmPolicy defaults() {
        return new SubscriptionConfirmPolicy(2_000_000_000L, 3);
    }
}

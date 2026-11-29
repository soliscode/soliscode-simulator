/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

/**
 * Backoff policy for {@link Reconnector}. Per F-003 R-10.
 *
 * @param initialBackoffNanos first backoff before the first reconnect attempt
 * @param maxBackoffNanos     ceiling for exponential growth
 * @param maxAttempts         {@code 0} means unlimited; positive values cap
 *                            attempts before declaring failure
 */
public record ReconnectPolicy(long initialBackoffNanos, long maxBackoffNanos, int maxAttempts) {

    /**
     * Checks the backoffs are positive and ordered, and the attempts not negative.
     *
     * @param initialBackoffNanos first backoff before the first reconnect attempt
     * @param maxBackoffNanos     ceiling for exponential growth
     * @param maxAttempts         {@code 0} means unlimited; positive values cap attempts before declaring failure
     * @throws IllegalArgumentException if a figure is out of range
     */
    public ReconnectPolicy {
        if (initialBackoffNanos <= 0) {
            throw new IllegalArgumentException(
                    "initialBackoffNanos must be positive, was: " + initialBackoffNanos);
        }
        if (maxBackoffNanos < initialBackoffNanos) {
            throw new IllegalArgumentException(
                    "maxBackoffNanos must be >= initialBackoffNanos");
        }
        if (maxAttempts < 0) {
            throw new IllegalArgumentException(
                    "maxAttempts must be non-negative (0 = unlimited), was: " + maxAttempts);
        }
    }

    /**
     * Defaults from F-003 configuration table: 1s initial, 30s cap, unlimited.
     *
     * @return the default policy
     */
    public static ReconnectPolicy defaults() {
        return new ReconnectPolicy(1_000_000_000L, 30_000_000_000L, 0);
    }

    /**
     * Computed backoff before attempt number {@code attemptIndex} (0-based).
     *
     * @param attemptIndex the attempt's number, from 0
     * @return the initial backoff doubled once an attempt, capped at the maximum
     */
    public long backoffForAttempt(final int attemptIndex) {
        if (attemptIndex < 0) {
            throw new IllegalArgumentException("attemptIndex must be non-negative");
        }
        // Cap the shift to avoid long overflow when attemptIndex is large.
        // initialBackoffNanos * 2^attemptIndex saturates at maxBackoffNanos.
        if (attemptIndex >= 62) {
            return maxBackoffNanos;
        }
        final long scaled = initialBackoffNanos << attemptIndex;
        if (scaled < initialBackoffNanos || scaled > maxBackoffNanos) {
            // overflow or above ceiling
            return maxBackoffNanos;
        }
        return scaled;
    }
}

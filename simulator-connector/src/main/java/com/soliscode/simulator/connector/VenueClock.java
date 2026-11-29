/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * The market's clock, as it reads against this machine's (T-0080,
 * T-0081): at the machine's instant {@code anchor} it reads {@code
 * venueAtAnchor}, and it runs at {@code rate} times the machine's
 * speed. Orders are stamped in its time.
 *
 * @param anchor        a moment on this machine's clock
 * @param venueAtAnchor what the market's clock read then
 * @param rate          the market's seconds a second of this machine's;
 *                      positive
 */
public record VenueClock(Instant anchor, Instant venueAtAnchor, double rate) {

    /** A market on this machine's time. */
    public static final VenueClock MACHINE = new VenueClock(Instant.EPOCH, Instant.EPOCH, 1.0);

    private static final double NANOS_PER_SECOND = 1e9;

    /**
     * Checks the clock is complete and its rate positive and finite.
     *
     * @param anchor        a moment on this machine's clock
     * @param venueAtAnchor what the market's clock read then
     * @param rate          the market's seconds a second of this machine's; positive
     * @throws IllegalArgumentException if the rate is not positive or is infinite
     */
    public VenueClock {
        Objects.requireNonNull(anchor, "anchor");
        Objects.requireNonNull(venueAtAnchor, "venueAtAnchor");
        if (!(rate > 0.0) || Double.isInfinite(rate)) {
            throw new IllegalArgumentException("rate must be positive, was: " + rate);
        }
    }

    /**
     * A market whose clock runs at this machine's speed, {@code offset} ahead of it.
     *
     * @param offset how far ahead of this machine the market's clock is; negative for behind
     * @return the clock
     */
    public static VenueClock offset(final Duration offset) {
        return new VenueClock(Instant.EPOCH, Instant.EPOCH.plus(offset), 1.0);
    }

    /**
     * What the market's clock reads at this machine's instant {@code machine}.
     *
     * @param machine an instant on this machine's clock
     * @return the market's time then
     */
    public Instant at(final Instant machine) {
        final Duration since = Duration.between(anchor, machine);
        if (rate == 1.0) {
            return venueAtAnchor.plus(since);
        }
        final double nanos = (since.getSeconds() * NANOS_PER_SECOND + since.getNano()) * rate;
        return venueAtAnchor.plusNanos(Math.round(nanos));
    }
}

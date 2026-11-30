/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.time.Duration;
import java.util.Objects;

/**
 * The settings of a {@code fixp-1.1} order-entry session (F-003 R-33):
 * the application schema it carries, by name, and the keepalive interval
 * it asks the market for in its {@code Establish}, which is how long the
 * simulator may stay silent.
 *
 * @param application       the application schema's name, one {@link FixpApplications#byName} knows,
 *                          such as {@code oe-sbe-v1}
 * @param keepaliveInterval the interval, in whole milliseconds, from {@value #MIN_KEEPALIVE_MILLIS} ms to
 *                          {@value #MAX_KEEPALIVE_MILLIS} ms
 */
public record FixpSettings(String application, Duration keepaliveInterval) {

    /** The keepalive interval a session asks for when the deployment gives none (decided with the user). */
    public static final Duration DEFAULT_KEEPALIVE = Duration.ofSeconds(10);

    /** The shortest keepalive interval a session may ask for, in milliseconds. */
    public static final long MIN_KEEPALIVE_MILLIS = 100L;

    /** The longest keepalive interval a session may ask for, in milliseconds: an hour. */
    public static final long MAX_KEEPALIVE_MILLIS = 3_600_000L;

    /**
     * Checks the application is one this build has and the interval is in range.
     *
     * @param application       the application schema's name
     * @param keepaliveInterval the keepalive interval
     * @throws IllegalArgumentException if this build has no application of that name, or the interval is
     *         not a whole number of milliseconds within its range
     */
    public FixpSettings {
        Objects.requireNonNull(application, "application");
        Objects.requireNonNull(keepaliveInterval, "keepaliveInterval");
        if (FixpApplications.byName(application).isEmpty()) {
            throw new IllegalArgumentException("this build has no FIXP application schema " + application
                    + "; it has " + String.join(", ", FixpApplications.names()));
        }
        final long millis = keepaliveInterval.toMillis();
        if (!keepaliveInterval.equals(Duration.ofMillis(millis))
                || millis < MIN_KEEPALIVE_MILLIS || millis > MAX_KEEPALIVE_MILLIS) {
            throw new IllegalArgumentException("keepaliveInterval must be whole milliseconds from "
                    + MIN_KEEPALIVE_MILLIS + " ms to " + MAX_KEEPALIVE_MILLIS + " ms, was: " + keepaliveInterval);
        }
    }

    /**
     * Settings with the default keepalive interval.
     *
     * @param applicationArg the application schema's name
     */
    public FixpSettings(final String applicationArg) {
        this(applicationArg, DEFAULT_KEEPALIVE);
    }

    /**
     * The application schema these settings name.
     *
     * @return the application
     */
    public FixpApplication applicationSchema() {
        return FixpApplications.byName(application).orElseThrow();
    }
}

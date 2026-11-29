/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.report;

import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/**
 * Whether and how a run reports on its instruments (F-010 R-08).
 *
 * @param directory           where the report files go
 * @param intervalNanos       simulated time between reports while the run
 *                            goes on; each ends an interval
 * @param returnIntervalNanos how far apart the mid is sampled for volatility
 * @param sessionNanos        the trading day volatility is scaled to
 * @param targets             the instrument table's figures by symbol, or
 *                            empty
 */
public record ReportSettings(Path directory, long intervalNanos, long returnIntervalNanos, long sessionNanos,
                             Map<String, Map<String, String>> targets) {

    /** Five minutes between reports, when nothing says otherwise. */
    public static final long DEFAULT_INTERVAL_NANOS = 300_000_000_000L;
    /** Returns over 30 seconds. */
    public static final long DEFAULT_RETURN_INTERVAL_NANOS = 30_000_000_000L;
    /**
     * A trading day of 6 h 30 m, as the scenario's {@code daily_volatility_pct} assumes by default: for a
     * scenario that sets no {@code session_length}.
     */
    public static final long DEFAULT_SESSION_NANOS = 23_400_000_000_000L;

    /**
     * Copies the targets and checks the times.
     *
     * @throws IllegalArgumentException if an interval or the session is not positive
     */
    public ReportSettings {
        Objects.requireNonNull(directory, "directory");
        targets = Map.copyOf(targets);
        if (intervalNanos <= 0L || returnIntervalNanos <= 0L || sessionNanos <= 0L) {
            throw new IllegalArgumentException("the report's intervals and session must be positive");
        }
    }

    /**
     * A report to a directory, at the default intervals.
     *
     * @param directory where the report files go
     * @param targets   the instrument table's figures by symbol, or empty
     * @return the settings
     */
    public static ReportSettings in(final Path directory, final Map<String, Map<String, String>> targets) {
        return new ReportSettings(directory, DEFAULT_INTERVAL_NANOS, DEFAULT_RETURN_INTERVAL_NANOS,
                DEFAULT_SESSION_NANOS, targets);
    }

    /**
     * These settings with this much simulated time between reports.
     *
     * @param nanos the interval, in nanoseconds; positive
     * @return a copy with the interval replaced
     */
    public ReportSettings withIntervalNanos(final long nanos) {
        return new ReportSettings(directory, nanos, returnIntervalNanos, sessionNanos, targets);
    }

    /**
     * These settings scaling volatility to a trading day of this length: the scenario's {@code session_length}.
     *
     * @param nanos the trading day, in nanoseconds; positive
     * @return a copy with the session replaced
     */
    public ReportSettings withSessionNanos(final long nanos) {
        return new ReportSettings(directory, intervalNanos, returnIntervalNanos, nanos, targets);
    }
}

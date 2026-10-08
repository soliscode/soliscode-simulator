package com.soliscode.simulator.controller;

/**
 * One instrument's fundamental-value process (ADR-006): an
 * Ornstein-Uhlenbeck process
 * {@code dr = reversion * (mean - r) dt + volatility dW}.
 *
 * <p>Values are prices in ticks. Time is in seconds of simulated time.
 * With these units the process, left alone, settles into a spread
 * around the mean with standard deviation
 * {@code volatility / sqrt(2 * reversion)}.
 *
 * @param mean                long-term mean the value reverts to
 * @param reversionPerSecond  mean-reversion rate; zero makes the
 *                            process a random walk
 * @param volatility          standard deviation of the shock
 *                            accumulated over one second, before
 *                            reversion
 * @param initialValue        value at the time the instrument is added
 * @param floorAtZero         whether the value is reflected at zero,
 *                            as for a price; {@code false} lets it go
 *                            negative, as for a rate or a spread
 */
public record FundamentalParameters(
        double mean,
        double reversionPerSecond,
        double volatility,
        double initialValue,
        boolean floorAtZero) {

    public FundamentalParameters {
        requireFinite(mean, "mean");
        requireFinite(initialValue, "initialValue");
        if (!(reversionPerSecond >= 0.0) || Double.isInfinite(reversionPerSecond)) {
            throw new IllegalArgumentException(
                    "reversionPerSecond must be zero or positive, was: " + reversionPerSecond);
        }
        if (!(volatility >= 0.0) || Double.isInfinite(volatility)) {
            throw new IllegalArgumentException("volatility must be zero or positive, was: " + volatility);
        }
        if (floorAtZero && (mean < 0.0 || initialValue < 0.0)) {
            throw new IllegalArgumentException("a process floored at zero cannot start or centre below it");
        }
    }

    /** A price process: floored at zero, starting at its mean. */
    public static FundamentalParameters price(final double mean,
                                              final double reversionPerSecond,
                                              final double volatility) {
        return new FundamentalParameters(mean, reversionPerSecond, volatility, mean, true);
    }

    private static void requireFinite(final double value, final String name) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new IllegalArgumentException(name + " must be finite, was: " + value);
        }
    }
}

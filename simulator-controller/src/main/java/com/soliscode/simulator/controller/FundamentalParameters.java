/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.controller;

import org.jspecify.annotations.Nullable;

/**
 * One instrument's fundamental-value process (ADR-006): an
 * Ornstein-Uhlenbeck process
 * {@code dr = reversion * (mean - r) dt + volatility dW}, to which jumps
 * and a volatility that varies over time can be added (T-0073).
 *
 * <p>Values are prices in ticks. Time is in seconds of simulated time.
 * With these units the process, left alone, settles into a spread
 * around the mean with standard deviation
 * {@code volatility / sqrt(2 * reversion)}.
 *
 * <p>{@code volatility} is always the whole of it: with jumps, the
 * continuous part carries what the jumps do not, so the variance
 * accumulated per second is still {@code volatility^2}; with a
 * volatility that varies, that is its long-run average.
 *
 * @param mean                 long-term mean the value reverts to
 * @param reversionPerSecond   mean-reversion rate; zero makes the
 *                             process a random walk
 * @param volatility           standard deviation of the shock
 *                             accumulated over one second, before
 *                             reversion, jumps included
 * @param initialValue         value at the time the instrument is added
 * @param floorAtZero          whether the value is reflected at zero,
 *                             as for a price; {@code false} lets it go
 *                             negative, as for a rate or a spread
 * @param jumps                jumps arriving at random, or {@code null}
 *                             for none
 * @param stochasticVolatility how the volatility varies over time, or
 *                             {@code null} for a constant volatility
 */
public record FundamentalParameters(
        double mean,
        double reversionPerSecond,
        double volatility,
        double initialValue,
        boolean floorAtZero,
        @Nullable Jumps jumps,
        @Nullable StochasticVolatility stochasticVolatility) {

    /**
     * Checks the parameters.
     *
     * @throws IllegalArgumentException if a value is out of range, or the jumps carry more variance than the
     *                                  volatility
     */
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
        if (jumps != null && jumps.variancePerSecond() > volatility * volatility * (1.0 + 1e-9)) {
            throw new IllegalArgumentException("the jumps carry a variance of " + jumps.variancePerSecond()
                    + " a second, more than the volatility's " + volatility * volatility);
        }
    }

    /**
     * A process with neither jumps nor a varying volatility.
     *
     * @param meanArg               long-term mean the value reverts to
     * @param reversionPerSecondArg mean-reversion rate; zero makes the process a random walk
     * @param volatilityArg         standard deviation of the shock accumulated over one second
     * @param initialValueArg       value at the time the instrument is added
     * @param floorAtZeroArg        whether the value is reflected at zero
     */
    public FundamentalParameters(final double meanArg,
                                 final double reversionPerSecondArg,
                                 final double volatilityArg,
                                 final double initialValueArg,
                                 final boolean floorAtZeroArg) {
        this(meanArg, reversionPerSecondArg, volatilityArg, initialValueArg, floorAtZeroArg, null, null);
    }

    /**
     * A price process: floored at zero, starting at its mean.
     *
     * @param mean               long-term mean the value reverts to, and its starting value
     * @param reversionPerSecond mean-reversion rate; zero makes the process a random walk
     * @param volatility         standard deviation of the shock accumulated over one second
     * @return the process, with neither jumps nor a varying volatility
     */
    public static FundamentalParameters price(final double mean,
                                              final double reversionPerSecond,
                                              final double volatility) {
        return new FundamentalParameters(mean, reversionPerSecond, volatility, mean, true);
    }

    /**
     * The same process with these jumps and this varying volatility; either may be {@code null}.
     *
     * @param jumpsArg                the jumps, or {@code null} for none
     * @param stochasticVolatilityArg how the volatility varies, or {@code null} for a constant one
     * @return a copy of these parameters with the jumps and varying volatility replaced
     */
    public FundamentalParameters with(final @Nullable Jumps jumpsArg,
                                      final @Nullable StochasticVolatility stochasticVolatilityArg) {
        return new FundamentalParameters(mean, reversionPerSecond, volatility, initialValue, floorAtZero,
                jumpsArg, stochasticVolatilityArg);
    }

    /**
     * The volatility of the continuous part: what is left of {@code
     * volatility} once the jumps' variance is taken out.
     *
     * @return the continuous part's volatility, zero when the jumps carry it all
     */
    public double diffusionVolatility() {
        if (jumps == null) {
            return volatility;
        }
        final double total = volatility * volatility;
        final double left = total - jumps.variancePerSecond();
        // A remainder within rounding of nothing is nothing: all the variance is in the jumps.
        return left <= total * 1e-9 ? 0.0 : Math.sqrt(left);
    }

    private static void requireFinite(final double value, final String name) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new IllegalArgumentException(name + " must be finite, was: " + value);
        }
    }

    /** The distribution a jump's size is drawn from: centred on zero, either way. */
    public enum JumpSizes {
        /** Normal: excess kurtosis 0. */
        NORMAL,
        /** Laplace (double exponential): excess kurtosis 3, so large jumps are commoner. */
        LAPLACE
    }

    /**
     * Jumps arriving as a Poisson process, each moving the value by a
     * size drawn independently. With mean reversion a jump fades like
     * any other move.
     *
     * @param ratePerSecond how many arrive a second, on average
     * @param sizeStdDev    the standard deviation of a jump's size, in
     *                      ticks
     * @param sizes         the distribution of the sizes
     */
    public record Jumps(double ratePerSecond, double sizeStdDev, JumpSizes sizes) {

        /**
         * Checks the parameters.
         *
         * @throws IllegalArgumentException if a rate or size is negative or infinite, or no distribution is given
         */
        public Jumps {
            if (!(ratePerSecond >= 0.0) || Double.isInfinite(ratePerSecond)) {
                throw new IllegalArgumentException("ratePerSecond must be zero or positive, was: " + ratePerSecond);
            }
            if (!(sizeStdDev >= 0.0) || Double.isInfinite(sizeStdDev)) {
                throw new IllegalArgumentException("sizeStdDev must be zero or positive, was: " + sizeStdDev);
            }
            if (sizes == null) {
                throw new IllegalArgumentException("sizes must be given");
            }
        }

        /**
         * The variance the jumps add a second, on average.
         *
         * @return the rate times the size's variance, in ticks squared a second
         */
        public double variancePerSecond() {
            return ratePerSecond * sizeStdDev * sizeStdDev;
        }
    }

    /**
     * A volatility that varies over time: its logarithm reverts to a
     * level, as an Ornstein-Uhlenbeck process does, with a given half
     * life and a given spread. The level is set so that the variance,
     * on average over time, is the process's {@code volatility} squared
     * (less the jumps'), so that the instrument's volatility over a long
     * run is the same as without it.
     *
     * @param halfLifeSeconds        how long a departure of the
     *                               volatility from its level takes to
     *                               halve: its speed
     * @param volatilityOfVolatility the standard deviation of the
     *                               logarithm of the volatility around its
     *                               level, over a long run: 0.4 means the
     *                               volatility is typically within a factor
     *                               of about 1.5 either way
     */
    public record StochasticVolatility(double halfLifeSeconds, double volatilityOfVolatility) {

        /** The longest the volatility is held constant for. */
        static final double MAX_STEP_SECONDS = 10.0;
        /** Steps to a half life, at most: the volatility moves smoothly on the scale of its own speed. */
        static final double STEPS_PER_HALF_LIFE = 50.0;

        /**
         * Checks the parameters.
         *
         * @throws IllegalArgumentException if the half life is not positive and finite, or the volatility of
         *                                  volatility is negative or infinite
         */
        public StochasticVolatility {
            if (!(halfLifeSeconds > 0.0) || Double.isInfinite(halfLifeSeconds)) {
                throw new IllegalArgumentException("halfLifeSeconds must be positive, was: " + halfLifeSeconds);
            }
            if (!(volatilityOfVolatility >= 0.0) || Double.isInfinite(volatilityOfVolatility)) {
                throw new IllegalArgumentException(
                        "volatilityOfVolatility must be zero or positive, was: " + volatilityOfVolatility);
            }
        }

        /**
         * How long the volatility is held at one value: a fiftieth of
         * its half life, and at most ten seconds. Within a step the
         * process is drawn exactly.
         *
         * @return the step, in seconds
         */
        public double stepSeconds() {
            return Math.min(MAX_STEP_SECONDS, halfLifeSeconds / STEPS_PER_HALF_LIFE);
        }
    }
}

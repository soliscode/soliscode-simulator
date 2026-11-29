/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.controller;

import java.util.Random;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.controller.FundamentalParameters.JumpSizes;
import com.soliscode.simulator.controller.FundamentalParameters.Jumps;
import com.soliscode.simulator.controller.FundamentalParameters.StochasticVolatility;

/**
 * One instrument's fundamental value, advanced lazily and exactly: an
 * Ornstein-Uhlenbeck process, with jumps and a varying volatility when
 * its parameters ask for them (F-006, T-0073).
 *
 * <p>Over a gap of {@code d} seconds at a volatility {@code sigma}, the
 * process from a value {@code r} is normal with mean
 * {@code mean + (r - mean) * e^(-k d)} and variance
 * {@code sigma^2 * (1 - e^(-2 k d)) / (2 k)}, where {@code k} is the
 * reversion rate. {@link #advanceTo} draws from that distribution
 * directly, so one step over a long gap and many steps over the same
 * gap are statistically the same.
 *
 * <p>Jumps arrive as a Poisson process. Each arriving within a gap, at
 * {@code u} seconds into it, adds its size times {@code e^(-k (d - u))},
 * the reversion it has had since; the process is linear, so this too is
 * exact.
 *
 * <p>A varying volatility is held constant over steps of a fixed length
 * on a grid that starts when the process does
 * ({@link StochasticVolatility#stepSeconds}). Its logarithm is an
 * Ornstein-Uhlenbeck process sampled exactly at each step, starting from
 * its long-run distribution, so that the variance is at its average from
 * the start. A gap is drawn step by step, exactly within each, so the
 * cost of a gap follows its length in steps; the grid keeps the
 * distribution of the value independent of when it is asked for.
 *
 * <p>Not thread-safe; the engine serialises access.
 */
final class FundamentalProcess {

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;
    private static final double LN2 = Math.log(2.0);

    private final FundamentalParameters parameters;
    private final Random rng;
    private final double diffusion;
    private final @Nullable Jumps jumps;
    private final @Nullable StochasticVolatility varying;
    private final long startNanos;
    private final long stepNanos;
    /// One step's decay of the log-volatility, and the spread of its innovation.
    private final double logDecay;
    private final double logInnovation;
    private double value;
    private long asOfNanos;
    /// The log-volatility's departure from its level, in the step that holds {@link #asOfNanos}.
    private double logVolatility;
    private long stepIndex;

    FundamentalProcess(final FundamentalParameters parametersArg, final Random rngArg, final long nowNanos) {
        this.parameters = parametersArg;
        this.rng = rngArg;
        this.diffusion = parametersArg.diffusionVolatility();
        this.jumps = parametersArg.jumps();
        this.varying = parametersArg.stochasticVolatility();
        this.value = parametersArg.initialValue();
        this.asOfNanos = nowNanos;
        this.startNanos = nowNanos;
        final StochasticVolatility v = varying;
        if (v == null) {
            stepNanos = Long.MAX_VALUE;
            logDecay = 1.0;
            logInnovation = 0.0;
        } else {
            stepNanos = Math.max(1L, Math.round(v.stepSeconds() * NANOS_PER_SECOND));
            final double decay = Math.exp(-LN2 / v.halfLifeSeconds() * stepNanos / NANOS_PER_SECOND);
            logDecay = decay;
            logInnovation = v.volatilityOfVolatility() * Math.sqrt(1.0 - decay * decay);
            logVolatility = v.volatilityOfVolatility() * rng.nextGaussian();
        }
    }

    /**
     * Bring the process to {@code nowNanos} and return its value there.
     * A time at or before the last one computed returns the value
     * unchanged: the process has a single path and does not run
     * backwards.
     */
    double advanceTo(final long nowNanos) {
        while (asOfNanos < nowNanos) {
            final long stepEnd = varying == null
                    ? Long.MAX_VALUE
                    : startNanos + (stepIndex + 1L) * stepNanos;
            final long to = Math.min(nowNanos, stepEnd);
            value = reflect(evolve(value, (to - asOfNanos) / NANOS_PER_SECOND, volatilityNow()));
            asOfNanos = to;
            if (to == stepEnd) {
                logVolatility = logVolatility * logDecay + logInnovation * rng.nextGaussian();
                stepIndex++;
            }
        }
        return value;
    }

    /** Add {@code amount} to the value as of {@code nowNanos}; the process continues from the result. */
    double jump(final long nowNanos, final double amount) {
        advanceTo(nowNanos);
        value = reflect(value + amount);
        return value;
    }

    /**
     * The volatility of the continuous part in the current step: the
     * diffusion's, times {@code e^(x - s^2)} for a log-departure {@code
     * x} of long-run spread {@code s}, whose square averages 1.
     */
    double volatilityNow() {
        final StochasticVolatility v = varying;
        if (v == null) {
            return diffusion;
        }
        final double s = v.volatilityOfVolatility();
        return diffusion * Math.exp(logVolatility - s * s);
    }

    /** The value {@code seconds} after {@code from}, at a constant volatility, with any jumps in between. */
    private double evolve(final double from, final double seconds, final double sigma) {
        final double k = parameters.reversionPerSecond();
        final double next;
        if (k == 0.0) {
            // No reversion: a random walk. Written as before T-0073, so a plain process draws the same values.
            next = from + Math.sqrt(sigma * sigma * seconds) * rng.nextGaussian();
        } else {
            final double decay = Math.exp(-k * seconds);
            final double variance = sigma * sigma * (1.0 - decay * decay) / (2.0 * k);
            next = parameters.mean() + (from - parameters.mean()) * decay + Math.sqrt(variance) * rng.nextGaussian();
        }
        return next + jumpsWithin(seconds, k);
    }

    /** The sum of the jumps arriving in a gap, each faded by the reversion since it arrived. */
    private double jumpsWithin(final double seconds, final double k) {
        final Jumps j = jumps;
        if (j == null || j.ratePerSecond() == 0.0 || j.sizeStdDev() == 0.0) {
            return 0.0;
        }
        double total = 0.0;
        // Arrivals by their exponential gaps: exact, and the cost follows the number of jumps.
        double at = -Math.log(1.0 - rng.nextDouble()) / j.ratePerSecond();
        while (at < seconds) {
            total += size(j) * (k == 0.0 ? 1.0 : Math.exp(-k * (seconds - at)));
            at += -Math.log(1.0 - rng.nextDouble()) / j.ratePerSecond();
        }
        return total;
    }

    private double size(final Jumps j) {
        if (j.sizes() == JumpSizes.NORMAL) {
            return j.sizeStdDev() * rng.nextGaussian();
        }
        // Laplace with scale b has standard deviation b * sqrt(2).
        final double magnitude = j.sizeStdDev() / Math.sqrt(2.0) * -Math.log(1.0 - rng.nextDouble());
        return rng.nextBoolean() ? magnitude : -magnitude;
    }

    private double reflect(final double candidate) {
        return parameters.floorAtZero() && candidate < 0.0 ? -candidate : candidate;
    }
}

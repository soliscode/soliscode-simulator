/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.controller;

import java.util.Random;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.controller.FundamentalParameters.JumpSizes;
import com.soliscode.simulator.controller.FundamentalParameters.Jumps;
import com.soliscode.simulator.controller.FundamentalParameters.StochasticVolatility;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * The moments of the fundamental process's jumps and varying volatility
 * against their parameters (T-0073, F-006 AC-14 to AC-18). Every test is
 * seeded, so each gives the same numbers on every run; the tolerances
 * are several standard errors of the estimate.
 */
final class FundamentalProcessTest {

    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final double MEAN = 10_000.0;

    // ---- jumps ---------------------------------------------------------------

    @Test
    void jumpsShouldArriveAtTheirRateWithSizesOfTheirSpread() {
        // All of the variance in jumps, so the value moves only when one arrives.
        final double rate = 0.5;
        final double size = 20.0;
        final FundamentalProcess process = randomWalk(Math.sqrt(rate) * size,
                new Jumps(rate, size, JumpSizes.NORMAL), null, 1L);
        final double[] moves = increments(process, 0.01, 5_000_000);

        final Moments jumps = Moments.ofNonZero(moves);
        final double seconds = moves.length * 0.01;
        assertThat(jumps.count() / seconds).as("arrivals a second").isCloseTo(rate, within(0.01));
        assertThat(jumps.stdDev()).as("size spread").isCloseTo(size, within(0.4));
        assertThat(jumps.mean()).as("centred").isCloseTo(0.0, within(0.6));
        assertThat(jumps.excessKurtosis()).as("normal sizes").isCloseTo(0.0, within(0.3));
    }

    @Test
    void laplaceJumpsShouldHaveTheirFatterTails() {
        final double rate = 0.5;
        final double size = 20.0;
        final FundamentalProcess process = randomWalk(Math.sqrt(rate) * size,
                new Jumps(rate, size, JumpSizes.LAPLACE), null, 2L);
        final Moments jumps = Moments.ofNonZero(increments(process, 0.01, 5_000_000));

        assertThat(jumps.stdDev()).as("size spread").isCloseTo(size, within(0.5));
        assertThat(jumps.excessKurtosis()).as("Laplace: 3").isCloseTo(3.0, within(1.2));
    }

    @Test
    void jumpsShouldTakeTheirShareOfTheVolatilityAndFattenTheTailsOfShortReturns() {
        // Half the variance in jumps, one every 100 s on average.
        final double sigma = 2.0;
        final double rate = 0.01;
        final double size = Math.sqrt(0.5 * sigma * sigma / rate);
        final FundamentalProcess process = randomWalk(sigma, new Jumps(rate, size, JumpSizes.NORMAL), null, 3L);
        final double interval = 10.0;
        final Moments moves = Moments.of(increments(process, interval, 400_000));

        assertThat(moves.variance() / interval).as("the variance a second is still sigma squared")
                .isCloseTo(sigma * sigma, within(0.1));
        // A compound Poisson part adds rate * E[J^4] / (sigma^4 * interval): 3 * 0.25 / 0.1 = 7.5.
        final double expected = rate * 3.0 * Math.pow(size, 4) / Math.pow(sigma, 4) / interval;
        assertThat(moves.excessKurtosis()).isCloseTo(expected, within(1.0));
    }

    @Test
    void aJumpShouldFadeWithTheReversion() {
        // No diffusion and a jump rate so low that one is certain only by a long wait: compare with the decay.
        final double k = 0.01;
        final FundamentalProcess process = new FundamentalProcess(
                new FundamentalParameters(MEAN, k, 0.0, MEAN, true), new Random(4L), 0L);
        process.jump(0L, 100.0);
        assertThat(process.advanceTo(100L * NANOS_PER_SECOND) - MEAN)
                .isCloseTo(100.0 * Math.exp(-k * 100.0), within(1e-9));
    }

    @Test
    void jumpsCarryingMoreThanTheVolatilityShouldBeRefused() {
        assertThatThrownBy(() -> new FundamentalParameters(MEAN, 0.0, 1.0, MEAN, true,
                new Jumps(1.0, 2.0, JumpSizes.NORMAL), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("more than the volatility");
        assertThatThrownBy(() -> new Jumps(-1.0, 1.0, JumpSizes.NORMAL)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StochasticVolatility(0.0, 0.5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StochasticVolatility(60.0, -0.1)).isInstanceOf(IllegalArgumentException.class);
    }

    // ---- a varying volatility --------------------------------------------------

    @Test
    void aVaryingVolatilityShouldAverageToTheProcessVolatility() {
        final double sigma = 3.0;
        final StochasticVolatility varying = new StochasticVolatility(50.0, 0.5);
        final FundamentalProcess process = randomWalk(sigma, null, varying, 5L);
        final double step = varying.stepSeconds();
        final Moments moves = Moments.of(increments(process, step, 2_000_000));

        assertThat(moves.variance() / step).as("long-run variance a second").isCloseTo(sigma * sigma, within(0.3));
        // Gaussian at a log-normal volatility of log-spread s: excess kurtosis 3 (e^(4 s^2) - 1).
        assertThat(moves.excessKurtosis()).isCloseTo(3.0 * (Math.exp(1.0) - 1.0), within(1.5));
    }

    @Test
    void theClusteringOfAVaryingVolatilityShouldDecayAtItsSpeed() {
        final double halfLife = 50.0;
        final double s = 0.5;
        final StochasticVolatility varying = new StochasticVolatility(halfLife, s);
        final FundamentalProcess process = randomWalk(3.0, null, varying, 6L);
        final double step = varying.stepSeconds();
        final double[] absolute = increments(process, step, 2_000_000);
        for (int i = 0; i < absolute.length; i++) {
            absolute[i] = Math.abs(absolute[i]);
        }

        // Lags of a tenth, one, and five half lives.
        for (final double lagHalfLives : new double[] {0.1, 1.0, 5.0}) {
            final int lag = (int) Math.round(lagHalfLives * halfLife / step);
            final double rho = Math.pow(0.5, lag * step / halfLife);
            assertThat(autocorrelation(absolute, lag)).as("lag of %s half lives", lagHalfLives)
                    .isCloseTo(expectedAbsoluteAutocorrelation(s, rho), within(0.02));
        }
        assertThat(autocorrelation(absolute, (int) Math.round(20 * halfLife / step)))
                .as("gone after twenty half lives").isCloseTo(0.0, within(0.02));
    }

    @Test
    void withNeitherTheProcessShouldDrawExactlyWhatTheOrnsteinUhlenbeckProcessDrewBefore() {
        for (final double k : new double[] {0.1, 0.0}) {
            final FundamentalProcess process = new FundamentalProcess(
                    new FundamentalParameters(MEAN, k, 2.0, MEAN, true), new Random(7L), 0L);
            // The process as it was before T-0073, from the same seed: the same draws, to the last bit.
            final Random rng = new Random(7L);
            double value = MEAN;
            long now = 0L;
            for (int i = 1; i <= 100; i++) {
                final long gap = 37_000_000L * i;
                final double seconds = gap / (double) NANOS_PER_SECOND;
                if (k == 0.0) {
                    value = value + Math.sqrt(2.0 * 2.0 * seconds) * rng.nextGaussian();
                } else {
                    final double decay = Math.exp(-k * seconds);
                    final double mean = MEAN + (value - MEAN) * decay;
                    value = mean + Math.sqrt(2.0 * 2.0 * (1.0 - decay * decay) / (2.0 * k)) * rng.nextGaussian();
                }
                value = value < 0.0 ? -value : value;
                now += gap;
                assertThat(process.advanceTo(now)).as("k %s, step %s", k, i).isEqualTo(value);
            }
        }
    }

    @Test
    void theValueAfterAFixedTimeShouldNotDependOnHowOftenItWasAskedFor() {
        final FundamentalParameters parameters = new FundamentalParameters(MEAN, 0.002, 2.0, MEAN, true,
                new Jumps(0.02, 8.0, JumpSizes.LAPLACE), new StochasticVolatility(100.0, 0.5));
        final int paths = 10_000;
        final long horizon = 300L * NANOS_PER_SECOND;
        final double[] once = new double[paths];
        final double[] often = new double[paths];
        // One generator seeds the rest, as the engine does: consecutive seeds give correlated first draws.
        final Random seeds = new Random(8L);
        for (int p = 0; p < paths; p++) {
            once[p] = new FundamentalProcess(parameters, new Random(seeds.nextLong()), 0L).advanceTo(horizon);
            final FundamentalProcess asked = new FundamentalProcess(parameters, new Random(seeds.nextLong()), 0L);
            for (long t = 0L; t < horizon; t += 700_000_000L) {
                asked.advanceTo(t);
            }
            often[p] = asked.advanceTo(horizon);
        }
        final Moments a = Moments.of(once);
        final Moments b = Moments.of(often);
        assertThat(b.mean()).isCloseTo(a.mean(), within(2.0));
        assertThat(b.stdDev() / a.stdDev()).isCloseTo(1.0, within(0.05));
    }

    // ---- helpers -----------------------------------------------------------------

    private static FundamentalProcess randomWalk(final double sigma, final @Nullable Jumps jumps,
                                                 final @Nullable StochasticVolatility varying,
                                                 final long seed) {
        return new FundamentalProcess(new FundamentalParameters(MEAN, 0.0, sigma, MEAN, false, jumps, varying),
                new Random(seed), 0L);
    }

    /** The process's moves over {@code count} consecutive intervals. */
    private static double[] increments(final FundamentalProcess process, final double seconds, final int count) {
        final long interval = Math.round(seconds * NANOS_PER_SECOND);
        final double[] moves = new double[count];
        double last = process.advanceTo(0L);
        for (int i = 0; i < count; i++) {
            final double next = process.advanceTo((i + 1L) * interval);
            moves[i] = next - last;
            last = next;
        }
        return moves;
    }

    /**
     * The autocorrelation at a lag of {@code |r|} for Gaussian moves at a
     * volatility {@code c e^x}, {@code x} normal with spread {@code s} and
     * correlation {@code rho} across the lag.
     */
    private static double expectedAbsoluteAutocorrelation(final double s, final double rho) {
        final double m2 = 2.0 / Math.PI;
        final double v = s * s;
        return m2 * (Math.exp(v * (1.0 + rho)) - Math.exp(v)) / (Math.exp(2.0 * v) - m2 * Math.exp(v));
    }

    private static double autocorrelation(final double[] xs, final int lag) {
        final Moments m = Moments.of(xs);
        double sum = 0.0;
        for (int i = 0; i + lag < xs.length; i++) {
            sum += (xs[i] - m.mean()) * (xs[i + lag] - m.mean());
        }
        return sum / (xs.length - lag) / m.variance();
    }

    /** Sample moments. */
    private record Moments(long count, double mean, double variance, double excessKurtosis) {

        static Moments of(final double[] xs) {
            double sum = 0.0;
            for (final double x : xs) {
                sum += x;
            }
            final double mean = sum / xs.length;
            double m2 = 0.0;
            double m4 = 0.0;
            for (final double x : xs) {
                final double d = (x - mean) * (x - mean);
                m2 += d;
                m4 += d * d;
            }
            m2 /= xs.length;
            m4 /= xs.length;
            return new Moments(xs.length, mean, m2, m4 / (m2 * m2) - 3.0);
        }

        static Moments ofNonZero(final double[] xs) {
            int n = 0;
            for (final double x : xs) {
                if (x != 0.0) {
                    n++;
                }
            }
            final double[] nonZero = new double[n];
            int i = 0;
            for (final double x : xs) {
                if (x != 0.0) {
                    nonZero[i++] = x;
                }
            }
            return of(nonZero);
        }

        double stdDev() {
            return Math.sqrt(variance);
        }
    }
}

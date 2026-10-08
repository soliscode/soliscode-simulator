package com.soliscode.simulator.controller;

import java.util.Random;

/**
 * One Ornstein-Uhlenbeck process, advanced lazily and exactly.
 *
 * <p>The process has a closed-form distribution over any gap {@code d}
 * seconds: from a value {@code r}, the value after {@code d} is normal
 * with mean {@code mean + (r - mean) * e^(-k d)} and variance
 * {@code volatility^2 * (1 - e^(-2 k d)) / (2 k)}, where {@code k} is
 * the reversion rate. {@link #advanceTo} draws from that distribution
 * directly, so one step over a long gap and many steps over the same
 * gap are statistically the same, and the cost does not depend on how
 * much simulated time has passed.
 *
 * <p>Not thread-safe; the engine serialises access.
 */
final class OrnsteinUhlenbeckProcess {

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final FundamentalParameters parameters;
    private final Random rng;
    private double value;
    private long asOfNanos;

    OrnsteinUhlenbeckProcess(final FundamentalParameters parametersArg, final Random rngArg, final long nowNanos) {
        this.parameters = parametersArg;
        this.rng = rngArg;
        this.value = parametersArg.initialValue();
        this.asOfNanos = nowNanos;
    }

    /**
     * Bring the process to {@code nowNanos} and return its value there.
     * A time at or before the last one computed returns the value
     * unchanged: the process has a single path and does not run
     * backwards.
     */
    double advanceTo(final long nowNanos) {
        if (nowNanos > asOfNanos) {
            final double seconds = (nowNanos - asOfNanos) / NANOS_PER_SECOND;
            final double k = parameters.reversionPerSecond();
            final double sigma = parameters.volatility();
            final double mean;
            final double variance;
            if (k == 0.0) {
                // No reversion: a random walk.
                mean = value;
                variance = sigma * sigma * seconds;
            } else {
                final double decay = Math.exp(-k * seconds);
                mean = parameters.mean() + (value - parameters.mean()) * decay;
                variance = sigma * sigma * (1.0 - decay * decay) / (2.0 * k);
            }
            value = reflect(mean + Math.sqrt(variance) * rng.nextGaussian());
            asOfNanos = nowNanos;
        }
        return value;
    }

    /** Add {@code amount} to the value as of {@code nowNanos}; the process continues from the result. */
    double jump(final long nowNanos, final double amount) {
        advanceTo(nowNanos);
        value = reflect(value + amount);
        return value;
    }

    private double reflect(final double candidate) {
        return parameters.floorAtZero() && candidate < 0.0 ? -candidate : candidate;
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

/**
 * What an agent knows of an instrument's fundamental value (ADR-006,
 * F-006): the kind of process it follows, and how noisy the agent's own
 * observations of it are, in ticks and seconds of simulated time. An
 * agent that values instruments holds one per instrument, and estimates
 * the value from its observations with a Kalman filter ({@code
 * ValueEstimates}).
 *
 * @param mean               long-term mean of fundamental value
 * @param reversionPerSecond its mean-reversion rate
 * @param volatility         its volatility
 * @param observationNoise   standard deviation of the noise on this
 *                           agent's observations; zero for an agent that
 *                           observes the value itself
 */
public record ValueModel(double mean, double reversionPerSecond, double volatility, double observationNoise) {

    /** Prior variance standing in for "no idea" when the process has no stationary spread. */
    private static final double DIFFUSE_VARIANCE = 1.0e12;

    /**
     * Checks the model's parameters.
     *
     * @param mean               long-term mean of fundamental value, finite
     * @param reversionPerSecond its mean-reversion rate, zero or positive
     * @param volatility         its volatility, zero or positive
     * @param observationNoise   standard deviation of the noise on the agent's observations, zero or positive
     * @throws IllegalArgumentException if a parameter is out of range
     */
    public ValueModel {
        if (!(reversionPerSecond >= 0.0) || !(volatility >= 0.0) || !(observationNoise >= 0.0)) {
            throw new IllegalArgumentException("reversion, volatility and observation noise must be zero or positive");
        }
        if (Double.isNaN(mean) || Double.isInfinite(mean)) {
            throw new IllegalArgumentException("mean must be finite, was: " + mean);
        }
    }

    /** Long-run variance of the process: what the agent assumes before it has observed anything. */
    double stationaryVariance() {
        return reversionPerSecond == 0.0
                ? DIFFUSE_VARIANCE
                : volatility * volatility / (2.0 * reversionPerSecond);
    }
}

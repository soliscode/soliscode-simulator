/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

/**
 * Unicast controller-generated private signal to a single agent. Must-
 * deliver — losing a fundamental observation silently desyncs a
 * {@code ValueAgent}'s belief state.
 *
 * <p>Carries a category and a scalar value for one instrument. The one
 * category in use is {@link #FUNDAMENTAL_OBSERVATION} (ADR-006, F-006).
 *
 * @param deliveredAt simulated time the signal was produced
 * @param category    what the value is
 * @param instrument  the instrument it concerns
 * @param value       the signal's value; for a fundamental observation,
 *                    a price in ticks
 */
public record PrivateSignal(long deliveredAt, String category, String instrument, double value)
        implements Event {

    /**
     * A private observation of an instrument's fundamental value: the
     * value itself plus the recipient's own observation noise.
     */
    public static final String FUNDAMENTAL_OBSERVATION = "FUNDAMENTAL_OBSERVATION";

    @Override
    public boolean isMustDeliver() {
        return true;
    }
}

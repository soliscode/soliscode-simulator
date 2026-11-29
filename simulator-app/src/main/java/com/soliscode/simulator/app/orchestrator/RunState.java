/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.orchestrator;

/**
 * Where a run of a bundle is (F-010 R-07). A run goes forward through
 * these in order, skipping {@link #STARTING_MARKET} when the deployment
 * connects to a market already running, and ends in {@link #FINISHED} or
 * {@link #FAILED}.
 */
public enum RunState {
    /** Created; nothing started yet. */
    CREATED,
    /** Starting the market and waiting for it to be ready. */
    STARTING_MARKET,
    /** Logging every agent's sessions on. */
    CONNECTING,
    /** The agents are trading. */
    RUNNING,
    /** Stopping the agents, logging their sessions out, and stopping the market. */
    STOPPING,
    /** Ended as asked: the scenario's duration was reached, or the run was stopped. */
    FINISHED,
    /** Ended by a failure, which the run's status names. */
    FAILED;

    /**
     * Whether the run has ended.
     *
     * @return true for {@link #FINISHED} and {@link #FAILED}
     */
    public boolean isFinal() {
        return this == FINISHED || this == FAILED;
    }
}

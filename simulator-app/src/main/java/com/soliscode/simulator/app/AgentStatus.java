/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.util.Objects;

/**
 * One agent of a run as it is now: a flat record of plain values, keyed
 * by the agent's id, read while the run goes on ({@link
 * ScenarioRunner.Observer#started}).
 *
 * @param agentId    the agent's id, which is its session name
 * @param population its population
 * @param index      its index in the population
 * @param kind       its kind, as the scenario names it
 * @param state      its lifecycle state, such as {@code RUNNING}
 * @param fills      fill reports the market has delivered to it
 * @param traded     the total quantity of those fills
 * @param failed     whether the kernel took it out of service
 */
public record AgentStatus(String agentId, String population, int index, String kind, String state, long fills,
                          long traded, boolean failed) {

    /**
     * Checks that none of the names is missing.
     *
     * @param agentId    the agent's id, which is its session name
     * @param population its population
     * @param index      its index in the population
     * @param kind       its kind, as the scenario names it
     * @param state      its lifecycle state, such as {@code RUNNING}
     * @param fills      fill reports the market has delivered to it
     * @param traded     the total quantity of those fills
     * @param failed     whether the kernel took it out of service
     */
    public AgentStatus {
        Objects.requireNonNull(agentId, "agentId");
        Objects.requireNonNull(population, "population");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(state, "state");
    }
}

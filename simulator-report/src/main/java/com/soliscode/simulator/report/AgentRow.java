/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.report;

import java.util.Objects;

/**
 * One agent in the report (T-0136, F-009 R-11): who it is, the protocols
 * its sessions spoke, and the market-data events given to its mailbox
 * over the run, as the tape in front of the mailbox counts them.
 *
 * @param agent       the agent's id, its session name
 * @param population  its population
 * @param index       its index in the population
 * @param kind        its kind, as the scenario names it
 * @param orderEntry  its order-entry session's protocol, such as {@code fix-4.4}
 * @param marketData  its market-data session's protocol
 * @param bookUpdates market-data events given to its mailbox
 */
public record AgentRow(String agent, String population, int index, String kind, String orderEntry,
                       String marketData, long bookUpdates) {

    /** Checks that every text field is given. */
    public AgentRow {
        Objects.requireNonNull(agent, "agent");
        Objects.requireNonNull(population, "population");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(orderEntry, "orderEntry");
        Objects.requireNonNull(marketData, "marketData");
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.orchestrator;

import java.time.Instant;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * What a run of a bundle is doing now: one flat record of plain values,
 * keyed by {@code runId}, so that it can be shown as a row as it is
 * (F-010; the admin interface reads runs this way).
 *
 * @param runId          the run's id: the scenario's id and the time the
 *                       run was created, as its directory is named
 * @param bundle         the bundle's directory
 * @param scenarioId     the scenario's id
 * @param state          where the run is
 * @param since          when it got there
 * @param runDirectory   the run's directory
 * @param marketLaunched whether the run starts the market
 * @param marketPid      the market's process id, or 0 if the run has not
 *                       started one
 * @param orderEntryPort the market's order-entry port, or 0 before it is known
 * @param marketDataPort the market's market-data port, or 0 before it is known
 * @param fixpPort       the market's binary order-entry port (T-0138), or 0
 *                       for none or before it is known
 * @param agents         how many agents are trading, or 0 before they are
 * @param failure        why the run failed, or {@code null}
 */
public record RunStatus(String runId, String bundle, String scenarioId, RunState state, Instant since,
                        String runDirectory, boolean marketLaunched, long marketPid, int orderEntryPort,
                        int marketDataPort, int fixpPort, int agents, @Nullable String failure) {

    /**
     * Checks that none of the names, the state or the time is missing.
     *
     * @param runId          the run's id
     * @param bundle         the bundle's directory
     * @param scenarioId     the scenario's id
     * @param state          where the run is
     * @param since          when it got there
     * @param runDirectory   the run's directory
     * @param marketLaunched whether the run starts the market
     * @param marketPid      the market's process id, or 0 if the run has not started one
     * @param orderEntryPort the market's order-entry port, or 0 before it is known
     * @param marketDataPort the market's market-data port, or 0 before it is known
     * @param fixpPort       the market's binary order-entry port, or 0 for none or before it is known
     * @param agents         how many agents are trading, or 0 before they are
     * @param failure        why the run failed, or {@code null}
     */
    public RunStatus {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(bundle, "bundle");
        Objects.requireNonNull(scenarioId, "scenarioId");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(since, "since");
        Objects.requireNonNull(runDirectory, "runDirectory");
    }

    RunStatus moved(final RunState to, final Instant at) {
        return new RunStatus(runId, bundle, scenarioId, to, at, runDirectory, marketLaunched, marketPid,
                orderEntryPort, marketDataPort, fixpPort, agents, failure);
    }

    RunStatus withMarket(final long pid, final int orderEntry, final int marketData, final int fixp) {
        return new RunStatus(runId, bundle, scenarioId, state, since, runDirectory, marketLaunched, pid, orderEntry,
                marketData, fixp, agents, failure);
    }

    RunStatus withAgents(final int count) {
        return new RunStatus(runId, bundle, scenarioId, state, since, runDirectory, marketLaunched, marketPid,
                orderEntryPort, marketDataPort, fixpPort, count, failure);
    }

    RunStatus failed(final String why, final Instant at) {
        return new RunStatus(runId, bundle, scenarioId, RunState.FAILED, at, runDirectory, marketLaunched, marketPid,
                orderEntryPort, marketDataPort, fixpPort, agents, why);
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * A scenario bundle (F-010 R-02), loaded and checked as a whole: a
 * directory holding a {@code scenario.yaml}, a {@code deployment.yaml},
 * and, when used, the instrument table the scenario names and a {@code
 * market.yaml}. Built only by {@link BundleLoader}, so the files are
 * each valid and fit each other.
 *
 * @param directory      the bundle's directory
 * @param scenario       the scenario, expanded
 * @param deployment     the deployment
 * @param sessionNames   each agent's session name, in agent order, as
 *                       the deployment names them for the scenario
 * @param table          the instrument table the scenario reads, or
 *                       {@code null} if it lists its instruments
 * @param marketSettings the bundle's {@code market.yaml}, or {@code null}
 *                       if it has none. Checked to be a YAML mapping and
 *                       otherwise not read: it is for the market, when
 *                       the simulator starts one (F-010 R-05, not built)
 */
public record Bundle(
        Path directory,
        Scenario scenario,
        Deployment deployment,
        List<String> sessionNames,
        @Nullable Path table,
        @Nullable Path marketSettings) {

    /** The scenario file's name in a bundle. */
    public static final String SCENARIO = "scenario.yaml";
    /** The deployment file's name in a bundle. */
    public static final String DEPLOYMENT = "deployment.yaml";
    /** The market settings file's name in a bundle. */
    public static final String MARKET = "market.yaml";
    /** The instrument table's usual name in a bundle. */
    public static final String INSTRUMENTS = "instruments.csv";

    /**
     * Checks the bundle is complete, and copies its session names.
     *
     * @param directory      the bundle's directory
     * @param scenario       the scenario, expanded
     * @param deployment     the deployment
     * @param sessionNames   each agent's session name, in agent order
     * @param table          the instrument table the scenario reads, or {@code null}
     * @param marketSettings the bundle's {@code market.yaml}, or {@code null}
     */
    public Bundle {
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(scenario, "scenario");
        Objects.requireNonNull(deployment, "deployment");
        sessionNames = List.copyOf(sessionNames);
    }

    /**
     * Each agent's protocols, in agent order, as the deployment gives them for the scenario (F-009 R-11).
     *
     * @return one entry for each agent
     */
    public List<Deployment.AgentProtocols> agentProtocols() {
        return deployment.protocols(scenario);
    }
}

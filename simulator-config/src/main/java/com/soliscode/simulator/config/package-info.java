/**
 * Scenario configuration (ADR-009, F-007): the {@code scenario.yaml}
 * model, its JSON Schemas under {@code src/main/resources/schemas/},
 * and {@link com.soliscode.simulator.config.ScenarioLoader}, which
 * parses a file with Jackson's YAML support, validates it, and returns
 * a {@link com.soliscode.simulator.config.Scenario} with every default
 * applied.
 *
 * <p>This module only describes a run. Building agents from a scenario
 * is in {@code simulator-agents-core}, and building the fundamental
 * engine in {@code simulator-controller}. {@code deployment.yaml} is not
 * implemented yet.
 */
@NullMarked
package com.soliscode.simulator.config;

import org.jspecify.annotations.NullMarked;

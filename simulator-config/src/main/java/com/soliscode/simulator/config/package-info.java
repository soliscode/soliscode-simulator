/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * Scenario and deployment configuration (ADR-009): the {@code
 * scenario.yaml} model (F-007) and the {@code deployment.yaml} model
 * (F-009), their JSON Schemas under {@code src/main/resources/schemas/},
 * and the loaders — {@link com.soliscode.simulator.config.ScenarioLoader}
 * and {@link com.soliscode.simulator.config.DeploymentLoader} — which
 * parse a file with Jackson's YAML support, validate it, and return a
 * {@link com.soliscode.simulator.config.Scenario} or a {@link
 * com.soliscode.simulator.config.Deployment} with every default applied.
 *
 * <p>This module only describes a run. Building agents from a scenario
 * is in {@code simulator-agents-core}, building the fundamental engine
 * in {@code simulator-controller}, and running under a deployment in
 * {@code simulator-app}.
 */
@NullMarked
package com.soliscode.simulator.config;

import org.jspecify.annotations.NullMarked;

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * The admin interface's webui plugins (F-010, T-0065): {@link
 * com.soliscode.simulator.adminui.SimulatorDataSourcePlugin} serves the
 * bundles, runs, agents, and market log as tables, and {@link
 * com.soliscode.simulator.adminui.SimulatorCommandPlugin} carries out
 * validate, start, and stop. Both reach the simulator's orchestrator
 * service over HTTP only, and use no simulator class.
 */
@NullMarked
package com.soliscode.simulator.adminui;

import org.jspecify.annotations.NullMarked;

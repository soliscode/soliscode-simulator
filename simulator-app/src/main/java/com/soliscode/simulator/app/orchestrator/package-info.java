/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * Running a scenario bundle from nothing to nothing (F-010 R-07): {@link
 * com.soliscode.simulator.app.orchestrator.BundleRun} starts the market
 * when the deployment says so, runs the scenario, and stops everything
 * it started, however the run ends.
 *
 * <p>A run is observed through {@link
 * com.soliscode.simulator.app.orchestrator.RunStatus}, a flat record keyed
 * by the run's id, which a run hands to its listeners at each change and
 * to anyone who asks; and it is stopped by asking it to stop, from any
 * thread. The {@code up} command is one client of this; the admin
 * interface designed in F-010 is to be another.
 */
@NullMarked
package com.soliscode.simulator.app.orchestrator;

import org.jspecify.annotations.NullMarked;

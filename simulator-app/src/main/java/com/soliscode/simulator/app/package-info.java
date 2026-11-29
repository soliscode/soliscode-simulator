/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * Running a scenario in one process (F-008).
 *
 * <p>{@link com.soliscode.simulator.app.LocalScenario} assembles a
 * loaded scenario's fundamental engine and agents. {@link
 * com.soliscode.simulator.app.ScenarioRunner} connects them to a market
 * through a {@link com.soliscode.simulator.app.MarketLink}, runs them
 * paced to the wall clock, stops them, and returns a {@link
 * com.soliscode.simulator.app.RunSummary}. {@link
 * com.soliscode.simulator.app.ArtioMarketLink} is the link over FIX.
 *
 * <p>Plain Java. The Spring Boot application of ADR-003 is not built,
 * and the market is not embedded here: only the integration tests start
 * one in their own JVM.
 */
package com.soliscode.simulator.app;

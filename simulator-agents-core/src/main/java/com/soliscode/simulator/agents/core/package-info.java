/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * The agent kinds.
 *
 * <p>Holds the {@code TradingAgent} base, which tracks orders and
 * positions, the two behavioural bases {@code LiquidityProviderAgent}
 * and {@code LiquidityTakerAgent}, and the four kinds built so far:
 * {@code MarketMakerAgent}, {@code MomentumAgent}, {@code NoiseAgent},
 * and {@code ValueAgent} (F-005, F-006). {@code ScenarioAgents} builds
 * them from a loaded scenario (F-007).
 *
 * <p>ADR-005 describes more kinds, and an execution-algorithm base,
 * than exist. This module must not depend on {@code
 * simulator-controller}: an agent has no route to the fundamental
 * value but the private signals it is sent.
 */
package com.soliscode.simulator.agents.core;

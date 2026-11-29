/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * The simulation controller, of which the fundamental value is built.
 *
 * <p>{@link com.soliscode.simulator.controller.FundamentalEngine} runs
 * the fundamental value process of each instrument and sends agents
 * their private observations of it, and {@code ScenarioFundamentals}
 * builds one from a loaded scenario (ADR-006, F-006, F-007).
 *
 * <p>Not built: the event timeline (ADR-007), the agent registry, the
 * market launcher (ADR-003), and report aggregation (ADR-010).
 */
package com.soliscode.simulator.controller;

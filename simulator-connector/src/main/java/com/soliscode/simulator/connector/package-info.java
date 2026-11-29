/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * Artio-backed market connector. Per ADR-003.
 *
 * <p>One {@code FixLibrary} instance per agent process hosting all
 * sessions; per-agent OE+MD session pairs in {@code split} mode or a
 * single session in {@code shared} mode. The {@link
 * com.soliscode.simulator.connector.ArtioMarketConnector} implements
 * the {@link com.soliscode.simulator.agent.api.MarketConnector}
 * interface and adapts agent-facing types to FIX 4.4 wire messages via
 * the {@link com.soliscode.simulator.connector.SessionSender}
 * abstraction. F-003.
 */
@NullMarked
package com.soliscode.simulator.connector;

import org.jspecify.annotations.NullMarked;

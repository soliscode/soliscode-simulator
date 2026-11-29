/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * The agent programming interface.
 *
 * <p>Holds the {@link com.soliscode.simulator.agent.api.Agent} base
 * class with its thirteen handlers, the lifecycle states, the events
 * delivered to the handlers, the contexts passed with them, and the
 * interfaces an agent acts through: {@link
 * com.soliscode.simulator.agent.api.MarketConnector} and {@link
 * com.soliscode.simulator.agent.api.KernelHandle}. Producers of events
 * deliver through {@link com.soliscode.simulator.agent.api.MailboxSink}.
 *
 * <p>Per ADR-004 and ADR-006. Plain Java with no Spring dependency. The
 * {@code AgentFactory} {@link java.util.ServiceLoader} interface that
 * ADR-004 describes is not built: the kinds are an enum in {@code
 * simulator-config}.
 */
@NullMarked
package com.soliscode.simulator.agent.api;

import org.jspecify.annotations.NullMarked;

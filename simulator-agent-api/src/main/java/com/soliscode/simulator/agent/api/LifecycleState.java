/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

/**
 * Kernel-owned lifecycle state of an agent. Per ADR-004.
 *
 * <p>Transitions are driven by the kernel in response to connector state,
 * scenario lifecycle, and error policy. Agent code never transitions
 * this state machine; it observes the current state via {@link
 * Agent#state()} and reacts via the handler set.
 */
public enum LifecycleState {
    /** Constructor returned; no kernel work yet. */
    NEW,
    /** {@code onInit} called or in progress. */
    INITIALIZING,
    /** Connector logon in flight. */
    CONNECTING,
    /** Initial market-data / market-event subscriptions in flight. */
    SUBSCRIBING,
    /** Steady state — full event delivery. */
    READY,
    /** A session degraded; event delivery paused except {@code onSessionState}. */
    DEGRADED,
    /** Scenario stop or controller halt in progress. */
    STOPPING,
    /** Terminal: clean shutdown completed. */
    STOPPED,
    /** Terminal: unrecoverable error. */
    FAILED
}

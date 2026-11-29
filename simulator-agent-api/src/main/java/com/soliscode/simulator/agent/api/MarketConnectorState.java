/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

/**
 * Aggregate state of a {@link MarketConnector}. See F-003 R-04.
 *
 * <p>{@link #NEW} — instance created; no logon attempted.<br>
 * {@link #CONNECTING} — at least one constituent FIX session is in logon.<br>
 * {@link #READY} — all constituent sessions logged on; submit/cancel/subscribe accepted.<br>
 * {@link #DEGRADED} — at least one session dropped; submit/cancel/subscribe refused.<br>
 * {@link #STOPPING} — graceful logout in progress.<br>
 * {@link #STOPPED} — terminal: clean shutdown.<br>
 * {@link #FAILED} — terminal: unrecoverable error.
 */
public enum MarketConnectorState {
    /** Instance created; no logon attempted. */
    NEW,
    /** At least one constituent FIX session is in logon. */
    CONNECTING,
    /** All constituent sessions logged on; submit, cancel and subscribe accepted. */
    READY,
    /** At least one session dropped; submit, cancel and subscribe refused. */
    DEGRADED,
    /** Graceful logout in progress. */
    STOPPING,
    /** Terminal: clean shutdown. */
    STOPPED,
    /** Terminal: unrecoverable error. */
    FAILED
}

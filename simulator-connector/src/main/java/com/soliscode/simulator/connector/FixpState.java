/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

/** Where one FIXP connection stands (F-003 design, "FIXP 1.1 order entry", "State"). */
enum FixpState {
    /** The TCP connection is being made. */
    CONNECTING,
    /** {@code Negotiate} sent; waiting for the market's answer. */
    NEGOTIATING,
    /** {@code Establish} sent; waiting for the market's answer. */
    ESTABLISHING,
    /** Established at the market, with gaps in its numbers still being asked for. */
    RECOVERING,
    /** Established, nothing missing that is still asked for. */
    ESTABLISHED,
    /** The market has begun its finish ({@code FinishedSending}). */
    FINISHING,
    /** The simulator sent {@code Terminate} and waits for the market's. */
    TERMINATING,
    /** Being closed: what is queued, a {@code Terminate} above all, is flushed for a moment first. */
    CLOSING,
    /** Closed. */
    CLOSED;

    /** Whether the session is up at the market: it carries orders. */
    boolean isLoggedOn() {
        return this == RECOVERING || this == ESTABLISHED;
    }

    /** Whether the market has acknowledged the establishment and the connection is not yet ending. */
    boolean isEstablished() {
        return this == RECOVERING || this == ESTABLISHED || this == FINISHING;
    }

    /**
     * Whether the market's numbered messages and sequence-forming messages are read: once the
     * establishment is acknowledged and until the close starts, a {@code Terminate} of the simulator's
     * awaiting its answer included, as Artio delivers reports after a {@code Logout} on FIX.
     */
    boolean isReceiving() {
        return isEstablished() || this == TERMINATING;
    }

    /** Whether the channel is still open. */
    boolean isOpen() {
        return this != CLOSED;
    }
}

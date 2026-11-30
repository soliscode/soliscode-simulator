/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

/**
 * Narrow interface between the {@link ArtioMarketConnector}'s logic and
 * an underlying FIX session. The connector emits {@link
 * FixOutboundMessage} values; implementations adapt those to the
 * specific session technology (real Artio {@code Session} in
 * production, capture-only stubs in tests).
 *
 * <p>Implementations must be safe to call from the agent's drain
 * thread while the underlying transport's I/O thread is running. The
 * transport itself need not be thread-safe — an Artio {@code Session}
 * is not — so an implementation over such a transport serialises its
 * calls against the I/O thread.
 */
public interface SessionSender {

    /**
     * Attempt to send the message on this session. Returns {@code true}
     * if accepted; {@code false} if the outbound buffer cannot accept
     * the message (back-pressure). Throws if the transport fails; the
     * message was not sent.
     *
     * @param message the message to send
     * @return true if the session took the message, false under back-pressure
     */
    boolean send(FixOutboundMessage message);

    /**
     * Whether the session is currently in the FIX {@code LoggedOn} state.
     *
     * @return true while logged on
     */
    boolean isLoggedOn();

    /**
     * Whether the session's connection is open. A session that has sent
     * a {@code Logout} and is waiting for the reply is connected and not
     * logged on.
     *
     * @return true while the connection is open
     */
    boolean isConnected();

    /**
     * Send a FIX {@code Logout} (35=5) and leave the session waiting for
     * the counterparty's. The connection closes when that arrives. If
     * the {@code Logout} cannot be sent the connection is dropped at
     * once. Does nothing on a session that is not logged on.
     */
    void logout();

    /** Drop the session's connection at once, without a {@code Logout}. Does nothing if it is not connected. */
    void requestDisconnect();

    /**
     * Session identity (typically the {@code SenderCompID}).
     *
     * @return the session's {@code SenderCompID}
     */
    String compId();

    /**
     * The symbol of the check of order entry on this session (F-003 R-18): its protocol's, one no market
     * lists. FIX's unless the session says otherwise.
     *
     * @return the symbol
     */
    default String checkSymbol() {
        return ArtioMarketConnector.CHECK_SYMBOL;
    }
}

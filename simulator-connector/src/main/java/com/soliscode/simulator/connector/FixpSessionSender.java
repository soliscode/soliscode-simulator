/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

/**
 * A connector's order-entry {@link SessionSender} over a FIXP session
 * (F-003 R-33): {@link #send} encodes and writes on the calling thread,
 * under the present connection's write lock, and returns false under
 * back-pressure or when the session does not carry orders; the rest hand
 * their work to the session's I/O thread. Whether the session is up is a
 * read of a volatile field, with no lock.
 */
final class FixpSessionSender implements SessionSender {

    private final FixpSession session;

    FixpSessionSender(final FixpSession sessionArg) {
        this.session = sessionArg;
    }

    FixpSession session() {
        return session;
    }

    @Override
    public boolean send(final FixOutboundMessage message) {
        final FixpConnection connection = session.connection();
        return connection != null && connection.sendApplication(message);
    }

    @Override
    public boolean isLoggedOn() {
        return session.isLoggedOn();
    }

    @Override
    public boolean isConnected() {
        return session.isConnected();
    }

    @Override
    public void logout() {
        session.logout();
    }

    @Override
    public void requestDisconnect() {
        session.requestDisconnect();
    }

    @Override
    public String compId() {
        return session.name();
    }

    @Override
    public String checkSymbol() {
        return WireProtocol.FIXP_1_1.checkSymbol();
    }
}

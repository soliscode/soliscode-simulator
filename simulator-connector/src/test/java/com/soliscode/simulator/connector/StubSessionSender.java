/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

/**
 * Capture-only {@link SessionSender} used by connector unit tests.
 * Records every {@link FixOutboundMessage} sent; toggleable
 * logged-on / accepts state.
 */
final class StubSessionSender implements SessionSender {

    private final String compId;
    private final List<FixOutboundMessage> sent = new ArrayList<>();
    private boolean loggedOn;
    private boolean accepts = true;
    @Nullable private RuntimeException sendFailure;
    private int disconnectRequests;
    private int logoutRequests;
    private boolean connected;
    private boolean ignoresDisconnect;

    StubSessionSender(final String compIdArg) {
        this.compId = compIdArg;
    }

    @Override
    public boolean send(final FixOutboundMessage message) {
        final RuntimeException failure = sendFailure;
        if (failure != null) {
            throw failure;
        }
        if (!accepts) {
            return false;
        }
        sent.add(message);
        return true;
    }

    @Override
    public boolean isLoggedOn() {
        return loggedOn;
    }

    @Override
    public boolean isConnected() {
        return connected;
    }

    /** As a session that has sent its Logout: no longer logged on, still connected until told otherwise. */
    @Override
    public void logout() {
        logoutRequests++;
        loggedOn = false;
    }

    @Override
    public void requestDisconnect() {
        disconnectRequests++;
        if (ignoresDisconnect) {
            return;
        }
        loggedOn = false;
        connected = false;
    }

    @Override
    public String compId() {
        return compId;
    }

    /** Logged on implies connected; logging off here is the market closing the session, so not connected. */
    void setLoggedOn(final boolean loggedOnArg) {
        this.loggedOn = loggedOnArg;
        this.connected = loggedOnArg;
    }

    /** Make every subsequent {@link #send} throw, as a failing transport would. */
    void setSendFailure(final RuntimeException failure) {
        this.sendFailure = failure;
    }

    /**
     * Make {@link #requestDisconnect} count the request and leave the session logged on, as a transport that drops
     * a refused disconnect would. Not Artio, whose refused disconnect leaves the session not logged on and is
     * written again on each poll (F-003 design, "Restoring subscriptions").
     */
    void setIgnoresDisconnect(final boolean ignoresDisconnectArg) {
        this.ignoresDisconnect = ignoresDisconnectArg;
    }

    void setAccepts(final boolean acceptsArg) {
        this.accepts = acceptsArg;
    }

    List<FixOutboundMessage> sent() {
        return List.copyOf(sent);
    }

    int disconnectRequests() {
        return disconnectRequests;
    }

    int logoutRequests() {
        return logoutRequests;
    }
}

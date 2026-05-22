package com.soliscode.simulator.connector;

import java.util.ArrayList;
import java.util.List;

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
    private int disconnectRequests;

    StubSessionSender(final String compIdArg) {
        this.compId = compIdArg;
    }

    @Override
    public boolean send(final FixOutboundMessage message) {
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
    public void requestDisconnect() {
        disconnectRequests++;
        loggedOn = false;
    }

    @Override
    public String compId() {
        return compId;
    }

    void setLoggedOn(final boolean loggedOnArg) {
        this.loggedOn = loggedOnArg;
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
}

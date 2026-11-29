/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.SessionStateEvent;

/**
 * An agent that records the RFQ events, business rejects and execution
 * reports the market sends it, and its connector's state changes, for
 * tests that drive a connector's RFQ methods themselves (T-0087, T-0131).
 * It sends nothing.
 */
final class RfqProbeAgent extends Agent {

    private final List<Event> events = new CopyOnWriteArrayList<>();

    RfqProbeAgent(final AgentId idArg) {
        super(idArg);
    }

    @Override
    public void onRfq(final RfqEvent e) {
        events.add(e);
    }

    @Override
    public void onBusinessReject(final BusinessRejectEvent e) {
        events.add(e);
    }

    @Override
    public void onSessionState(final SessionStateEvent e) {
        events.add(e);
    }

    @Override
    public void onExecutionReport(final ExecutionReportEvent e) {
        events.add(e);
    }

    /** Every event of the type recorded, in arrival order. */
    <T extends Event> List<T> all(final Class<T> type) {
        return events.stream().filter(type::isInstance).map(type::cast).toList();
    }

    /** The first event of the type that matches, if one has arrived. */
    <T extends Event> Optional<T> first(final Class<T> type, final Predicate<T> matching) {
        return all(type).stream().filter(matching).findFirst();
    }

    /** Everything recorded, in arrival order, for a failure's message. */
    List<Event> events() {
        return List.copyOf(events);
    }
}

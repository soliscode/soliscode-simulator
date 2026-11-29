/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.ArrayList;
import java.util.List;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.MailboxSink;

/**
 * Capture-only {@link MailboxSink} used by connector unit tests.
 * Records every event enqueued, in arrival order.
 */
final class CapturingMailboxSink implements MailboxSink {

    private final List<Enqueued> entries = new ArrayList<>();

    @Override
    public void enqueue(final AgentId target, final Event event) {
        entries.add(new Enqueued(target, event));
    }

    List<Enqueued> entries() {
        return List.copyOf(entries);
    }

    int countOf(final Class<? extends Event> type) {
        return (int) entries.stream().filter(e -> type.isInstance(e.event())).count();
    }

    record Enqueued(AgentId target, Event event) { }
}

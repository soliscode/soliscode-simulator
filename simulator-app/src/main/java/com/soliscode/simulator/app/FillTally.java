/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MailboxSink;

/**
 * Counts the fill reports delivered to each agent, and totals their
 * quantity, on their way to the agents' mailboxes. The count is of reports, taken before any agent
 * sees them, so it does not depend on an agent's own bookkeeping.
 */
final class FillTally implements MailboxSink {

    private final MailboxSink delegate;
    private final Map<AgentId, AtomicLong> fills = new ConcurrentHashMap<>();
    private final Map<AgentId, AtomicLong> quantity = new ConcurrentHashMap<>();

    FillTally(final MailboxSink delegateArg) {
        this.delegate = Objects.requireNonNull(delegateArg, "delegate");
    }

    @Override
    public void enqueue(final AgentId target, final Event event) {
        if (event instanceof ExecutionReportEvent report && isFill(report.execType()) && report.lastQty() > 0L) {
            fills.computeIfAbsent(target, id -> new AtomicLong()).incrementAndGet();
            quantity.computeIfAbsent(target, id -> new AtomicLong()).addAndGet(report.lastQty());
        }
        delegate.enqueue(target, event);
    }

    /** Fill reports delivered to the agent so far. */
    long fills(final AgentId agent) {
        final AtomicLong count = fills.get(agent);
        return count == null ? 0L : count.get();
    }

    /** Total quantity of the fills reported to the agent so far, bought and sold alike. */
    long tradedQuantity(final AgentId agent) {
        final AtomicLong total = quantity.get(agent);
        return total == null ? 0L : total.get();
    }

    private static boolean isFill(final ExecType type) {
        return type == ExecType.TRADE || type == ExecType.FILL || type == ExecType.PARTIAL_FILL;
    }
}

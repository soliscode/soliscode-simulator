/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.Side;

/**
 * An independent record of what each agent has traded. It sits between
 * the connectors and the agents' mailboxes and totals the {@code
 * LastQty} of every fill report as the connector delivers it, before
 * any agent sees it. A test compares an agent's own tracked position
 * against this, so the comparison does not rest on the agent's
 * arithmetic. It also keeps each order the market has said is working,
 * so that a test can see what an agent has resting without reading the
 * agent's own record of its orders, which is its handlers' alone
 * (T-0155).
 */
final class FillLedger implements MailboxSink {

    private final MailboxSink delegate;
    private final Map<AgentId, AtomicLong> netByAgent = new ConcurrentHashMap<>();
    private final Map<AgentInstrument, AtomicLong> netByAgentAndInstrument = new ConcurrentHashMap<>();
    private final Map<ClOrdId, AtomicLong> filledByOrder = new ConcurrentHashMap<>();
    private final AtomicLong fills = new AtomicLong();
    private final AtomicLong tradedQuantity = new AtomicLong();
    /** Each order the market last said was working, by its ClOrdID; a replaced one goes by its new id. */
    private final Map<ClOrdId, Working> working = new ConcurrentHashMap<>();

    FillLedger(final MailboxSink delegateArg) {
        this.delegate = Objects.requireNonNull(delegateArg, "delegate");
    }

    @Override
    public void enqueue(final AgentId target, final Event event) {
        if (event instanceof ExecutionReportEvent report && isFill(report.execType()) && report.lastQty() > 0L) {
            final long signed = report.side() == Side.BUY ? report.lastQty() : -report.lastQty();
            netByAgent.computeIfAbsent(target, _ -> new AtomicLong()).addAndGet(signed);
            netByAgentAndInstrument.computeIfAbsent(new AgentInstrument(target, report.instrument()),
                    _ -> new AtomicLong()).addAndGet(signed);
            filledByOrder.computeIfAbsent(report.clOrdId(), _ -> new AtomicLong()).addAndGet(report.lastQty());
            fills.incrementAndGet();
            tradedQuantity.addAndGet(report.lastQty());
        }
        if (event instanceof ExecutionReportEvent report) {
            track(target, report);
        }
        delegate.enqueue(target, event);
    }

    /** The quantity the market has reported filled under the order's ClOrdID. */
    long filled(final ClOrdId order) {
        final AtomicLong filled = filledByOrder.get(order);
        return filled == null ? 0L : filled.get();
    }

    /** Net quantity bought less sold that the market has reported to the agent, across all instruments. */
    long netPosition(final AgentId agent) {
        final AtomicLong net = netByAgent.get(agent);
        return net == null ? 0L : net.get();
    }

    /** Net quantity of one instrument bought less sold that the market has reported to the agent. */
    long netPosition(final AgentId agent, final String instrument) {
        final AtomicLong net = netByAgentAndInstrument.get(new AgentInstrument(agent, instrument));
        return net == null ? 0L : net.get();
    }

    /** Number of fill reports delivered, across all agents; each trade produces two. */
    long fills() {
        return fills.get();
    }

    /** Sum of the fill quantities reported, across all agents; each trade is counted on both sides. */
    long tradedQuantity() {
        return tradedQuantity.get();
    }

    /**
     * The orders of the agent's on one side that the market last said
     * were working, with quantity left, in no particular order.
     */
    List<ClOrdId> working(final AgentId agent, final Side side) {
        return working.entrySet().stream()
                .filter(e -> e.getValue().agent().equals(agent) && e.getValue().side() == side)
                .map(Map.Entry::getKey)
                .toList();
    }

    /**
     * What the market said last of the report's order: working with
     * quantity left, or not. A report that answers a cancel or replace
     * request carries the request's ClOrdID and the order's in
     * OrigClOrdID: until the replace is done the order goes by its own,
     * and once it is done, by the request's. A pending report changes
     * nothing: a pending-new order is not working until the market has
     * accepted it.
     */
    private void track(final AgentId target, final ExecutionReportEvent report) {
        final ExecType type = report.execType();
        if (type == ExecType.PENDING_NEW || type == ExecType.PENDING_CANCEL || type == ExecType.PENDING_REPLACE) {
            return;
        }
        final ClOrdId original = report.origClOrdId();
        ClOrdId order = report.clOrdId();
        if (original != null) {
            if (type == ExecType.REPLACED) {
                working.remove(original);
            } else if (!working.containsKey(report.clOrdId())) {
                // Not an order that already goes by the report's id, as one replaced does on a market that
                // goes on giving the old id with it.
                order = original;
            }
        }
        if (report.leavesQty() > 0L && !isFinal(type)) {
            working.put(order, new Working(target, report.side()));
        } else {
            working.remove(order);
        }
    }

    /** Execution types that end an order, whatever quantity a report gives as left. */
    private static boolean isFinal(final ExecType type) {
        return type == ExecType.CANCELED || type == ExecType.REJECTED || type == ExecType.EXPIRED
                || type == ExecType.DONE_FOR_DAY;
    }

    private static boolean isFill(final ExecType type) {
        return type == ExecType.TRADE || type == ExecType.FILL || type == ExecType.PARTIAL_FILL;
    }

    private record AgentInstrument(AgentId agent, String instrument) { }

    private record Working(AgentId agent, Side side) { }
}

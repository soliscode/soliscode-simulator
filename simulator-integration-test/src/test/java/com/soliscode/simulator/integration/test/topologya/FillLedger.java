package com.soliscode.simulator.integration.test.topologya;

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
 * arithmetic.
 */
final class FillLedger implements MailboxSink {

    private final MailboxSink delegate;
    private final Map<AgentId, AtomicLong> netByAgent = new ConcurrentHashMap<>();
    private final Map<AgentInstrument, AtomicLong> netByAgentAndInstrument = new ConcurrentHashMap<>();
    private final Map<ClOrdId, AtomicLong> filledByOrder = new ConcurrentHashMap<>();
    private final AtomicLong fills = new AtomicLong();
    private final AtomicLong tradedQuantity = new AtomicLong();

    FillLedger(final MailboxSink delegateArg) {
        this.delegate = Objects.requireNonNull(delegateArg, "delegate");
    }

    @Override
    public void enqueue(final AgentId target, final Event event) {
        if (event instanceof ExecutionReportEvent report && isFill(report.execType()) && report.lastQty() > 0L) {
            final long signed = report.side() == Side.BUY ? report.lastQty() : -report.lastQty();
            netByAgent.computeIfAbsent(target, id -> new AtomicLong()).addAndGet(signed);
            netByAgentAndInstrument.computeIfAbsent(new AgentInstrument(target, report.instrument()),
                    key -> new AtomicLong()).addAndGet(signed);
            filledByOrder.computeIfAbsent(report.clOrdId(), id -> new AtomicLong()).addAndGet(report.lastQty());
            fills.incrementAndGet();
            tradedQuantity.addAndGet(report.lastQty());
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

    private static boolean isFill(final ExecType type) {
        return type == ExecType.TRADE || type == ExecType.FILL || type == ExecType.PARTIAL_FILL;
    }

    private record AgentInstrument(AgentId agent, String instrument) { }
}

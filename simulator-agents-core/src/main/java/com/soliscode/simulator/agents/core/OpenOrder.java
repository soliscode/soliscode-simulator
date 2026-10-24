package com.soliscode.simulator.agents.core;

import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.Side;

/**
 * Read-only view of one of an agent's working orders, as {@link
 * TradingAgent} tracks it from the execution reports the agent has
 * received.
 *
 * <p>A view is live: its values change as reports arrive. It is valid
 * from the order's submission until the order closes — filled,
 * cancelled, rejected, or expired — and must not be kept after {@link
 * TradingAgent#onOrderClosed} has been called for it, because the
 * object behind it is reused for a later order.
 */
public interface OpenOrder {

    /** The id that currently identifies the order; changes when a replace is accepted. */
    ClOrdId clOrdId();

    String instrument();

    Side side();

    /** Limit price in wire-level integer ticks; 0 for a market order. */
    long priceTicks();

    /** Total order quantity, as last restated. */
    long quantity();

    /** Quantity filled so far. */
    long cumQty();

    /** Quantity still working at the market. */
    long leavesQty();

    /**
     * Whether the order is not to be touched for now: a cancel or
     * replace has been sent and not yet answered, or the market has
     * said the order is finished and the report that finished it is
     * still on its way.
     */
    boolean hasPendingRequest();

    /**
     * Whether the order's final report is on its way: a cancel has been
     * sent and not yet answered, or the market has said the order is
     * finished and the report that finished it has not arrived. Not so
     * for an order with a replace in flight, which the replace's answer
     * leaves working. A run waits for these before logging its sessions
     * out (T-0077).
     */
    boolean isFinalReportDue();
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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
 *
 * <p>Sealed: the tracker's pooled entry is the one implementation, and
 * it keeps {@code Object}'s identity equality, so agents compare views
 * with {@code ==}.
 */
public sealed interface OpenOrder permits OrderTracker.TrackedOrder {

    /**
     * The id that currently identifies the order; changes when a replace is accepted.
     *
     * @return the order's current {@code ClOrdID}
     */
    ClOrdId clOrdId();

    /**
     * The instrument's symbol.
     *
     * @return the symbol the order is in
     */
    String instrument();

    /**
     * Which side the order is on.
     *
     * @return the order's side
     */
    Side side();

    /**
     * Limit price in wire-level integer ticks; 0 for a market order.
     *
     * @return the limit price in ticks, or 0
     */
    long priceTicks();

    /**
     * Total order quantity, as last restated.
     *
     * @return the order's total quantity
     */
    long quantity();

    /**
     * Quantity filled so far.
     *
     * @return the filled quantity
     */
    long cumQty();

    /**
     * Quantity still working at the market.
     *
     * @return the quantity still working
     */
    long leavesQty();

    /**
     * Whether the order is not to be touched for now: a cancel or
     * replace has been sent and not yet answered, or the market has
     * said the order is finished and the report that finished it is
     * still on its way.
     *
     * @return whether a request or the final report is outstanding
     */
    boolean hasPendingRequest();

    /**
     * Whether the order's final report is on its way: a cancel has been
     * sent and not yet answered, or the market has said the order is
     * finished and the report that finished it has not arrived. Not so
     * for an order with a replace in flight, which the replace's answer
     * leaves working. A run waits for these before logging its sessions
     * out (T-0077).
     *
     * @return whether the order's final report is still to come
     */
    boolean isFinalReportDue();
}

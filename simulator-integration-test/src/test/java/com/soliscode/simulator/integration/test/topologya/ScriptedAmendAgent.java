/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.TimeInForce;

/**
 * Scripted agent for the cancel / cancel-replace smokes (T-0021). Rests
 * one LIMIT buy from {@code onStart}, then amends it as soon as the
 * market acknowledges it, according to its {@link Script}. Records
 * every execution report and cancel reject it is handed.
 *
 * <p>All order traffic happens inside agent handlers, so it runs on the
 * kernel's drain thread like a production agent's would. The recorded
 * lists and ids are read from the test thread.
 */
final class ScriptedAmendAgent extends Agent {

    /** What the agent does once its resting order is acknowledged. */
    enum Script {
        /** Cancel the resting order. */
        CANCEL,
        /** Replace the resting order's quantity. */
        REPLACE_QUANTITY,
        /** Rest nothing; cancel an order the market has never seen. */
        CANCEL_UNKNOWN_ORDER,
        /** Rest nothing; replace an order the market has never seen. */
        REPLACE_UNKNOWN_ORDER
    }

    static final ClOrdId UNKNOWN_ORDER = new ClOrdId("NO-SUCH-ORDER");

    private final MarketConnector connector;
    private final Script script;
    private final String instrument;
    private final long quantity;
    private final long replacementQuantity;
    private final long limitPriceTicks;

    private final List<ExecutionReportEvent> reports = new CopyOnWriteArrayList<>();
    private final List<OrderCancelRejectEvent> cancelRejects = new CopyOnWriteArrayList<>();
    @Nullable private volatile ClOrdId restingId;
    @Nullable private volatile ClOrdId amendId;

    ScriptedAmendAgent(final AgentId idArg,
                       final MarketConnector connectorArg,
                       final Script scriptArg,
                       final String instrumentArg,
                       final long quantityArg,
                       final long replacementQuantityArg,
                       final long limitPriceTicksArg) {
        super(idArg);
        this.connector = Objects.requireNonNull(connectorArg, "connector");
        this.script = Objects.requireNonNull(scriptArg, "script");
        this.instrument = Objects.requireNonNull(instrumentArg, "instrument");
        this.quantity = quantityArg;
        this.replacementQuantity = replacementQuantityArg;
        this.limitPriceTicks = limitPriceTicksArg;
    }

    /** Id of the order rested from {@code onStart}, or {@code null} if none was. */
    @Nullable ClOrdId restingId() {
        return restingId;
    }

    /** Id returned by the cancel / replace call, or {@code null} if not yet issued. */
    @Nullable ClOrdId amendId() {
        return amendId;
    }

    List<ExecutionReportEvent> reports() {
        return List.copyOf(reports);
    }

    List<OrderCancelRejectEvent> cancelRejects() {
        return List.copyOf(cancelRejects);
    }

    @Override
    public void onStart(final StartContext ctx) {
        if (script == Script.CANCEL_UNKNOWN_ORDER) {
            amendId = connector.cancel(new CancelRequest(UNKNOWN_ORDER, instrument, Side.BUY, quantity));
            return;
        }
        if (script == Script.REPLACE_UNKNOWN_ORDER) {
            amendId = connector.replace(new ReplaceRequest(
                    UNKNOWN_ORDER, instrument, Side.BUY, OrderType.LIMIT, replacementQuantity, limitPriceTicks));
            return;
        }
        restingId = connector.submit(new Order(
                instrument, Side.BUY, OrderType.LIMIT, TimeInForce.DAY, quantity, limitPriceTicks, null));
    }

    @Override
    public void onExecutionReport(final ExecutionReportEvent e) {
        reports.add(e);
        final ClOrdId resting = restingId;
        if (amendId != null || resting == null
                || e.execType() != ExecType.NEW || !e.clOrdId().equals(resting)) {
            return;
        }
        if (script == Script.CANCEL) {
            amendId = connector.cancel(new CancelRequest(resting, instrument, Side.BUY, quantity));
        } else {
            amendId = connector.replace(new ReplaceRequest(
                    resting, instrument, Side.BUY, OrderType.LIMIT, replacementQuantity, limitPriceTicks));
        }
    }

    @Override
    public void onOrderCancelReject(final OrderCancelRejectEvent e) {
        cancelRejects.add(e);
    }
}

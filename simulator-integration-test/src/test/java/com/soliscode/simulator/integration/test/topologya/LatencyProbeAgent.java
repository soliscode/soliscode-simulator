/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ConnectorNotReadyException;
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
import com.soliscode.simulator.agent.api.WakeupContext;

/**
 * The latency runs' trader (T-0138, F-003 "Latency"): at each wakeup it
 * sends a new order that rests, below the maker's bid, and acts on the
 * orders the market has acknowledged since: an original is cancelled or
 * replaced in turn, and a replaced order is cancelled. So at 40 wakeups a
 * second it sends 40 new orders, 20 replaces and 40 cancels a second, and
 * holds only the few orders not yet answered. It never trades.
 */
final class LatencyProbeAgent extends Agent {

    private static final String WAKEUP = "latency-probe";
    private static final long QUANTITY = 10L;

    private final MarketConnector connector;
    private final String instrument;
    private final long priceTicks;
    private final long intervalNanos;
    /** Orders sent and not yet acknowledged, and whether each is an original. */
    private final Map<ClOrdId, Boolean> unanswered = new HashMap<>();
    /** Orders acknowledged since the last wakeup, and whether each is an original. */
    private final List<Map.Entry<ClOrdId, Boolean>> acknowledged = new ArrayList<>();
    private long originals;

    /**
     * @param idArg         the agent's id
     * @param connectorArg  its connector
     * @param instrumentArg what it trades
     * @param priceTicksArg the price of every order: low enough to rest
     * @param rateHz        wakeups, and new orders, a second
     */
    LatencyProbeAgent(final AgentId idArg, final MarketConnector connectorArg, final String instrumentArg,
                      final long priceTicksArg, final double rateHz) {
        super(idArg);
        this.connector = Objects.requireNonNull(connectorArg, "connector");
        this.instrument = Objects.requireNonNull(instrumentArg, "instrument");
        this.priceTicks = priceTicksArg;
        this.intervalNanos = (long) (1_000_000_000.0 / rateHz);
    }

    @Override
    public void onStart(final StartContext ctx) {
        kernel().scheduleWakeup(intervalNanos, WAKEUP);
    }

    @Override
    public void onWakeup(final WakeupContext ctx) {
        try {
            for (final Map.Entry<ClOrdId, Boolean> order : acknowledged) {
                if (order.getValue() && originals++ % 2L == 1L) {
                    unanswered.put(connector.replace(new ReplaceRequest(order.getKey(), instrument, Side.BUY,
                            OrderType.LIMIT, QUANTITY + 1L, priceTicks)), Boolean.FALSE);
                } else {
                    connector.cancel(new CancelRequest(order.getKey(), instrument, Side.BUY, QUANTITY));
                }
            }
            acknowledged.clear();
            unanswered.put(connector.submit(new Order(instrument, Side.BUY, OrderType.LIMIT, TimeInForce.DAY,
                    QUANTITY, priceTicks, null)), Boolean.TRUE);
        } catch (final ConnectorNotReadyException _) {
            // Refused (back-pressure, or the connector not READY): nothing was sent; try again next time.
            acknowledged.clear();
        } finally {
            kernel().scheduleWakeup(intervalNanos, WAKEUP);
        }
    }

    @Override
    public void onExecutionReport(final ExecutionReportEvent e) {
        final Boolean original = unanswered.remove(e.clOrdId());
        if (original != null && (e.execType() == ExecType.NEW || e.execType() == ExecType.REPLACED)) {
            acknowledged.add(Map.entry(e.clOrdId(), original));
        }
    }

    @Override
    public void onOrderCancelReject(final OrderCancelRejectEvent e) {
        unanswered.remove(e.clOrdId());
    }
}

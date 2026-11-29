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
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.TimeInForce;

/**
 * Agent for the self-match smoke (T-0023). Rests one LIMIT buy from
 * {@code onStart}; when the market acknowledges it, submits a LIMIT
 * sell of the same size at the same price, which crosses the agent's
 * own resting order. Both orders carry the same account, which is what
 * the market's self-match prevention keys on. Records every execution
 * report it is handed.
 *
 * <p>Order traffic runs in agent handlers, on the kernel's drain
 * thread. The ids and reports are read from the test thread.
 */
final class SelfMatchAgent extends Agent {

    private final MarketConnector connector;
    private final String instrument;
    private final long quantity;
    private final long priceTicks;
    private final String account;

    private final List<ExecutionReportEvent> reports = new CopyOnWriteArrayList<>();
    @Nullable private volatile ClOrdId restingBuyId;
    @Nullable private volatile ClOrdId crossingSellId;

    SelfMatchAgent(final AgentId idArg,
                   final MarketConnector connectorArg,
                   final String instrumentArg,
                   final long quantityArg,
                   final long priceTicksArg,
                   final String accountArg) {
        super(idArg);
        this.connector = Objects.requireNonNull(connectorArg, "connector");
        this.instrument = Objects.requireNonNull(instrumentArg, "instrument");
        this.quantity = quantityArg;
        this.priceTicks = priceTicksArg;
        this.account = Objects.requireNonNull(accountArg, "account");
    }

    /** Id of the buy rested from {@code onStart}, or {@code null} before then. */
    @Nullable ClOrdId restingBuyId() {
        return restingBuyId;
    }

    /** Id of the sell that crosses the resting buy, or {@code null} if not yet submitted. */
    @Nullable ClOrdId crossingSellId() {
        return crossingSellId;
    }

    List<ExecutionReportEvent> reports() {
        return List.copyOf(reports);
    }

    @Override
    public void onStart(final StartContext ctx) {
        restingBuyId = connector.submit(order(Side.BUY));
    }

    @Override
    public void onExecutionReport(final ExecutionReportEvent e) {
        reports.add(e);
        final ClOrdId resting = restingBuyId;
        if (crossingSellId == null && resting != null
                && e.execType() == ExecType.NEW && e.clOrdId().equals(resting)) {
            crossingSellId = connector.submit(order(Side.SELL));
        }
    }

    private Order order(final Side side) {
        return new Order(instrument, side, OrderType.LIMIT, TimeInForce.DAY, quantity, priceTicks, account);
    }
}

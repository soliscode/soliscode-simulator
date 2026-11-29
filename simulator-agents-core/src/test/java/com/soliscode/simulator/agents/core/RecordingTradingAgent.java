/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;

/**
 * A {@link TradingAgent} with no strategy, for testing the base class:
 * it exposes the protected order operations and records what the hooks
 * were told.
 */
final class RecordingTradingAgent extends TradingAgent {

    private final List<String> fills = new ArrayList<>();
    private final List<ClOrdId> closed = new ArrayList<>();
    private int reconnects;
    private boolean recording = true;

    private final FakeKernel clock = new FakeKernel();

    RecordingTradingAgent(final MarketConnector connector, final List<String> instruments) {
        super(new AgentId("AGENT"), connector, instruments);
        AgentDriver.wireKernel(this, clock);
    }

    /** The agent's clock, for tests that need simulated time to pass. */
    FakeKernel clock() {
        return clock;
    }

    @Nullable OpenOrder buy(final long quantity, final long price) {
        return submit(0, Side.BUY, OrderType.LIMIT, TimeInForce.DAY, quantity, price);
    }

    @Nullable OpenOrder sell(final long quantity, final long price) {
        return submit(0, Side.SELL, OrderType.LIMIT, TimeInForce.DAY, quantity, price);
    }

    boolean cancelOrder(final OpenOrder order) {
        return cancel(order);
    }

    boolean replaceOrder(final OpenOrder order, final long quantity, final long price) {
        return replace(order, quantity, price);
    }

    /** Stop recording what the hooks see, so that the hooks themselves allocate nothing. */
    void stopRecording() {
        recording = false;
    }

    int cancelAll() {
        return cancelAllOpenOrders();
    }

    /** Each fill the hook saw, as {@code SIDE qty@price}. */
    List<String> fills() {
        return List.copyOf(fills);
    }

    /** The id each closed order had when it closed. */
    List<ClOrdId> closed() {
        return List.copyOf(closed);
    }

    int reconnects() {
        return reconnects;
    }

    @Override
    protected void onFill(final int instrument, final Side side, final long quantity,
                          final long priceTicks, final @Nullable OpenOrder order) {
        if (recording) {
            fills.add(side + " " + quantity + "@" + priceTicks);
        }
    }

    @Override
    protected void onOrderClosed(final OpenOrder order) {
        if (recording) {
            closed.add(order.clOrdId());
        }
    }

    @Override
    protected void onReconnected() {
        reconnects++;
        super.onReconnected();
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link MomentumAgent}'s signal and order logic, with
 * no market. Each test moves the book and wakes the agent once per
 * price, as its arrival process would.
 */
final class MomentumAgentTest {

    private static final int SHORT_WINDOW = 2;
    private static final int LONG_WINDOW = 4;
    private static final long ORDER_SIZE = 10L;
    private static final long MAX_POSITION = 20L;

    private FakeConnector connector;
    private FakeKernel kernel;
    private MomentumAgent agent;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        kernel = new FakeKernel();
        agent = new MomentumAgent(new AgentId("MOM"), connector, List.of(Events.AAPL), new Random(7L), 10.0,
                new MomentumAgent.Parameters(SHORT_WINDOW, LONG_WINDOW, ORDER_SIZE, MAX_POSITION, 5));
        AgentDriver.wireKernel(agent, kernel);
    }

    @Test
    void shouldSubscribeAndStartItsArrivalProcessOnStart() {
        agent.onStart(new StartContext(kernel));

        assertThat(connector.subscriptions()).hasSize(1);
        assertThat(kernel.wakeupDelays()).hasSize(1);
        assertThat(kernel.wakeupDelays().get(0)).isPositive();
    }

    @Test
    void shouldNotTradeBeforeLongWindowIsFull() {
        sampleAt(100, 101, 102);

        assertThat(agent.samples(0)).isEqualTo(3);
        assertThat(agent.signal(0)).isZero();
        assertThat(connector.orders()).isEmpty();
    }

    @Test
    void shouldBuyAtBestAskWhenShortAverageIsAboveLong() {
        sampleAt(100, 101, 102, 103);

        // Short average of the last two mids (102.5) is above the long average (101.5).
        assertThat(agent.signal(0)).isEqualTo(1);
        final List<Order> orders = connector.orders();
        assertThat(orders).hasSize(1);
        final Order order = orders.get(0);
        assertThat(order.side()).isEqualTo(Side.BUY);
        assertThat(order.type()).isEqualTo(OrderType.LIMIT);
        assertThat(order.tif()).isEqualTo(TimeInForce.IMMEDIATE_OR_CANCEL);
        assertThat(order.quantity()).isEqualTo(ORDER_SIZE);
        assertThat(order.limitPriceTicks()).as("the best ask of the last book").isEqualTo(104L);
        assertThat(agent.ordersSent()).isEqualTo(1L);
    }

    @Test
    void shouldSellAtBestBidWhenShortAverageIsBelowLong() {
        sampleAt(103, 102, 101, 100);

        assertThat(agent.signal(0)).isEqualTo(-1);
        final Order order = connector.orders().get(0);
        assertThat(order.side()).isEqualTo(Side.SELL);
        assertThat(order.limitPriceTicks()).as("the best bid of the last book").isEqualTo(99L);
    }

    @Test
    void shouldDoNothingWhenAveragesAreEqual() {
        sampleAt(100, 100, 100, 100);

        assertThat(agent.signal(0)).isZero();
        assertThat(connector.orders()).isEmpty();
    }

    @Test
    void shouldFollowTheWindowsAsTheySlide() {
        // Rising, then falling: the short average must cross back below the long.
        sampleAt(100, 101, 102, 103);
        assertThat(agent.signal(0)).isEqualTo(1);

        sampleAt(102, 100, 98);

        assertThat(agent.samples(0)).isEqualTo(7);
        // Last four mids 103, 102, 100, 98: short (99) below long (100.75).
        assertThat(agent.signal(0)).isEqualTo(-1);
        assertThat(connector.last().order().side()).isEqualTo(Side.SELL);
    }

    @Test
    void shouldStopBuyingAtPositionLimit() {
        sampleAt(100, 101, 102, 103);
        fillLastOrder(Side.BUY);
        sampleAt(104);
        fillLastOrder(Side.BUY);
        assertThat(agent.position(0)).isEqualTo(MAX_POSITION);
        final int ordersSoFar = connector.orders().size();

        sampleAt(105, 106);

        assertThat(agent.signal(0)).isEqualTo(1);
        assertThat(connector.orders()).as("no further buys at the limit").hasSize(ordersSoFar);
    }

    @Test
    void shouldCountOrdersNotYetFilledAgainstPositionLimit() {
        sampleAt(100, 101, 102, 103);
        sampleAt(104);
        assertThat(connector.orders()).as("two orders sent, neither reported yet").hasSize(2);

        // Flat as far as fills go, but the limit of 20 is already spoken for.
        sampleAt(105, 106);

        assertThat(agent.position(0)).isZero();
        assertThat(connector.orders()).hasSize(2);
    }

    @Test
    void shouldReduceAPositionRegardlessOfTheLimit() {
        sampleAt(100, 101, 102, 103);
        fillLastOrder(Side.BUY);
        sampleAt(104);
        fillLastOrder(Side.BUY);
        assertThat(agent.position(0)).isEqualTo(MAX_POSITION);

        // The price turns: selling reduces the long position, so the limit does not apply.
        sampleAt(100, 96, 92);

        assertThat(agent.signal(0)).isEqualTo(-1);
        assertThat(connector.last().order().side()).isEqualTo(Side.SELL);
    }

    @Test
    void shouldNotTradeWithoutAQuoteToHit() {
        sampleAt(100, 101, 102);
        // Only a last trade to go on: there is a price to sample but no ask to buy from.
        agent.onMarketData(Events.bookWithTrade(new long[] {}, new long[] {}, 110, 5));
        agent.onWakeup(new WakeupContext(kernel, 1L, "arrival"));

        assertThat(agent.signal(0)).isEqualTo(1);
        assertThat(connector.orders()).isEmpty();
    }

    @Test
    void shouldNotTradeWhileConnectorIsNotReady() {
        connector.setState(MarketConnectorState.DEGRADED);

        sampleAt(100, 101, 102, 103);

        assertThat(agent.signal(0)).isEqualTo(1);
        assertThat(agent.sendFailures()).isZero();
    }

    @Test
    void shouldSkipSampleWhenThereIsNoPrice() {
        agent.onWakeup(new WakeupContext(kernel, 1L, "arrival"));

        assertThat(agent.samples(0)).isZero();
        assertThat(kernel.wakeupDelays()).as("the arrival process continues").hasSize(1);
    }

    @Test
    void shouldRejectWindowsThatAreNotShortThenLong() {
        assertThatThrownBy(() -> new MomentumAgent.Parameters(4, 4, 10, 20, 5))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- helpers -----------------------------------------------------------

    /** For each mid, show a book one tick either side of it and wake the agent once. */
    private void sampleAt(final long... mids) {
        for (final long mid : mids) {
            agent.onMarketData(Events.book(new long[] {mid - 1, 500}, new long[] {mid + 1, 500}));
            agent.onWakeup(new WakeupContext(kernel, 1L, "arrival"));
        }
    }

    private void fillLastOrder(final Side side) {
        final FakeConnector.Sent sent = connector.last();
        agent.onExecutionReport(Events.fill(sent.id(), side, ORDER_SIZE,
                sent.order().limitPriceTicks(), ORDER_SIZE, 0));
    }
}

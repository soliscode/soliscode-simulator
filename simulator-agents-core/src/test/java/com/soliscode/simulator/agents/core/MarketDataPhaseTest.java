/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.List;
import java.util.Random;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.agent.api.TradingStatusEvent;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for what {@link TradingAgent#onMarketData} keeps of a book: its mark with one side or none, and whether
 * a trade it sees makes the next call the closing one; and the price a taker gives an order for a cross in a call.
 */
final class MarketDataPhaseTest {

    private static final int CONTINUOUS = 17;
    private static final int PRE_OPEN = 21;
    private static final int CLOSED = 18;
    private static final long[] NONE = {};

    private FakeConnector connector;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
    }

    // ---- the mark ----------------------------------------------------------

    @Test
    void aBookWithBothSidesIsMarkedAtTheirSum() {
        final Taker agent = taker(PhaseBehaviour.UNAWARE);

        agent.onMarketData(Events.bookWithTrade(new long[] {99, 10}, new long[] {103, 10}, 90L, 5L));

        assertThat(agent.markTimesTwo(0)).isEqualTo(202L);
    }

    @Test
    void aBookWithOneSideIsMarkedAtItsLastTradeOrNotAtAll() {
        final Taker agent = taker(PhaseBehaviour.UNAWARE);

        agent.onMarketData(Events.book(new long[] {99, 10}, NONE));
        assertThat(agent.markTimesTwo(0)).isEqualTo(TradingAgent.NO_PRICE);
        assertThat(agent.bestBid(0)).isEqualTo(99L);
        assertThat(agent.bestAsk(0)).isEqualTo(TradingAgent.NO_PRICE);

        agent.onMarketData(Events.book(NONE, new long[] {103, 10}));
        assertThat(agent.markTimesTwo(0)).isEqualTo(TradingAgent.NO_PRICE);
        assertThat(agent.bestBid(0)).isEqualTo(TradingAgent.NO_PRICE);

        agent.onMarketData(Events.bookWithTrade(NONE, new long[] {103, 10}, 101L, 5L));
        assertThat(agent.markTimesTwo(0)).isEqualTo(202L);
        // A later book without a trade keeps the last one for the mark.
        agent.onMarketData(Events.book(new long[] {99, 10}, NONE));
        assertThat(agent.markTimesTwo(0)).isEqualTo(202L);
        assertThat(agent.lastTradePrice(0)).isEqualTo(101L);
    }

    @Test
    void aBookForAnInstrumentTheAgentDoesNotTradeChangesNothing() {
        final Taker agent = taker(PhaseBehaviour.UNAWARE);

        agent.onMarketData(Events.bookFor(Events.MSFT, new long[] {99, 10}, new long[] {103, 10}));

        assertThat(agent.markTimesTwo(0)).isEqualTo(TradingAgent.NO_PRICE);
        assertThat(agent.bestBid(0)).isEqualTo(TradingAgent.NO_PRICE);
    }

    // ---- trades since the close ---------------------------------------------

    @Test
    void aTradeAtTheSamePriceButAnotherSizeSeenInACallMakesTheNextCallTheClosingOne() {
        final Taker agent = taker(aware());
        status(agent, CLOSED);
        agent.onMarketData(Events.bookWithTrade(NONE, NONE, 100L, 10L));
        status(agent, PRE_OPEN);
        assertThat(agent.inClosingCall(0)).isFalse();

        agent.onMarketData(Events.bookWithTrade(NONE, NONE, 100L, 20L));
        status(agent, PRE_OPEN);

        assertThat(agent.inClosingCall(0)).isTrue();
    }

    @Test
    void theSameTradeRepeatedInACallIsNotATradeSinceTheClose() {
        final Taker agent = taker(aware());
        status(agent, CLOSED);
        agent.onMarketData(Events.bookWithTrade(NONE, NONE, 100L, 10L));
        status(agent, PRE_OPEN);

        agent.onMarketData(Events.bookWithTrade(NONE, NONE, 100L, 10L));
        status(agent, PRE_OPEN);

        assertThat(agent.inClosingCall(0)).isFalse();
    }

    @Test
    void aTradeSeenWhileClosedIsNotATradeSinceTheClose() {
        final Taker agent = taker(aware());
        status(agent, CLOSED);
        agent.onMarketData(Events.bookWithTrade(NONE, NONE, 100L, 10L));

        agent.onMarketData(Events.bookWithTrade(NONE, NONE, 101L, 30L));
        status(agent, PRE_OPEN);

        assertThat(agent.inClosingCall(0)).isFalse();
        assertThat(agent.lastTradePrice(0)).isEqualTo(101L);
    }

    // ---- a taker's order for a cross -----------------------------------------

    @Test
    void aTakerSellingInACallLimitsItsOrderAtTheBestBid() {
        final Taker agent = taker(aware());
        agent.onMarketData(Events.book(new long[] {99, 10}, new long[] {103, 10}));
        status(agent, PRE_OPEN);

        assertThat(agent.take(Side.SELL)).isNotNull();

        final Order order = connector.last().order();
        assertThat(order.tif()).isEqualTo(TimeInForce.AT_THE_OPENING);
        assertThat(order.limitPriceTicks()).isEqualTo(99L);
    }

    @Test
    void aTakerInACallWithNoOppositeQuoteLimitsItsOrderAtTheLastTrade() {
        final Taker agent = taker(aware());
        agent.onMarketData(Events.bookWithTrade(new long[] {99, 10}, NONE, 101L, 5L));
        status(agent, PRE_OPEN);

        assertThat(agent.take(Side.BUY)).isNotNull();

        final Order order = connector.last().order();
        assertThat(order.side()).isEqualTo(Side.BUY);
        assertThat(order.type()).isEqualTo(OrderType.LIMIT);
        assertThat(order.limitPriceTicks()).isEqualTo(101L);
    }

    @Test
    void aTakerInACallWithNoOppositeQuoteAndNoTradeSendsNothing() {
        final Taker agent = taker(aware());
        agent.onMarketData(Events.book(new long[] {99, 10}, NONE));
        status(agent, PRE_OPEN);

        assertThat(agent.take(Side.BUY)).isNull();

        assertThat(connector.sent()).isEmpty();
    }

    @Test
    void aTakerInContinuousTradingStillNeedsAnOppositeQuote() {
        final Taker agent = taker(aware());
        agent.onMarketData(Events.bookWithTrade(new long[] {99, 10}, NONE, 101L, 5L));
        status(agent, CONTINUOUS);

        assertThat(agent.take(Side.BUY)).isNull();
        assertThat(agent.take(Side.SELL)).isNotNull();

        assertThat(connector.last().order().tif()).isEqualTo(TimeInForce.IMMEDIATE_OR_CANCEL);
    }

    private Taker taker(final PhaseBehaviour behaviour) {
        final Taker agent = new Taker(connector);
        agent.setPhaseBehaviour(behaviour);
        AgentDriver.wireKernel(agent, new FakeKernel());
        return agent;
    }

    private static PhaseBehaviour aware() {
        return new PhaseBehaviour(true, 1.0, OrderType.LIMIT, 1.0);
    }

    private static void status(final TradingAgent agent, final int securityTradingStatus) {
        agent.onTradingStatus(new TradingStatusEvent(1L, Events.AAPL, securityTradingStatus, null));
    }

    /** A taker of one instrument whose orders the test asks for. */
    private static final class Taker extends LiquidityTakerAgent {

        Taker(final MarketConnector connectorArg) {
            super(new AgentId("TAKER"), connectorArg, List.of(Events.AAPL), new Random(1L), 1.0);
        }

        @Nullable OpenOrder take(final Side side) {
            return take(0, side, 10L);
        }
    }
}

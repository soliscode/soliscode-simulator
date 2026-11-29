/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.agents.core.NoiseAgent;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.BootstrapConfig;
import com.soliscode.simulator.connector.ArtioMarketConnector;
import com.soliscode.simulator.connector.ReconnectPolicy;
import com.soliscode.simulator.connector.WireProtocol;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-003 R-32, AC-77 (T-0136): a market-data session over FIXT.1.1, FIX
 * 5.0 SP2, against the embedded market with that session bound to its FIX
 * 5.0 SP2 dialect. It logs on over FIXT.1.1, takes market data, and,
 * dropped by the market, logs on over FIXT.1.1 again and takes market
 * data on its restored subscription. The market refuses a {@code
 * BeginString} other than its binding's, so a reconnect in FIX 4.4 would
 * get no market data at all.
 */
final class Fix50Sp2ReconnectSmokeTest {

    private static final ReconnectPolicy POLICY = new ReconnectPolicy(
            TimeUnit.MILLISECONDS.toNanos(500L), TimeUnit.MILLISECONDS.toNanos(2_000L), 5);
    private static final long ORDER_QTY = 100L;
    private static final long RESTING_PRICE_TICKS = 50L;
    private static final int MD_DEPTH = 5;
    private static final long RESTORE_BUDGET_MS = 10_000L;
    private static final String MD_COMP_ID = TopologyAFixture.AGENT1_ID + ".MD";

    @Nullable private TopologyAFixture fixture;

    @BeforeEach
    void start() {
        fixture = TopologyAFixture.startWithoutConnectors(BootstrapConfig.defaults().withReconnectPolicy(POLICY),
                "--market.md-fix.dialects.[" + MD_COMP_ID + "]=fix.5.0sp2.standard")
                .speakMarketData(TopologyAFixture.AGENT1_ID, WireProtocol.FIX_5_0_SP2);
    }

    @AfterEach
    void stop() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    void aFix50Sp2MarketDataSessionTakesMarketDataAndLogsOnOverFixt11AgainAfterADrop() {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();
        final ArtioMarketConnector connector = f.connector1();
        assertThat(f.beginStringOf(MD_COMP_ID)).isEqualTo("FIXT.1.1");
        assertThat(f.beginStringOf(TopologyAFixture.AGENT1_ID + ".OE")).as("order entry stays FIX 4.4")
                .isEqualTo("FIX.4.4");

        final NoiseAgent subscriber = new NoiseAgent(
                new AgentId(TopologyAFixture.AGENT1_ID), connector, new Random(1L), 1.0, 1L,
                TopologyAFixture.INSTRUMENT, ORDER_QTY, RESTING_PRICE_TICKS,
                new MarketDataSubscriptionRequest(List.of(TopologyAFixture.INSTRUMENT), MD_DEPTH, false, false));
        final NoiseAgent quoter = new NoiseAgent(
                new AgentId(TopologyAFixture.AGENT2_ID), f.connector2(), new Random(2L), 1.0, 1L,
                TopologyAFixture.INSTRUMENT, ORDER_QTY, RESTING_PRICE_TICKS);
        f.register(subscriber);
        f.register(quoter);

        Awaitility.await("a snapshot over FIXT.1.1")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> subscriber.receivedMarketData() >= 1L);
        final long beforeDrop = subscriber.receivedMarketData();

        assertThat(f.dropMarketDataSessionFromMarket(MD_COMP_ID)).as("market had the FIXT.1.1 session").isTrue();
        Awaitility.await("connector DEGRADED")
                .atMost(5, TimeUnit.SECONDS)
                .pollInterval(5, TimeUnit.MILLISECONDS)
                .until(() -> connector.state() == MarketConnectorState.DEGRADED);
        Awaitility.await("connector READY again, its subscription confirmed")
                .atMost(RESTORE_BUDGET_MS, TimeUnit.MILLISECONDS)
                .pollInterval(10, TimeUnit.MILLISECONDS)
                .until(() -> connector.state() == MarketConnectorState.READY);
        assertThat(f.beginStringOf(MD_COMP_ID)).as("the reconnected session").isEqualTo("FIXT.1.1");
        // READY can be told before the agent has handled the snapshot that confirmed it.
        Awaitility.await("market data on the reconnected session")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> subscriber.receivedMarketData() > beforeDrop);

        // A change of the book, which only the restored subscription can tell the subscriber of.
        f.connector2().submit(new Order(TopologyAFixture.INSTRUMENT, Side.BUY, OrderType.LIMIT, TimeInForce.DAY,
                ORDER_QTY, RESTING_PRICE_TICKS, null));
        Awaitility.await("the book's change over FIXT.1.1")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> showsBid(subscriber.lastMarketData()));
        assertThat(f.inboundDecodeFailures()).as("inbound messages that failed to decode").isZero();
    }

    private static boolean showsBid(final @Nullable MarketDataEvent event) {
        return event != null
                && event.bids().contains(new MarketDataEvent.DepthLevel(RESTING_PRICE_TICKS, ORDER_QTY));
    }
}

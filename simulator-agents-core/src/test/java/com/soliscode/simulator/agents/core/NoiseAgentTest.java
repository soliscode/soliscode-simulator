/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.Random;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for {@link NoiseAgent}: its arrivals, what it sends at each, and what it counts of its reports. */
final class NoiseAgentTest {

    private FakeConnector connector;
    private FakeKernel kernel;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        kernel = new FakeKernel();
    }

    @Test
    void eachArrivalSendsALimitOrderAtItsPriceAndSchedulesTheNext() {
        final NoiseAgent noise = noise(0L);

        wake(noise);

        assertThat(noise.submittedOrders()).isEqualTo(1L);
        assertThat(connector.last().order().type()).isEqualTo(OrderType.LIMIT);
        assertThat(connector.last().order().tif()).isEqualTo(TimeInForce.DAY);
        assertThat(connector.last().order().limitPriceTicks()).isEqualTo(100L);
        assertThat(kernel.wakeupTags()).containsExactly("arrival");
    }

    @Test
    void anAgentSendingMarketOrdersSendsThemImmediateOrCancel() {
        final NoiseAgent noise = NoiseAgent.withMarketOrders(new AgentId("NOISE"), connector, new Random(1L), 10.0,
                0L, Events.AAPL, 10L, null);
        AgentDriver.wireKernel(noise, kernel);

        wake(noise);

        assertThat(connector.last().order().type()).isEqualTo(OrderType.MARKET);
        assertThat(connector.last().order().tif()).isEqualTo(TimeInForce.IMMEDIATE_OR_CANCEL);
    }

    @Test
    void anArrivalWhileTheConnectorIsNotReadySendsNothingButStillSchedulesTheNext() {
        final NoiseAgent noise = noise(0L);
        connector.setState(MarketConnectorState.DEGRADED);

        wake(noise);

        assertThat(connector.sent()).isEmpty();
        assertThat(noise.submittedOrders()).isZero();
        assertThat(noise.submitFailures()).isZero();
        assertThat(kernel.wakeupTags()).hasSize(1);
    }

    @Test
    void anOrderTheConnectorRefusesIsCountedAFailureAndTheNextArrivalStillComes() {
        final NoiseAgent noise = noise(0L);
        connector.refuseSends();

        wake(noise);

        assertThat(noise.submittedOrders()).isZero();
        assertThat(noise.submitFailures()).isEqualTo(1L);
        assertThat(kernel.wakeupTags()).hasSize(1);
    }

    @Test
    void anAgentToldToStopAfterTwoWakeupsSchedulesNoThird() {
        final NoiseAgent noise = noise(2L);

        wake(noise);
        assertThat(kernel.wakeupTags()).hasSize(1);
        wake(noise);

        assertThat(noise.wakeupCount()).isEqualTo(2L);
        assertThat(noise.submittedOrders()).isEqualTo(2L);
        assertThat(kernel.wakeupTags()).as("no arrival after the last").hasSize(1);
    }

    @Test
    void everyReportIsCountedAndOnlyTradesAndFillsAreCountedTrades() {
        final NoiseAgent noise = noise(0L);
        final ClOrdId id = new ClOrdId("X");

        noise.onExecutionReport(Events.report(id, null, Side.BUY, ExecType.NEW, 10L, 0L, 0L, 0L));
        noise.onExecutionReport(Events.report(id, null, Side.BUY, ExecType.PARTIAL_FILL, 6L, 4L, 4L, 100L));
        noise.onExecutionReport(Events.report(id, null, Side.BUY, ExecType.FILL, 0L, 10L, 6L, 100L));
        noise.onExecutionReport(Events.report(id, null, Side.BUY, ExecType.TRADE, 0L, 10L, 6L, 100L));
        noise.onExecutionReport(Events.report(id, null, Side.BUY, ExecType.CANCELED, 0L, 0L, 0L, 0L));

        assertThat(noise.receivedReports()).isEqualTo(5L);
        assertThat(noise.receivedTrades()).isEqualTo(3L);
    }

    private NoiseAgent noise(final long stopAfterWakeups) {
        final NoiseAgent noise = new NoiseAgent(new AgentId("NOISE"), connector, new Random(1L), 10.0,
                stopAfterWakeups, Events.AAPL, 10L, 100L);
        AgentDriver.wireKernel(noise, kernel);
        return noise;
    }

    private void wake(final NoiseAgent noise) {
        noise.onWakeup(new WakeupContext(kernel, kernel.currentTime(), "arrival"));
    }
}

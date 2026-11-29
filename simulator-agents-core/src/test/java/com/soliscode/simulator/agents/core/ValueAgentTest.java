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
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Unit tests for {@link ValueAgent}: its estimate of fundamental value
 * from private observations, and its trading rule. No market and no
 * controller — observations and market data are fed in directly.
 */
final class ValueAgentTest {

    private static final long SECOND = 1_000_000_000L;
    private static final double MEAN = 100.0;
    private static final double REVERSION = 0.5;
    private static final double VOLATILITY = 2.0;
    private static final double THRESHOLD = 3.0;
    private static final long ORDER_SIZE = 10L;
    private static final long MAX_POSITION = 20L;

    private FakeConnector connector;
    private FakeKernel kernel;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        kernel = new FakeKernel();
    }

    // ---- belief ------------------------------------------------------------

    @Test
    void shouldBelieveOnlyTheProcessBeforeAnyObservation() {
        final ValueAgent agent = agent(4.0);

        assertThat(agent.observations(0)).isZero();
        assertThat(agent.estimate(0)).isEqualTo(MEAN);
        // Stationary spread of the process: volatility / sqrt(2 * reversion) = 2.
        assertThat(agent.uncertainty(0)).isCloseTo(2.0, within(1e-12));
    }

    @Test
    void shouldBelieveEachObservationWhenItHasNoNoise() {
        final ValueAgent agent = agent(0.0);

        observe(agent, 112.5, SECOND);

        assertThat(agent.estimate(0)).isEqualTo(112.5);
        assertThat(agent.uncertainty(0)).isZero();
        observe(agent, 97.0, 2 * SECOND);
        assertThat(agent.estimate(0)).isEqualTo(97.0);
    }

    @Test
    void shouldWeighAnObservationAgainstWhatItAlreadyBelieves() {
        // Prior variance 4, observation variance 16: the observation gets a fifth of the weight.
        final ValueAgent agent = agent(4.0);

        observe(agent, 110.0, SECOND);

        assertThat(agent.estimate(0)).isCloseTo(102.0, within(1e-9));
        assertThat(agent.uncertainty(0)).isCloseTo(Math.sqrt(3.2), within(1e-9));
        assertThat(agent.observations(0)).isEqualTo(1L);
    }

    @Test
    void shouldLetBeliefDriftToTheMeanAndGrowLessSureBetweenObservations() {
        final ValueAgent agent = agent(4.0);
        observe(agent, 110.0, SECOND);
        final double estimateBefore = agent.estimate(0);
        final double varianceBefore = agent.uncertainty(0) * agent.uncertainty(0);

        // Two seconds later it observes exactly what it would have predicted anyway.
        final double decay = Math.exp(-REVERSION * 2.0);
        final double predicted = MEAN + (estimateBefore - MEAN) * decay;
        final double predictedVariance = varianceBefore * decay * decay
                + VOLATILITY * VOLATILITY * (1.0 - decay * decay) / (2.0 * REVERSION);
        observe(agent, predicted, 3 * SECOND);

        // An observation equal to the prediction leaves the estimate there and only sharpens it.
        assertThat(agent.estimate(0)).isCloseTo(predicted, within(1e-9));
        assertThat(agent.estimate(0)).as("drifted toward the mean").isLessThan(estimateBefore);
        final double gain = predictedVariance / (predictedVariance + 16.0);
        assertThat(agent.uncertainty(0)).isCloseTo(Math.sqrt((1.0 - gain) * predictedVariance), within(1e-9));
    }

    @Test
    void shouldSettleNearAValueItKeepsObserving() {
        final ValueAgent agent = agent(4.0);
        final Random noise = new Random(5L);

        // The true value sits at 101.5, well inside the process's usual range;
        // observations scatter around it by the agent's noise.
        for (int i = 1; i <= 400; i++) {
            observe(agent, 101.5 + 4.0 * noise.nextGaussian(), i * SECOND / 20);
        }

        assertThat(agent.estimate(0)).isCloseTo(101.5, within(1.0));
        assertThat(agent.uncertainty(0))
                .as("surer than the process alone (2) or one observation (4) would make it").isLessThan(1.5);
    }

    @Test
    void shouldLeanTowardTheMeanWhenTheValueSitsFarFromIt() {
        final ValueAgent agent = agent(4.0);
        final Random noise = new Random(5L);

        // 108 is four of the process's standard deviations above its mean. The agent
        // believes the value reverts, so it never quite credits a level this far out.
        for (int i = 1; i <= 400; i++) {
            observe(agent, 108.0 + 4.0 * noise.nextGaussian(), i * SECOND / 20);
        }

        assertThat(agent.estimate(0)).isGreaterThan(104.0).isLessThan(108.0);
    }

    @Test
    void shouldIgnoreSignalsThatAreNotFundamentalObservationsOfItsInstrument() {
        final ValueAgent agent = agent(0.0);

        agent.onPrivateSignal(new PrivateSignal(SECOND, "ORDER_FLOW", Events.AAPL, 500.0));
        agent.onPrivateSignal(new PrivateSignal(SECOND, PrivateSignal.FUNDAMENTAL_OBSERVATION, "MSFT", 500.0));

        assertThat(agent.observations(0)).isZero();
        assertThat(agent.estimate(0)).isEqualTo(MEAN);
    }

    // ---- trading -----------------------------------------------------------

    @Test
    void shouldSubscribeAndStartItsArrivalProcessOnStart() {
        final ValueAgent agent = agent(0.0);

        agent.onStart(new StartContext(kernel));

        assertThat(connector.subscriptions()).hasSize(1);
        assertThat(kernel.wakeupDelays()).hasSize(1);
    }

    @Test
    void shouldBuyWhenTheMarketOffersBelowItsEstimateByMoreThanTheThreshold() {
        final ValueAgent agent = agent(0.0);
        observe(agent, 110.0, SECOND);

        // Ask 106 is 4 below the estimate; the threshold is 3.
        wake(agent, 104, 106);

        final Order order = connector.orders().get(0);
        assertThat(order.side()).isEqualTo(Side.BUY);
        assertThat(order.limitPriceTicks()).isEqualTo(106L);
        assertThat(order.quantity()).isEqualTo(ORDER_SIZE);
        assertThat(order.tif()).isEqualTo(TimeInForce.IMMEDIATE_OR_CANCEL);
        assertThat(agent.ordersSent()).isEqualTo(1L);
    }

    @Test
    void shouldSellWhenTheMarketBidsAboveItsEstimateByMoreThanTheThreshold() {
        final ValueAgent agent = agent(0.0);
        observe(agent, 110.0, SECOND);

        wake(agent, 114, 116);

        final Order order = connector.orders().get(0);
        assertThat(order.side()).isEqualTo(Side.SELL);
        assertThat(order.limitPriceTicks()).isEqualTo(114L);
    }

    @Test
    void shouldNotTradeWhileTheMarketIsWithinTheThreshold() {
        final ValueAgent agent = agent(0.0);
        observe(agent, 110.0, SECOND);

        // Ask exactly 3 below and bid exactly 3 above: at the threshold, not beyond it.
        wake(agent, 105, 107);
        wake(agent, 113, 115);
        wake(agent, 109, 111);

        assertThat(connector.orders()).isEmpty();
    }

    @Test
    void shouldNotTradeBeforeItHasObservedAnything() {
        final ValueAgent agent = agent(0.0);

        // Far below the process mean, which is all the agent knows so far.
        wake(agent, 50, 52);

        assertThat(connector.orders()).isEmpty();
        assertThat(kernel.wakeupDelays()).as("the arrival process continues").hasSize(1);
    }

    @Test
    void shouldStayWithinItsPositionLimitCountingOrdersInFlight() {
        final ValueAgent agent = agent(0.0);
        observe(agent, 110.0, SECOND);

        wake(agent, 98, 100);
        wake(agent, 98, 100);
        wake(agent, 98, 100);

        assertThat(connector.orders()).as("two orders of 10 reach the limit of 20").hasSize(2);
    }

    @Test
    void shouldTradeBackWhenItsEstimateFallsBelowTheMarket() {
        final ValueAgent agent = agent(0.0);
        observe(agent, 110.0, SECOND);
        wake(agent, 98, 100);
        agent.onExecutionReport(Events.fill(connector.last().id(), Side.BUY, ORDER_SIZE, 100, ORDER_SIZE, 0));
        assertThat(agent.position(0)).isEqualTo(ORDER_SIZE);

        // The value turns out to be much lower than the market now bids.
        observe(agent, 90.0, 2 * SECOND);
        wake(agent, 98, 100);

        assertThat(connector.last().order().side()).isEqualTo(Side.SELL);
        assertThat(connector.last().order().limitPriceTicks()).isEqualTo(98L);
    }

    @Test
    void shouldNotTradeWhileConnectorIsNotReady() {
        final ValueAgent agent = agent(0.0);
        observe(agent, 110.0, SECOND);
        connector.setState(MarketConnectorState.DEGRADED);

        wake(agent, 98, 100);

        assertThat(agent.sendFailures()).isZero();
        assertThat(agent.ordersSent()).isZero();
    }

    // ---- helpers -----------------------------------------------------------

    private ValueAgent agent(final double observationNoise) {
        final ValueAgent agent = new ValueAgent(new AgentId("VALUE"), connector, Events.AAPL,
                new Random(3L), 10.0,
                new ValueAgent.Parameters(MEAN, REVERSION, VOLATILITY, observationNoise, THRESHOLD,
                        ORDER_SIZE, MAX_POSITION, 5));
        AgentDriver.wireKernel(agent, kernel);
        return agent;
    }

    private static void observe(final ValueAgent agent, final double value, final long atNanos) {
        agent.onPrivateSignal(new PrivateSignal(atNanos, PrivateSignal.FUNDAMENTAL_OBSERVATION, Events.AAPL, value));
    }

    /** Show a book and wake the agent once, as its arrival process would. */
    private void wake(final ValueAgent agent, final long bid, final long ask) {
        agent.onMarketData(Events.book(new long[] {bid, 500}, new long[] {ask, 500}));
        agent.onWakeup(new WakeupContext(kernel, 1L, "arrival"));
    }
}

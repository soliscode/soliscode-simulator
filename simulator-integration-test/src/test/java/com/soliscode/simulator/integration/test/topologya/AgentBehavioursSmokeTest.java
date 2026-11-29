/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agents.core.MarketMakerAgent;
import com.soliscode.simulator.agents.core.MomentumAgent;
import com.soliscode.simulator.agents.core.NoiseAgent;
import com.soliscode.simulator.agents.core.TradingAgent;
import com.soliscode.simulator.app.LocalScenario;
import com.soliscode.simulator.config.KindParameters;
import com.soliscode.simulator.config.Scenario;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Agent behaviours smoke (F-005 / T-0031). The first run in which
 * agents make a market between themselves: a {@link MarketMakerAgent}
 * quotes both sides, a {@link NoiseAgent} hits those quotes with market
 * orders in random directions, and a {@link MomentumAgent} trades on
 * the price moves that result. Each is in its own firm, on its own
 * pair of FIX sessions, against the embedded market. The agents and
 * their settings come from {@code scenarios/agent-behaviours.yaml}
 * (F-007); the test constructs none of them.
 *
 * <p>The test asserts that a two-sided book forms, that trades occur,
 * and that the agents' own books are right: each agent's tracked
 * position equals what the market reported to it — totalled
 * independently by {@link FillLedger} — and the positions of all three
 * net to zero, as they must when every trade has two sides.
 */
final class AgentBehavioursSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(AgentBehavioursSmokeTest.class);

    private static final String SCENARIO = "scenarios/agent-behaviours.yaml";
    private static final long RUN_NANOS = TimeUnit.SECONDS.toNanos(6);
    private static final long STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    @Nullable private TopologyAFixture fixture;

    @BeforeEach
    void start() {
        fixture = TopologyAFixture.start();
    }

    @AfterEach
    void stop() {
        final TopologyAFixture f = fixture;
        if (f == null) {
            return;
        }
        try {
            assertThat(f.inboundDecodeFailures()).as("inbound messages that failed to decode").isZero();
        } finally {
            f.close();
        }
    }

    @Test
    void marketMakerMomentumAndNoiseAgentsTradeAndKeepTheirBooksStraight() {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();

        final LocalScenario scenario = f.assemble(SCENARIO);
        final MarketMakerAgent maker = scenario.agent("market_maker", 0, MarketMakerAgent.class);
        final MomentumAgent momentum = scenario.agent("momentum", 0, MomentumAgent.class);
        final NoiseAgent noise = scenario.agent("noise", 0, NoiseAgent.class);
        final Scenario.PopulationSpec momentumPopulation = scenario.scenario().population("momentum");
        final long momentumMaxPosition = ((KindParameters.Momentum) momentumPopulation.parameters())
                .instrument(momentumPopulation.instruments().get(0)).maxPosition();

        // The maker first, so there are quotes for the takers to trade against: working as the market says,
        // since the agent's own record of its orders is its handlers'.
        final FillLedger ledger = f.ledger();
        f.register(maker);
        Awaitility.await("market maker has a working quote on both sides")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> !ledger.working(maker.id(), Side.BUY).isEmpty()
                        && !ledger.working(maker.id(), Side.SELL).isEmpty()
                        && maker.bestBid(0) != TradingAgent.NO_PRICE
                        && maker.bestAsk(0) != TradingAgent.NO_PRICE);
        assertThat(maker.bestBid(0)).as("a two-sided book: bid below ask").isLessThan(maker.bestAsk(0));

        f.register(momentum);
        f.register(noise);
        f.runPaced(RUN_NANOS, STEP_NANOS);

        // With the scheduler stopped no taker sends anything more. Wait for
        // the reports still in flight: the books are settled when every
        // agent agrees with the ledger.
        Awaitility.await("every agent's position matches what the market reported to it")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> maker.position(0) == ledger.netPosition(maker.id())
                        && momentum.position(0) == ledger.netPosition(momentum.id())
                        && noise.position(0) == ledger.netPosition(noise.id())
                        && maker.position(0) + momentum.position(0) + noise.position(0) == 0L);

        LOG.info("Agent behaviours smoke: fills={} traded={} positions maker={} momentum={} noise={} "
                        + "makerPnl realised={} unrealised={} requotes={} "
                        + "momentum samples={} orders={} noise orders={}",
                ledger.fills(), ledger.tradedQuantity(), maker.position(0), momentum.position(0), noise.position(0),
                maker.realisedPnl(0), maker.unrealisedPnl(0), maker.requotes(),
                momentum.samples(0), momentum.ordersSent(), noise.submittedOrders());

        assertThat(ledger.fills()).as("fill reports delivered").isPositive();
        assertThat(noise.receivedTrades()).as("noise agent's market orders traded").isPositive();
        assertThat(maker.boughtQuantity(0) + maker.soldQuantity(0)).as("market maker's quotes were hit").isPositive();
        assertThat(momentum.samples(0)).as("momentum agent sampled past its long window").isGreaterThan(8);

        assertThat(maker.position(0)).as("maker position vs ledger").isEqualTo(ledger.netPosition(maker.id()));
        assertThat(momentum.position(0)).as("momentum position vs ledger").isEqualTo(ledger.netPosition(momentum.id()));
        assertThat(noise.position(0)).as("noise position vs ledger").isEqualTo(ledger.netPosition(noise.id()));
        assertThat(maker.position(0) + momentum.position(0) + noise.position(0))
                .as("positions across all agents net to zero").isZero();

        assertThat(Math.abs(momentum.position(0)))
                .as("momentum agent stayed within its position limit").isLessThanOrEqualTo(momentumMaxPosition);

        for (final TradingAgent agent : List.of(maker, momentum, noise)) {
            assertThat(agent.position(0))
                    .as("%s: position is bought less sold", agent.id())
                    .isEqualTo(agent.boughtQuantity(0) - agent.soldQuantity(0));
            assertThat(agent.untrackedFills()).as("%s: fills for orders it was not tracking", agent.id()).isZero();
            assertThat(agent.duplicateFillReports()).as("%s: duplicate fill reports", agent.id()).isZero();
        }
    }
}

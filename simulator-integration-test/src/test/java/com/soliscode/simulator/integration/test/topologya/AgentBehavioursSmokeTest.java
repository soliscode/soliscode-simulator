package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agents.core.MarketMakerAgent;
import com.soliscode.simulator.agents.core.MomentumAgent;
import com.soliscode.simulator.agents.core.NoiseAgent;
import com.soliscode.simulator.agents.core.TradingAgent;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Agent behaviours smoke (F-005 / T-0031). The first run in which
 * agents make a market between themselves: a {@link MarketMakerAgent}
 * quotes both sides, a {@link NoiseAgent} hits those quotes with market
 * orders in random directions, and a {@link MomentumAgent} trades on
 * the price moves that result. Each is in its own firm, on its own
 * pair of FIX sessions, against the embedded market.
 *
 * <p>The test asserts that a two-sided book forms, that trades occur,
 * and that the agents' own books are right: each agent's tracked
 * position equals what the market reported to it — totalled
 * independently by {@link FillLedger} — and the positions of all three
 * net to zero, as they must when every trade has two sides.
 */
final class AgentBehavioursSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(AgentBehavioursSmokeTest.class);

    private static final String INSTRUMENT = TopologyAFixture.INSTRUMENT;
    private static final long REFERENCE_PRICE_TICKS = 100L;
    private static final long RUN_NANOS = TimeUnit.SECONDS.toNanos(6);
    private static final long STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final double TAKER_ARRIVALS_PER_SECOND = 10.0;
    private static final long MOMENTUM_MAX_POSITION = 300L;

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

        final MarketMakerAgent maker = new MarketMakerAgent(
                new AgentId(TopologyAFixture.AGENT1_ID), f.connector1(), List.of(INSTRUMENT),
                new MarketMakerAgent.Parameters(
                        REFERENCE_PRICE_TICKS,
                        /* halfSpreadTicks */ 2L,
                        /* quoteSize */ 100L,
                        /* skewLotSize */ 100L,
                        /* skewTicksPerLot */ 1L,
                        /* maxSkewTicks */ 5L,
                        /* maxPosition */ 1_000L,
                        /* requoteIntervalNanos */ TimeUnit.MILLISECONDS.toNanos(100),
                        /* marketDataDepth */ 5));
        final MomentumAgent momentum = new MomentumAgent(
                new AgentId(TopologyAFixture.AGENT2_ID), f.connector2(), List.of(INSTRUMENT),
                new Random(11L), TAKER_ARRIVALS_PER_SECOND,
                new MomentumAgent.Parameters(
                        /* shortWindow */ 3, /* longWindow */ 8,
                        /* orderSize */ 30L, MOMENTUM_MAX_POSITION, /* marketDataDepth */ 5));
        final NoiseAgent noise = NoiseAgent.withMarketOrders(
                new AgentId(TopologyAFixture.AGENT3_ID), f.connector3(), new Random(23L),
                TAKER_ARRIVALS_PER_SECOND, /* stopAfterWakeups */ 0L, INSTRUMENT, /* quantity */ 40L, null);

        // The maker first, so there are quotes for the takers to trade against.
        f.register(maker);
        Awaitility.await("market maker has a working quote on both sides")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> maker.bidQuote(0) != null && maker.askQuote(0) != null
                        && maker.bestBid(0) != TradingAgent.NO_PRICE
                        && maker.bestAsk(0) != TradingAgent.NO_PRICE);
        assertThat(maker.bestBid(0)).as("a two-sided book: bid below ask").isLessThan(maker.bestAsk(0));

        f.register(momentum);
        f.register(noise);
        f.runPaced(RUN_NANOS, STEP_NANOS);

        // With the scheduler stopped no taker sends anything more. Wait for
        // the reports still in flight: the books are settled when every
        // agent agrees with the ledger.
        final FillLedger ledger = f.ledger();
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
                .as("momentum agent stayed within its position limit").isLessThanOrEqualTo(MOMENTUM_MAX_POSITION);

        for (final TradingAgent agent : List.of(maker, momentum, noise)) {
            assertThat(agent.position(0))
                    .as("%s: position is bought less sold", agent.id())
                    .isEqualTo(agent.boughtQuantity(0) - agent.soldQuantity(0));
            assertThat(agent.untrackedFills()).as("%s: fills for orders it was not tracking", agent.id()).isZero();
            assertThat(agent.duplicateFillReports()).as("%s: duplicate fill reports", agent.id()).isZero();
        }
    }
}

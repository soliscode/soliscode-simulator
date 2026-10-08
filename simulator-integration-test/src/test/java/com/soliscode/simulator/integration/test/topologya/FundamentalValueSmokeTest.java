package com.soliscode.simulator.integration.test.topologya;

import java.util.ArrayList;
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
import com.soliscode.simulator.agents.core.OpenOrder;
import com.soliscode.simulator.agents.core.TradingAgent;
import com.soliscode.simulator.agents.core.ValueAgent;
import com.soliscode.simulator.controller.FundamentalEngine;
import com.soliscode.simulator.controller.FundamentalParameters;
import com.soliscode.simulator.controller.SimulationClock;
import com.soliscode.simulator.kernel.DefaultScheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Fundamental value smoke (F-006 / T-0032): price discovery. The
 * market opens around one price while the instrument's fundamental
 * value sits well above it. Two {@link ValueAgent}s receive private
 * noisy observations of that value from the {@link FundamentalEngine}
 * and buy while the market offers below what they believe; a {@link
 * MarketMakerAgent}, which knows nothing of the fundamental, follows
 * the trades.
 *
 * <p>The test asserts that the market price climbs to the fundamental
 * value and then stays near it, and that the agents' books are right:
 * each position matches the {@link FillLedger} and all net to zero.
 */
final class FundamentalValueSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(FundamentalValueSmokeTest.class);

    private static final String INSTRUMENT = TopologyAFixture.INSTRUMENT;
    private static final long OPENING_PRICE_TICKS = 100L;
    private static final double FUNDAMENTAL_MEAN = 130.0;
    private static final double REVERSION_PER_SECOND = 0.5;
    private static final double VOLATILITY = 1.0;
    private static final double THRESHOLD_TICKS = 2.0;
    private static final double OBSERVATIONS_PER_SECOND = 5.0;
    private static final double ARRIVALS_PER_SECOND = 10.0;

    private static final long STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final long SAMPLE_EVERY_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final int SAMPLES = 24;
    /// Samples from this one on must show the market settled at the fundamental.
    private static final int SETTLED_FROM_SAMPLE = 14;
    /// How far the market mid may sit from the fundamental once settled. The value
    /// agents stop trading within their threshold of their own noisy estimates, the
    /// maker's quotes are a half spread either side of the last trade, and the
    /// fundamental itself keeps moving.
    private static final double SETTLED_TOLERANCE_TICKS = 8.0;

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
    void valueAgentsTradeTheMarketToTheFundamentalValue() {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();

        final FundamentalEngine engine = new FundamentalEngine(
                clockOver(f.scheduler()), f.ledger(), new Random(2026L));
        engine.addInstrument(INSTRUMENT,
                FundamentalParameters.price(FUNDAMENTAL_MEAN, REVERSION_PER_SECOND, VOLATILITY));

        final MarketMakerAgent maker = new MarketMakerAgent(
                new AgentId(TopologyAFixture.AGENT1_ID), f.connector1(), List.of(INSTRUMENT),
                new MarketMakerAgent.Parameters(
                        OPENING_PRICE_TICKS,
                        /* halfSpreadTicks */ 2L,
                        /* quoteSize */ 100L,
                        /* skewLotSize */ 100L,
                        /* skewTicksPerLot */ 1L,
                        /* maxSkewTicks */ 5L,
                        /* maxPosition */ 5_000L,
                        /* requoteIntervalNanos */ TimeUnit.MILLISECONDS.toNanos(100),
                        /* marketDataDepth */ 5));
        final ValueAgent sharper = valueAgent(TopologyAFixture.AGENT2_ID, f, /* observationNoise */ 2.0, 31L);
        final ValueAgent duller = valueAgent(TopologyAFixture.AGENT3_ID, f, /* observationNoise */ 4.0, 37L);

        f.register(maker);
        Awaitility.await("market maker is quoting both sides around the opening price")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> maker.bestBid(0) != TradingAgent.NO_PRICE && maker.bestAsk(0) != TradingAgent.NO_PRICE);
        final double openingMid = mid(maker);
        assertThat(openingMid).as("market opens at its own price, far from the fundamental")
                .isCloseTo(OPENING_PRICE_TICKS, within(2.0));

        f.register(sharper);
        f.register(duller);
        engine.subscribe(sharper.id(), INSTRUMENT, 2.0, OBSERVATIONS_PER_SECOND);
        engine.subscribe(duller.id(), INSTRUMENT, 4.0, OBSERVATIONS_PER_SECOND);

        final List<Double> gaps = new ArrayList<>();
        final StringBuilder path = new StringBuilder();
        for (int sample = 0; sample < SAMPLES; sample++) {
            f.runPaced(SAMPLE_EVERY_NANOS, STEP_NANOS);
            final double fundamental = engine.value(INSTRUMENT);
            final double market = mid(maker);
            gaps.add(market - fundamental);
            path.append(String.format(" %.1f/%.1f", market, fundamental));
        }
        engine.stop();
        LOG.info("Fundamental value smoke: market/fundamental every 0.5 s:{}", path);

        // Settle the books before reading them.
        final FillLedger ledger = f.ledger();
        Awaitility.await("every agent's position matches what the market reported to it")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> maker.position(0) == ledger.netPosition(maker.id())
                        && sharper.position(0) == ledger.netPosition(sharper.id())
                        && duller.position(0) == ledger.netPosition(duller.id())
                        && maker.position(0) + sharper.position(0) + duller.position(0) == 0L);

        LOG.info("Fundamental value smoke: fills={} positions maker={} sharper={} duller={} "
                        + "estimates sharper={} duller={} observations={} maker pnl realised={} unrealised={}",
                ledger.fills(), maker.position(0), sharper.position(0), duller.position(0),
                String.format("%.1f", sharper.estimate(0)), String.format("%.1f", duller.estimate(0)),
                engine.observationsDelivered(), maker.realisedPnl(0), maker.unrealisedPnl(0));

        LOG.info("Fundamental value smoke: book {}/{} maker bid={} ask={} untrackedReports={} goneAtMarket={} "
                        + "sendFailures={} openOrders={} stranded={}",
                maker.bestBid(0), maker.bestAsk(0), describe(maker.bidQuote(0)), describe(maker.askQuote(0)),
                maker.untrackedReports(), maker.ordersGoneAtMarket(), maker.sendFailures(), maker.openOrderCount(),
                maker.strandedOrderCount());

        // The value agents were told what the instrument is worth, privately and noisily.
        assertThat(sharper.observations(0)).as("observations delivered to the sharper agent").isPositive();
        assertThat(duller.observations(0)).as("observations delivered to the duller agent").isPositive();
        assertThat(sharper.estimate(0)).isCloseTo(engine.value(INSTRUMENT), within(6.0));

        // They bought, and the price went to the fundamental and stayed.
        assertThat(sharper.boughtQuantity(0) + duller.boughtQuantity(0)).as("value agents bought").isPositive();
        assertThat(gaps.get(0)).as("the market starts well below the fundamental").isLessThan(-SETTLED_TOLERANCE_TICKS);
        for (int sample = SETTLED_FROM_SAMPLE; sample < SAMPLES; sample++) {
            assertThat(Math.abs(gaps.get(sample)))
                    .as("gap between market and fundamental at sample %d of:%s", sample, path)
                    .isLessThanOrEqualTo(SETTLED_TOLERANCE_TICKS);
        }

        // And everyone's books are right.
        assertThat(maker.position(0) + sharper.position(0) + duller.position(0))
                .as("positions across all agents net to zero").isZero();
        for (final TradingAgent agent : List.of(maker, sharper, duller)) {
            assertThat(agent.position(0)).as("%s: position vs ledger", agent.id())
                    .isEqualTo(ledger.netPosition(agent.id()));
            assertThat(agent.untrackedFills()).as("%s: fills for orders it was not tracking", agent.id()).isZero();
        }
    }

    private static ValueAgent valueAgent(final String id, final TopologyAFixture f,
                                         final double observationNoise, final long seed) {
        final boolean second = TopologyAFixture.AGENT2_ID.equals(id);
        return new ValueAgent(new AgentId(id), second ? f.connector2() : f.connector3(), List.of(INSTRUMENT),
                new Random(seed), ARRIVALS_PER_SECOND,
                new ValueAgent.Parameters(FUNDAMENTAL_MEAN, REVERSION_PER_SECOND, VOLATILITY, observationNoise,
                        THRESHOLD_TICKS, /* orderSize */ 40L, /* maxPosition */ 2_000L, /* marketDataDepth */ 5));
    }

    private static String describe(final @Nullable OpenOrder order) {
        return order == null ? "none"
                : order.clOrdId() + "@" + order.priceTicks() + " leaves=" + order.leavesQty()
                        + (order.hasPendingRequest() ? " (busy)" : "");
    }

    private static double mid(final TradingAgent agent) {
        return agent.markTimesTwo(0) / 2.0;
    }

    /** The controller's clock in a single process: the kernel's scheduler. */
    private static SimulationClock clockOver(final DefaultScheduler scheduler) {
        return new SimulationClock() {
            @Override
            public long currentTime() {
                return scheduler.currentTime();
            }

            @Override
            public void scheduleAt(final long whenNanos, final Runnable task) {
                scheduler.scheduleAt(whenNanos, task);
            }
        };
    }
}

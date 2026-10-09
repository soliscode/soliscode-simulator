package com.soliscode.simulator.integration.test.topologya;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agents.core.MarketMakerAgent;
import com.soliscode.simulator.agents.core.OpenOrder;
import com.soliscode.simulator.agents.core.TradingAgent;
import com.soliscode.simulator.agents.core.ValueAgent;
import com.soliscode.simulator.app.LocalScenario;
import com.soliscode.simulator.controller.FundamentalEngine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Fundamental value smoke (F-006 / T-0032): price discovery. The
 * market opens around one price while the instrument's fundamental
 * value sits well above it. Two {@link ValueAgent}s receive private
 * noisy observations of that value from the {@link FundamentalEngine}
 * and buy while the market offers below what they believe; a {@link
 * MarketMakerAgent}, which knows nothing of the fundamental, follows
 * the trades. The engine, the agents, and every setting come from
 * {@code scenarios/price-discovery.yaml} (F-007).
 *
 * <p>The test asserts that the market price climbs to the fundamental
 * value and then stays near it, and that the agents' books are right:
 * each position matches the {@link FillLedger} and all net to zero.
 */
final class FundamentalValueSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(FundamentalValueSmokeTest.class);

    private static final String INSTRUMENT = TopologyAFixture.INSTRUMENT;
    private static final String SCENARIO = "scenarios/price-discovery.yaml";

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

        final LocalScenario scenario = f.assemble(SCENARIO);
        final FundamentalEngine engine = scenario.fundamentals();
        final MarketMakerAgent maker = scenario.agent("market_maker", 0, MarketMakerAgent.class);
        final ValueAgent sharper = scenario.agent("sharper", 0, ValueAgent.class);
        final ValueAgent duller = scenario.agent("duller", 0, ValueAgent.class);
        final long openingPriceTicks = scenario.scenario().instrument(INSTRUMENT).startingPriceTicks();

        f.register(maker);
        Awaitility.await("market maker is quoting both sides around the opening price")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> maker.bestBid(0) != TradingAgent.NO_PRICE && maker.bestAsk(0) != TradingAgent.NO_PRICE);
        final double openingMid = mid(maker);
        assertThat(openingMid).as("market opens at its own price, far from the fundamental")
                .isCloseTo(openingPriceTicks, within(2.0));

        f.register(sharper);
        f.register(duller);
        assertThat(scenario.startObservations()).as("observation subscriptions").isEqualTo(2);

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

    private static String describe(final @Nullable OpenOrder order) {
        return order == null ? "none"
                : order.clOrdId() + "@" + order.priceTicks() + " leaves=" + order.leavesQty()
                        + (order.hasPendingRequest() ? " (busy)" : "");
    }

    private static double mid(final TradingAgent agent) {
        return agent.markTimesTwo(0) / 2.0;
    }
}

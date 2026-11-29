/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agents.core.MarketMakerAgent;
import com.soliscode.simulator.agents.core.TradingAgent;
import com.soliscode.simulator.agents.core.ValueAgent;
import com.soliscode.simulator.app.LocalScenario;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap;
import com.soliscode.simulator.connector.SubscriptionRequestMode;
import com.soliscode.simulator.controller.FundamentalEngine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Two-instrument smoke (F-005 / F-006, T-0033): the same three agents
 * trade two instruments whose fundamental values sit at very different
 * levels. One market opens below its fundamental and one above. A
 * {@link MarketMakerAgent} quotes each around that instrument's own
 * opening price, and two {@link ValueAgent}s, told privately and
 * noisily what each instrument is worth, buy the one and sell the
 * other. Everything is built from {@code scenarios/two-instruments.yaml}
 * (F-007), which gives each instrument its own starting price.
 *
 * <p>The test asserts that each market settles at its own fundamental
 * (the median of the later samples is close to it and none is far from
 * it), and that every agent's position in each instrument matches the
 * {@link FillLedger}.
 */
final class TwoInstrumentSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(TwoInstrumentSmokeTest.class);

    private static final List<String> INSTRUMENTS =
            List.of(TopologyAFixture.INSTRUMENT, TopologyAFixture.SECOND_INSTRUMENT);
    private static final String SCENARIO = "scenarios/two-instruments.yaml";
    /// The starting price the scenario file gives each instrument. The first is
    /// cheap there against its fundamental value, the second dear.
    private static final long[] OPENING_PRICE_TICKS = {100L, 400L};

    private static final long STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final long SAMPLE_EVERY_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final int SAMPLES = 24;
    /// Samples from this one on must show both markets settled.
    private static final int SETTLED_FROM_SAMPLE = 14;
    /// How far a market's mid may sit from its fundamental once settled, as in the
    /// single-instrument smoke. It is asked of the median of the settled samples, so that no
    /// one sample decides the test.
    private static final double SETTLED_TOLERANCE_TICKS = 8.0;
    /// How far any one settled sample may be from the fundamental. A market that leaves and
    /// does not come back fails on the median, one that runs away fails here.
    private static final double STRAY_SAMPLE_LIMIT_TICKS = 16.0;

    @Nullable private TopologyAFixture fixture;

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

    /**
     * Run once for each way a two-instrument subscription can be put on
     * the wire: a request per instrument, and one request naming both
     * (F-003 R-07). The second depends on the market serving every
     * symbol of a request.
     */
    @ParameterizedTest
    @EnumSource(SubscriptionRequestMode.class)
    void eachMarketSettlesAtItsOwnFundamentalValue(final SubscriptionRequestMode requestMode) {
        final TopologyAFixture f = TopologyAFixture.start(
                ArtioConnectorBootstrap.BootstrapConfig.defaults().withSubscriptionRequestMode(requestMode));
        fixture = f;

        final LocalScenario scenario = f.assemble(SCENARIO);
        final FundamentalEngine engine = scenario.fundamentals();
        final MarketMakerAgent maker = scenario.agent("market_maker", 0, MarketMakerAgent.class);
        final ValueAgent sharper = scenario.agent("sharper", 0, ValueAgent.class);
        final ValueAgent duller = scenario.agent("duller", 0, ValueAgent.class);
        assertThat(maker.instrument(0)).isEqualTo(INSTRUMENTS.get(0));
        assertThat(maker.instrument(1)).isEqualTo(INSTRUMENTS.get(1));

        f.register(maker);
        Awaitility.await("market maker is quoting both sides of both instruments")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> isQuoted(maker, 0) && isQuoted(maker, 1));
        for (int i = 0; i < INSTRUMENTS.size(); i++) {
            assertThat(scenario.scenario().instrument(INSTRUMENTS.get(i)).startingPriceTicks())
                    .isEqualTo(OPENING_PRICE_TICKS[i]);
            assertThat(mid(maker, i)).as("%s opens at its own configured price", INSTRUMENTS.get(i))
                    .isCloseTo(OPENING_PRICE_TICKS[i], within(2.0));
        }

        f.register(sharper);
        f.register(duller);
        assertThat(scenario.startObservations()).as("observation subscriptions").isEqualTo(4);

        final double[][] gaps = new double[INSTRUMENTS.size()][SAMPLES];
        final StringBuilder[] paths = {new StringBuilder(), new StringBuilder()};
        final StringBuilder[] details = {new StringBuilder(), new StringBuilder()};
        for (int sample = 0; sample < SAMPLES; sample++) {
            f.runPaced(SAMPLE_EVERY_NANOS, STEP_NANOS);
            for (int i = 0; i < INSTRUMENTS.size(); i++) {
                final double fundamental = engine.value(INSTRUMENTS.get(i));
                final double market = mid(maker, i);
                gaps[i][sample] = market - fundamental;
                paths[i].append(String.format(" %.1f/%.1f", market, fundamental));
                // What the maker was doing at this sample, for when a run goes wrong: its position, the book
                // as it sees it, and the last trade. Not its fair value, which reads its working orders, and
                // those are its handlers' (T-0155).
                details[i].append(String.format(" [%d pos=%d book=%d/%d last=%d]", sample,
                        maker.position(i), maker.bestBid(i), maker.bestAsk(i), maker.lastTradePrice(i)));
            }
        }
        engine.stop();
        for (int i = 0; i < INSTRUMENTS.size(); i++) {
            LOG.info("Two-instrument smoke: {} market/fundamental every 0.5 s:{}", INSTRUMENTS.get(i), paths[i]);
            LOG.info("Two-instrument smoke: {} maker detail:{}", INSTRUMENTS.get(i), details[i]);
        }

        // Settle the books before reading them.
        final FillLedger ledger = f.ledger();
        final List<TradingAgent> agents = List.of(maker, sharper, duller);
        Awaitility.await("every agent's position in each instrument matches what the market reported to it")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> booksAgree(agents, ledger));
        LOG.info("Two-instrument smoke: fills={} positions maker={}/{} sharper={}/{} duller={}/{} "
                        + "estimates sharper={}/{} observations={}",
                ledger.fills(), maker.position(0), maker.position(1), sharper.position(0), sharper.position(1),
                duller.position(0), duller.position(1),
                String.format("%.1f", sharper.estimate(0)), String.format("%.1f", sharper.estimate(1)),
                engine.observationsDelivered());

        // The value agents learned what each instrument is worth, and traded each the right way.
        for (int i = 0; i < INSTRUMENTS.size(); i++) {
            assertThat(sharper.observations(i)).as("observations of %s", INSTRUMENTS.get(i)).isPositive();
            assertThat(sharper.estimate(i)).as("estimate of %s", INSTRUMENTS.get(i))
                    .isCloseTo(engine.value(INSTRUMENTS.get(i)), within(6.0));
        }
        assertThat(sharper.boughtQuantity(0) + duller.boughtQuantity(0))
                .as("value agents bought the instrument that opened cheap").isPositive();
        assertThat(sharper.soldQuantity(1) + duller.soldQuantity(1))
                .as("value agents sold the instrument that opened dear").isPositive();

        // Each market went to its own fundamental and stayed.
        assertThat(gaps[0][0]).as("the first market starts well below its fundamental")
                .isLessThan(-SETTLED_TOLERANCE_TICKS);
        assertThat(gaps[1][0]).as("the second market starts well above its fundamental")
                .isGreaterThan(SETTLED_TOLERANCE_TICKS);
        for (int i = 0; i < INSTRUMENTS.size(); i++) {
            final double[] settled = new double[SAMPLES - SETTLED_FROM_SAMPLE];
            for (int sample = SETTLED_FROM_SAMPLE; sample < SAMPLES; sample++) {
                settled[sample - SETTLED_FROM_SAMPLE] = Math.abs(gaps[i][sample]);
                assertThat(Math.abs(gaps[i][sample]))
                        .as("%s: gap between market and fundamental at sample %d of:%s",
                                INSTRUMENTS.get(i), sample, paths[i])
                        .isLessThanOrEqualTo(STRAY_SAMPLE_LIMIT_TICKS);
            }
            assertThat(median(settled))
                    .as("%s: median gap between market and fundamental from sample %d on, of:%s",
                            INSTRUMENTS.get(i), SETTLED_FROM_SAMPLE, paths[i])
                    .isLessThanOrEqualTo(SETTLED_TOLERANCE_TICKS);
        }
        assertThat(mid(maker, 1) - mid(maker, 0)).as("the two markets are at different levels")
                .isGreaterThan(200.0);

        // And everyone's books are right, instrument by instrument.
        for (int i = 0; i < INSTRUMENTS.size(); i++) {
            assertThat(maker.position(i) + sharper.position(i) + duller.position(i))
                    .as("%s: positions across all agents net to zero", INSTRUMENTS.get(i)).isZero();
            for (final TradingAgent agent : agents) {
                assertThat(agent.position(i)).as("%s: position in %s vs ledger", agent.id(), INSTRUMENTS.get(i))
                        .isEqualTo(ledger.netPosition(agent.id(), INSTRUMENTS.get(i)));
            }
        }
        for (final TradingAgent agent : agents) {
            assertThat(agent.untrackedFills()).as("%s: fills for orders it was not tracking", agent.id()).isZero();
        }
    }

    private static boolean booksAgree(final List<TradingAgent> agents, final FillLedger ledger) {
        for (int i = 0; i < INSTRUMENTS.size(); i++) {
            long net = 0L;
            for (final TradingAgent agent : agents) {
                if (agent.position(i) != ledger.netPosition(agent.id(), INSTRUMENTS.get(i))) {
                    return false;
                }
                net += agent.position(i);
            }
            if (net != 0L) {
                return false;
            }
        }
        return true;
    }

    private static double median(final double[] values) {
        final double[] sorted = values.clone();
        Arrays.sort(sorted);
        final int middle = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[middle] : (sorted[middle - 1] + sorted[middle]) / 2.0;
    }

    private static boolean isQuoted(final TradingAgent agent, final int instrument) {
        return agent.bestBid(instrument) != TradingAgent.NO_PRICE
                && agent.bestAsk(instrument) != TradingAgent.NO_PRICE;
    }

    private static double mid(final TradingAgent agent, final int instrument) {
        return agent.markTimesTwo(instrument) / 2.0;
    }
}

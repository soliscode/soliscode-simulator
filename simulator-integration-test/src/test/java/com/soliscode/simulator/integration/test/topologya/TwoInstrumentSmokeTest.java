package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.Map;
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
import com.soliscode.simulator.agents.core.TradingAgent;
import com.soliscode.simulator.agents.core.ValueAgent;
import com.soliscode.simulator.connector.ArtioMarketConnector;
import com.soliscode.simulator.controller.FundamentalEngine;
import com.soliscode.simulator.controller.FundamentalParameters;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Two-instrument smoke (F-005 / F-006, T-0033): the same three agents
 * trade two instruments whose fundamental values sit at very different
 * levels. One market opens below its fundamental and one above. A
 * {@link MarketMakerAgent} quotes each around that instrument's own
 * opening price, and two {@link ValueAgent}s, told privately and
 * noisily what each instrument is worth, buy the one and sell the
 * other.
 *
 * <p>The test asserts that each market settles at its own fundamental,
 * and that every agent's position in each instrument matches the
 * {@link FillLedger}.
 */
final class TwoInstrumentSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(TwoInstrumentSmokeTest.class);

    private static final List<String> INSTRUMENTS =
            List.of(TopologyAFixture.INSTRUMENT, TopologyAFixture.SECOND_INSTRUMENT);
    /// Where the maker opens each market, and where each instrument's value really sits:
    /// the first instrument is cheap at its opening price, the second dear.
    private static final long[] OPENING_PRICE_TICKS = {100L, 400L};
    private static final double[] FUNDAMENTAL_MEAN = {130.0, 370.0};
    private static final double REVERSION_PER_SECOND = 0.5;
    private static final double VOLATILITY = 1.0;
    private static final double THRESHOLD_TICKS = 2.0;
    private static final double OBSERVATIONS_PER_SECOND = 5.0;
    private static final double ARRIVALS_PER_SECOND = 10.0;

    private static final long STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final long SAMPLE_EVERY_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final int SAMPLES = 24;
    /// Samples from this one on must show both markets settled.
    private static final int SETTLED_FROM_SAMPLE = 14;
    /// How far a market's mid may sit from its fundamental once settled, as in the
    /// single-instrument smoke.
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
    void eachMarketSettlesAtItsOwnFundamentalValue() {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();

        final FundamentalEngine engine = new FundamentalEngine(f.clock(), f.ledger(), new Random(2026L));
        for (int i = 0; i < INSTRUMENTS.size(); i++) {
            engine.addInstrument(INSTRUMENTS.get(i),
                    FundamentalParameters.price(FUNDAMENTAL_MEAN[i], REVERSION_PER_SECOND, VOLATILITY));
        }

        final MarketMakerAgent.Parameters quoting = new MarketMakerAgent.Parameters(
                OPENING_PRICE_TICKS[0],
                /* halfSpreadTicks */ 2L,
                /* quoteSize */ 100L,
                /* skewLotSize */ 100L,
                /* skewTicksPerLot */ 1L,
                /* maxSkewTicks */ 5L,
                /* maxPosition */ 5_000L,
                /* requoteIntervalNanos */ TimeUnit.MILLISECONDS.toNanos(100),
                /* marketDataDepth */ 5);
        final MarketMakerAgent maker = new MarketMakerAgent(
                new AgentId(TopologyAFixture.AGENT1_ID), f.connector1(), INSTRUMENTS,
                Map.of(INSTRUMENTS.get(0), quoting,
                        INSTRUMENTS.get(1), quoting.withReferencePriceTicks(OPENING_PRICE_TICKS[1])));
        final ValueAgent sharper = valueAgent(TopologyAFixture.AGENT2_ID, f.connector2(), 2.0, 31L);
        final ValueAgent duller = valueAgent(TopologyAFixture.AGENT3_ID, f.connector3(), 4.0, 37L);

        f.register(maker);
        Awaitility.await("market maker is quoting both sides of both instruments")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> isQuoted(maker, 0) && isQuoted(maker, 1));
        for (int i = 0; i < INSTRUMENTS.size(); i++) {
            assertThat(mid(maker, i)).as("%s opens at its own price", INSTRUMENTS.get(i))
                    .isCloseTo(OPENING_PRICE_TICKS[i], within(2.0));
        }

        f.register(sharper);
        f.register(duller);
        for (final String instrument : INSTRUMENTS) {
            engine.subscribe(sharper.id(), instrument, 2.0, OBSERVATIONS_PER_SECOND);
            engine.subscribe(duller.id(), instrument, 4.0, OBSERVATIONS_PER_SECOND);
        }

        final double[][] gaps = new double[INSTRUMENTS.size()][SAMPLES];
        final StringBuilder[] paths = {new StringBuilder(), new StringBuilder()};
        for (int sample = 0; sample < SAMPLES; sample++) {
            f.runPaced(SAMPLE_EVERY_NANOS, STEP_NANOS);
            for (int i = 0; i < INSTRUMENTS.size(); i++) {
                final double fundamental = engine.value(INSTRUMENTS.get(i));
                final double market = mid(maker, i);
                gaps[i][sample] = market - fundamental;
                paths[i].append(String.format(" %.1f/%.1f", market, fundamental));
            }
        }
        engine.stop();
        for (int i = 0; i < INSTRUMENTS.size(); i++) {
            LOG.info("Two-instrument smoke: {} market/fundamental every 0.5 s:{}", INSTRUMENTS.get(i), paths[i]);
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
            for (int sample = SETTLED_FROM_SAMPLE; sample < SAMPLES; sample++) {
                assertThat(Math.abs(gaps[i][sample]))
                        .as("%s: gap between market and fundamental at sample %d of:%s",
                                INSTRUMENTS.get(i), sample, paths[i])
                        .isLessThanOrEqualTo(SETTLED_TOLERANCE_TICKS);
            }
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

    private static ValueAgent valueAgent(final String id, final ArtioMarketConnector connector,
                                         final double observationNoise, final long seed) {
        return new ValueAgent(new AgentId(id), connector, INSTRUMENTS, new Random(seed), ARRIVALS_PER_SECOND,
                Map.of(INSTRUMENTS.get(0), believing(FUNDAMENTAL_MEAN[0], observationNoise),
                        INSTRUMENTS.get(1), believing(FUNDAMENTAL_MEAN[1], observationNoise)));
    }

    private static ValueAgent.Parameters believing(final double mean, final double observationNoise) {
        return new ValueAgent.Parameters(mean, REVERSION_PER_SECOND, VOLATILITY, observationNoise,
                THRESHOLD_TICKS, /* orderSize */ 40L, /* maxPosition */ 2_000L, /* marketDataDepth */ 5);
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

    private static boolean isQuoted(final TradingAgent agent, final int instrument) {
        return agent.bestBid(instrument) != TradingAgent.NO_PRICE
                && agent.bestAsk(instrument) != TradingAgent.NO_PRICE;
    }

    private static double mid(final TradingAgent agent, final int instrument) {
        return agent.markTimesTwo(instrument) / 2.0;
    }
}

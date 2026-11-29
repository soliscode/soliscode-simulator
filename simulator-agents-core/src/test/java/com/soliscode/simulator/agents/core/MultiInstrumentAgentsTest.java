/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * Agents trading two instruments at very different price levels
 * (T-0033): each instrument is quoted, estimated, and traded on its own
 * settings, and an agent cannot be built with an instrument's settings
 * missing.
 */
final class MultiInstrumentAgentsTest {

    private static final long SECOND = 1_000_000_000L;
    private static final List<String> BOTH = List.of(Events.AAPL, Events.MSFT);
    private static final int AAPL = 0;
    private static final int MSFT = 1;

    private static final long AAPL_REFERENCE = 100L;
    private static final long MSFT_REFERENCE = 4_000L;
    private static final long AAPL_HALF_SPREAD = 2L;
    private static final long MSFT_HALF_SPREAD = 25L;
    private static final long AAPL_QUOTE_SIZE = 100L;
    private static final long MSFT_QUOTE_SIZE = 10L;

    private FakeConnector connector;
    private FakeKernel kernel;

    @BeforeEach
    void setUp() {
        connector = new FakeConnector();
        kernel = new FakeKernel();
    }

    // ---- market maker ------------------------------------------------------

    @Test
    void makerShouldQuoteEachInstrumentAroundItsOwnReferencePrice() {
        final MarketMakerAgent maker = maker();

        maker.onStart(new StartContext(kernel));

        assertThat(connector.subscriptions()).hasSize(1);
        assertThat(connector.subscriptions().get(0).instruments()).containsExactly(Events.AAPL, Events.MSFT);
        assertThat(maker.fairValue(AAPL)).isEqualTo(AAPL_REFERENCE);
        assertThat(maker.fairValue(MSFT)).isEqualTo(MSFT_REFERENCE);
        assertThat(prices(Events.AAPL, Side.BUY)).containsExactly(AAPL_REFERENCE - AAPL_HALF_SPREAD);
        assertThat(prices(Events.AAPL, Side.SELL)).containsExactly(AAPL_REFERENCE + AAPL_HALF_SPREAD);
        assertThat(prices(Events.MSFT, Side.BUY)).containsExactly(MSFT_REFERENCE - MSFT_HALF_SPREAD);
        assertThat(prices(Events.MSFT, Side.SELL)).containsExactly(MSFT_REFERENCE + MSFT_HALF_SPREAD);
        assertThat(connector.orders().stream().filter(o -> o.instrument().equals(Events.MSFT)).map(Order::quantity))
                .as("each instrument is quoted in its own size").containsOnly(MSFT_QUOTE_SIZE);
    }

    @Test
    void makerShouldUseTheShortestRequoteIntervalAndTheGreatestDepth() {
        final MarketMakerAgent maker = maker();

        maker.onStart(new StartContext(kernel));

        assertThat(kernel.wakeupDelays()).containsExactly(500_000L);
        assertThat(connector.subscriptions().get(0).depth()).isEqualTo(8);
    }

    @Test
    void makerShouldFollowOneMarketWithoutMovingItsQuotesInTheOther() {
        final MarketMakerAgent maker = maker();
        maker.onStart(new StartContext(kernel));
        connector.clear();

        // Someone else quotes MSFT 4190 / 4210; nothing happens in AAPL.
        maker.onMarketData(Events.bookFor(Events.MSFT,
                new long[] {4_190, 500, 3_975, MSFT_QUOTE_SIZE}, new long[] {4_025, MSFT_QUOTE_SIZE, 4_210, 500}));

        assertThat(maker.fairValue(MSFT)).isEqualTo(4_200L);
        assertThat(maker.fairValue(AAPL)).isEqualTo(AAPL_REFERENCE);
        final List<ReplaceRequest> replaces = connector.replaces();
        assertThat(replaces).hasSize(2);
        assertThat(replaces).allSatisfy(r -> assertThat(r.instrument()).isEqualTo(Events.MSFT));
        assertThat(replaces.get(0).limitPriceTicks())
                .as("the bid follows to one tick below the maker's own MSFT ask, still at 4025").isEqualTo(4_024L);
        assertThat(replaces.get(1).limitPriceTicks()).isEqualTo(4_200L + MSFT_HALF_SPREAD);
    }

    @Test
    void makerShouldSkewAndLimitEachInstrumentOnItsOwnPosition() {
        final MarketMakerAgent maker = maker();
        maker.onStart(new StartContext(kernel));
        final OpenOrder bid = maker.bidQuote(MSFT);
        assertThat(bid).isNotNull();

        // Bought the whole MSFT bid: at MSFT's limit of 10, with one MSFT skew step of 5 ticks.
        maker.onExecutionReport(Events.fillFor(Events.MSFT, bid.clOrdId(), Side.BUY,
                MSFT_QUOTE_SIZE, 3_975, MSFT_QUOTE_SIZE, 0));

        assertThat(maker.position(MSFT)).isEqualTo(MSFT_QUOTE_SIZE);
        assertThat(maker.position(AAPL)).isZero();
        assertThat(maker.bidQuote(MSFT)).as("no MSFT bid at MSFT's long limit").isNull();
        assertThat(maker.bidQuote(AAPL)).as("AAPL is still quoted on both sides").isNotNull();
        final OpenOrder aaplBid = maker.bidQuote(AAPL);
        assertThat(aaplBid).isNotNull();
        assertThat(aaplBid.priceTicks()).as("AAPL quotes are not skewed by the MSFT position")
                .isEqualTo(AAPL_REFERENCE - AAPL_HALF_SPREAD);
        assertThat(connector.last().replace()).isNotNull();
        assertThat(connector.last().replace().instrument()).isEqualTo(Events.MSFT);
        // Fair value is still MSFT's reference price; the ask comes down by MSFT's skew: 4000 + 25 - 5.
        assertThat(connector.last().replace().limitPriceTicks()).isEqualTo(4_020L);
    }

    @Test
    void makerShouldRefuseAnInstrumentWithNoParameters() {
        assertThatThrownBy(() -> new MarketMakerAgent(new AgentId("MM"), connector, BOTH,
                Map.of(Events.AAPL, makerParameters(AAPL_REFERENCE))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MarketMakerAgent")
                .hasMessageContaining(Events.MSFT);
    }

    @Test
    void makerShouldRefuseParametersForAnInstrumentItDoesNotTrade() {
        assertThatThrownBy(() -> new MarketMakerAgent(new AgentId("MM"), connector, List.of(Events.AAPL),
                Map.of(Events.AAPL, makerParameters(AAPL_REFERENCE), "MFST", makerParameters(MSFT_REFERENCE))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MFST");
    }

    // ---- value agent -------------------------------------------------------

    @Test
    void valueAgentShouldStartEachInstrumentFromItsOwnProcess() {
        final ValueAgent agent = valueAgent();

        assertThat(agent.estimate(AAPL)).isEqualTo(100.0);
        assertThat(agent.estimate(MSFT)).isEqualTo(4_000.0);
        // Stationary spread, volatility / sqrt(2 * reversion): 2 / 1 and 60 / 2.
        assertThat(agent.uncertainty(AAPL)).isCloseTo(2.0, within(1e-12));
        assertThat(agent.uncertainty(MSFT)).isCloseTo(30.0, within(1e-12));
    }

    @Test
    void valueAgentShouldWeighEachInstrumentsObservationsByThatInstrumentsNoise() {
        final ValueAgent agent = valueAgent();

        // AAPL: prior variance 4, noise variance 16, so a fifth of the way to the observation.
        observe(agent, Events.AAPL, 110.0, SECOND);
        // MSFT: prior variance 900, noise variance 900, so half way.
        observe(agent, Events.MSFT, 4_100.0, SECOND);

        assertThat(agent.estimate(AAPL)).isCloseTo(102.0, within(1e-9));
        assertThat(agent.estimate(MSFT)).isCloseTo(4_050.0, within(1e-9));
        assertThat(agent.observations(AAPL)).isEqualTo(1L);
        assertThat(agent.observations(MSFT)).isEqualTo(1L);
    }

    @Test
    void valueAgentShouldRevertEachEstimateTowardItsOwnMean() {
        final ValueAgent agent = valueAgent();
        observe(agent, Events.AAPL, 110.0, SECOND);
        observe(agent, Events.MSFT, 4_100.0, SECOND);
        final double aaplBefore = agent.estimate(AAPL);
        final double msftBefore = agent.estimate(MSFT);

        // A long time later, observations exactly at what the agent would then expect: the means.
        observe(agent, Events.AAPL, 100.0, 60 * SECOND);
        observe(agent, Events.MSFT, 4_000.0, 60 * SECOND);

        assertThat(aaplBefore).isGreaterThan(100.0);
        assertThat(msftBefore).isGreaterThan(4_000.0);
        assertThat(agent.estimate(AAPL)).isCloseTo(100.0, within(1e-6));
        assertThat(agent.estimate(MSFT)).isCloseTo(4_000.0, within(1e-6));
    }

    @Test
    void valueAgentShouldTradeEachInstrumentAgainstItsOwnEstimateThresholdAndSize() {
        final ValueAgent agent = valueAgent();
        observe(agent, Events.AAPL, 150.0, SECOND);
        observe(agent, Events.MSFT, 4_100.0, SECOND);
        // AAPL's estimate is 110: an ask of 105 is more than AAPL's threshold of 3 below it.
        agent.onMarketData(Events.bookFor(Events.AAPL, new long[] {103, 500}, new long[] {105, 500}));
        // MSFT's estimate is 4050: an ask of 4020 is inside MSFT's threshold of 40, a bid of 4010 too.
        agent.onMarketData(Events.bookFor(Events.MSFT, new long[] {4_010, 500}, new long[] {4_020, 500}));

        agent.onWakeup(new WakeupContext(kernel, 1L, "arrival"));

        assertThat(connector.orders()).hasSize(1);
        assertThat(connector.orders().get(0).instrument()).isEqualTo(Events.AAPL);
        assertThat(connector.orders().get(0).quantity()).isEqualTo(10L);

        // MSFT now offered well below what the agent believes.
        connector.clear();
        agent.onMarketData(Events.bookFor(Events.AAPL, new long[] {109, 500}, new long[] {111, 500}));
        agent.onMarketData(Events.bookFor(Events.MSFT, new long[] {3_990, 500}, new long[] {4_000, 500}));
        agent.onWakeup(new WakeupContext(kernel, 1L, "arrival"));

        assertThat(connector.orders()).hasSize(1);
        final Order order = connector.orders().get(0);
        assertThat(order.instrument()).isEqualTo(Events.MSFT);
        assertThat(order.side()).isEqualTo(Side.BUY);
        assertThat(order.limitPriceTicks()).isEqualTo(4_000L);
        assertThat(order.quantity()).as("MSFT's own order size").isEqualTo(2L);
    }

    @Test
    void valueAgentShouldRefuseAnInstrumentWithNoParameters() {
        assertThatThrownBy(() -> new ValueAgent(new AgentId("VALUE"), connector, BOTH, new Random(3L), 10.0,
                Map.of(Events.MSFT, valueParameters(4_000.0, 2.0, 60.0, 30.0, 40.0, 2L))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ValueAgent")
                .hasMessageContaining(Events.AAPL);
    }

    // ---- momentum agent ----------------------------------------------------

    @Test
    void momentumAgentShouldKeepEachInstrumentsOwnWindowsAndSize() {
        final MomentumAgent agent = new MomentumAgent(new AgentId("MOMENTUM"), connector, BOTH,
                new Random(3L), 10.0,
                Map.of(Events.AAPL, new MomentumAgent.Parameters(1, 2, 30L, 300L, 5),
                        Events.MSFT, new MomentumAgent.Parameters(2, 4, 3L, 30L, 5)));
        AgentDriver.wireKernel(agent, kernel);

        for (final long step : new long[] {0, 1, 2}) {
            agent.onMarketData(Events.bookFor(Events.AAPL, new long[] {99 + step, 500}, new long[] {101 + step, 500}));
            agent.onMarketData(Events.bookFor(Events.MSFT,
                    new long[] {3_990 - 10 * step, 500}, new long[] {4_010 - 10 * step, 500}));
            agent.onWakeup(new WakeupContext(kernel, 1L, "arrival"));
        }

        assertThat(agent.signal(AAPL)).as("AAPL's two-sample window is full and rising").isEqualTo(1);
        assertThat(agent.signal(MSFT)).as("MSFT's four-sample window is not full yet").isZero();
        assertThat(connector.orders()).isNotEmpty().allSatisfy(o -> {
            assertThat(o.instrument()).isEqualTo(Events.AAPL);
            assertThat(o.quantity()).isEqualTo(30L);
        });

        connector.clear();
        agent.onMarketData(Events.bookFor(Events.MSFT, new long[] {3_950, 500}, new long[] {3_970, 500}));
        agent.onMarketData(Events.bookFor(Events.AAPL, new long[] {101, 500}, new long[] {103, 500}));
        agent.onWakeup(new WakeupContext(kernel, 1L, "arrival"));

        assertThat(agent.signal(MSFT)).as("MSFT falling").isEqualTo(-1);
        assertThat(connector.orders().stream().filter(o -> o.instrument().equals(Events.MSFT)))
                .singleElement()
                .satisfies(o -> {
                    assertThat(o.side()).isEqualTo(Side.SELL);
                    assertThat(o.quantity()).isEqualTo(3L);
                });
    }

    @Test
    void momentumAgentShouldRefuseAnInstrumentWithNoParameters() {
        assertThatThrownBy(() -> new MomentumAgent(new AgentId("MOMENTUM"), connector, BOTH, new Random(3L), 10.0,
                Map.of(Events.AAPL, new MomentumAgent.Parameters(1, 2, 30L, 300L, 5))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(Events.MSFT);
    }

    // ---- helpers -----------------------------------------------------------

    private MarketMakerAgent maker() {
        final MarketMakerAgent maker = new MarketMakerAgent(new AgentId("MM"), connector, BOTH,
                Map.of(Events.AAPL, makerParameters(AAPL_REFERENCE),
                        Events.MSFT, new MarketMakerAgent.Parameters(MSFT_REFERENCE, MSFT_HALF_SPREAD,
                                MSFT_QUOTE_SIZE, 10L, 5L, 50L, 10L, 500_000L, 8)));
        AgentDriver.wireKernel(maker, kernel);
        return maker;
    }

    private static MarketMakerAgent.Parameters makerParameters(final long reference) {
        return new MarketMakerAgent.Parameters(reference, AAPL_HALF_SPREAD, AAPL_QUOTE_SIZE, 100L, 1L, 5L,
                300L, 1_000_000L, 5);
    }

    private ValueAgent valueAgent() {
        final ValueAgent agent = new ValueAgent(new AgentId("VALUE"), connector, BOTH, new Random(3L), 10.0,
                Map.of(Events.AAPL, valueParameters(100.0, 0.5, 2.0, 4.0, 3.0, 10L),
                        Events.MSFT, valueParameters(4_000.0, 2.0, 60.0, 30.0, 40.0, 2L)));
        AgentDriver.wireKernel(agent, kernel);
        return agent;
    }

    private static ValueAgent.Parameters valueParameters(final double mean, final double reversion,
                                                         final double volatility, final double noise,
                                                         final double threshold, final long orderSize) {
        return new ValueAgent.Parameters(mean, reversion, volatility, noise, threshold, orderSize,
                10L * orderSize, 5);
    }

    private static void observe(final ValueAgent agent, final String instrument, final double value,
                                final long atNanos) {
        agent.onPrivateSignal(new PrivateSignal(atNanos, PrivateSignal.FUNDAMENTAL_OBSERVATION, instrument, value));
    }

    /** Prices of the new orders the agent has sent for one side of one instrument. */
    private List<Long> prices(final String instrument, final Side side) {
        return connector.orders().stream()
                .filter(o -> o.instrument().equals(instrument) && o.side() == side)
                .map(Order::limitPriceTicks)
                .toList();
    }
}

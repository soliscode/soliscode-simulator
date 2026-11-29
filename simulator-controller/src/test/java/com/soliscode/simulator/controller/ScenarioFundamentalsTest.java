/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.controller;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.ScenarioLoader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * Unit tests for {@link ScenarioFundamentals} (F-007): the engine a
 * scenario describes, where each instrument's value starts, and what a
 * seed does to its path.
 */
final class ScenarioFundamentalsTest {

    private static final AgentId VALUE_TRADER = new AgentId("VALUE01");
    private static final String SCENARIO = """
            schema_version: 1
            scenario: { id: fundamentals%s }
            instruments:
              - id: AAPL
                starting_price: 100
                fundamental: { r_bar: 130, kappa: 0.5, sigma_s: 2.0 }
              - id: MSFT
                tick_size: 0.05
                starting_price: 20.00
                fundamental: { r_bar: 18.50, kappa: 0.5, sigma_s: 0.10, initial_value: 19.00 }
              - id: CASH
                starting_price: 1
            populations:
              makers:
                kind: MarketMakerAgent
                count: 1
                instruments: ALL
                parameters: { half_spread_ticks: 2, quote_size: 100, inventory_limit: 1000 }
              value_traders:
                kind: ValueAgent
                count: 1
                instruments: [AAPL, MSFT]
                parameters: { threshold_ticks: 2, order_size: 40, max_position: 2000, wakeup_rate_hz: 10 }
                private_signal: { sigma_n: 0, observation_rate_hz: 4 }
            """;

    private final ManualClock clock = new ManualClock();
    private final List<Event> delivered = new ArrayList<>();

    @Test
    void jumpsAndAVaryingVolatilityShouldReachTheEngineInItsUnits() {
        final Scenario scenario = ScenarioLoader.parse("t", """
                schema_version: 1
                scenario: { id: varying }
                instruments:
                  - id: AAPL
                    starting_price: 100
                    fundamental:
                      kappa: 0
                      sigma_s: 2.0
                      jumps: { rate_per_hour: 7.2, size: 3, distribution: LAPLACE }
                      stochastic_volatility: { half_life: 30m, volatility_of_volatility: 0.4 }
                  - id: MSFT
                    starting_price: 20
                    fundamental: { kappa: 0, sigma_s: 0.1 }
                populations:
                  makers:
                    kind: MarketMakerAgent
                    count: 1
                    instruments: ALL
                    parameters: { half_spread_ticks: 2, quote_size: 100, inventory_limit: 1000 }
                """);

        final FundamentalParameters aapl = ScenarioFundamentals.parameters(scenario.instrument("AAPL").fundamental());
        assertThat(aapl.jumps()).isEqualTo(new FundamentalParameters.Jumps(0.002, 3.0,
                FundamentalParameters.JumpSizes.LAPLACE));
        assertThat(aapl.stochasticVolatility()).isEqualTo(new FundamentalParameters.StochasticVolatility(1_800.0, 0.4));
        assertThat(aapl.volatility()).as("the whole volatility").isEqualTo(2.0);
        assertThat(aapl.diffusionVolatility()).as("less the jumps' 0.002 x 9 a second")
                .isCloseTo(Math.sqrt(4.0 - 0.018), within(1e-12));
        final FundamentalParameters msft = ScenarioFundamentals.parameters(scenario.instrument("MSFT").fundamental());
        assertThat(msft.jumps()).isNull();
        assertThat(msft.stochasticVolatility()).isNull();
    }

    @Test
    void anInstrumentsOwnVolatilityShouldBeWhatItsFactorsLeaveOfTheWholeAndTheyShouldMoveItsValue() {
        final Scenario scenario = ScenarioLoader.parse("t", """
                schema_version: 1
                scenario: { id: curve, seed: 7 }
                instruments:
                  - id: TWO
                    starting_price: 100
                    fundamental: { kappa: 0, sigma_s: 5.0, factors: { level: { sigma_s: 3.0 } } }
                  - id: TEN
                    starting_price: 100
                    fundamental:
                      kappa: 0
                      sigma_s: 5.0
                      factors: { level: { sigma_s: 3.0 }, slope: { sigma_s: 4.0 } }
                populations:
                  makers:
                    kind: MarketMakerAgent
                    count: 1
                    instruments: ALL
                    parameters: { half_spread_ticks: 2, quote_size: 100, inventory_limit: 1000 }
                """);

        assertThat(ScenarioFundamentals.parameters(scenario.instrument("TWO").fundamental()).volatility())
                .as("sqrt(25 - 9)").isCloseTo(4.0, within(1e-12));
        assertThat(ScenarioFundamentals.parameters(scenario.instrument("TEN").fundamental()).volatility())
                .as("all of it in the factors").isCloseTo(0.0, within(1e-12));

        final ManualClock curveClock = new ManualClock();
        final FundamentalEngine engine = ScenarioFundamentals.engine(scenario, curveClock, (agent, event) -> { });
        curveClock.advanceSeconds(10.0);
        assertThat(engine.value("TEN")).as("a value that moves with its factors alone").isNotEqualTo(100.0);
    }

    @Test
    void eachInstrumentsValueShouldStartAtItsStartingPriceUnlessToldOtherwise() {
        final FundamentalEngine engine = engine(scenario(""));

        assertThat(engine.value("AAPL")).as("the starting price").isEqualTo(100.0);
        assertThat(engine.value("MSFT")).as("initial_value, 19.00 / 0.05").isEqualTo(380.0);
        assertThatThrownBy(() -> engine.value("CASH")).as("no fundamental block, no process")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void eachValueShouldRevertTowardItsOwnMean() {
        final String noVolatility = String.format(SCENARIO, "")
                .replace("sigma_s: 2.0", "sigma_s: 0").replace("sigma_s: 0.10", "sigma_s: 0");
        final FundamentalEngine engine = engine(ScenarioLoader.parse("test", noVolatility));

        clock.advanceSeconds(60.0);

        assertThat(engine.value("AAPL")).isCloseTo(130.0, within(1e-6));
        assertThat(engine.value("MSFT")).isCloseTo(370.0, within(1e-6));
    }

    @Test
    void aSeedShouldMakeTheFundamentalPathsRepeat() {
        assertThat(path(scenario(", seed: 11"))).isEqualTo(path(scenario(", seed: 11")));
        assertThat(path(scenario(", seed: 12"))).isNotEqualTo(path(scenario(", seed: 11")));
    }

    @Test
    void withoutASeedThePathsShouldDifferFromRunToRun() {
        assertThat(path(scenario(""))).isNotEqualTo(path(scenario("")));
    }

    @Test
    void shouldSubscribeAValueTraderToEveryInstrumentItsPopulationTrades() {
        final Scenario scenario = scenario(", seed: 11");
        final FundamentalEngine engine = engine(scenario);

        assertThat(ScenarioFundamentals.subscribe(engine, scenario.population("makers"), 0, new AgentId("MM")))
                .as("a market maker is not told the value").isZero();
        assertThat(ScenarioFundamentals.subscribe(engine, scenario.population("value_traders"), 0, VALUE_TRADER))
                .isEqualTo(2);
        clock.advanceSeconds(1.0);

        final List<PrivateSignal> signals = delivered.stream().map(PrivateSignal.class::cast).toList();
        assertThat(signals).as("four a second on each of two instruments").hasSize(8);
        assertThat(signals).extracting(PrivateSignal::instrument).containsOnly("AAPL", "MSFT");
        assertThat(signals).filteredOn(s -> s.instrument().equals("MSFT"))
                .allSatisfy(s -> assertThat(s.value()).as("no noise: the value itself, near MSFT's level")
                        .isBetween(340.0, 400.0));
    }

    /** T-0087, AC-21: the RFQ kinds are told the value too, each at its own population's rate. */
    @Test
    void shouldSubscribeRequestersAndDealersToTheValue() {
        final Scenario scenario = ScenarioLoader.parse("rfq", """
                schema_version: 1
                scenario: { id: rfq, seed: 3 }
                instruments:
                  - { id: UST10Y, tick_size: 0.00390625, starting_price: 100, fundamental: { kappa: 0, sigma_s: 0.01 } }
                populations:
                  clients:
                    kind: RfqRequesterAgent
                    count: 1
                    instruments: ALL
                    parameters: { request_rate_hz: 1, order_size: 1000, max_position: 5000, max_cost_ticks: 3 }
                    private_signal: { sigma_n: 0, observation_rate_hz: 2 }
                  dealers:
                    kind: RfqDealerAgent
                    count: 1
                    instruments: ALL
                    parameters: { half_spread_ticks: 2, reference_size: 1000, inventory_limit: 10000 }
                    private_signal: { sigma_n: 0, observation_rate_hz: 3 }
                """);
        final FundamentalEngine engine = engine(scenario);

        assertThat(ScenarioFundamentals.subscribe(engine, scenario.population("clients"), 0, new AgentId("C")))
                .isEqualTo(1);
        assertThat(ScenarioFundamentals.subscribe(engine, scenario.population("dealers"), 0, new AgentId("D")))
                .isEqualTo(1);
        clock.advanceSeconds(1.0);

        assertThat(delivered).as("two a second for the client, three for the dealer").hasSize(5);
    }

    private static Scenario scenario(final String seedClause) {
        return ScenarioLoader.parse("test", String.format(SCENARIO, seedClause));
    }

    private FundamentalEngine engine(final Scenario scenario) {
        return ScenarioFundamentals.engine(scenario, clock, (target, event) -> delivered.add(event));
    }

    /** Both instruments' values at ten later times, on a fresh clock. */
    private static List<Double> path(final Scenario scenario) {
        final ManualClock time = new ManualClock();
        final FundamentalEngine engine = ScenarioFundamentals.engine(scenario, time, (target, event) -> { });
        final List<Double> values = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            time.advanceSeconds(0.5);
            values.add(engine.value("AAPL"));
            values.add(engine.value("MSFT"));
        }
        return values;
    }
}

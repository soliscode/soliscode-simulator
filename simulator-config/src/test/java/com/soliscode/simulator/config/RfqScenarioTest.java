/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.config.ScenarioException.Problem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.within;

/**
 * The scenario format's RFQ kinds (T-0087, F-005 R-16, R-17, AC-21):
 * {@code RfqRequesterAgent} and {@code RfqDealerAgent} populations, their
 * parameters in ticks or in bps of the price, their defaults, what is
 * refused, and the round trip through {@code --expand}'s writer.
 */
final class RfqScenarioTest {

    /** A tick of 1/256, at a price of 100: 25,600 ticks, and 1 bps is 2.56 ticks. */
    private static final String BOND = """
            schema_version: 1
            scenario: { id: rfq }
            instruments:
              - id: UST10Y
                tick_size: 0.00390625
                starting_price: 100
                lot_size: 1000000
                price_basis: PERCENT_OF_PAR
                asset_class: GOVERNMENT_BOND
                fundamental: { kappa: 0.0001, sigma_s: 0.01 }
            populations:
            """;
    private static final String SIGNAL = "    private_signal: { sigma_n_bps: 0.5, observation_rate_hz: 2 }\n";

    @TempDir
    private Path directory;

    // ---- lists (T-0119, F-007 R-13, AC-17) ------------------------------------

    @Test
    void aRequesterWithListsTakesTheirShapeAndLineSizeFromTheTable() throws IOException {
        Files.writeString(directory.resolve("instruments.csv"), """
                symbol,price,rfq_size
                UST2Y,100,2000000
                UST10Y,100,5000000
                """);
        final Scenario scenario = ScenarioLoader.load(Files.writeString(directory.resolve("scenario.yaml"), """
                schema_version: 1
                scenario: { id: rfq-lists }
                instruments:
                  table: instruments.csv
                  tick_size: 0.00390625
                  lot_size: 1000000
                  price_basis: PERCENT_OF_PAR
                  asset_class: GOVERNMENT_BOND
                  fundamental: { kappa: 0.0001, sigma_s: 0.01 }
                populations:
                  clients:
                    kind: RfqRequesterAgent
                    count: 1
                    instruments: ALL
                    parameters:
                      request_rate_hz: 0.5
                      order_size: { column: rfq_size }
                      max_position: { column: rfq_size, times: 10 }
                      max_cost_ticks: 3
                      list_share: 0.1
                      list_lines_min: 3
                      list_lines_max: 7
                      list_quote_wait: 20s
                      list_order_size: { column: rfq_size, times: 0.5 }
                """ + SIGNAL));

        final KindParameters.RfqRequester p = (KindParameters.RfqRequester) scenario.population("clients").parameters();
        assertThat(p.listShare()).isEqualTo(0.1);
        assertThat(p.listLinesMin()).isEqualTo(3);
        assertThat(p.listLinesMax()).isEqualTo(7);
        assertThat(p.listQuoteWaitNanos()).isEqualTo(20_000_000_000L);
        assertThat(p.instrument("UST2Y").listOrderSize()).as("half of 2 million").isEqualTo(1_000_000L);
        assertThat(p.instrument("UST10Y").listOrderSize()).as("half of 5 million, to the nearest lot, half up")
                .isEqualTo(3_000_000L);

        final Scenario again = ScenarioLoader.parse("rfq-lists", ScenarioWriter.write(scenario));
        assertThat(again.population("clients").parameters()).isEqualTo(p);
    }

    @Test
    void withoutListsARequesterSendsNoneAndIsWrittenWithNoListKey() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND + """
                  clients:
                    kind: RfqRequesterAgent
                    count: 1
                    instruments: ALL
                    parameters: { request_rate_hz: 1, order_size: 2000000, max_position: 5000000, max_cost_ticks: 3,
                                  quote_wait: 2s }
                """ + SIGNAL);

        final KindParameters.RfqRequester p = (KindParameters.RfqRequester) scenario.population("clients").parameters();
        assertThat(p.listShare()).isZero();
        assertThat(p.listQuoteWaitNanos()).as("quote_wait").isEqualTo(2_000_000_000L);
        assertThat(p.instrument("UST10Y").listOrderSize()).as("order_size").isEqualTo(2_000_000L);
        final String written = ScenarioWriter.write(scenario);
        assertThat(written).doesNotContain("list_share", "list_lines", "list_quote_wait", "list_order_size");
        assertThat(ScenarioLoader.parse("rfq", written).population("clients").parameters()).isEqualTo(p);
    }

    @Test
    void theListKeysAreRefusedOutOfRangeOrWithoutListShare() {
        final String client = BOND + """
                  clients:
                    kind: RfqRequesterAgent
                    count: 1
                    instruments: ALL
                    parameters: { request_rate_hz: 1, order_size: 1000000, max_position: 5000000, max_cost_ticks: 3,
                                  request_timeout: 30s, %s }
                """ + SIGNAL;
        assertThat(problemsOf(client.formatted("list_lines_min: 3, list_order_size: 1000000")))
                .extracting(Problem::location).contains("populations.clients.parameters.list_lines_min",
                        "populations.clients.parameters.list_order_size");
        assertThat(problemsOf(client.formatted("list_share: 0.5, list_lines_min: 8, list_lines_max: 4")))
                .extracting(Problem::location).contains("populations.clients.parameters.list_lines_min");
        assertThat(problemsOf(client.formatted("list_share: 0.5, list_quote_wait: 30s")))
                .extracting(Problem::location).contains("populations.clients.parameters.list_quote_wait");
        assertThat(problemsOf(client.formatted("list_share: 0.5, list_order_size: 6000000")))
                .extracting(Problem::location).contains("populations.clients.parameters.list_order_size");
        assertThat(problemsOf(client.formatted("list_share: 1.5"))).isNotEmpty();
        assertThat(problemsOf(client.formatted("list_share: 0.5, list_lines_max: 101"))).isNotEmpty();
    }

    @Test
    void aDealerTakesItsListSettingsOrItsSingleRequestsOnes() {
        final String dealers = BOND + """
                  dealers:
                    kind: RfqDealerAgent
                    count: 1
                    instruments: ALL
                    parameters: { half_spread_ticks: 2, reference_size: 1000000, inventory_limit: 9000000,
                                  pass_probability: 0.2, response_time: 1s %s }
                """ + SIGNAL;
        final KindParameters.RfqDealer set = (KindParameters.RfqDealer) ScenarioLoader.parse("rfq",
                dealers.formatted(", list_pass_probability: 0.4, list_response_time: 3s"))
                .population("dealers").parameters();
        assertThat(set.listPassProbability()).isEqualTo(0.4);
        assertThat(set.listResponseTimeNanos()).isEqualTo(3_000_000_000L);
        final KindParameters.RfqDealer unset = (KindParameters.RfqDealer) ScenarioLoader.parse("rfq",
                dealers.formatted("")).population("dealers").parameters();
        assertThat(unset.listPassProbability()).isEqualTo(0.2);
        assertThat(unset.listResponseTimeNanos()).isEqualTo(1_000_000_000L);
        // Written out: the list keys only where they differ; both load back equal.
        final Scenario unsetScenario = ScenarioLoader.parse("rfq", dealers.formatted(""));
        final String writtenUnset = ScenarioWriter.write(unsetScenario);
        assertThat(writtenUnset).doesNotContain("list_pass_probability", "list_response_time");
        assertThat(ScenarioLoader.parse("rfq", writtenUnset).population("dealers").parameters()).isEqualTo(unset);
        final Scenario setScenario = ScenarioLoader.parse("rfq",
                dealers.formatted(", list_pass_probability: 0.4, list_response_time: 3s"));
        assertThat(ScenarioLoader.parse("rfq", ScenarioWriter.write(setScenario)).population("dealers")
                .parameters()).isEqualTo(set);
        assertThat(problemsOf(BOND + """
                  noise:
                    kind: NoiseAgent
                    count: 1
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 1, order_size: 1, list_share: 0.5 }
                """)).as("a list key on a kind that has none").isNotEmpty();
    }

    @Test
    void aRequesterPopulationIsBuiltWithItsSettingsAndDefaults() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND + """
                  clients:
                    kind: RfqRequesterAgent
                    count: 2
                    instruments: ALL
                    parameters:
                      request_rate_hz: 0.5
                      order_notional: 10000000
                      max_position_notional: 50000000
                      max_cost_bps: 1
                """ + SIGNAL);

        final Scenario.PopulationSpec clients = scenario.population("clients");
        assertThat(clients.kind()).isEqualTo(AgentKind.RFQ_REQUESTER);
        final KindParameters.RfqRequester p = (KindParameters.RfqRequester) clients.parameters();
        assertThat(p.requestRateHz()).isEqualTo(0.5);
        assertThat(p.quoteWaitNanos()).isEqualTo(3_000_000_000L);
        assertThat(p.quoteGatherNanos()).isEqualTo(200_000_000L);
        assertThat(p.requestTimeoutNanos()).isEqualTo(600_000_000_000L);
        assertThat(p.statusWaitNanos()).as("status_wait's default").isEqualTo(5_000_000_000L);
        assertThat(p.observationRateHz()).isEqualTo(2.0);
        final KindParameters.RfqRequester.Requesting r = p.instrument("UST10Y");
        // $10 million of face value at 100 is 10 lots of $1 million: a size in face value, as the bundle trades.
        assertThat(r.orderSize()).isPositive();
        assertThat(r.maxPosition()).isEqualTo(5 * r.orderSize());
        assertThat(r.maxCostTicks()).isCloseTo(2.56, within(1e-9));
        assertThat(r.observationNoiseTicks()).isCloseTo(1.28, within(1e-9));
    }

    @Test
    void aDealerPopulationIsBuiltWithItsSettingsAndDefaults() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND + """
                  dealers:
                    kind: RfqDealerAgent
                    count: 5
                    instruments: ALL
                    parameters:
                      half_spread_bps: 1
                      reference_notional: 10000000
                      inventory_limit_notional: 100000000
                      skew_bps_per_lot: 0.5
                      pass_probability: 0.25
                      learning_rate: 0.05
                """ + SIGNAL);

        final KindParameters.RfqDealer d = (KindParameters.RfqDealer) scenario.population("dealers").parameters();
        assertThat(d.passProbability()).isEqualTo(0.25);
        assertThat(d.learningRate()).isEqualTo(0.05);
        assertThat(d.sizePremium()).isZero();
        assertThat(d.responseTimeNanos()).isEqualTo(500_000_000L);
        assertThat(d.spreadMultiplierMin()).isEqualTo(0.5);
        assertThat(d.spreadMultiplierMax()).isEqualTo(2.0);
        assertThat(d.statusWaitNanos()).as("status_wait's default").isEqualTo(5_000_000_000L);
        final KindParameters.RfqDealer.Dealing q = d.instrument("UST10Y");
        assertThat(q.halfSpreadTicks()).isCloseTo(2.56, within(1e-9));
        assertThat(q.skewTicksPerLot()).isCloseTo(1.28, within(1e-9));
        // Defaults: the skew's cap and the requote threshold are the half spread; the skew lot the reference.
        assertThat(q.maxSkewTicks()).isCloseTo(2.56, within(1e-9));
        assertThat(q.requoteThresholdTicks()).isCloseTo(2.56, within(1e-9));
        assertThat(q.skewLotSize()).isEqualTo(q.referenceSize());
        assertThat(q.inventoryLimit()).isEqualTo(10 * q.referenceSize());
    }

    @Test
    void writtenOutByExpandAndReadBackTheScenarioIsTheSame() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND + """
                  clients:
                    kind: RfqRequesterAgent
                    count: 1
                    instruments: ALL
                    parameters: { request_rate_hz: 1, order_size: 1000000, max_position: 5000000, max_cost_ticks: 3,
                                  quote_wait: 2s, quote_gather: 100ms, request_timeout: 5m }
                """ + SIGNAL + """
                  dealers:
                    kind: RfqDealerAgent
                    count: 2
                    instruments: ALL
                    parameters: { half_spread_ticks: 2.5, reference_size: 1000000, inventory_limit: 9000000,
                                  size_premium: 0.5, response_time: 1s, spread_multiplier_min: 0.8,
                                  spread_multiplier_max: 1.5, request_timeout: 6m }
                """ + SIGNAL);

        final String written = ScenarioWriter.write(scenario);
        final Scenario again = ScenarioLoader.parse("rfq", written);

        assertThat(written).doesNotContain("market_data");
        assertThat(again.population("clients").parameters()).isEqualTo(scenario.population("clients").parameters());
        assertThat(again.population("dealers").parameters()).isEqualTo(scenario.population("dealers").parameters());
    }

    @Test
    void statusWaitIsReadAndWrittenBackByExpandItsDefaultIncluded() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND + """
                  clients:
                    kind: RfqRequesterAgent
                    count: 1
                    instruments: ALL
                    parameters: { request_rate_hz: 1, order_size: 1000000, max_position: 5000000, max_cost_ticks: 3,
                                  status_wait: 750ms }
                """ + SIGNAL + """
                  dealers:
                    kind: RfqDealerAgent
                    count: 1
                    instruments: ALL
                    parameters: { half_spread_ticks: 2.5, reference_size: 1000000, inventory_limit: 9000000 }
                """ + SIGNAL);

        final KindParameters.RfqRequester clients =
                (KindParameters.RfqRequester) scenario.population("clients").parameters();
        final KindParameters.RfqDealer dealers = (KindParameters.RfqDealer) scenario.population("dealers").parameters();
        assertThat(clients.statusWaitNanos()).isEqualTo(750_000_000L);
        assertThat(dealers.statusWaitNanos()).isEqualTo(5_000_000_000L);

        final String written = ScenarioWriter.write(scenario);
        assertThat(written).contains("status_wait: 750ms").contains("status_wait: 5s");
        final Scenario again = ScenarioLoader.parse("rfq", written);
        assertThat(again.population("clients").parameters()).isEqualTo(clients);
        assertThat(again.population("dealers").parameters()).isEqualTo(dealers);
    }

    @Test
    void aStatusWaitNotShorterThanTheRequestTimeoutIsRefused() {
        final List<Problem> problems = problemsOf(BOND + """
                  clients:
                    kind: RfqRequesterAgent
                    count: 1
                    instruments: ALL
                    parameters: { request_rate_hz: 1, order_size: 1, max_position: 1, max_cost_ticks: 1,
                                  request_timeout: 1m, status_wait: 1m }
                """ + SIGNAL + """
                  dealers:
                    kind: RfqDealerAgent
                    count: 1
                    instruments: ALL
                    parameters: { half_spread_ticks: 2, reference_size: 1, inventory_limit: 1,
                                  request_timeout: 30s, status_wait: 2m }
                """ + SIGNAL);

        assertThat(problems).extracting(Problem::location).contains(
                "populations.clients.parameters.status_wait",
                "populations.dealers.parameters.status_wait");
        assertThat(problems).filteredOn(p -> p.location().endsWith("status_wait"))
                .allSatisfy(p -> assertThat(p.toString()).contains("must be shorter than request_timeout"));
    }

    @Test
    void aStatusWaitThatIsNotADurationIsRefused() {
        final List<Problem> problems = problemsOf(BOND + """
                  clients:
                    kind: RfqRequesterAgent
                    count: 1
                    instruments: ALL
                    parameters: { request_rate_hz: 1, order_size: 1, max_position: 1, max_cost_ticks: 1,
                                  status_wait: soon }
                """ + SIGNAL);

        assertThat(problems).extracting(Problem::location).contains("populations.clients.parameters.status_wait");
    }

    @Test
    void anRfqPopulationNeedsAPrivateSignalAndAFundamental() {
        final List<Problem> problems = problemsOf("""
                schema_version: 1
                scenario: { id: rfq }
                instruments:
                  - { id: UST10Y, starting_price: 100 }
                populations:
                  clients:
                    kind: RfqRequesterAgent
                    count: 1
                    instruments: ALL
                    parameters: { request_rate_hz: 1, order_size: 1, max_position: 1, max_cost_ticks: 1 }
                """);

        assertThat(problems).anySatisfy(p -> assertThat(p.toString()).contains("private_signal"));
        assertThat(problems).anySatisfy(p -> assertThat(p.toString())
                .startsWith("populations.clients.instruments: an RfqRequesterAgent acts on fundamental value"));
    }

    @Test
    void phasesAndMarketDataAreRefusedForTheRfqKinds() {
        final List<Problem> problems = problemsOf(BOND + """
                  dealers:
                    kind: RfqDealerAgent
                    count: 1
                    instruments: ALL
                    parameters: { half_spread_ticks: 2, reference_size: 1, inventory_limit: 1 }
                    phases: { aware: true }
                    market_data: { depth: 1 }
                """ + SIGNAL);

        assertThat(problems).extracting(Problem::location)
                .contains("populations.dealers.phases", "populations.dealers.market_data");
    }

    @Test
    void outOfRangeSettingsAreRefused() {
        final List<Problem> problems = problemsOf(BOND + """
                  clients:
                    kind: RfqRequesterAgent
                    count: 1
                    instruments: ALL
                    parameters: { request_rate_hz: 1, order_size: 1, max_position: 1, max_cost_ticks: 1,
                                  quote_wait: 10s, request_timeout: 5s }
                """ + SIGNAL + """
                  dealers:
                    kind: RfqDealerAgent
                    count: 1
                    instruments: ALL
                    parameters: { half_spread_ticks: 2, reference_size: 10, inventory_limit: 5, pass_probability: 2,
                                  spread_multiplier_min: 1.5, spread_multiplier_max: 0.5, requote_threshold_ticks: 0 }
                """ + SIGNAL);

        assertThat(problems).extracting(Problem::location).contains(
                "populations.clients.parameters.request_timeout",
                "populations.dealers.parameters.inventory_limit",
                "populations.dealers.parameters.spread_multiplier_min",
                "populations.dealers.parameters.spread_multiplier_max",
                "populations.dealers.parameters.requote_threshold_ticks");
        assertThat(problems).anySatisfy(p -> assertThat(p.location()).contains("pass_probability"));
    }

    @Test
    void aRequesterNeedsItsCostAndADealerItsHalfSpread() {
        final List<Problem> problems = problemsOf(BOND + """
                  clients:
                    kind: RfqRequesterAgent
                    count: 1
                    instruments: ALL
                    parameters: { request_rate_hz: 1, order_size: 1, max_position: 1 }
                """ + SIGNAL + """
                  dealers:
                    kind: RfqDealerAgent
                    count: 1
                    instruments: ALL
                    parameters: { reference_size: 1, inventory_limit: 1 }
                """ + SIGNAL);

        assertThat(problems).anySatisfy(p -> assertThat(p.toString()).contains("max_cost_ticks or max_cost_bps"));
        assertThat(problems).anySatisfy(p -> assertThat(p.toString())
                .contains("half_spread_ticks or half_spread_bps"));
    }

    private static List<Problem> problemsOf(final String yaml) {
        final ScenarioException refused =
                catchThrowableOfType(ScenarioException.class, () -> ScenarioLoader.parse("test", yaml));
        assertThat(refused).as("the scenario should have been refused").isNotNull();
        return refused.problems();
    }
}

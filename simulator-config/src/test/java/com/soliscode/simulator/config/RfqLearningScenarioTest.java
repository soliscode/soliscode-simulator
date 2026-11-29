/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.config.ScenarioException.Problem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * F-007 R-17, AC-21 (T-0123): what a dealer population learns from, its
 * {@code cover_weight} and {@code price_weight}, read, refused and written
 * back.
 */
final class RfqLearningScenarioTest {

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
    private static final String DEALERS = """
              dealers:
                kind: RfqDealerAgent
                count: 2
                instruments: ALL
                parameters: { half_spread_ticks: 2, reference_size: 1000000, inventory_limit: 10000000%s }
                private_signal: { sigma_n_bps: 0.5, observation_rate_hz: 2 }
            """;
    private static final String CLIENTS = """
              clients:
                kind: RfqRequesterAgent
                count: 1
                instruments: ALL
                parameters: { request_rate_hz: 1, order_size: 1000000, max_position: 5000000, max_cost_ticks: 3%s }
                private_signal: { sigma_n_bps: 0.5, observation_rate_hz: 2 }
            """;
    private static final String AT = "populations.dealers.parameters.";

    @Test
    void theWeightsAreReadAndWrittenBackEqual() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND
                + DEALERS.formatted(", learning_rate: 0.02, cover_weight: 0.5, price_weight: 0.25"));

        final KindParameters.RfqDealer d = (KindParameters.RfqDealer) scenario.population("dealers").parameters();
        assertThat(d.learningRate()).isEqualTo(0.02);
        assertThat(d.coverWeight()).isEqualTo(0.5);
        assertThat(d.priceWeight()).isEqualTo(0.25);

        final String written = ScenarioWriter.write(scenario);
        assertThat(written).contains("cover_weight", "price_weight");
        assertThat(ScenarioLoader.parse("rfq", written).population("dealers").parameters()).isEqualTo(d);
    }

    @Test
    void withoutThemACoverIsALossAsAnyAndThePriceIsUnusedAndNeitherIsWritten() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND + DEALERS.formatted(", learning_rate: 0.02"));

        final KindParameters.RfqDealer d = (KindParameters.RfqDealer) scenario.population("dealers").parameters();
        assertThat(d.coverWeight()).isEqualTo(1.0);
        assertThat(d.priceWeight()).isZero();
        final String written = ScenarioWriter.write(scenario);
        assertThat(written).doesNotContain("cover_weight", "price_weight");
        assertThat(ScenarioLoader.parse("rfq", written).population("dealers").parameters()).isEqualTo(d);
    }

    @Test
    void theDefaultsWrittenOutAreNotWritten() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND
                + DEALERS.formatted(", learning_rate: 0.02, cover_weight: 1, price_weight: 0"));
        assertThat(ScenarioWriter.write(scenario)).doesNotContain("cover_weight", "price_weight");
    }

    @Test
    void eachIsRefusedOutOfRangeAndWithoutALearningRate() {
        assertThat(locations(BOND + DEALERS.formatted(", learning_rate: 0.02, cover_weight: 1.5")))
                .anyMatch(l -> l.startsWith(AT + "cover_weight"));
        assertThat(locations(BOND + DEALERS.formatted(", learning_rate: 0.02, price_weight: -0.1")))
                .anyMatch(l -> l.startsWith(AT + "price_weight"));
        assertThat(problems(BOND + DEALERS.formatted(", cover_weight: 0.5")))
                .as("no learning_rate").anySatisfy(p -> {
                    assertThat(p.location()).isEqualTo(AT + "cover_weight");
                    assertThat(p.message()).contains("learning_rate", "absent");
                });
        assertThat(problems(BOND + DEALERS.formatted(", learning_rate: 0, price_weight: 0.5")))
                .as("a learning_rate of 0").anySatisfy(p -> {
                    assertThat(p.location()).isEqualTo(AT + "price_weight");
                    assertThat(p.message()).contains("learning_rate");
                });
    }

    @Test
    void theKeysAreRefusedOnAnotherKind() {
        assertThat(problems(BOND + CLIENTS.formatted(", cover_weight: 0.5")))
                .anySatisfy(p -> assertThat(p.location() + " " + p.message()).contains("cover_weight"));
        assertThat(problems(BOND + CLIENTS.formatted(", price_weight: 0.5")))
                .anySatisfy(p -> assertThat(p.location() + " " + p.message()).contains("price_weight"));
    }

    private static List<String> locations(final String yaml) {
        return problems(yaml).stream().map(Problem::location).toList();
    }

    private static List<Problem> problems(final String yaml) {
        final ScenarioException refused =
                catchThrowableOfType(ScenarioException.class, () -> ScenarioLoader.parse("test", yaml));
        assertThat(refused).as("the scenario should have been refused").isNotNull();
        return refused.problems();
    }
}

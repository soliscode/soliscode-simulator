/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.math.BigDecimal;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.ScenarioLoader;
import com.soliscode.simulator.connector.PriceGrid;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The price grid the runner gives the connector for a scenario (T-0088):
 * each instrument at its tick, with positive prices, so that a level the
 * market shows below one tick, a market order resting for a cross, is not
 * taken as a price (F-003 R-11).
 */
final class ArtioMarketLinkPricesTest {

    @Test
    void aScenariosGridListsEachInstrumentWithPositivePrices() {
        final Scenario scenario = ScenarioLoader.parse("t", """
                schema_version: 1
                scenario: { id: prices }
                instruments:
                  - { id: AAA, starting_price: 10, tick_size: 0.01 }
                  - { id: BBB, starting_price: 99.5, tick_size: 0.00390625 }
                populations:
                  noise:
                    kind: NoiseAgent
                    count: 2
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                """);

        final PriceGrid grid = ArtioMarketLink.Address.prices(scenario);

        assertThat(grid.size()).isEqualTo(2);
        assertThat(grid.isPositive("AAA")).isTrue();
        assertThat(grid.isPositive("BBB")).isTrue();
        assertThat(grid.isPositive("CCC")).as("not listed").isFalse();
        assertThat(PriceGrid.of(Map.of("AAA", BigDecimal.ONE)).isPositive("AAA"))
                .as("a plain grid").isFalse();
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.config.Scenario.PhaseSpec;
import com.soliscode.simulator.config.Scenario.PopulationSpec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for the checks {@link PopulationSpec} makes of itself, for
 * code that builds one without a scenario file: how many instruments each
 * agent trades, and the rate its sessions are dropped at (T-0131).
 */
final class PopulationSpecTest {

    private static final List<String> TWO = List.of("AAA", "BBB");

    @Test
    void shouldTakeAnyNumberOfInstrumentsPerAgentFromNoneToAllAndADropRateOfAtLeast0() {
        assertThat(population(0, 0.0).instrumentsOf(0)).containsExactly("AAA", "BBB");
        assertThat(population(2, 0.5).sessionDropsPerHour()).isEqualTo(0.5);
    }

    @Test
    void shouldRefuseInstrumentsPerAgentBelow0OrAboveThePopulationsInstruments() {
        assertThatThrownBy(() -> population(-1, 0.0)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("instrumentsPerAgent must be from 0 to 2, was: -1");
        assertThatThrownBy(() -> population(3, 0.0)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("instrumentsPerAgent must be from 0 to 2, was: 3");
    }

    @Test
    void shouldRefuseADropRateThatIsNegativeOrNotFinite() {
        assertThatThrownBy(() -> population(0, -0.5)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("sessionDropsPerHour must be a finite number of at least 0, was: -0.5");
        assertThatThrownBy(() -> population(0, Double.NaN)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("sessionDropsPerHour must be a finite number of at least 0, was: NaN");
        assertThatThrownBy(() -> population(0, Double.POSITIVE_INFINITY)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("sessionDropsPerHour must be a finite number of at least 0, was: Infinity");
    }

    private static PopulationSpec population(final int instrumentsPerAgent, final double sessionDropsPerHour) {
        return new PopulationSpec("noise", AgentKind.NOISE, 1, TWO, instrumentsPerAgent, parameters(), 1,
                PhaseSpec.UNAWARE, sessionDropsPerHour);
    }

    private static KindParameters parameters() {
        return ScenarioLoader.parse("test", """
                schema_version: 1
                scenario: { id: population }
                instruments:
                  - { id: AAA, starting_price: 10 }
                  - { id: BBB, starting_price: 20 }
                populations:
                  noise:
                    kind: NoiseAgent
                    count: 1
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                """).population("noise").parameters();
    }
}

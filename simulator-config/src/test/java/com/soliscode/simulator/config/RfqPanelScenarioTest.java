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

/**
 * F-007 R-14, AC-18 (T-0122): a requester population's dealer selection,
 * read, refused and written back.
 */
final class RfqPanelScenarioTest {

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
              - id: UST2Y
                tick_size: 0.00390625
                starting_price: 100
                lot_size: 1000000
                price_basis: PERCENT_OF_PAR
                asset_class: GOVERNMENT_BOND
                fundamental: { kappa: 0.0001, sigma_s: 0.01 }
            populations:
            """;
    private static final String SIGNAL = "    private_signal: { sigma_n_bps: 0.5, observation_rate_hz: 2 }\n";
    private static final String DEALERS = """
              dealers:
                kind: RfqDealerAgent
                count: %d
                instruments: %s
                parameters: { half_spread_ticks: 2, reference_size: 1000000, inventory_limit: 10000000 }
            """ + SIGNAL;
    private static final String CLIENTS = """
              clients:
                kind: RfqRequesterAgent
                count: 1
                instruments: ALL
                parameters: { request_rate_hz: 1, order_size: 1000000, max_position: 5000000, max_cost_ticks: 3,
                              %s }
            """ + SIGNAL;

    @TempDir
    private Path directory;

    @Test
    void aPanelAndItsBoundsFromTheTableAreReadAndWrittenBackEqual() throws IOException {
        Files.writeString(directory.resolve("instruments.csv"), """
                symbol,price,dealers
                UST2Y,100,2.6
                UST10Y,100,4
                """);
        final Scenario scenario = ScenarioLoader.load(Files.writeString(directory.resolve("scenario.yaml"), """
                schema_version: 1
                scenario: { id: rfq-panels }
                instruments:
                  table: instruments.csv
                  tick_size: 0.00390625
                  lot_size: 1000000
                  price_basis: PERCENT_OF_PAR
                  asset_class: GOVERNMENT_BOND
                  fundamental: { kappa: 0.0001, sigma_s: 0.01 }
                populations:
                """ + CLIENTS.formatted("panel_size: 5, panel_concentration: 1.5, record_weight: 0.5, "
                + "dealers_per_request_min: { column: dealers, times: 0.5 }, "
                + "dealers_per_request_max: { column: dealers }") + DEALERS.formatted(6, "ALL")));

        final KindParameters.RfqRequester p = (KindParameters.RfqRequester) scenario.population("clients").parameters();
        assertThat(p.choosesDealers()).isTrue();
        assertThat(scenario.choosesDealers()).isTrue();
        assertThat(p.panelSize()).isEqualTo(5);
        assertThat(p.panelConcentration()).isEqualTo(1.5);
        assertThat(p.recordWeight()).isEqualTo(0.5);
        assertThat(p.instrument("UST2Y").dealersMin()).as("1.3, rounded").isEqualTo(1);
        assertThat(p.instrument("UST2Y").dealersMax()).as("2.6, rounded half up").isEqualTo(3);
        assertThat(p.instrument("UST10Y").dealersMin()).isEqualTo(2);
        assertThat(p.instrument("UST10Y").dealersMax()).isEqualTo(4);

        final String written = ScenarioWriter.write(scenario);
        assertThat(written).contains("panel_size", "dealers_per_request_min");
        assertThat(ScenarioLoader.parse("rfq-panels", written).population("clients").parameters()).isEqualTo(p);
    }

    @Test
    void withoutAPanelNoDealerIsNamedAndNoKeyIsWritten() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND + CLIENTS.formatted("quote_wait: 2s")
                + DEALERS.formatted(2, "ALL"));

        final KindParameters.RfqRequester p = (KindParameters.RfqRequester) scenario.population("clients").parameters();
        assertThat(p.choosesDealers()).isFalse();
        assertThat(scenario.choosesDealers()).isFalse();
        assertThat(ScenarioWriter.write(scenario)).doesNotContain("panel_size", "panel_concentration",
                "record_weight", "dealers_per_request");
    }

    @Test
    void eachBadSettingIsRefusedAtItsPlace() {
        final String at = "populations.clients.parameters.";
        assertThat(locations(BOND + CLIENTS.formatted("panel_size: 0") + DEALERS.formatted(4, "ALL")))
                .contains(at + "panel_size");
        assertThat(locations(BOND + CLIENTS.formatted("panel_size: 5") + DEALERS.formatted(4, "ALL")))
                .as("above the dealer agents").contains(at + "panel_size");
        assertThat(locations(BOND + CLIENTS.formatted("panel_size: 4, dealers_per_request_max: 5")
                + DEALERS.formatted(6, "ALL"))).as("below a maximum").contains(at + "panel_size");
        assertThat(locations(BOND + CLIENTS.formatted("panel_size: 4, dealers_per_request_min: 4, "
                + "dealers_per_request_max: 3") + DEALERS.formatted(6, "ALL")))
                .contains(at + "dealers_per_request_min");
        assertThat(locations(BOND + CLIENTS.formatted("panel_size: 4, dealers_per_request_min: 0.4")
                + DEALERS.formatted(6, "ALL"))).as("0 once rounded").contains(at + "dealers_per_request_min");
        assertThat(locations(BOND + CLIENTS.formatted("panel_size: 4, panel_concentration: 11")
                + DEALERS.formatted(6, "ALL"))).contains(at + "panel_concentration");
        assertThat(locations(BOND + CLIENTS.formatted("panel_size: 4, record_weight: -1")
                + DEALERS.formatted(6, "ALL"))).isNotEmpty();
        assertThat(locations(BOND + CLIENTS.formatted("record_weight: 1, dealers_per_request_max: 3")
                + DEALERS.formatted(6, "ALL"))).as("read only with panel_size")
                .contains(at + "record_weight", at + "dealers_per_request_max");
        assertThat(locations(BOND + CLIENTS.formatted("panel_size: 1"))).as("no dealer population")
                .contains(at + "panel_size");
    }

    @Test
    void aDealerThatDoesNotTradeEveryInstrumentTheClientsAskAboutIsRefused() {
        assertThat(locations(BOND + CLIENTS.formatted("panel_size: 2, dealers_per_request_min: 1, "
                + "dealers_per_request_max: 2") + DEALERS.formatted(3, "[UST10Y]")))
                .contains("populations.clients.parameters.panel_size");
    }

    @Test
    void aListTooLongToNameItsDealersOnEveryLineIsRefused() {
        final String at = "populations.clients.parameters.list_lines_max";
        // 100 lines × (86 + 34 × 5) bytes is 25,600, more than 14,336.
        assertThat(locations(BOND + CLIENTS.formatted("panel_size: 5, list_share: 0.1, list_lines_max: 100")
                + DEALERS.formatted(6, "ALL"))).contains(at);
        // 15 lines × 256 is 3,840: taken.
        final Scenario fits = ScenarioLoader.parse("rfq", BOND + CLIENTS.formatted(
                "panel_size: 5, list_share: 0.1, list_lines_max: 15") + DEALERS.formatted(6, "ALL"));
        assertThat(fits.choosesDealers()).isTrue();
    }

    @Test
    void theKeysAreRefusedOnAnotherKind() {
        assertThat(locations(BOND + """
                  dealers:
                    kind: RfqDealerAgent
                    count: 2
                    instruments: ALL
                    parameters: { half_spread_ticks: 2, reference_size: 1000000, inventory_limit: 10000000,
                                  panel_size: 2 }
                """ + SIGNAL)).isNotEmpty();
    }

    private static List<String> locations(final String yaml) {
        final ScenarioException refused =
                catchThrowableOfType(ScenarioException.class, () -> ScenarioLoader.parse("test", yaml));
        assertThat(refused).as("the scenario should have been refused").isNotNull();
        return refused.problems().stream().map(Problem::location).toList();
    }
}

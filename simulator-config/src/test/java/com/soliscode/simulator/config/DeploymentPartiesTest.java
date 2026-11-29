/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.config.ScenarioException.Problem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * F-009 R-10, AC-14 (T-0122): each agent's party id, from the deployment
 * or, for a market the simulator launches, its firm id there.
 */
final class DeploymentPartiesTest {

    private static final String SIGNAL = "    private_signal: { sigma_n_bps: 0.5, observation_rate_hz: 2 }\n";
    private static final String SCENARIO = """
            schema_version: 1
            scenario: { id: parties }
            instruments:
              - id: UST10Y
                tick_size: 0.00390625
                starting_price: 100
                lot_size: 1000000
                price_basis: PERCENT_OF_PAR
                asset_class: GOVERNMENT_BOND
                fundamental: { kappa: 0.0001, sigma_s: 0.01 }
            populations:
              clients:
                kind: RfqRequesterAgent
                count: 1
                instruments: ALL
                parameters: { request_rate_hz: 1, order_size: 1000000, max_position: 5000000, max_cost_ticks: 3
                              %s }
            """ + SIGNAL + """
              dealers:
                kind: RfqDealerAgent
                count: 2
                instruments: ALL
                parameters: { half_spread_ticks: 2, reference_size: 1000000, inventory_limit: 10000000 }
            """ + SIGNAL;
    private static final Scenario CHOOSING = ScenarioLoader.parse("choosing", SCENARIO.formatted(
            ", panel_size: 2, dealers_per_request_min: 1, dealers_per_request_max: 2"));
    private static final Scenario ASKING_ALL = ScenarioLoader.parse("all", SCENARIO.formatted(""));
    private static final String CONNECT = """
            schema_version: 1
            deployment:
              sessions:
                names:
            %s
              market:
                connect_to: { host: market.local, port_a: 9876, port_b: 9877 }
            """;
    private static final String LAUNCH = """
            schema_version: 1
            deployment:
              market:
                launch: { release: 0.1.35 }
            """;

    @Test
    void aGivenPartyIdIsTheAgentsAndTheOthersHaveNone() {
        final Deployment deployment = TestProtocols.parse("d", CONNECT.formatted(names(
                "{ population: dealers, index: 0, name: D0, party_id: FIRM.7 }",
                "{ population: dealers, index: 1, name: D1, party_id: FIRM-8 }")));

        assertThat(deployment.partyIds(CHOOSING)).containsExactly(null, "FIRM.7", "FIRM-8");
        assertThat(deployment.sessionNames(CHOOSING)).containsExactly("SIM_AGENT1", "D0", "D1");
    }

    @Test
    void aLaunchedMarketsPartyIdsAreTheFirmIdsTheSimulatorWrites() {
        final Deployment deployment = TestProtocols.parse("d", LAUNCH);

        assertThat(deployment.partyIds(CHOOSING)).containsExactly("1", "2", "3");
        assertThat(Deployment.launchedFirmId(0)).isEqualTo(1);
    }

    @Test
    void aPartyIdBesideALaunchedMarketIsRefused() {
        assertThat(problemsOf("""
                schema_version: 1
                deployment:
                  sessions:
                    names:
                      - { population: dealers, index: 0, name: D0, party_id: "7" }
                  market:
                    launch: { release: 0.1.35 }
                """)).contains("deployment.sessions.names[0].party_id");
    }

    @Test
    void aBadOrTooLongPartyIdIsRefused() {
        assertThat(problemsOf(CONNECT.formatted(names("{ population: dealers, index: 0, name: D0, party_id: a b }"))))
                .contains("deployment.sessions.names[0].party_id");
        assertThat(problemsOf(CONNECT.formatted(names(
                "{ population: dealers, index: 0, name: D0, party_id: ABCDEFGHIJKLMNOPQ }"))))
                .as("17 characters").contains("deployment.sessions.names[0].party_id");
    }

    @Test
    void twoAgentsWithOnePartyIdAreRefused() {
        final Deployment deployment = TestProtocols.parse("d", CONNECT.formatted(names(
                "{ population: dealers, index: 0, name: D0, party_id: \"9\" }",
                "{ population: dealers, index: 1, name: D1, party_id: \"9\" }")));

        assertThat(fitProblems(deployment, CHOOSING)).anyMatch(m -> m.contains("party id 9"));
    }

    @Test
    void aChoosingScenarioNeedsEveryDealersPartyId() {
        final Deployment one = TestProtocols.parse("d", CONNECT.formatted(names(
                "{ population: dealers, index: 0, name: D0, party_id: \"4\" }")));

        assertThat(fitProblems(one, CHOOSING)).anyMatch(m -> m.contains("dealers[1]"))
                .noneMatch(m -> m.contains("dealers[0]"));
        assertThat(one.sessionNames(ASKING_ALL)).as("a scenario that names no dealer needs none").hasSize(3);
        final Deployment local = Deployment.local(new Deployment.MarketAddress("h", 1, 2, "MARKET"),
                Deployment.MarketDataRequests.PER_INSTRUMENT, "SIM", 1);
        assertThat(fitProblems(local, CHOOSING)).as("the command line's market options give none")
                .anyMatch(m -> m.contains("dealers[0]"));
    }

    private static String names(final String... entries) {
        return String.join("\n", Arrays.stream(entries).map(e -> "      - " + e).toList());
    }

    private static List<String> problemsOf(final String yaml) {
        final DeploymentException refused =
                catchThrowableOfType(DeploymentException.class, () -> TestProtocols.parse("test", yaml));
        assertThat(refused).as("the deployment should have been refused").isNotNull();
        return refused.problems().stream().map(Problem::location).toList();
    }

    private static List<String> fitProblems(final Deployment deployment, final Scenario scenario) {
        final DeploymentException refused =
                catchThrowableOfType(DeploymentException.class, () -> deployment.sessionNames(scenario));
        assertThat(refused).as("the deployment should not fit").isNotNull();
        return refused.problems().stream().map(Problem::message).toList();
    }
}

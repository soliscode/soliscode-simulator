/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.config.Deployment.AgentProtocols;
import com.soliscode.simulator.config.Deployment.MarketDataRequests;
import com.soliscode.simulator.config.Deployment.Protocol;
import com.soliscode.simulator.config.ScenarioException.Problem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * F-009 R-11, AC-15 and AC-16 (T-0136): each population's protocols, a
 * default for each role and the populations' exceptions, checked against
 * the build's protocols and fitted to the scenario.
 */
final class DeploymentProtocolsTest {

    private static final Scenario SCENARIO = ScenarioLoader.parse("three", """
            schema_version: 1
            scenario: { id: three }
            instruments:
              - { id: AAA, starting_price: 10.00, tick_size: 0.01 }
            populations:
              makers:
                kind: MarketMakerAgent
                count: 1
                instruments: ALL
                parameters: { half_spread_ticks: 2, quote_size: 100, inventory_limit: 1000 }
              takers:
                kind: NoiseAgent
                count: 2
                instruments: ALL
                parameters: { wakeup_rate_hz: 1, order_size: 100 }
            """);
    private static final String SPLIT = """
            schema_version: 1
            deployment:
              market:
                connect_to: { host: market.local, port_a: 9876, port_b: 9877 }
                market_data_requests: combined
            %s
            """;
    private static final Protocol FIX_50 = new Protocol("fix-5.0sp2", Map.of());
    /** fix-4.4 for order entry as the loader gives it: with the build's traits, its check's symbol among them. */
    private static final Protocol FIX_OE = new Protocol("fix-4.4", Map.of(), TestProtocols.FIX_ORDER_ENTRY);
    private static final AgentProtocols LOADED = new AgentProtocols(FIX_OE, Protocol.FIX_4_4);

    @Test
    void shouldGiveEveryAgentFix44WithoutAProtocolsBlock() {
        final Deployment deployment = parse("");

        assertThat(deployment.protocols()).isEqualTo(new Deployment.Protocols(FIX_OE, Protocol.FIX_4_4, List.of()));
        assertThat(deployment.protocols(SCENARIO)).containsExactly(LOADED, LOADED, LOADED);
        assertThat(Deployment.local(new Deployment.MarketAddress("h", 1, 2, "M"), MarketDataRequests.PER_INSTRUMENT,
                "S", 1).protocols()).isEqualTo(Deployment.Protocols.DEFAULT);
    }

    @Test
    void shouldGiveEachPopulationItsOwnForTheRolesItNamesAndTheDefaultForTheRest() {
        final Deployment deployment = parse("""
                  protocols:
                    order_entry: { protocol: fix-4.4 }
                    market_data: { protocol: fix-4.4, requests: per-instrument }
                    populations:
                      - population: takers
                        market_data: { protocol: fix-5.0sp2, requests: combined }
                """);

        deployment.sessionNames(SCENARIO);
        final List<AgentProtocols> each = deployment.protocols(SCENARIO);
        assertThat(each).hasSize(3);
        assertThat(each.get(0).marketData()).isEqualTo(new Protocol("fix-4.4", Map.of("requests", "per-instrument")));
        assertThat(each.get(1).marketData()).isEqualTo(new Protocol("fix-5.0sp2", Map.of("requests", "combined")));
        assertThat(each.get(2)).isEqualTo(each.get(1));
        assertThat(each.get(1).orderEntry()).as("the role it does not name keeps the default")
                .isEqualTo(FIX_OE);
        assertThat(each.get(0).marketData().requests(MarketDataRequests.COMBINED))
                .isEqualTo(MarketDataRequests.PER_INSTRUMENT);
        assertThat(each.get(1).marketData().requests(MarketDataRequests.PER_INSTRUMENT))
                .isEqualTo(MarketDataRequests.COMBINED);
    }

    @Test
    void shouldReplaceTheDefaultWholeForARoleAPopulationGives() {
        final Deployment deployment = parse("""
                  protocols:
                    market_data: { protocol: fix-4.4, requests: per-instrument }
                    populations:
                      - { population: takers, market_data: { protocol: fix-5.0sp2 } }
                """);

        final AgentProtocols taker = deployment.protocols(SCENARIO).get(1);
        assertThat(taker.marketData()).isEqualTo(FIX_50);
        assertThat(taker.marketData().requests(MarketDataRequests.COMBINED)).as("the deployment's, not the default's")
                .isEqualTo(MarketDataRequests.COMBINED);
    }

    @Test
    void shouldRefuseAProtocolTheBuildLacksForItsRoleNamingTheProtocolsItHas() {
        assertThat(refused("""
                  protocols:
                    order_entry: { protocol: fix-5.0sp2 }
                    market_data: { protocol: fix-5.0 }
                """)).containsExactly(
                new Problem("deployment.protocols.order_entry.protocol",
                        "this build has no order-entry protocol fix-5.0sp2; it has fix-4.4, fixp-1.1"),
                new Problem("deployment.protocols.market_data.protocol",
                        "this build has no market-data protocol fix-5.0; it has fix-4.4, fix-5.0sp2"));
    }

    @Test
    void shouldRefuseASettingTheProtocolDoesNotTakeInItsRoleAndABadValue() {
        assertThat(refused("""
                  protocols:
                    order_entry: { protocol: fix-4.4, requests: combined }
                    market_data: { protocol: fix-4.4, requests: all, keepalive: 5s }
                """)).containsExactly(
                new Problem("deployment.protocols.order_entry.requests", "fix-4.4 takes no setting requests for "
                        + "order-entry"),
                new Problem("deployment.protocols.market_data.requests", "'all' is not one of per-instrument, "
                        + "combined"),
                new Problem("deployment.protocols.market_data.keepalive", "fix-4.4 takes no setting keepalive for "
                        + "market-data"));
    }

    @Test
    void shouldRefuseUnknownKeysAndAPopulationNamingNoRole() {
        final List<Problem> problems = refused("""
                  protocols:
                    drop_copy: { protocol: fix-4.4 }
                    market_data: { name: fix-4.4 }
                    populations:
                      - { population: takers }
                """);

        assertThat(problems).extracting(Problem::location).contains("deployment.protocols",
                "deployment.protocols.market_data", "deployment.protocols.populations[0]");
    }

    @Test
    void shouldRefuseAPopulationsBlockThatIsNotAListOrHoldsSomethingElse() {
        assertThat(refused("""
                  protocols:
                    populations: { takers: { market_data: { protocol: fix-5.0sp2 } } }
                """)).extracting(Problem::location).containsExactly("deployment.protocols.populations");
        assertThat(refused("""
                  protocols:
                    populations: [ takers ]
                """)).extracting(Problem::location).containsExactly("deployment.protocols.populations[0]");
    }

    @Test
    void shouldRefuseAgainstTheScenarioAPopulationItLacksOrOneListedTwice() {
        final Deployment deployment = parse("""
                  protocols:
                    populations:
                      - { population: takers, market_data: { protocol: fix-5.0sp2 } }
                      - { population: tikers, market_data: { protocol: fix-5.0sp2 } }
                      - { population: takers, market_data: { protocol: fix-4.4 } }
                """);

        final DeploymentException refused =
                catchThrowableOfType(DeploymentException.class, () -> deployment.sessionNames(SCENARIO));
        assertThat(refused.problems()).containsExactly(
                new Problem("deployment.protocols.populations[1].population", "scenario three has no population "
                        + "tikers"),
                new Problem("deployment.protocols.populations[2].population", "population takers is listed twice, "
                        + "also at deployment.protocols.populations[0]"));
    }

    @Test
    void shouldRefuseInSharedModeAPopulationWhoseTwoProtocolsDiffer() {
        final Deployment deployment = TestProtocols.parse("shared.yaml", """
                schema_version: 1
                deployment:
                  sessions: { mode: shared }
                  market:
                    connect_to: { host: market.local, port_a: 9876 }
                  protocols:
                    populations:
                      - { population: takers, market_data: { protocol: fix-5.0sp2 } }
                """);

        final DeploymentException refused =
                catchThrowableOfType(DeploymentException.class, () -> deployment.sessionNames(SCENARIO));
        assertThat(refused.problems()).containsExactly(new Problem("deployment.protocols", "population takers "
                + "would speak fix-4.4 for order entry and fix-5.0sp2 for market data, but in shared mode one "
                + "session carries both"));
    }

    private static Deployment parse(final String protocols) {
        return TestProtocols.parse("d.yaml", SPLIT.formatted(protocols));
    }

    private static List<Problem> refused(final String protocols) {
        return catchThrowableOfType(DeploymentException.class, () -> parse(protocols)).problems();
    }
}

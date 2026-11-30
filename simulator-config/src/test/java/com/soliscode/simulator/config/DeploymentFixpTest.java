/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.config.Deployment.AgentProtocols;
import com.soliscode.simulator.config.Deployment.Protocol;
import com.soliscode.simulator.config.ScenarioException.Problem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * F-009 R-11 and R-02, AC-19 (T-0138): binary order entry, {@code
 * fixp-1.1}, its settings, the market's binary port, and what a
 * deployment with a population on it is refused against a scenario.
 */
final class DeploymentFixpTest {

    private static final Scenario SCENARIO = ScenarioLoader.parse("fixp", """
            schema_version: 1
            scenario: { id: fixp }
            instruments:
              - { id: AAA, starting_price: 10.00, tick_size: 0.01 }
              - { id: SEVENTEEN_LETTERS, starting_price: 10.00, tick_size: 0.01 }
              - { id: FINE, starting_price: 10.00, tick_size: 0.0000000001 }
              - id: BOND
                tick_size: 0.00390625
                starting_price: 100
                lot_size: 1000000
                price_basis: PERCENT_OF_PAR
                asset_class: GOVERNMENT_BOND
                fundamental: { kappa: 0.0001, sigma_s: 0.01 }
            populations:
              takers:
                kind: NoiseAgent
                count: 2
                instruments: [AAA]
                parameters: { wakeup_rate_hz: 1, order_size: 100 }
              wide:
                kind: NoiseAgent
                count: 1
                instruments: [AAA, SEVENTEEN_LETTERS, FINE]
                parameters: { wakeup_rate_hz: 1, order_size: 100 }
              dealers:
                kind: RfqDealerAgent
                count: 1
                instruments: [BOND]
                parameters: { half_spread_ticks: 2, reference_size: 1000000, inventory_limit: 9000000,
                              pass_probability: 0.2, response_time: 1s }
                private_signal: { sigma_n_bps: 0.5, observation_rate_hz: 2 }
            """);
    private static final String CONNECT = """
            schema_version: 1
            deployment:
              sessions: { status_requests: %s }
              market:
                connect_to: { host: market.local, port_a: 9876, port_b: 9877%s }
              protocols:
            %s
            """;
    private static final String TAKERS_ON_FIXP = """
                populations:
                  - { population: takers, order_entry: { protocol: fixp-1.1, application: oe-sbe-v1 } }
            """;
    private static final String FIXP_PORT = ", port_fixp: 9878";
    /** A symbol with a character outside printable US-ASCII. */
    private static final String CAFE = "CAF" + (char) 0xC9;

    @Test
    void shouldLoadFixpForOrderEntryWithItsApplicationAndKeepalive() {
        final Deployment deployment = parse("market_data", FIXP_PORT, """
                    order_entry: { protocol: fixp-1.1, application: oe-sbe-v1, keepalive_interval: 250ms }
                    populations:
                      - { population: takers, order_entry: { protocol: fixp-1.1, application: oe-sbe-v1 } }
                      - { population: wide, order_entry: { protocol: fix-4.4 } }
                      - { population: dealers, order_entry: { protocol: fix-4.4 } }
                """);

        final Protocol fixp = deployment.protocols().orderEntry();
        assertThat(fixp).isEqualTo(new Protocol("fixp-1.1",
                Map.of("application", "oe-sbe-v1", "keepalive_interval", "250ms"), TestProtocols.FIXP_TRAITS));
        assertThat(fixp.keepaliveNanos(1L)).isEqualTo(250_000_000L);
        assertThat(deployment.market().fixpPort()).isEqualTo(9878);
        assertThat(deployment.sessionNames(SCENARIO)).hasSize(4);
        final List<AgentProtocols> each = deployment.protocols(SCENARIO);
        assertThat(each.get(0).orderEntry().keepaliveNanos(7L)).as("no keepalive_interval: the default")
                .isEqualTo(7L);
        assertThat(each.get(0).orderEntry().traits().dialsFixpPort()).isTrue();
        assertThat(each.get(3).orderEntry().name()).isEqualTo(Protocol.FIX_4_4.name());
        assertThat(each.get(3).orderEntry().traits().checkSymbol()).isEqualTo("SIM-ORDER-ENTRY-CHECK");
    }

    @Test
    void shouldRefuseFixpForMarketDataAndWithoutOrWithAnUnknownApplication() {
        assertThat(refused("none", FIXP_PORT, """
                    order_entry: { protocol: fixp-1.1 }
                    market_data: { protocol: fixp-1.1 }
                    populations:
                      - { population: takers, order_entry: { protocol: fixp-1.1, application: oe-sbe-v9 } }
                """)).containsExactly(
                new Problem("deployment.protocols.order_entry", "fixp-1.1 needs the setting application, one of "
                        + "oe-sbe-v1"),
                new Problem("deployment.protocols.market_data.protocol", "this build has no market-data protocol "
                        + "fixp-1.1; it has fix-4.4, fix-5.0sp2"),
                new Problem("deployment.protocols.populations[0].order_entry.application", "this build has no "
                        + "application oe-sbe-v9 for fixp-1.1; it has oe-sbe-v1"));
    }

    @Test
    void shouldRefuseAKeepaliveIntervalThatIsNotWholeMillisecondsWithinRange() {
        for (final String good : List.of("100ms", "10s", "1h")) {
            assertThatNoException().as(good).isThrownBy(() -> parse("none", FIXP_PORT,
                    "    order_entry: { protocol: fixp-1.1, application: oe-sbe-v1, keepalive_interval: " + good
                            + " }"));
        }
        assertThat(refused("none", FIXP_PORT, """
                    order_entry: { protocol: fixp-1.1, application: oe-sbe-v1, keepalive_interval: often }
                    populations:
                      - { population: takers, order_entry: { protocol: fixp-1.1, application: oe-sbe-v1,
                                                              keepalive_interval: 1500us } }
                      - { population: wide, order_entry: { protocol: fixp-1.1, application: oe-sbe-v1,
                                                            keepalive_interval: 99ms } }
                      - { population: dealers, order_entry: { protocol: fixp-1.1, application: oe-sbe-v1,
                                                               keepalive_interval: 61m } }
                """)).containsExactly(
                new Problem("deployment.protocols.order_entry.keepalive_interval", "'often' is not a duration; "
                        + "write it like 10s or 500ms"),
                new Problem("deployment.protocols.populations[0].order_entry.keepalive_interval", "'1500us' is not "
                        + "a whole number of milliseconds, which is all a FIXP keepalive interval can be"),
                new Problem("deployment.protocols.populations[1].order_entry.keepalive_interval", "'99ms' is outside "
                        + "100ms to 1h"),
                new Problem("deployment.protocols.populations[2].order_entry.keepalive_interval", "'61m' is outside "
                        + "100ms to 1h"));
    }

    @Test
    void shouldNeedPortFixpBesideAFixpPopulationAndRefuseItWithNone() {
        assertThat(misfits(parse("none", "", TAKERS_ON_FIXP))).containsExactly(new Problem(
                "deployment.market.connect_to", "a population's order entry is fixp-1.1, so give port_fixp, the "
                        + "market's binary order-entry port, as well as port_a"));
        assertThat(misfits(parse("order_entry", FIXP_PORT, "    order_entry: { protocol: fix-4.4 }"))).containsExactly(
                new Problem("deployment.market.connect_to.port_fixp", "no population's order entry is a protocol on "
                        + "the market's binary order-entry port, such as fixp-1.1, so there is none to give; remove "
                        + "it"));
        assertThat(refused("none", ", port_fixp: 9877", TAKERS_ON_FIXP)).containsExactly(new Problem(
                "deployment.market.connect_to.port_fixp", "port_fixp must differ from port_a and port_b"));
        assertThat(refused("none", ", port_fixp: 9876", TAKERS_ON_FIXP)).extracting(Problem::location)
                .containsExactly("deployment.market.connect_to.port_fixp");
    }

    @Test
    void shouldNeedNoBinaryPortForADefaultOfFixpThatEveryPopulationOverrides() {
        final String everyOverride = """
                    order_entry: { protocol: fixp-1.1, application: oe-sbe-v1 }
                    populations:
                      - { population: takers, order_entry: { protocol: fix-4.4 } }
                      - { population: wide, order_entry: { protocol: fix-4.4 } }
                      - { population: dealers, order_entry: { protocol: fix-4.4 } }
                """;

        final Deployment without = parse("none", "", everyOverride);
        assertThat(without.sessionNames(SCENARIO)).hasSize(4);
        assertThat(without.dialsFixpPort(SCENARIO)).isFalse();
        assertThat(misfits(parse("none", FIXP_PORT, everyOverride))).extracting(Problem::location)
                .containsExactly("deployment.market.connect_to.port_fixp");
        assertThat(parse("none", FIXP_PORT, TAKERS_ON_FIXP).dialsFixpPort(SCENARIO)).isTrue();
    }

    @Test
    void shouldTakeALaunchedMarketsFixpPortOnlyBesideAFixpPopulation() {
        final String launch = """
                schema_version: 1
                deployment:
                  sessions: { status_requests: none }
                  market:
                    launch: { release: 0.1.35, ports: { order_entry: 9876, market_data: 9877%s } }
                  protocols:
                %s
                """;
        assertThat(TestProtocols.parse("l.yaml", launch.formatted(", fixp: 9878", TAKERS_ON_FIXP)).market())
                .isEqualTo(new Deployment.MarketAddress(Deployment.LAUNCHED_MARKET_HOST, 9876, 9877, 9878,
                        Deployment.DEFAULT_MARKET_COMP_ID));
        assertThat(TestProtocols.parse("l.yaml", launch.formatted("", TAKERS_ON_FIXP)).market().fixpPort())
                .as("chosen by the market").isZero();
        assertThat(misfits(TestProtocols.parse("l.yaml", launch.formatted(", fixp: 9878",
                "    order_entry: { protocol: fix-4.4 }")))).extracting(Problem::location)
                .containsExactly("deployment.market.launch.ports.fixp");
        assertThat(catchThrowableOfType(DeploymentException.class, () -> TestProtocols.parse("l.yaml",
                launch.formatted(", fixp: 9877", TAKERS_ON_FIXP))).problems()).containsExactly(new Problem(
                "deployment.market.launch.ports.fixp", "fixp must differ from order_entry and market_data"));
    }

    @Test
    void shouldRefuseAnRfqPopulationOnFixpAtItsProtocolsPlace() {
        final Deployment deployment = parse("market_data", FIXP_PORT, """
                    order_entry: { protocol: fixp-1.1, application: oe-sbe-v1 }
                    populations:
                      - { population: wide, order_entry: { protocol: fix-4.4 } }
                """);

        assertThat(misfits(deployment)).containsExactly(new Problem("deployment.protocols.order_entry",
                "population dealers is RfqDealerAgent, which trades by RFQ, and its order entry, fixp-1.1, cannot "
                        + "carry RFQ"));
    }

    @Test
    void shouldRefuseStatusRequestsOnOrderEntryBesideAFixpPopulationGivenOrByDefault() {
        final Problem refusal = new Problem("deployment.sessions.status_requests", "population takers's order entry, "
                + "fixp-1.1, cannot carry requests for trading status; give market_data or none");
        assertThat(misfits(parse("order_entry", FIXP_PORT, TAKERS_ON_FIXP))).containsExactly(refusal);
        assertThat(misfits(TestProtocols.parse("d.yaml", """
                schema_version: 1
                deployment:
                  market:
                    connect_to: { host: market.local, port_a: 9876, port_b: 9877, port_fixp: 9878 }
                  protocols:
                """ + TAKERS_ON_FIXP))).as("by default").containsExactly(refusal);
        for (final String fine : List.of("market_data", "none")) {
            assertThatNoException().as(fine)
                    .isThrownBy(() -> parse(fine, FIXP_PORT, TAKERS_ON_FIXP).sessionNames(SCENARIO));
        }
    }

    @Test
    void shouldRefuseAgainstARunningMarketASymbolOrTickItsOrderEntryCannotHold() {
        final Deployment deployment = parse("none", FIXP_PORT, """
                    populations:
                      - { population: wide, order_entry: { protocol: fixp-1.1, application: oe-sbe-v1 } }
                """);

        assertThat(misfits(deployment)).containsExactly(
                new Problem("deployment.protocols.populations[0].order_entry", "population wide trades "
                        + "SEVENTEEN_LETTERS, of 17 characters, and its order entry, fixp-1.1, holds a symbol of at "
                        + "most 16"),
                new Problem("deployment.protocols.populations[0].order_entry", "population wide trades FINE, whose "
                        + "tick_size, 0.0000000001, has more than the 9 decimals its order entry, fixp-1.1, holds a "
                        + "price to"));
    }

    @Test
    void shouldLeaveALaunchedMarketsSymbolsAndTicksToItsConfiguration() {
        final Deployment deployment = TestProtocols.parse("l.yaml", """
                schema_version: 1
                deployment:
                  sessions: { status_requests: none }
                  market:
                    launch: { release: 0.1.35 }
                  protocols:
                    populations:
                      - { population: wide, order_entry: { protocol: fixp-1.1, application: oe-sbe-v1 } }
                """);

        assertThatNoException().isThrownBy(() -> deployment.sessionNames(SCENARIO));
    }

    @Test
    void shouldRefuseFixpInSharedMode() {
        final Deployment deployment = TestProtocols.parse("shared.yaml", """
                schema_version: 1
                deployment:
                  sessions: { mode: shared, status_requests: none }
                  market:
                    connect_to: { host: market.local, port_a: 9876, port_fixp: 9878 }
                  protocols:
                """ + TAKERS_ON_FIXP);

        assertThat(misfits(deployment)).containsExactly(new Problem("deployment.protocols", "population takers "
                + "would speak fixp-1.1 for order entry and fix-4.4 for market data, but in shared mode one session "
                + "carries both"));
    }

    @Test
    void shouldRefuseTraitsWithANegativeLimit() {
        assertThatThrownBy(() -> new Deployment.Traits(true, true, -1, 0, false, Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Deployment.Traits(true, true, 0, -1, false, Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRefuseAnyInstrumentNamedAsTheCheckOfAnyPopulationsOrderEntry() {
        final Scenario reserved = ScenarioLoader.parse("reserved", """
                schema_version: 1
                scenario: { id: reserved }
                instruments:
                  - { id: AAA, starting_price: 10.00, tick_size: 0.01 }
                  - { id: SIM-OE-CHECK, starting_price: 10.00, tick_size: 0.01 }
                  - { id: SIM-ORDER-ENTRY-CHECK, starting_price: 10.00, tick_size: 0.01 }
                populations:
                  takers:
                    kind: NoiseAgent
                    count: 1
                    instruments: [AAA]
                    parameters: { wakeup_rate_hz: 1, order_size: 100 }
                  others:
                    kind: NoiseAgent
                    count: 1
                    instruments: [SIM-OE-CHECK, SIM-ORDER-ENTRY-CHECK]
                    parameters: { wakeup_rate_hz: 1, order_size: 100 }
                """);
        final Deployment deployment = parse("market_data", FIXP_PORT, TAKERS_ON_FIXP);

        assertThat(catchThrowableOfType(DeploymentException.class, () -> deployment.sessionNames(reserved))
                .problems()).containsExactly(
                new Problem("deployment.protocols.populations[0].order_entry", "the scenario lists SIM-OE-CHECK, "
                        + "the symbol the connector's check of order entry on the order entry of population takers, "
                        + "fixp-1.1, is sent with; it is reserved, and no instrument may take it"),
                new Problem("deployment.protocols.order_entry", "the scenario lists SIM-ORDER-ENTRY-CHECK, the "
                        + "symbol the connector's check of order entry on the order entry of population others, "
                        + "fix-4.4, is sent with; it is reserved, and no instrument may take it"));
    }

    @Test
    void shouldRefuseASymbolWithACharacterFixpCannotCarry() {
        final Scenario accented = ScenarioLoader.parse("accented", """
                schema_version: 1
                scenario: { id: accented }
                instruments:
                  - { id: "%1$s", starting_price: 10.00, tick_size: 0.01 }
                populations:
                  takers:
                    kind: NoiseAgent
                    count: 1
                    instruments: ["%1$s"]
                    parameters: { wakeup_rate_hz: 1, order_size: 100 }
                """.formatted(CAFE));

        assertThat(catchThrowableOfType(DeploymentException.class,
                () -> parse("market_data", FIXP_PORT, TAKERS_ON_FIXP).sessionNames(accented)).problems())
                .containsExactly(new Problem("deployment.protocols.populations[0].order_entry", "population takers "
                        + "trades " + CAFE + ", which has a character other than printable US-ASCII, and its order "
                        + "entry, fixp-1.1, holds only those in a symbol"));
    }

    @Test
    void shouldCompareProtocolsByNameAndSettingsTheirTraitsFollowingFromThem() {
        final Protocol loaded = new Protocol("fix-4.4", Map.of(), TestProtocols.FIX_ORDER_ENTRY);

        assertThat(loaded).isEqualTo(Protocol.FIX_4_4).hasSameHashCodeAs(Protocol.FIX_4_4);
        assertThat(loaded).isNotEqualTo(new Protocol("fix-4.4", Map.of("requests", "combined")))
                .isNotEqualTo(new Protocol("fix-5.0sp2", Map.of())).isNotEqualTo("fix-4.4");
    }

    private static Deployment parse(final String statusRequests, final String fixpPort, final String protocols) {
        return TestProtocols.parse("d.yaml", CONNECT.formatted(statusRequests, fixpPort, protocols));
    }

    private static List<Problem> refused(final String statusRequests, final String fixpPort,
                                         final String protocols) {
        return catchThrowableOfType(DeploymentException.class, () -> parse(statusRequests, fixpPort, protocols))
                .problems();
    }

    private static List<Problem> misfits(final Deployment deployment) {
        return catchThrowableOfType(DeploymentException.class, () -> deployment.sessionNames(SCENARIO)).problems();
    }
}

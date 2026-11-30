/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.market;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.soliscode.simulator.app.BuiltProtocols;
import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.ScenarioLoader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F-010 R-06 and AC-29 (T-0138): the launched market's binary order
 * entry, derived from the agents' order-entry protocols: switched on, with
 * its port, only when one is on {@code fixp-1.1}; each such agent's
 * order-entry session a FIXP session; and with it on, every instrument's
 * symbol held to what a FIXP session carries.
 */
final class MarketConfigurationFixpTest {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final Instant ANCHOR = Instant.parse("2026-11-29T18:00:00Z");
    private static final Path READY = Path.of("/run/venue/market.ready");
    private static final Path WORK = Path.of("/run/venue/work");
    private static final Map<String, String> SETTINGS = Map.of("application", "oe-sbe-v1");
    private static final Deployment.AgentProtocols FIXP = new Deployment.AgentProtocols(
            new Deployment.Protocol("fixp-1.1", SETTINGS,
                    BuiltProtocols.CATALOG.traits(Deployment.Role.ORDER_ENTRY, "fixp-1.1", SETTINGS)),
            Deployment.Protocol.FIX_4_4);
    private static final Deployment.AgentProtocols FIX = Deployment.AgentProtocols.FIX_4_4;
    /** A client and a dealer of RFQ, on FIX, and a value trader beside them. */
    private static final Scenario RFQ = ScenarioLoader.parse("rfq.yaml", """
            schema_version: 1
            scenario: { id: rfq }
            instruments:
              - { id: AAA, starting_price: 100, tick_size: 0.01, fundamental: { kappa: 0.0, sigma_s: 0.01 } }
            populations:
              clients:
                kind: RfqRequesterAgent
                count: 1
                instruments: ALL
                parameters: { request_rate_hz: 1, order_size: 10, max_position: 100, max_cost_ticks: 2 }
                private_signal: { sigma_n: 0.01, observation_rate_hz: 1 }
              dealers:
                kind: RfqDealerAgent
                count: 1
                instruments: ALL
                parameters: { half_spread_ticks: 2, reference_size: 10, inventory_limit: 100 }
                private_signal: { sigma_n: 0.01, observation_rate_hz: 1 }
              noise:
                kind: NoiseAgent
                count: 1
                instruments: ALL
                parameters: { wakeup_rate_hz: 1, order_size: 10 }
            """);
    private static final Scenario LONG = ScenarioLoader.parse("long.yaml", """
            schema_version: 1
            scenario: { id: long }
            instruments:
              - { id: AAA, starting_price: 10, tick_size: 0.01 }
              - { id: SEVENTEEN_LETTERS, starting_price: 10, tick_size: 0.01 }
            populations:
              noise:
                kind: NoiseAgent
                count: 1
                instruments: [AAA]
                parameters: { wakeup_rate_hz: 1, order_size: 10 }
            """);

    @Test
    void shouldSwitchBinaryOrderEntryOnWithItsPortAndMakeEachSuchAgentsSessionFixp() throws Exception {
        final JsonNode market = write(RFQ, List.of(FIX, FIX, FIXP), new MarketConfiguration.Ports(1, 2, 0, 0, 9884));

        assertThat(market.path("order-entry").path("fixp").path("enabled").asBoolean()).isTrue();
        assertThat(market.path("order-entry").path("fixp").path("port").asInt()).isEqualTo(9884);
        final JsonNode fixp = market.path("firms").get(2).path("sessions").get(0);
        assertThat(fixp.path("target-comp-id").asText()).isEqualTo("N1.OE");
        assertThat(fixp.path("protocol").asText()).isEqualTo("FIXP");
        assertThat(fixp.path("allowed-instruments").asText()).isEqualTo("*");
        assertThat(fixp.path("cancel-on-disconnect").asBoolean(true)).isFalse();
        assertThat(fixp.has("heartbeat-interval")).as("the market refuses one on a FIXP session").isFalse();
        assertThat(fixp.has("rfq-role")).as("in a scenario with RFQ, too").isFalse();
        final JsonNode dealer = market.path("firms").get(1).path("sessions").get(0);
        assertThat(dealer.path("rfq-role").asText()).isEqualTo("DEALER");
        assertThat(dealer.has("protocol")).as("FIX, the market's default").isFalse();
        assertThat(dealer.path("heartbeat-interval").asInt()).isEqualTo(30);
        assertThat(market.path("md-fix").path("dialects").path("[N1.MD]").asText()).isEqualTo("fix.4.4.standard");
    }

    @Test
    void shouldGiveTheMarketPortZeroToChooseAndSwitchItOffWithNoAgentOnFixp() throws Exception {
        assertThat(write(RFQ, List.of(FIX, FIX, FIXP), new MarketConfiguration.Ports(1, 2, 0, 0))
                .path("order-entry").path("fixp").path("port").asInt(-1)).isZero();
        final JsonNode off = write(RFQ, List.of(FIX, FIX, FIX), new MarketConfiguration.Ports(1, 2, 0, 0, 9884))
                .path("order-entry").path("fixp");
        assertThat(off.path("enabled").isBoolean()).as("written either way").isTrue();
        assertThat(off.path("enabled").asBoolean(true)).isFalse();
        assertThat(off.has("port")).isFalse();
    }

    @Test
    void shouldRefuseAMarketYamlThatSetsWhatItDerivesOfBinaryOrderEntry() {
        assertThat(MarketConfiguration.refusals("""
                market:
                  order-entry:
                    fixp: { enabled: true, port: 9880, bind-host: "127.0.0.1" }
                """)).containsExactly(
                "market.order-entry.fixp.enabled: the simulator writes it, from the deployment's order-entry "
                        + "protocols: on when a population's is fixp-1.1 (T-0138); remove it",
                "market.order-entry.fixp.port: the simulator writes it, from the deployment's launch.ports.fixp, or "
                        + "0 for a port the market chooses (T-0138); remove it");
        assertThat(MarketConfiguration.ownedKeys()).contains("market.order-entry.fixp.enabled",
                "market.order-entry.fixp.port");
    }

    @Test
    void shouldRefuseWithBinaryOrderEntryOnAnySymbolTooLongForAFixpSession() {
        assertThat(MarketConfiguration.scenarioRefusals(LONG, List.of(FIXP), null)).containsExactly(
                "scenario.yaml: SEVENTEEN_LETTERS: its symbol has 17 characters, and binary order entry, on for "
                        + "fixp-1.1 with oe-sbe-v1, holds at most 16; the market refuses at its start a symbol it "
                        + "could not carry");
        assertThat(MarketConfiguration.scenarioRefusals(LONG, List.of(FIX), null)).as("off").isEmpty();
        assertThatThrownBy(() -> MarketConfiguration.write(LONG, List.of("N1"), List.of(FIXP), "VENUE", null,
                new MarketConfiguration.Ports(1, 2, 0, 0), READY, WORK, ANCHOR))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("SEVENTEEN_LETTERS");
    }

    private static JsonNode write(final Scenario scenario, final List<Deployment.AgentProtocols> protocols,
                                  final MarketConfiguration.Ports ports) throws Exception {
        return YAML.readTree(MarketConfiguration.write(scenario, List.of("C1", "D1", "N1"), protocols, "VENUE",
                null, ports, READY, WORK, ANCHOR)).path("market");
    }
}

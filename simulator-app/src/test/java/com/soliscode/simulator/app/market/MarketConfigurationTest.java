/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.market;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.soliscode.simulator.app.BuiltProtocols;
import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.config.DeploymentLoader;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.ScenarioLoader;
import com.soliscode.simulator.connector.VenueClock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link MarketConfiguration} (F-010 R-06, AC-06): the
 * market's configuration lists exactly the scenario's instruments and the
 * deployment's sessions, passes {@code market.yaml} through and adds no
 * settings of its own choosing (T-0079), and refuses a {@code
 * market.yaml} that sets what the simulator derives.
 */
final class MarketConfigurationTest {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final Instant ANCHOR = Instant.parse("2026-10-26T18:00:00Z");
    private static final MarketConfiguration.Ports PORTS = new MarketConfiguration.Ports(9880, 9881, 9882, 9883);
    private static final Scenario SCENARIO = ScenarioLoader.parse("two.yaml", """
            schema_version: 1
            scenario: { id: two }
            instruments:
              - { id: AAA, starting_price: 10.00, tick_size: 0.01 }
              - { id: "NO", starting_price: 20.00, tick_size: 0.01, lot_size: 100 }
            populations:
              noise:
                kind: NoiseAgent
                count: 2
                instruments: ALL
                parameters: { wakeup_rate_hz: 1, order_size: 100 }
            """);

    @Test
    void shouldListExactlyTheScenarioInstrumentsAndTheDeploymentSessions() throws Exception {
        final JsonNode market = write(null).path("market");

        assertThat(market.path("instruments")).hasSize(2);
        assertThat(market.path("instruments").get(0).path("symbol").asText()).isEqualTo("AAA");
        assertThat(market.path("instruments").get(1).path("symbol").asText()).isEqualTo("NO");
        assertThat(market.path("instruments").get(1).path("tick").asText()).isEqualTo("0.01");
        assertThat(market.path("instruments").get(1).path("lowest-price").asText()).isEqualTo("0.01");
        assertThat(market.path("instruments").get(1).path("highest-price").asText()).isEqualTo("1000000");
        assertThat(market.path("instruments").get(1).path("lot-size").asLong()).isEqualTo(100L);
        assertThat(market.path("instruments").get(1).path("min-qty").asLong()).isEqualTo(100L);
        assertThat(market.path("firms")).hasSize(2);
        assertThat(market.path("firms").get(1).path("sessions").get(0).path("target-comp-id").asText())
                .isEqualTo("AGENT_B.OE");
        assertThat(market.path("sessions").path("list")).hasSize(2);
        assertThat(market.path("sessions").path("list").get(0).path("target-comp-id").asText())
                .isEqualTo("AGENT_A.MD");
        assertThat(market.path("sessions").path("acceptor-comp-id").asText()).isEqualTo("VENUE");
        assertThat(market.path("order-entry").path("port").asInt()).isEqualTo(9880);
        assertThat(market.path("market-data").path("port").asInt()).isEqualTo(9881);
        assertThat(market.path("drop-copy").path("port").asInt()).isEqualTo(9882);
        assertThat(market.path("readiness-file").asText()).isEqualTo("/run/venue/market.ready");
        assertThat(market.path("work-dir").asText()).isEqualTo("/run/venue/work");
    }

    @Test
    void shouldGiveNoSessionAnRfqRoleWithoutAnRfqPopulation() throws Exception {
        for (final JsonNode firm : write(null).path("market").path("firms")) {
            assertThat(firm.path("sessions").get(0).has("rfq-role")).as("%s", firm.path("name")).isFalse();
        }
    }

    @Test
    void shouldInviteOnlyDealersToQuoteInAScenarioWithRfq() throws Exception {
        final Scenario rfq = ScenarioLoader.parse("rfq.yaml", """
                schema_version: 1
                scenario: { id: rfq }
                instruments:
                  - { id: AAA, starting_price: 100, tick_size: 0.01, fundamental: { kappa: 0.0, sigma_s: 0.01 } }
                populations:
                  clients:
                    kind: RfqRequesterAgent
                    count: 2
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
        final JsonNode firms = YAML.readTree(MarketConfiguration.write(rfq, List.of("C1", "C2", "D1", "N1"), fix44(4),
                "VENUE",
                null, PORTS, Path.of("/run/venue/market.ready"), Path.of("/run/venue/work"), ANCHOR))
                .path("market").path("firms");

        assertThat(firms).hasSize(4);
        assertThat(firms.get(0).path("sessions").get(0).path("rfq-role").asText()).isEqualTo("REQUESTER");
        assertThat(firms.get(1).path("sessions").get(0).path("rfq-role").asText()).isEqualTo("REQUESTER");
        assertThat(firms.get(2).path("sessions").get(0).path("rfq-role").asText()).isEqualTo("DEALER");
        assertThat(firms.get(3).path("sessions").get(0).path("rfq-role").asText())
                .as("an agent that does not quote is not invited").isEqualTo("REQUESTER");
        // T-0122, F-009 R-10: a launched market's firm ids are the party ids the clients name the dealers by.
        final List<String> written = new ArrayList<>();
        firms.forEach(firm -> written.add(firm.path("id").asText()));
        assertThat(DeploymentLoader.parse("launch.yaml", """
                schema_version: 1
                deployment:
                  market:
                    launch: { release: 0.1.35 }
                """, BuiltProtocols.CATALOG).partyIds(rfq)).containsExactlyElementsOf(written);
    }

    @Test
    void shouldAddNoSettingsOfItsOwnChoosing() throws Exception {
        final JsonNode root = write(null);

        // Only what it derives: the bundle's market.yaml says everything else (T-0079).
        assertThat(root.fieldNames()).toIterable().containsExactlyInAnyOrder("market", "server");
        assertThat(root.path("market").fieldNames()).toIterable().containsExactlyInAnyOrder("order-entry",
                "market-data", "drop-copy", "readiness-file", "work-dir", "instruments", "firms", "sessions", "clock",
                "md-fix");
        assertThat(root.path("market").path("md-fix").fieldNames()).toIterable().as("every market-data session's")
                .containsExactly("dialects");
        assertThat(root.path("market").path("sessions").fieldNames()).toIterable()
                .containsExactlyInAnyOrder("acceptor-comp-id", "list");
        assertThat(root.path("market").path("clock").fieldNames()).toIterable().as("the scenario's time rate")
                .containsExactly("rate");
    }

    @Test
    void shouldQuoteEveryString() {
        final String text = MarketConfiguration.write(SCENARIO, List.of("AGENT_A", "AGENT_B"), fix44(2),
                "VENUE", null, PORTS,
                Path.of("/run/venue/market.ready"), Path.of("/run/venue/work"), ANCHOR);

        assertThat(text).contains("symbol: \"NO\"").contains("target-comp-id: \"AGENT_A.MD\"")
                .doesNotContain("symbol: NO");
    }

    @Test
    void shouldPassTheBundlesSettingsThroughBesideWhatItDerives() throws Exception {
        final JsonNode root = write("""
                market:
                  trading-schedule: { mode: DAILY }
                  market-data: { depth: 10 }
                  risk: { max-order-notional: 5 }
                  sessions: { max-auth-failures: 3 }
                  transport: { inbound-queue-capacity: 8192 }
                left-out:
                  market.clock.start: the machine's time
                """);
        final JsonNode market = root.path("market");

        assertThat(market.path("trading-schedule").path("mode").asText()).isEqualTo("DAILY");
        assertThat(market.path("market-data").path("depth").asInt()).isEqualTo(10);
        assertThat(market.path("market-data").path("port").asInt()).isEqualTo(9881);
        assertThat(market.path("risk").path("max-order-notional").asLong()).isEqualTo(5L);
        assertThat(market.path("risk").has("max-daily-qty")).isFalse();
        assertThat(market.path("sessions").path("max-auth-failures").asInt()).isEqualTo(3);
        assertThat(market.path("sessions").path("acceptor-comp-id").asText()).isEqualTo("VENUE");
        assertThat(market.path("transport").path("inbound-queue-capacity").asInt()).isEqualTo(8192);
        assertThat(root.has("left-out")).as("the names of the settings left out are not passed on").isFalse();
    }

    @Test
    void shouldBindEveryMarketDataSessionToItsProtocolsDialect() throws Exception {
        final Deployment.Protocol fix50 = new Deployment.Protocol("fix-5.0sp2", Map.of());
        final JsonNode dialects = YAML.readTree(MarketConfiguration.write(SCENARIO, List.of("AGENT_A", "AGENT_B"),
                List.of(Deployment.AgentProtocols.FIX_4_4, new Deployment.AgentProtocols(Deployment.Protocol.FIX_4_4,
                        fix50)), "VENUE", null, PORTS, Path.of("/run/venue/market.ready"), Path.of("/run/venue/work"),
                ANCHOR)).path("market").path("md-fix").path("dialects");

        // In brackets, so that the market's binder keeps the dot in the session's name.
        assertThat(dialects.properties()).extracting(Map.Entry::getKey)
                .containsExactly("[AGENT_A.MD]", "[AGENT_B.MD]");
        assertThat(dialects.path("[AGENT_A.MD]").asText()).isEqualTo("fix.4.4.standard");
        assertThat(dialects.path("[AGENT_B.MD]").asText()).isEqualTo("fix.5.0sp2.standard");
        assertThatThrownBy(() -> MarketConfiguration.write(SCENARIO, List.of("AGENT_A", "AGENT_B"), fix44(1),
                "VENUE", null, PORTS, Path.of("/run/venue/market.ready"), Path.of("/run/venue/work"), ANCHOR))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("one agent's protocols");
    }

    @Test
    void shouldRefuseSettingsTheSimulatorDerives() {
        final String settings = """
                market:
                  instruments: []
                  firms: []
                  sessions: { list: [], acceptor-comp-id: X, max-auth-failures: 3 }
                  order-entry: { port: 1 }
                  market-data: { depth: 5, port: 2 }
                  md-fix: { default-dialect: fix.4.4.standard, dialects: { A.MD: fix.4.4.standard } }
                  readiness-file: x
                  work-dir: y
                spring: { profiles: { active: x } }
                """;

        assertThat(MarketConfiguration.refusals(settings)).containsExactly(
                "spring: only market: settings are passed to the market",
                "market.firms: the simulator writes it, from the scenario's agents and the deployment's session "
                        + "names; remove it",
                "market.instruments: the simulator writes it, from the scenario's instruments; remove it",
                "market.market-data.port: the simulator writes it, from the deployment, or 0 for a port the market "
                        + "chooses; remove it",
                "market.md-fix.dialects: the simulator writes it, from the deployment's market-data protocol for "
                        + "each population (T-0136); remove it",
                "market.order-entry.port: the simulator writes it, from the deployment, or 0 for a port the market "
                        + "chooses; remove it",
                "market.readiness-file: the simulator writes it, from the run directory; remove it",
                "market.sessions.acceptor-comp-id: the simulator writes it, from the deployment's comp_id; remove it",
                "market.sessions.list: the simulator writes it, from the scenario's agents and the deployment's "
                        + "session names; remove it",
                "market.work-dir: the simulator writes it, from the run directory; remove it");
        assertThatThrownBy(() -> write(settings)).isInstanceOf(IllegalArgumentException.class);
    }

    /** A derived setting written with dots in its keys is as much a second source as one written nested (T-0136). */
    @Test
    void shouldRefuseDerivedSettingsWrittenWithDotsInTheirKeys() {
        assertThat(MarketConfiguration.refusals("""
                market:
                  md-fix.dialects.[A.MD]: fix.5.0sp2.standard
                  sessions.list: []
                  md-fix: { default-dialect: fix.4.4.standard }
                """)).containsExactly(
                "market.md-fix.dialects: the simulator writes it, from the deployment's market-data protocol for "
                        + "each population (T-0136); remove it",
                "market.sessions.list: the simulator writes it, from the scenario's agents and the deployment's "
                        + "session names; remove it");
    }

    /** The market binds with Spring Boot's relaxed binding: each spelling it binds is a second source (T-0153). */
    @Test
    void shouldRefuseDerivedSettingsInEverySpellingTheMarketBinds() {
        final String settings = """
                market:
                  mdFix:
                    dialects: { "[A.MD]": fix.4.4.standard, "[B.MD]": fix.5.0sp2.standard }
                  sessions: { acceptor_comp_id: X }
                  READINESS-FILE: x
                  "[workdir]": y
                  orderEntry: { FIXP: { Enabled: true } }
                  md.fix.dialects: not md-fix
                """;

        assertThat(MarketConfiguration.refusals(settings)).containsExactly(
                "market.mdFix.dialects: the market reads it as market.md-fix.dialects, which the simulator writes, "
                        + "from the deployment's market-data protocol for each population (T-0136); remove it",
                "market.orderEntry.FIXP.Enabled: the market reads it as market.order-entry.fixp.enabled, which the "
                        + "simulator writes, from the deployment's order-entry protocols: on when a population's is "
                        + "fixp-1.1 (T-0138); remove it",
                "market.READINESS-FILE: the market reads it as market.readiness-file, which the simulator writes, "
                        + "from the run directory; remove it",
                "market.sessions.acceptor_comp_id: the market reads it as market.sessions.acceptor-comp-id, which "
                        + "the simulator writes, from the deployment's comp_id; remove it",
                "market[workdir]: the market reads it as market.work-dir, which the simulator writes, from the run "
                        + "directory; remove it");
        assertThatThrownBy(() -> write(settings)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("market.mdFix.dialects");
    }

    /** The market's own spelling and another of the same setting are each refused, once, where each is written. */
    @Test
    void shouldRefuseEachSpellingOfADerivedSettingOnce() {
        assertThat(MarketConfiguration.refusals("""
                market:
                  md-fix: { dialects: { "[A.MD]": fix.4.4.standard } }
                  md_fix.dialects.[B.MD]: fix.4.4.standard
                  MD-FIX: { DIALECTS: { "[C.MD]": fix.4.4.standard }, default-dialect: fix.4.4.standard }
                  md-fix[dialects]: { "[D.MD]": fix.4.4.standard }
                """)).containsExactly(
                "market.md-fix.dialects: the simulator writes it, from the deployment's market-data protocol for "
                        + "each population (T-0136); remove it",
                "market.md_fix.dialects: the market reads it as market.md-fix.dialects, which the simulator writes, "
                        + "from the deployment's market-data protocol for each population (T-0136); remove it",
                "market.MD-FIX.DIALECTS: the market reads it as market.md-fix.dialects, which the simulator writes, "
                        + "from the deployment's market-data protocol for each population (T-0136); remove it",
                "market.md-fix[dialects]: the market reads it as market.md-fix.dialects, which the simulator writes, "
                        + "from the deployment's market-data protocol for each population (T-0136); remove it");
        assertThat(MarketConfiguration.refusals("market:\n  \"[md-fix]\": { dialects: {} }\n  INSTRUMENTS_: []\n"))
                .as("a bracketed element binds only as its letters and digits; punctuation after them is skipped")
                .containsExactly("market.INSTRUMENTS_: the market reads it as market.instruments, which the "
                        + "simulator writes, from the scenario's instruments; remove it");
    }

    @Test
    void shouldRefuseTheFieldsTheSimulatorWritesForAnInstrumentInEverySpellingTheMarketBinds() {
        assertThat(MarketConfiguration.refusals("""
                each-instrument: { Tick: "0.01", lotSize: 100, "[symbol]": X, eod: {} }
                by-instrument: { NOTE: { PRICE_BASIS: PER_UNIT, reference: { coupon-rate: "4.5" } } }
                """)).containsExactly(
                "each-instrument.lotSize: the market reads it as lot-size, which the simulator writes, from the "
                        + "scenario's lot_size; remove it",
                "each-instrument[symbol]: the market reads it as symbol, which the simulator writes, from the "
                        + "scenario's instrument id; remove it",
                "each-instrument.Tick: the market reads it as tick, which the simulator writes, from the scenario's "
                        + "tick_size; remove it",
                "by-instrument.NOTE.PRICE_BASIS: the market reads it as price-basis, which the simulator writes, "
                        + "from the scenario's price_basis; remove it");
    }

    /** The simulator reads start and offset only where the market's own spelling nests them, to anchor the clock. */
    @Test
    void shouldRefuseTheClocksSettingsInASpellingTheSimulatorDoesNotRead() {
        assertThat(MarketConfiguration.refusals("market:\n  Clock: { Start: \"2026-10-27T13:25:00Z\" }\n"))
                .containsExactly("market.Clock.Start: the market reads it as market.clock.start, which the simulator "
                        + "reads to anchor the market's clock; write it as clock: start: under market:");
        assertThat(MarketConfiguration.refusals("market:\n  clock.offset: -6h\n"))
                .containsExactly("market.clock.offset: written as one key, which the market reads but the simulator "
                        + "does not; the simulator reads it to anchor the market's clock; write it as clock: offset: "
                        + "under market:");
        assertThat(MarketConfiguration.refusals("""
                market:
                  clock: { start: "2026-10-27T13:25:00Z", ANCHOR: "2026-10-26T18:00:00Z" }
                """)).containsExactly("market.clock.ANCHOR: the market reads it as market.clock.anchor, which the "
                + "simulator writes when market.clock.start or offset moves the market's clock, from the moment it "
                + "starts the market, to keep its orders in the market's time; remove it");
        assertThat(MarketConfiguration.refusals(
                "market:\n  clock: { start: \"2026-10-27T13:25:00Z\", anchor: null }\n"))
                .as("a null anchor is still a key the market reads").singleElement().asString()
                .startsWith("market.clock.anchor: the simulator writes it");
        assertThat(MarketConfiguration.refusals("market:\n  clock: { \"start.x\": 1 }\n"))
                .as("nested under clock:, not one key").containsExactly("market.clock.start: the market reads it as "
                        + "market.clock.start, which the simulator reads to anchor the market's clock; write it as "
                        + "clock: start: under market:");
        assertThat(MarketConfiguration.refusals("market:\n  clock: { offset: -6h, rate_: 2 }\n"))
                .containsExactly("market.clock.rate_: the market reads it as market.clock.rate, which the simulator "
                        + "writes, from the scenario's time_rate, 1 unless it is ACCELERATED; remove it");
    }

    @Test
    void shouldAcceptSettingsThatAreEmptyOrJustMarket() {
        assertThat(MarketConfiguration.refusals("")).isEmpty();
        assertThat(MarketConfiguration.refusals("# nothing\n")).isEmpty();
        assertThat(MarketConfiguration.refusals("market:\n  market-data: { depth: 5 }\n")).isEmpty();
        assertThat(MarketConfiguration.refusals("market: {}\n")).isEmpty();
        assertThat(MarketConfiguration.refusals("- a list\n")).containsExactly("must be a mapping holding market:");
        assertThat(MarketConfiguration.refusals("market: 3\n"))
                .containsExactly("market: must be a mapping of the market's settings");
    }

    @Test
    void shouldTakeTheNamesOfSettingsLeftOutAsAMappingOfReasons() {
        assertThat(MarketConfiguration.refusals("left-out:\n  market.clock.start: the machine's time\n")).isEmpty();
        assertThat(MarketConfiguration.refusals("left-out: [market.clock.start]\n"))
                .containsExactly("left-out: must be a mapping of settings to why each is left out");
        assertThat(MarketConfiguration.refusals("left-out:\n  market.clock.start: { why: none }\n"))
                .containsExactly("left-out: market.clock.start: must be the reason, as text");
    }

    @Test
    void shouldAnchorAMovedClockAndKnowHowItReads() throws Exception {
        final String settings = """
                market:
                  clock: { start: "2026-10-27T13:25:00Z" }
                """;

        final JsonNode clock = write(settings).path("market").path("clock");

        assertThat(clock.path("anchor").asText()).isEqualTo("2026-10-26T18:00:00Z");
        assertThat(clock.path("start").asText()).isEqualTo("2026-10-27T13:25:00Z");
        assertThat(clock.path("rate").asDouble()).as("the scenario runs on the wall clock").isEqualTo(1.0);
        assertThat(MarketConfiguration.venueClock(settings, ANCHOR, 1.0))
                .isEqualTo(new VenueClock(ANCHOR, Instant.parse("2026-10-27T13:25:00Z"), 1.0));
        assertThat(MarketConfiguration.venueClock("market:\n  clock: { offset: -6h }\n", ANCHOR, 1.0).at(ANCHOR))
                .isEqualTo(ANCHOR.minus(Duration.ofHours(6)));
        assertThat(MarketConfiguration.venueClock("market:\n  clock: { offset: PT30M }\n", ANCHOR, 1.0).at(ANCHOR))
                .isEqualTo(ANCHOR.plus(Duration.ofMinutes(30)));
    }

    /** Every unit of Spring's short form moves the clock by that unit, as the market reads it. */
    @Test
    void shouldReadAnOffsetInEachUnitOfTheShortForm() {
        assertThat(offsetBy("1500ns")).isEqualTo(Duration.ofNanos(1_500));
        assertThat(offsetBy("250us")).isEqualTo(Duration.ofNanos(250_000));
        assertThat(offsetBy("750ms")).isEqualTo(Duration.ofMillis(750));
        assertThat(offsetBy("-45s")).isEqualTo(Duration.ofSeconds(-45));
        assertThat(offsetBy("+20m")).isEqualTo(Duration.ofMinutes(20));
        assertThat(offsetBy("3h")).isEqualTo(Duration.ofHours(3));
        assertThat(offsetBy("2d")).isEqualTo(Duration.ofDays(2));
        assertThatThrownBy(() -> offsetBy("soon"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("market.clock.offset is not a duration: soon");
    }

    @Test
    void shouldLeaveAClockOnTheMachinesTimeUnanchoredAtARateOfOne() throws Exception {
        final JsonNode clock = write(null).path("market").path("clock");

        assertThat(clock.has("anchor")).isFalse();
        assertThat(clock.path("rate").asDouble()).isEqualTo(1.0);
        assertThat(MarketConfiguration.venueClock(null, ANCHOR, 1.0).at(ANCHOR.plusSeconds(5)))
                .isEqualTo(ANCHOR.plusSeconds(5));
    }

    /** An accelerated scenario's market runs its clock at the scenario's rate, from where market.yaml says (T-0081). */
    @Test
    void shouldRunAnAcceleratedScenariosMarketClockAtItsRate() throws Exception {
        final Scenario fast = ScenarioLoader.parse("fast.yaml", """
                schema_version: 1
                scenario: { id: fast, duration: 1h, time_mode: ACCELERATED, time_rate: 20 }
                instruments:
                  - { id: AAA, starting_price: 10.00, tick_size: 0.01 }
                populations:
                  noise:
                    kind: NoiseAgent
                    count: 1
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 1, order_size: 100 }
                """);
        final String settings = "market:\n  clock: { start: \"2026-10-28T20:30:00Z\" }\n";

        final JsonNode clock = YAML.readTree(MarketConfiguration.write(fast, List.of("AGENT_A"), fix44(1),
                "VENUE", settings,
                PORTS, Path.of("/run/venue/market.ready"), Path.of("/run/venue/work"), ANCHOR))
                .path("market").path("clock");

        assertThat(clock.path("rate").asDouble()).isEqualTo(20.0);
        assertThat(clock.path("anchor").asText()).isEqualTo(ANCHOR.toString());
        assertThat(MarketConfiguration.venueClock(settings, ANCHOR, 20.0).at(ANCHOR.plusSeconds(180)))
                .as("three minutes are an hour").isEqualTo(Instant.parse("2026-10-28T21:30:00Z"));
        assertThat(MarketConfiguration.scenarioRefusals(fast, fix44(1), settings)).isEmpty();
        assertThat(MarketConfiguration.scenarioRefusals(fast, fix44(1), "market:\n  matching: {}\n")).singleElement()
                .asString().startsWith("market.yaml: market.clock: an ACCELERATED scenario's market runs its clock");
        assertThat(MarketConfiguration.scenarioRefusals(fast, fix44(1), null)).hasSize(1);
    }

    @Test
    void shouldRefuseAClockTheSimulatorCannotKeepInStepWith() {
        assertThat(MarketConfiguration.refusals("market:\n  clock: { rate: 2.0 }\n"))
                .singleElement().asString().startsWith("market.clock.rate: the simulator writes it");
        assertThat(MarketConfiguration.refusals("""
                market:
                  clock: { start: "2026-10-27T13:25:00Z", anchor: "2026-10-26T18:00:00Z" }
                """)).singleElement().asString().startsWith("market.clock.anchor: the simulator writes it");
        assertThat(MarketConfiguration.refusals("market:\n  clock: { start: tomorrow }\n"))
                .singleElement().asString().startsWith("market.clock.start: not an instant");
        assertThat(MarketConfiguration.refusals("market:\n  clock: { offset: soon }\n"))
                .singleElement().asString().startsWith("market.clock.offset: not a duration");
        assertThat(MarketConfiguration.refusals("market:\n  clock: { anchor: \"2026-10-26T18:00:00Z\" }\n"))
                .as("an anchor alone does not move the clock, and is the bundle's to give").isEmpty();
    }

    @Test
    void shouldGiveEveryInstrumentTheSettingsForEachInstrument() throws Exception {
        final JsonNode instruments = write("""
                each-instrument:
                  schedule: { open-time: "09:30:01", closing-uncross-time: "16:00" }
                  price-band: { enabled: true, reference: LAST_TRADE, width-bps: 500 }
                """).path("market").path("instruments");

        assertThat(instruments).hasSize(2);
        for (final JsonNode instrument : instruments) {
            assertThat(instrument.path("schedule").path("open-time").asText()).isEqualTo("09:30:01");
            assertThat(instrument.path("price-band").path("width-bps").asInt()).isEqualTo(500);
            assertThat(instrument.path("tick").asText()).isEqualTo("0.01");
        }
        assertThat(instruments.get(0).path("symbol").asText()).isEqualTo("AAA");
    }

    /** A bond's settings of its own, such as its reference data, and its price basis, from the scenario (T-0081). */
    @Test
    void shouldGiveOneInstrumentItsOwnSettingsAndEachItsPriceBasis() throws Exception {
        final Scenario bonds = ScenarioLoader.parse("bonds.yaml", """
                schema_version: 1
                scenario: { id: bonds }
                instruments:
                  - { id: NOTE, starting_price: 99.5, tick_size: 0.00390625, lot_size: 1000000,
                      price_basis: PERCENT_OF_PAR }
                  - { id: SHARE, starting_price: 20, tick_size: 0.01 }
                populations:
                  noise:
                    kind: NoiseAgent
                    count: 1
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 1, order_size: 1000000 }
                """);
        final String settings = """
                each-instrument:
                  eod: { settlement-lag-days: 1 }
                by-instrument:
                  NOTE:
                    reference: { security-type: TNOTE, security-id: "91282CJL6", coupon-rate: "4.5" }
                    eod: { settlement-lag-days: 2 }
                """;

        final JsonNode instruments = YAML.readTree(MarketConfiguration.write(bonds, List.of("AGENT_A"), fix44(1),
                "VENUE",
                settings, PORTS, Path.of("/run/venue/market.ready"), Path.of("/run/venue/work"), ANCHOR))
                .path("market").path("instruments");

        assertThat(instruments.get(0).path("price-basis").asText()).isEqualTo("PERCENT_OF_PAR");
        assertThat(instruments.get(0).path("reference").path("security-id").asText()).isEqualTo("91282CJL6");
        assertThat(instruments.get(0).path("eod").path("settlement-lag-days").asInt())
                .as("its own settings after those for every instrument").isEqualTo(2);
        assertThat(instruments.get(1).path("price-basis").asText()).isEqualTo("PER_UNIT");
        assertThat(instruments.get(1).has("reference")).isFalse();
        assertThat(instruments.get(1).path("eod").path("settlement-lag-days").asInt()).isEqualTo(1);
        assertThat(MarketConfiguration.scenarioRefusals(bonds, fix44(1), settings)).isEmpty();
    }

    @Test
    void shouldRefuseSettingsForOneInstrumentThatTheSimulatorWritesOrThatTheScenarioDoesNotList() {
        assertThat(MarketConfiguration.refusals("by-instrument: { NOTE: { tick: \"0.01\", price-basis: PER_UNIT } }\n"))
                .containsExactly(
                        "by-instrument.NOTE.price-basis: the simulator writes it, from the scenario's price_basis; "
                                + "remove it",
                        "by-instrument.NOTE.tick: the simulator writes it, from the scenario's tick_size; remove it");
        assertThat(MarketConfiguration.refusals("by-instrument: { NOTE: 1 }\n")).containsExactly(
                "by-instrument.NOTE: must be a mapping of the market's settings for the instrument");
        assertThat(MarketConfiguration.scenarioRefusals(SCENARIO, fix44(2), "by-instrument: { GONE: { eod: {} } }\n"))
                .containsExactly("market.yaml: by-instrument.GONE: the scenario lists no instrument GONE");
        assertThatThrownBy(() -> write("by-instrument: { GONE: { eod: {} } }\n"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("GONE");
    }

    @Test
    void shouldRefuseSettingsForEachInstrumentThatTheSimulatorDerives() {
        assertThat(MarketConfiguration.refusals("each-instrument: { lot-size: 100, symbol: X, eod: {} }\n"))
                .containsExactly(
                        "each-instrument.lot-size: the simulator writes it, from the scenario's lot_size; remove it",
                        "each-instrument.symbol: the simulator writes it, from the scenario's instrument id; "
                                + "remove it");
        assertThat(MarketConfiguration.refusals("each-instrument: [ schedule ]\n"))
                .containsExactly("each-instrument: must be a mapping of the market's settings for an instrument");
    }

    /** Each instrument's prices as the market takes them (release 0.1.24): decimal strings of its tick, as written. */
    @Test
    void shouldGiveTheMarketEachInstrumentsTickAsWritten() throws Exception {
        final Scenario ticks = ScenarioLoader.parse("ticks.yaml", """
                schema_version: 1
                scenario: { id: ticks }
                instruments:
                  - { id: NICKEL, starting_price: 20.05, tick_size: 0.05 }
                  - { id: BOND, starting_price: 99.515625, tick_size: 0.00390625 }
                  - { id: WHOLE, starting_price: 125, tick_size: 5 }
                populations:
                  noise:
                    kind: NoiseAgent
                    count: 1
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                """);

        final JsonNode instruments = YAML.readTree(MarketConfiguration.write(ticks, List.of("AGENT_A"), fix44(1),
                "VENUE", null,
                PORTS, Path.of("/run/venue/market.ready"), Path.of("/run/venue/work"), ANCHOR))
                .path("market").path("instruments");

        assertThat(instruments.findValuesAsText("tick")).containsExactly("0.05", "0.00390625", "5");
        assertThat(instruments.findValuesAsText("lowest-price")).containsExactly("0.05", "0.00390625", "5");
        assertThat(instruments.findValuesAsText("highest-price")).containsExactly("5000000", "390625", "500000000");
        assertThat(MarketConfiguration.tickRefusals(ticks)).isEmpty();
    }

    @Test
    void shouldRefuseATickWithMoreDecimalsThanTheMarketHoldsPricesTo() {
        final Scenario fine = ScenarioLoader.parse("fine.yaml", """
                schema_version: 1
                scenario: { id: fine }
                instruments:
                  - { id: OK, starting_price: 1, tick_size: 0.000000001 }
                  - { id: TOOFINE, starting_price: 1, tick_size: 0.0000000001 }
                populations:
                  noise:
                    kind: NoiseAgent
                    count: 1
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                """);

        assertThat(MarketConfiguration.tickRefusals(fine)).containsExactly(
                "TOOFINE: its tick_size, 0.0000000001, has more than the 9 decimals the market holds prices to");
        assertThatThrownBy(() -> MarketConfiguration.write(fine, List.of("AGENT_A"), fix44(1), "VENUE", null, PORTS,
                Path.of("/run/venue/market.ready"), Path.of("/run/venue/work"), ANCHOR))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("TOOFINE");
    }

    private static JsonNode write(final String settings) throws Exception {
        return YAML.readTree(MarketConfiguration.write(SCENARIO, List.of("AGENT_A", "AGENT_B"), fix44(2),
                "VENUE", settings,
                PORTS, Path.of("/run/venue/market.ready"), Path.of("/run/venue/work"), ANCHOR));
    }

    /** How far a {@code market.clock.offset} of {@code offset} puts the market's clock from the machine's. */
    private static Duration offsetBy(final String offset) {
        final String settings = "market:\n  clock: { offset: \"" + offset + "\" }\n";
        return Duration.between(ANCHOR, MarketConfiguration.venueClock(settings, ANCHOR, 1.0).at(ANCHOR));
    }

    /** Each of {@code agents} agents' sessions speaking FIX 4.4. */
    private static List<Deployment.AgentProtocols> fix44(final int agents) {
        return Collections.nCopies(agents, Deployment.AgentProtocols.FIX_4_4);
    }
}

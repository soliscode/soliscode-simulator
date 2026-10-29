package com.soliscode.simulator.app.market;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.ScenarioLoader;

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
    void shouldAddNoSettingsOfItsOwnChoosing() throws Exception {
        final JsonNode root = write(null);

        // Only what it derives: the bundle's market.yaml says everything else (T-0079).
        assertThat(root.fieldNames()).toIterable().containsExactlyInAnyOrder("market", "server");
        assertThat(root.path("market").fieldNames()).toIterable().containsExactlyInAnyOrder("order-entry",
                "market-data", "drop-copy", "readiness-file", "work-dir", "instruments", "firms", "sessions");
        assertThat(root.path("market").path("sessions").fieldNames()).toIterable()
                .containsExactlyInAnyOrder("acceptor-comp-id", "list");
    }

    @Test
    void shouldQuoteEveryString() {
        final String text = MarketConfiguration.write(SCENARIO, List.of("AGENT_A", "AGENT_B"), "VENUE", null, PORTS,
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
    void shouldRefuseSettingsTheSimulatorDerives() {
        final String settings = """
                market:
                  instruments: []
                  firms: []
                  sessions: { list: [], acceptor-comp-id: X, max-auth-failures: 3 }
                  order-entry: { port: 1 }
                  market-data: { depth: 5, port: 2 }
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
                "market.order-entry.port: the simulator writes it, from the deployment, or 0 for a port the market "
                        + "chooses; remove it",
                "market.readiness-file: the simulator writes it, from the run directory; remove it",
                "market.sessions.acceptor-comp-id: the simulator writes it, from the deployment's comp_id; remove it",
                "market.sessions.list: the simulator writes it, from the scenario's agents and the deployment's "
                        + "session names; remove it",
                "market.work-dir: the simulator writes it, from the run directory; remove it");
        assertThatThrownBy(() -> write(settings)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldAcceptSettingsThatAreEmptyOrJustMarket() {
        assertThat(MarketConfiguration.refusals("")).isEmpty();
        assertThat(MarketConfiguration.refusals("# nothing\n")).isEmpty();
        assertThat(MarketConfiguration.refusals("market:\n  market-data: { depth: 5 }\n")).isEmpty();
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
    void shouldAnchorAMovedClockAndKnowHowFarItIsAhead() throws Exception {
        final String settings = """
                market:
                  clock: { start: "2026-10-27T13:25:00Z", rate: 1.0 }
                """;

        final JsonNode clock = write(settings).path("market").path("clock");

        assertThat(clock.path("anchor").asText()).isEqualTo("2026-10-26T18:00:00Z");
        assertThat(clock.path("start").asText()).isEqualTo("2026-10-27T13:25:00Z");
        assertThat(MarketConfiguration.venueClockOffset(settings, ANCHOR))
                .isEqualTo(Duration.ofHours(19).plusMinutes(25));
        assertThat(MarketConfiguration.venueClockOffset("market:\n  clock: { offset: -6h }\n", ANCHOR))
                .isEqualTo(Duration.ofHours(-6));
        assertThat(MarketConfiguration.venueClockOffset("market:\n  clock: { offset: PT30M }\n", ANCHOR))
                .isEqualTo(Duration.ofMinutes(30));
    }

    @Test
    void shouldLeaveAClockOnTheMachinesTimeUnanchored() throws Exception {
        assertThat(write("market:\n  clock: { rate: 1.0 }\n").path("market").path("clock").has("anchor")).isFalse();
        assertThat(MarketConfiguration.venueClockOffset("market:\n  clock: { rate: 1.0 }\n", ANCHOR))
                .isEqualTo(Duration.ZERO);
        assertThat(MarketConfiguration.venueClockOffset(null, ANCHOR)).isEqualTo(Duration.ZERO);
    }

    @Test
    void shouldRefuseAClockTheSimulatorCannotKeepInStepWith() {
        assertThat(MarketConfiguration.refusals("market:\n  clock: { rate: 2.0 }\n"))
                .singleElement().asString().startsWith("market.clock.rate: the simulator's time runs");
        assertThat(MarketConfiguration.refusals("market:\n  clock: { rate: fast }\n")).hasSize(1);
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

        final JsonNode instruments = YAML.readTree(MarketConfiguration.write(ticks, List.of("AGENT_A"), "VENUE", null,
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
        assertThatThrownBy(() -> MarketConfiguration.write(fine, List.of("AGENT_A"), "VENUE", null, PORTS,
                Path.of("/run/venue/market.ready"), Path.of("/run/venue/work"), ANCHOR))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("TOOFINE");
    }

    private static JsonNode write(final String settings) throws Exception {
        return YAML.readTree(MarketConfiguration.write(SCENARIO, List.of("AGENT_A", "AGENT_B"), "VENUE", settings,
                PORTS, Path.of("/run/venue/market.ready"), Path.of("/run/venue/work"), ANCHOR));
    }
}

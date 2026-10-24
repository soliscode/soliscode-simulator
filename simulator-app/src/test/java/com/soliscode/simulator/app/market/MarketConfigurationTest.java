package com.soliscode.simulator.app.market;

import java.nio.file.Path;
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
        assertThat(market.path("instruments").get(1).path("tick-size").asLong()).isEqualTo(10_000L);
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
                Path.of("/run/venue/market.ready"), Path.of("/run/venue/work"));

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

    private static JsonNode write(final String settings) throws Exception {
        return YAML.readTree(MarketConfiguration.write(SCENARIO, List.of("AGENT_A", "AGENT_B"), "VENUE", settings,
                PORTS, Path.of("/run/venue/market.ready"), Path.of("/run/venue/work")));
    }
}

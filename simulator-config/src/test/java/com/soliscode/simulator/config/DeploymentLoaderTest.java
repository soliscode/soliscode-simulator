/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.agent.api.SessionMode;
import com.soliscode.simulator.config.Deployment.MarketAddress;
import com.soliscode.simulator.config.Deployment.MarketDataRequests;
import com.soliscode.simulator.config.Deployment.SessionName;
import com.soliscode.simulator.config.Deployment.StatusRequestType;
import com.soliscode.simulator.config.Deployment.StatusRequests;
import com.soliscode.simulator.config.ScenarioException.Problem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * Unit tests for {@link DeploymentLoader} and for fitting a {@link
 * Deployment} to a scenario (F-009): parsing and defaults, both session
 * modes and both request modes, the session-naming rule and its
 * overrides, and each way a deployment is refused.
 */
final class DeploymentLoaderTest {

    private static final String MINIMAL = """
            schema_version: 1
            deployment:
              market:
                connect_to: { host: market.local, port_a: 9876, port_b: 9877 }
            """;
    private static final String SCENARIO = """
            schema_version: 1
            scenario: { id: paired }
            instruments:
              - { id: AAPL, starting_price: 100 }
            populations:
              makers:
                kind: MarketMakerAgent
                count: 1
                instruments: ALL
                parameters: { half_spread_ticks: 2, quote_size: 100, inventory_limit: 1000 }
              noise:
                kind: NoiseAgent
                count: 3
                instruments: ALL
                parameters: { wakeup_rate_hz: 1, order_size: 1 }
            """;

    // ---- parsing -----------------------------------------------------------

    @Test
    void shouldLoadAMinimalDeploymentWithItsDefaults() {
        final Deployment deployment = TestProtocols.parse("minimal.yaml", MINIMAL);

        assertThat(deployment.source()).isEqualTo("minimal.yaml");
        assertThat(deployment.sessionMode()).isEqualTo(SessionMode.SPLIT);
        assertThat(deployment.heartbeatIntervalSeconds()).as("the FIX 4.4 convention").isEqualTo(30);
        assertThat(deployment.market()).isEqualTo(new MarketAddress("market.local", 9876, 9877, "MARKET"));
        assertThat(deployment.marketDataRequests()).isEqualTo(MarketDataRequests.PER_INSTRUMENT);
        assertThat(deployment.statusRequests()).as("on order entry").isEqualTo(StatusRequests.ORDER_ENTRY);
        assertThat(deployment.statusRequestType()).as("subscribing").isEqualTo(StatusRequestType.SUBSCRIBE);
        assertThat(deployment.naming().pattern()).isEqualTo("SIM_AGENT{n}");
        assertThat(deployment.naming().firstNumber()).isEqualTo(1);
        assertThat(deployment.naming().names()).isEmpty();
    }

    @Test
    void shouldLoadEverySetting() {
        final Deployment deployment = TestProtocols.parse("full.yaml", """
                schema_version: 1
                deployment:
                  topology: A
                  sessions:
                    mode: split
                    heartbeat_interval: 10s
                    status_requests: market_data
                    status_request_type: snapshot
                    name_pattern: "DESK-{population}-{index}"
                    first_number: 10
                    names:
                      - { population: makers, index: 0, name: MM.PRIMARY }
                  market:
                    connect_to: { host: 10.0.0.7, port_a: 1, port_b: 65535, comp_id: VENUE }
                    market_data_requests: combined
                """);

        assertThat(deployment.market()).isEqualTo(new MarketAddress("10.0.0.7", 1, 65_535, "VENUE"));
        assertThat(deployment.heartbeatIntervalSeconds()).isEqualTo(10);
        assertThat(deployment.marketDataRequests()).isEqualTo(MarketDataRequests.COMBINED);
        assertThat(deployment.statusRequests()).isEqualTo(StatusRequests.MARKET_DATA);
        assertThat(deployment.statusRequestType()).isEqualTo(StatusRequestType.SNAPSHOT);
        assertThat(deployment.naming().pattern()).isEqualTo("DESK-{population}-{index}");
        assertThat(deployment.naming().firstNumber()).isEqualTo(10);
        assertThat(deployment.naming().names()).containsExactly(new SessionName("makers", 0, "MM.PRIMARY"));
    }

    @Test
    void shouldLoadBothSessionModesAndBothRequestModes() {
        final Deployment shared = TestProtocols.parse("shared.yaml", """
                schema_version: 1
                deployment:
                  sessions: { mode: shared }
                  market:
                    connect_to: { host: market.local, port_a: 9876 }
                    market_data_requests: per-instrument
                """);

        assertThat(shared.sessionMode()).isEqualTo(SessionMode.SHARED);
        assertThat(shared.market()).as("one port; no market-data port")
                .isEqualTo(new MarketAddress("market.local", 9876, 0, "MARKET"));
        assertThat(shared.marketDataRequests()).isEqualTo(MarketDataRequests.PER_INSTRUMENT);
        assertThat(TestProtocols.parse("split.yaml", MINIMAL.replace("deployment:\n",
                "deployment:\n  sessions: { mode: split }\n")).sessionMode()).isEqualTo(SessionMode.SPLIT);
        assertThat(TestProtocols.parse("combined.yaml", MINIMAL + "    market_data_requests: combined\n")
                .marketDataRequests()).isEqualTo(MarketDataRequests.COMBINED);
    }

    @Test
    void shouldLoadEachSessionForStatusRequestsOrNone() {
        assertThat(statusRequestsOf("order_entry")).isEqualTo(StatusRequests.ORDER_ENTRY);
        assertThat(statusRequestsOf("market_data")).isEqualTo(StatusRequests.MARKET_DATA);
        assertThat(statusRequestsOf("none")).isEqualTo(StatusRequests.NONE);
        assertThat(TestProtocols.parse("shared.yaml", """
                schema_version: 1
                deployment:
                  sessions: { mode: shared, status_requests: market_data }
                  market:
                    connect_to: { host: market.local, port_a: 9876 }
                """).statusRequests()).as("the one session carries them either way").isEqualTo(
                        StatusRequests.MARKET_DATA);
        assertThat(Deployment.local(new MarketAddress("127.0.0.1", 1, 2, "MARKET"),
                MarketDataRequests.PER_INSTRUMENT, "SIM", 1).statusRequests()).isEqualTo(StatusRequests.ORDER_ENTRY);
    }

    @Test
    void shouldLoadEachStatusRequestType() {
        assertThat(statusRequestTypeOf("subscribe")).isEqualTo(StatusRequestType.SUBSCRIBE);
        assertThat(statusRequestTypeOf("snapshot")).isEqualTo(StatusRequestType.SNAPSHOT);
        assertThat(Deployment.local(new MarketAddress("127.0.0.1", 1, 2, "MARKET"),
                MarketDataRequests.PER_INSTRUMENT, "SIM", 1).statusRequestType())
                .isEqualTo(StatusRequestType.SUBSCRIBE);
    }

    @Test
    void shouldRefuseAStatusRequestTypeItDoesNotKnow() {
        assertThat(problemsOf(MINIMAL.replace("deployment:\n",
                "deployment:\n  sessions: { status_request_type: unsubscribe }\n")))
                .singleElement().satisfies(p -> assertThat(p.location())
                        .isEqualTo("deployment.sessions.status_request_type"));
    }

    @Test
    void shouldRefuseAStatusRequestsSettingItDoesNotKnow() {
        assertThat(problemsOf(MINIMAL.replace("deployment:\n", "deployment:\n  sessions: { status_requests: both }\n")))
                .singleElement().satisfies(p -> assertThat(p.location())
                        .isEqualTo("deployment.sessions.status_requests"));
    }

    @Test
    void shouldLoadFromAFile(@TempDir final Path directory) throws IOException {
        final Path file = directory.resolve("deployment.yaml");
        Files.writeString(file, MINIMAL);

        assertThat(TestProtocols.load(file).market().host()).isEqualTo("market.local");
        assertThatThrownBy(() -> TestProtocols.load(directory.resolve("missing.yaml")))
                .isInstanceOf(DeploymentException.class)
                .hasMessageContaining("missing.yaml")
                .hasMessageContaining("cannot be read");
    }

    // ---- refusals ----------------------------------------------------------

    @Test
    void shouldRefuseAnUnsupportedSchemaVersion() {
        assertThat(problemsOf(MINIMAL.replace("schema_version: 1", "schema_version: 2")))
                .singleElement().satisfies(p -> {
                    assertThat(p.location()).isEqualTo("schema_version");
                    assertThat(p.message()).contains("unsupported schema_version 2");
                });
    }

    @Test
    void shouldReadTheHeartbeatIntervalAsWholeSeconds() {
        assertThat(withHeartbeat("1s").heartbeatIntervalSeconds()).isEqualTo(1);
        assertThat(withHeartbeat("45s").heartbeatIntervalSeconds()).isEqualTo(45);
        assertThat(withHeartbeat("2m").heartbeatIntervalSeconds()).isEqualTo(120);
        assertThat(withHeartbeat("1m30s").heartbeatIntervalSeconds()).isEqualTo(90);
        assertThat(withHeartbeat("1h").heartbeatIntervalSeconds()).isEqualTo(3_600);
        assertThat(withHeartbeat("5000ms").heartbeatIntervalSeconds()).as("five whole seconds").isEqualTo(5);
    }

    @Test
    void shouldRefuseAHeartbeatIntervalFixCannotCarry() {
        for (final String bad : List.of("soon", "30", "1500ms", "0s", "500ms", "2h")) {
            assertThat(problemsOf(MINIMAL.replace("deployment:\n",
                    "deployment:\n  sessions: { heartbeat_interval: \"" + bad + "\" }\n")))
                    .as("heartbeat_interval: %s", bad)
                    .singleElement().satisfies(p -> {
                        assertThat(p.location()).isEqualTo("deployment.sessions.heartbeat_interval");
                        assertThat(p.message()).contains(bad);
                    });
        }
        assertThat(problemsOf(MINIMAL.replace("deployment:\n",
                "deployment:\n  sessions: { heartbeat_interval: 30 }\n")))
                .as("a bare number has no unit")
                .singleElement().satisfies(p -> assertThat(p.location())
                        .isEqualTo("deployment.sessions.heartbeat_interval"));
    }

    @Test
    void shouldReadTheUnreachableLimitOrDefaultIt() {
        assertThat(TestProtocols.parse("minimal.yaml", MINIMAL).unreachableLimitNanos())
                .as("60 s by default").isEqualTo(60_000_000_000L);
        assertThat(TestProtocols.parse("limit.yaml", MINIMAL.replace("    connect_to:",
                "    unreachable_limit: 2m\n    connect_to:")).unreachableLimitNanos()).isEqualTo(120_000_000_000L);
        for (final String bad : List.of("soon", "0s")) {
            assertThat(problemsOf(MINIMAL.replace("    connect_to:", "    unreachable_limit: " + bad
                    + "\n    connect_to:")))
                    .as("unreachable_limit: %s", bad)
                    .singleElement().satisfies(p -> {
                        assertThat(p.location()).isEqualTo("deployment.market.unreachable_limit");
                        assertThat(p.message()).isEqualTo("'" + bad + "' is not a positive duration; write it like "
                                + "60s or 2m");
                    });
        }
    }

    private static Deployment withHeartbeat(final String interval) {
        return TestProtocols.parse("heartbeat.yaml", MINIMAL.replace("deployment:\n",
                "deployment:\n  sessions: { heartbeat_interval: " + interval + " }\n"));
    }

    @Test
    void shouldRefuseMissingAndOutOfRangeSettings() {
        assertThat(problemsOf("schema_version: 1\ndeployment: {}\n"))
                .singleElement().satisfies(p -> assertThat(p.toString()).startsWith("deployment").contains("market"));
        assertThat(problemsOf(MINIMAL.replace("host: market.local, ", "")))
                .singleElement().satisfies(p -> {
                    assertThat(p.location()).isEqualTo("deployment.market.connect_to");
                    assertThat(p.message()).contains("host");
                });
        assertThat(problemsOf(MINIMAL.replace("port_a: 9876", "port_a: 70000")))
                .singleElement().satisfies(p -> assertThat(p.location())
                        .isEqualTo("deployment.market.connect_to.port_a"));
        assertThat(problemsOf(MINIMAL + "    market_data_requests: batched\n"))
                .singleElement().satisfies(p -> assertThat(p.location())
                        .isEqualTo("deployment.market.market_data_requests"));
        assertThat(problemsOf(MINIMAL.replace("port_b: 9877 }", "port_b: 9877, tls: true }")))
                .singleElement().satisfies(p -> assertThat(p.toString()).contains("tls"));
    }

    @Test
    void shouldRefusePortsThatDoNotFitTheSessionMode() {
        assertThat(problemsOf(MINIMAL.replace(", port_b: 9877", "")))
                .singleElement().satisfies(p -> {
                    assertThat(p.location()).isEqualTo("deployment.market.connect_to");
                    assertThat(p.message()).contains("split session mode needs port_b");
                });
        assertThat(problemsOf(MINIMAL.replace("deployment:\n", "deployment:\n  sessions: { mode: shared }\n")))
                .singleElement().satisfies(p -> {
                    assertThat(p.location()).isEqualTo("deployment.market.connect_to.port_b");
                    assertThat(p.message()).contains("shared session mode has one session per agent");
                });
    }

    @Test
    void shouldRefuseABadNamePatternOrName() {
        assertThat(problemsOf(MINIMAL.replace("deployment:\n",
                "deployment:\n  sessions: { name_pattern: \"AGENT{number}\" }\n")))
                .singleElement().satisfies(p -> {
                    assertThat(p.location()).isEqualTo("deployment.sessions.name_pattern");
                    assertThat(p.message()).contains("unknown placeholder {number}").contains("{n}");
                });
        assertThat(problemsOf(MINIMAL.replace("deployment:\n",
                "deployment:\n  sessions: { name_pattern: \"SIM AGENT {n}\" }\n")))
                .singleElement().satisfies(p -> assertThat(p.message()).contains("only letters, digits"));
        assertThat(problemsOf(MINIMAL.replace("deployment:\n", "deployment:\n  sessions:\n    names:\n"
                + "      - { population: makers, index: 0, name: \"MM|1\" }\n")))
                .singleElement().satisfies(p -> assertThat(p.location())
                        .isEqualTo("deployment.sessions.names[0].name"));
    }

    @Test
    void shouldRefuseNamesThatAreNotAListOfMappingsAtTheirPlace() {
        assertThat(problemsOf(MINIMAL.replace("deployment:\n",
                "deployment:\n  sessions:\n    names: { makers: MM.PRIMARY }\n")))
                .extracting(Problem::location).containsExactly("deployment.sessions.names");
        assertThat(problemsOf(MINIMAL.replace("deployment:\n",
                "deployment:\n  sessions:\n    names: [ MM.PRIMARY ]\n")))
                .extracting(Problem::location).containsExactly("deployment.sessions.names[0]");
    }

    @Test
    void shouldRefuseThePartsOfAdr009ThisVersionLeavesOutAndSayWhy() {
        final List<Problem> problems = problemsOf(resource("deployments/adr-009-deployment.yaml"));

        assertThat(problems).extracting(Problem::location).containsExactlyInAnyOrder(
                "deployment.topology", "deployment.controller", "deployment.processes");
        assertThat(problems).anySatisfy(p -> assertThat(p.toString())
                .startsWith("deployment.topology: topology B is not supported in this version"));
        assertThat(problems).anySatisfy(p -> assertThat(p.toString())
                .startsWith("deployment.controller: the controller block places a run across processes"));
        assertThat(problems).anySatisfy(p -> assertThat(p.toString())
                .startsWith("deployment.processes: the processes block places a run across processes"));
    }

    @Test
    void shouldRefuseAnyOtherUnknownKeyInTheValidatorsWords() {
        assertThat(problemsOf(MINIMAL.replace("deployment:\n", "deployment:\n  scale: 2\n")))
                .extracting(Problem::toString).containsExactly("deployment: property 'scale' is not defined in the "
                        + "schema and the schema does not allow additional properties");
    }

    @Test
    void shouldReadAMarketTheSimulatorStarts() {
        final Deployment deployment = TestProtocols.parse("launch.yaml", """
                schema_version: 1
                deployment:
                  market:
                    launch:
                      jar: ../market/market-app-boot.jar
                      settings: market.yaml
                      ready_timeout: 90s
                      stop_timeout: 10s
                      heap: 2g
                      comp_id: VENUE
                      ports: { order_entry: 9880, market_data: 9881 }
                """);

        final Deployment.MarketLaunch launch = deployment.launch();
        assertThat(launch).isNotNull();
        assertThat(launch.jar()).isEqualTo(Path.of("../market/market-app-boot.jar"));
        assertThat(launch.release()).isNull();
        assertThat(launch.settings()).isEqualTo(Path.of("market.yaml"));
        assertThat(launch.readyTimeoutNanos()).isEqualTo(90_000_000_000L);
        assertThat(launch.stopTimeoutNanos()).isEqualTo(10_000_000_000L);
        assertThat(launch.heap()).isEqualTo("2g");
        assertThat(deployment.market()).isEqualTo(new Deployment.MarketAddress("127.0.0.1", 9880, 9881, "VENUE"));
    }

    @Test
    void aLaunchedMarketShouldHaveDefaultsAndPortsChosenAtStart() {
        final Deployment deployment = TestProtocols.parse("launch.yaml", """
                schema_version: 1
                deployment:
                  market:
                    launch: { release: 0.1.13 }
                """);

        final Deployment.MarketLaunch launch = deployment.launch();
        assertThat(launch).isNotNull();
        assertThat(launch.release()).isEqualTo("0.1.13");
        assertThat(launch.jar()).isNull();
        assertThat(launch.settings()).isEqualTo(Path.of("market.yaml"));
        assertThat(launch.readyTimeoutNanos()).isEqualTo(Deployment.MarketLaunch.DEFAULT_READY_TIMEOUT_NANOS);
        assertThat(launch.heap()).isEqualTo("1g");
        assertThat(deployment.market()).isEqualTo(new Deployment.MarketAddress("127.0.0.1", 0, 0, "MARKET"));
        assertThat(TestProtocols.parse("d", MINIMAL).launch()).isNull();
    }

    @Test
    void shouldRefuseAMarketBothConnectedToAndStarted() {
        assertThat(problemsOf("""
                schema_version: 1
                deployment:
                  market:
                    connect_to: { host: 127.0.0.1, port_a: 9876, port_b: 9877 }
                    launch: { release: 0.1.13 }
                """)).extracting(Problem::toString).containsExactly("deployment.market: give either connect_to, "
                + "for a market already running, or launch, for one the simulator starts, not both");
        assertThat(problemsOf("""
                schema_version: 1
                deployment:
                  market: { market_data_requests: combined }
                """)).extracting(Problem::toString).containsExactly("deployment.market: give connect_to, for a "
                + "market already running, or launch, for one the simulator starts");
    }

    @Test
    void shouldRefuseALaunchThatCannotBeCarriedOut() {
        assertThat(problemsOf("""
                schema_version: 1
                deployment:
                  sessions: { mode: shared }
                  market:
                    launch:
                      jar: a.jar
                      release: 0.1.13
                      ready_timeout: soon
                      ports: { order_entry: 9, market_data: 9 }
                """)).extracting(Problem::toString).containsExactlyInAnyOrder(
                "deployment.market.launch: give either jar, a path to the market's executable jar, or release, a "
                        + "release of the market taken from the local Maven repository, not both",
                "deployment.market.launch: a market the simulator starts has separate order-entry and market-data "
                        + "acceptors, so it needs sessions.mode: split",
                "deployment.market.launch.ports: order_entry and market_data must be different ports",
                "deployment.market.launch.ready_timeout: 'soon' is not a positive duration; write it like 60s or 2m");
        assertThat(problemsOf("""
                schema_version: 1
                deployment:
                  market:
                    launch: { heap: lots, release: latest }
                """)).extracting(Problem::toString).containsExactlyInAnyOrder(
                "deployment.market.launch.release: a release of the market is three numbers, like 0.1.13",
                "deployment.market.launch.heap: a heap size is a number of megabytes or gigabytes, like 512m or 2g");
    }

    @Test
    void shouldRefuseTextThatIsNotADeploymentAtAll() {
        assertThat(problemsOf("")).singleElement().satisfies(p -> assertThat(p.message()).contains("empty"));
        assertThat(problemsOf("- a list\n")).singleElement()
                .satisfies(p -> assertThat(p.message()).contains("a deployment is a mapping"));
        assertThat(problemsOf("deployment: [unclosed\n")).singleElement()
                .satisfies(p -> assertThat(p.message()).startsWith("not valid YAML"));
    }

    // ---- fitting a scenario ------------------------------------------------

    @Test
    void shouldNameAgentsByTheDefaultPatternInTheScenariosOrder() {
        assertThat(TestProtocols.parse("d", MINIMAL).sessionNames(scenario()))
                .containsExactly("SIM_AGENT1", "SIM_AGENT2", "SIM_AGENT3", "SIM_AGENT4");
    }

    @Test
    void shouldNameAgentsByAPatternOfPopulationAndIndex() {
        final Deployment deployment = TestProtocols.parse("d", MINIMAL.replace("deployment:\n",
                "deployment:\n  sessions: { name_pattern: \"{population}.{index}\" }\n"));

        assertThat(deployment.sessionNames(scenario()))
                .containsExactly("makers.0", "noise.0", "noise.1", "noise.2");
    }

    @Test
    void shouldLetIndividualAgentsBeNamedAndNumberTheRestAsBefore() {
        final Deployment deployment = TestProtocols.parse("d", MINIMAL.replace("deployment:\n", """
                deployment:
                  sessions:
                    name_pattern: "SIM{n}"
                    first_number: 5
                    names:
                      - { population: noise, index: 1, name: NOISY }
                      - { population: makers, index: 0, name: MM }
                """));

        assertThat(deployment.sessionNames(scenario())).as("{n} still counts every agent")
                .containsExactly("MM", "SIM6", "NOISY", "SIM8");
    }

    @Test
    void localDeploymentShouldNameAgentsByPrefixAndNumber() {
        final Deployment deployment = Deployment.local(new MarketAddress("127.0.0.1", 1, 2, "MARKET"),
                MarketDataRequests.COMBINED, "TEST", 7);

        assertThat(deployment.sessionMode()).isEqualTo(SessionMode.SPLIT);
        assertThat(deployment.sessionNames(scenario())).containsExactly("TEST7", "TEST8", "TEST9", "TEST10");
    }

    @Test
    void shouldRefuseADeploymentThatDoesNotFitTheScenarioAndSayEverythingWrong() {
        final Deployment deployment = TestProtocols.parse("misfit.yaml", MINIMAL.replace("deployment:\n", """
                deployment:
                  sessions:
                    name_pattern: "SIM{n}"
                    names:
                      - { population: market_makers, index: 0, name: MM }
                      - { population: noise, index: 3, name: N3 }
                      - { population: noise, index: 0, name: SIM3 }
                      - { population: noise, index: 0, name: AGAIN }
                """));

        final DeploymentException refused =
                catchThrowableOfType(DeploymentException.class, () -> deployment.sessionNames(scenario()));

        assertThat(refused).isNotNull();
        assertThat(refused.getMessage()).startsWith("misfit.yaml: 4 problems");
        assertThat(refused.problems()).extracting(Problem::toString).containsExactly(
                "deployment.sessions.names[0].population: scenario paired has no population market_makers",
                "deployment.sessions.names[1].index: population noise has 3 agent(s), so no index 3",
                "deployment.sessions.names[3]: agent noise[0] is named twice",
                "deployment.sessions: agents noise[0] and noise[1] would both use the session name SIM3");
    }

    @Test
    void shouldRefuseAPatternThatGivesTwoAgentsOneName() {
        final Deployment deployment = TestProtocols.parse("d", MINIMAL.replace("deployment:\n",
                "deployment:\n  sessions: { name_pattern: \"{population}\" }\n"));

        assertThatThrownBy(() -> deployment.sessionNames(scenario()))
                .isInstanceOf(DeploymentException.class)
                .hasMessageContaining("agents noise[0] and noise[1] would both use the session name noise");
    }

    // ---- helpers -----------------------------------------------------------

    private static Scenario scenario() {
        return ScenarioLoader.parse("scenario", SCENARIO);
    }

    private static List<Problem> problemsOf(final String yaml) {
        final DeploymentException refused =
                catchThrowableOfType(DeploymentException.class, () -> TestProtocols.parse("test", yaml));
        assertThat(refused).as("the deployment should have been refused").isNotNull();
        return refused.problems();
    }

    private static String resource(final String name) {
        try (InputStream in = DeploymentLoaderTest.class.getClassLoader().getResourceAsStream(name)) {
            assertThat(in).as("test resource %s", name).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static StatusRequestType statusRequestTypeOf(final String value) {
        return TestProtocols.parse(value + ".yaml", MINIMAL.replace("deployment:\n",
                "deployment:\n  sessions: { status_request_type: " + value + " }\n")).statusRequestType();
    }

    private static StatusRequests statusRequestsOf(final String value) {
        return TestProtocols.parse(value + ".yaml", MINIMAL.replace("deployment:\n",
                "deployment:\n  sessions: { status_requests: " + value + " }\n")).statusRequests();
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.cli;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.SessionMode;
import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.BuiltProtocols;
import com.soliscode.simulator.app.MarketLink;
import com.soliscode.simulator.app.ScenarioRunException;
import com.soliscode.simulator.app.StopSignal;
import com.soliscode.simulator.app.market.MarketSettings;
import com.soliscode.simulator.config.BundleLoader;
import com.soliscode.simulator.config.ScenarioLoader;
import com.soliscode.simulator.connector.SubscriptionRequestMode;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link SimulatorCli}: what each command prints and
 * exits with, command-line parsing, and that nothing is connected to
 * unless a valid scenario is being run. No market: the link is a stub
 * that records the address it was asked for and then refuses.
 */
final class SimulatorCliTest {

    private static final String VALID = """
            schema_version: 1
            scenario: { id: cli-test, duration: 1s }
            instruments:
              - { id: AAPL, starting_price: 100 }
            populations:
              noise:
                kind: NoiseAgent
                count: 3
                instruments: ALL
                parameters: { wakeup_rate_hz: 1, order_size: 1 }
            """;

    /** A market release's list of its settings (T-0079), in the market's format, for a jar the tests write. */
    private static final String SETTINGS = """
            { "venue": "market", "version": "9.9.9", "format": 1, "settings": [
              { "key": "market.instruments", "default": null },
              { "key": "market.firms", "default": null },
              { "key": "market.sessions.list", "default": null },
              { "key": "market.sessions.acceptor-comp-id", "default": "MARKET" },
              { "key": "market.matching.order-state-pool-size", "default": "10000" },
              { "key": "market.market-data.depth", "default": "10" },
              { "key": "market.clock.start", "default": null }
            ] }
            """;

    private static final String DEPLOYMENT = """
            schema_version: 1
            deployment:
              topology: A
              sessions:
                mode: split
                name_pattern: "DESK{n}"
                names:
                  - { population: noise, index: 2, name: FIRM-NOISE }
              market:
                connect_to: { host: market.local, port_a: 9876, port_b: 9877, comp_id: VENUE }
                market_data_requests: combined
            """;

    @TempDir
    private Path directory;
    private Path valid;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private final List<ArtioMarketLink.Address> dialled = new ArrayList<>();

    @BeforeEach
    void writeScenario() throws IOException {
        valid = directory.resolve("valid.yaml");
        Files.writeString(valid, VALID);
    }

    // ---- validate ----------------------------------------------------------

    @Test
    void validateShouldSayAValidScenarioIsValidAndConnectToNothing() {
        final int status = execute("validate", valid.toString());

        assertThat(status).isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(text(out)).contains("valid.yaml: valid").contains("scenario cli-test")
                .contains("1 instrument(s)").contains("3 agent(s) in 1 population(s)");
        assertThat(text(err)).isEmpty();
        assertThat(dialled).isEmpty();
    }

    @Test
    void validateShouldListEveryProblemAndExitNonZero() throws IOException {
        final Path broken = directory.resolve("broken.yaml");
        Files.writeString(broken, VALID.replace("schema_version: 1", "schema_version: 9")
                .replace("instruments: ALL", "instruments: [MSFT]").replace("order_size: 1", "order_size: 0"));

        final int status = execute("validate", broken.toString());

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(out)).isEmpty();
        assertThat(text(err)).contains("broken.yaml: 3 problems")
                .contains("schema_version: unsupported schema_version 9")
                .contains("populations.noise.instruments: unknown instrument MSFT")
                .contains("populations.noise.parameters.order_size");
        assertThat(dialled).isEmpty();
    }

    @Test
    void validateShouldReportAFileThatCannotBeRead() {
        final int status = execute("validate", directory.resolve("absent.yaml").toString());

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("absent.yaml").contains("cannot be read");
    }

    // ---- run ---------------------------------------------------------------

    @Test
    void runShouldDialTheMarketItWasGiven() {
        final int status = execute("run", valid.toString(), "--host", "market.local",
                "--oe-port", "9876", "--md-port", "9877", "--market-comp-id", "VENUE");

        assertThat(dialled).usingRecursiveFieldByFieldElementComparatorIgnoringFields("prices")
                .containsExactly(new ArtioMarketLink.Address("market.local", 9876, 9877, "VENUE",
                        SubscriptionRequestMode.PER_INSTRUMENT, SessionMode.SPLIT));
        assertThat(dialled.get(0).prices().size()).as("the scenario's one instrument, priced on its tick").isOne();
        assertThat(status).as("the stub market refuses").isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("cannot run").contains("valid.yaml").contains("stub market is not there");
        assertThat(text(out)).isEmpty();
    }

    @Test
    void runShouldDefaultTheMarketCompId() {
        execute("run", valid.toString(), "--host", "127.0.0.1", "--oe-port", "1", "--md-port", "2");

        assertThat(dialled).usingRecursiveFieldByFieldElementComparatorIgnoringFields("prices").containsExactly(
                new ArtioMarketLink.Address("127.0.0.1", 1, 2, "MARKET", SubscriptionRequestMode.PER_INSTRUMENT,
                        SessionMode.SPLIT));
    }

    @Test
    void runShouldTakeTheMarketDataRequestMode() {
        execute("run", valid.toString(), "--host", "h", "--oe-port", "1", "--md-port", "2",
                "--md-requests", "combined");
        execute("run", valid.toString(), "--host", "h", "--oe-port", "1", "--md-port", "2",
                "--md-requests", "per-instrument");

        assertThat(dialled).extracting(ArtioMarketLink.Address::subscriptionRequests)
                .containsExactly(SubscriptionRequestMode.COMBINED, SubscriptionRequestMode.PER_INSTRUMENT);
    }

    @Test
    void runShouldNotDialForAnInvalidScenario() throws IOException {
        final Path broken = directory.resolve("broken.yaml");
        Files.writeString(broken, VALID.replace("NoiseAgent", "NoisyAgent"));

        final int status = execute("run", broken.toString(), "--host", "h", "--oe-port", "1", "--md-port", "2");

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("unknown agent kind");
        assertThat(dialled).isEmpty();
    }

    @Test
    void runShouldRefuseAcceleratedTimeWithoutStartingAnything() throws IOException {
        final Path accelerated = directory.resolve("accelerated.yaml");
        Files.writeString(accelerated, VALID.replace("duration: 1s",
                "duration: 1s, time_mode: ACCELERATED, time_rate: 10"));
        final RecordingLink link = new RecordingLink();

        final int status = SimulatorCli.execute(
                new String[] {"run", accelerated.toString(), "--host", "h", "--oe-port", "1", "--md-port", "2"},
                print(out), print(err), new StopSignal(), address -> link);

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("ACCELERATED").contains("one that up launches");
        assertThat(link.opened).as("no session was opened").isZero();
        assertThat(link.closed).isTrue();
    }

    // ---- with a deployment file --------------------------------------------

    @Test
    void validateShouldCheckBothFilesAndThatTheyFit() throws IOException {
        final Path deployment = deployment(DEPLOYMENT);

        final int status = execute("validate", valid.toString(), deployment.toString());

        assertThat(status).isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(text(out)).contains("valid.yaml: valid")
                .contains("deployment.yaml: valid, and fits the scenario")
                .contains("split sessions to VENUE at market.local:9876 and :9877")
                .contains("sessions DESK1, DESK2, FIRM-NOISE");
        assertThat(dialled).isEmpty();
    }

    @Test
    void validateShouldReportEveryProblemInBothFilesAtOnce() throws IOException {
        final Path broken = directory.resolve("broken.yaml");
        Files.writeString(broken, VALID.replace("NoiseAgent", "NoisyAgent"));
        final Path deployment = deployment(DEPLOYMENT.replace("port_a: 9876", "port_a: 0"));

        final int status = execute("validate", broken.toString(), deployment.toString());

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("broken.yaml: 1 problem").contains("unknown agent kind")
                .contains("deployment.yaml: 1 problem").contains("deployment.market.connect_to.port_a");
        assertThat(text(out)).isEmpty();
    }

    @Test
    void validateShouldRefuseADeploymentThatDoesNotFitTheScenario() throws IOException {
        final Path deployment = deployment(DEPLOYMENT.replace("index: 2", "index: 3"));

        final int status = execute("validate", valid.toString(), deployment.toString());

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("deployment.yaml: 1 problem")
                .contains("deployment.sessions.names[0].index: population noise has 3 agent(s), so no index 3")
                .contains("checked against").contains("valid.yaml");
        assertThat(text(out)).isEmpty();
    }

    /** F-009 R-11, AC-16 (T-0136): each population's protocols, and one the build lacks refused. */
    @Test
    void validateShouldPrintEachPopulationsProtocolsAndRefuseOneTheBuildLacks() throws IOException {
        final String protocols = DEPLOYMENT + """
                  protocols:
                    populations:
                      - { population: noise, market_data: { protocol: fix-5.0sp2 } }
                """;

        assertThat(execute("validate", valid.toString(), deployment(protocols).toString()))
                .isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(text(out)).contains("sessions DESK1, DESK2, FIRM-NOISE; protocols noise oe=fix-4.4 md=fix-5.0sp2)");

        out.reset();
        assertThat(execute("validate", valid.toString(), deployment(DEPLOYMENT).toString()))
                .isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(text(out)).as("no protocols block, no protocols").doesNotContain("protocols");

        out.reset();
        assertThat(execute("validate", valid.toString(), deployment(protocols.replace("fix-5.0sp2", "fix-4.4"))
                .toString())).isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(text(out)).as("a block that only spells out the defaults").doesNotContain("protocols");

        out.reset();
        assertThat(execute("validate", valid.toString(), deployment(DEPLOYMENT + """
                  protocols:
                    market_data: { protocol: fix-5.0sp2 }
                    populations:
                      - { population: noise, market_data: { protocol: fix-4.4 } }
                """).toString())).isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(text(out)).as("a default every population overrides still shows")
                .contains("; protocols noise oe=fix-4.4 md=fix-4.4)");

        out.reset();
        assertThat(execute("validate", valid.toString(),
                deployment(protocols.replace("fix-5.0sp2", "fix-9")).toString())).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("deployment.protocols.populations[0].market_data.protocol: this build has no "
                + "market-data protocol fix-9; it has fix-4.4, fix-5.0sp2");
        assertThat(text(out)).isEmpty();
        assertThat(dialled).isEmpty();
    }

    @Test
    void runShouldTakeTheMarketAndItsSettingsFromTheDeployment() throws IOException {
        execute("run", valid.toString(), deployment(DEPLOYMENT).toString(), "--step-ms", "20");
        execute("run", valid.toString(), deployment("""
                schema_version: 1
                deployment:
                  sessions: { mode: shared }
                  market:
                    connect_to: { host: one-port.local, port_a: 7000 }
                """).toString());

        assertThat(dialled).usingRecursiveFieldByFieldElementComparatorIgnoringFields("prices").containsExactly(
                new ArtioMarketLink.Address("market.local", 9876, 9877, "VENUE", SubscriptionRequestMode.COMBINED,
                        SessionMode.SPLIT),
                new ArtioMarketLink.Address("one-port.local", 7000, 0, "MARKET",
                        SubscriptionRequestMode.PER_INSTRUMENT, SessionMode.SHARED));
    }

    /** T-0122, F-009 AC-14: clients that choose their dealers need each dealer's party id. */
    @Test
    void aScenarioWhoseClientsChooseDealersIsRefusedWithoutTheDealersPartyIds() throws IOException {
        final String signal = "    private_signal: { sigma_n: 0.001, observation_rate_hz: 1 }\n";
        final Path choosing = Files.writeString(directory.resolve("choosing.yaml"), """
                schema_version: 1
                scenario: { id: choosing }
                instruments:
                  - { id: UST10Y, tick_size: 0.00390625, starting_price: 100,
                      fundamental: { kappa: 0.0001, sigma_s: 0.004 } }
                populations:
                  clients:
                    kind: RfqRequesterAgent
                    count: 1
                    instruments: ALL
                    parameters: { request_rate_hz: 1, order_size: 1000, max_position: 5000, max_cost_ticks: 3,
                                  panel_size: 2, dealers_per_request_min: 1, dealers_per_request_max: 2 }
                """ + signal + """
                  dealers:
                    kind: RfqDealerAgent
                    count: 2
                    instruments: ALL
                    parameters: { half_spread_ticks: 2, reference_size: 1000, inventory_limit: 10000 }
                """ + signal);
        final Path half = deployment("""
                schema_version: 1
                deployment:
                  sessions:
                    names:
                      - { population: dealers, index: 0, name: D0, party_id: "21" }
                  market:
                    connect_to: { host: market.local, port_a: 9876, port_b: 9877 }
                """);

        assertThat(execute("validate", choosing.toString(), half.toString())).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("dealer dealers[1] has no party_id").doesNotContain("dealers[0] has no");
        err.reset();
        assertThat(execute("run", choosing.toString(), half.toString())).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(execute("run", choosing.toString(), "--host", "h", "--oe-port", "1", "--md-port", "2"))
                .isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("dealer dealers[0] has no party_id");
        assertThat(dialled).as("refused before dialling").isEmpty();
    }

    @Test
    void runShouldNotDialWhenTheDeploymentDoesNotFit() throws IOException {
        final Path deployment = deployment(DEPLOYMENT.replace("population: noise", "population: traders"));

        final int status = execute("run", valid.toString(), deployment.toString());

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("scenario cli-test has no population traders");
        assertThat(dialled).isEmpty();
    }

    @Test
    void runShouldRefuseMarketOptionsBesideADeploymentFile() throws IOException {
        final String deployment = deployment(DEPLOYMENT).toString();

        assertUsage("--host cannot be given with a deployment file", "run", valid.toString(), deployment,
                "--host", "elsewhere");
        assertUsage("--md-requests cannot be given with a deployment file", "run", valid.toString(), deployment,
                "--md-requests", "combined");
        assertUsage("--session-prefix cannot be given with a deployment file", "run", valid.toString(), deployment,
                "--session-prefix", "X");
        assertThat(dialled).isEmpty();
    }

    // ---- bundles (F-010) ---------------------------------------------------

    @Test
    void validateShouldReadADirectoryAsABundle() throws IOException {
        final Path bundle = bundle();

        assertThat(execute("validate", bundle.toString())).isEqualTo(SimulatorCli.EXIT_OK);

        assertThat(text(out)).isEqualTo(bundle + ": a valid bundle\n"
                + "  scenario.yaml: scenario cli-bundle, 2 instrument(s), 2 agent(s) in 1 population(s), "
                + "instruments from instruments.csv\n"
                + "  deployment.yaml: fits the scenario (split sessions to VENUE at market.local:9876 and :9877; "
                + "sessions DESK1, DESK2)\n"
                + "  market.yaml: settings passed through to the market when the simulator starts it (this "
                + "deployment connects to a market already running)\n");
        assertThat(text(err)).isEmpty();
        assertThat(dialled).isEmpty();
    }

    @Test
    void validateShouldListEveryProblemInABundle() throws IOException {
        final Path bundle = bundle();
        Files.writeString(bundle.resolve("instruments.csv"), "symbol,price,spread_bps\nAAA,1.005,1\nBBB,2.00,1\n");
        Files.writeString(bundle.resolve("readme.txt"), "");

        assertThat(execute("validate", bundle.toString())).isEqualTo(SimulatorCli.EXIT_FAILED);

        assertThat(text(err)).startsWith(bundle + ": 2 problems")
                .contains("scenario.yaml: instruments.table: instruments.csv line 2 (AAA): the price 1.005")
                .contains("readme.txt: not a bundle file");
        assertThat(text(out)).isEmpty();
    }

    @Test
    void expandShouldPrintTheScenarioWrittenOutInFullAsYamlThatLoads() throws IOException {
        final Path bundle = bundle();

        assertThat(execute("validate", bundle.toString(), "--expand")).isEqualTo(SimulatorCli.EXIT_OK);

        final String printed = text(out);
        assertThat(printed).startsWith("# " + bundle + ": a valid bundle\n")
                .contains("half_spread_ticks:\n        per_instrument:\n          AAA: 5\n          BBB: 2\n")
                .contains("# makers: each agent's instruments\n#   0: AAA\n#   1: BBB\n");
        final Path expanded = Files.writeString(directory.resolve("expanded.yaml"), printed);
        assertThat(ScenarioLoader.load(expanded))
                .isEqualTo(BundleLoader.load(bundle, BuiltProtocols.CATALOG).scenario());
    }

    @Test
    void expandShouldWorkOnAScenarioFileToo() {
        assertThat(execute("validate", valid.toString(), "--expand")).isEqualTo(SimulatorCli.EXIT_OK);

        assertThat(text(out)).startsWith("# " + valid + ": valid (scenario cli-test, 1 instrument(s), 3 agent(s) "
                + "in 1 population(s))\nschema_version: 1\n");
    }

    @Test
    void aBundleShouldBeGivenAloneAndOnlyToValidate() throws IOException {
        final Path bundle = bundle();

        assertUsage("a bundle holds its own deployment.yaml; give the directory alone",
                "validate", bundle.toString(), "other.yaml");
        assertUsage("run takes a scenario file; a bundle directory is run by up", "run", bundle.toString());
        assertUsage("unknown option for run: --expand", "run", valid.toString(), "--expand");
        assertThat(dialled).isEmpty();
    }

    /** F-009 R-11 and R-02, AC-19 (T-0138): a population on binary order entry, and what is refused beside it. */
    @Test
    void validateAndRunShouldTakeAPopulationOnFixpOrderEntryAndRefuseStatusRequestsBesideIt() throws IOException {
        final String fixp = DEPLOYMENT.replace("port_b: 9877,", "port_b: 9877, port_fixp: 9878,") + """
                  protocols:
                    populations:
                      - { population: noise, order_entry: { protocol: fixp-1.1, application: oe-sbe-v1 } }
                """;
        final Path statusOnMarketData = deployment(fixp.replace("    mode: split\n",
                "    mode: split\n    status_requests: market_data\n"));

        assertThat(execute("validate", valid.toString(), statusOnMarketData.toString()))
                .isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(text(out)).contains("at market.local:9876 and :9877, binary order entry at :9878; sessions DESK1, "
                + "DESK2, FIRM-NOISE; protocols noise oe=fixp-1.1 md=fix-4.4)");

        execute("run", valid.toString(), statusOnMarketData.toString());
        assertThat(dialled).singleElement().extracting(ArtioMarketLink.Address::fixpPort).isEqualTo(9878);

        dialled.clear();
        err.reset();
        assertThat(execute("validate", valid.toString(), deployment(fixp).toString()))
                .isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("deployment.sessions.status_requests: population noise's order entry, "
                + "fixp-1.1, cannot carry requests for trading status; give market_data or none");
        assertThat(dialled).isEmpty();
    }

    /** F-010 R-06, AC-29 (T-0138): the launched market's binary order entry, and the symbols it refuses. */
    @Test
    void validateShouldPrintABundlesBinaryOrderEntryAndRefuseASymbolItCannotCarry() throws IOException {
        final Path bundle = bundle();
        launching(bundle);
        Files.writeString(bundle.resolve("deployment.yaml"), """
                schema_version: 1
                deployment:
                  sessions: { name_pattern: "DESK{n}", status_requests: none }
                  market:
                    launch: { jar: ../market.jar, comp_id: VENUE, ports: { fixp: 9878 } }
                  protocols:
                    populations:
                      - { population: makers, order_entry: { protocol: fixp-1.1, application: oe-sbe-v1 } }
                """);

        assertThat(execute("validate", bundle.toString(), "--market-config")).isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(text(out)).contains("on ports the market chooses, binary order entry on 9878; sessions")
                .contains("protocols makers oe=fixp-1.1 md=fix-4.4)")
                .contains("    fixp:\n      enabled: true\n      port: 9878\n")
                .contains("    - target-comp-id: \"DESK1.OE\"\n      protocol: \"FIXP\"\n");

        Files.writeString(bundle.resolve("instruments.csv"), "symbol,price,spread_bps\nAAA,200.00,2.5\n"
                + "SEVENTEEN_LETTERS,50.00,4\n");
        assertThat(execute("validate", bundle.toString())).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).isEqualTo(bundle + ": 1 problem\n  scenario.yaml: SEVENTEEN_LETTERS: its symbol has "
                + "17 characters, and binary order entry, on for fixp-1.1 with oe-sbe-v1, holds at most 16; the market "
                + "refuses at its start a symbol it could not carry\n");
    }

    @Test
    void validateShouldPrintTheMarketConfigurationOfABundleThatLaunchesIt() throws IOException {
        final Path bundle = bundle();
        launching(bundle);

        assertThat(execute("validate", bundle.toString(), "--market-config")).isEqualTo(SimulatorCli.EXIT_OK);

        assertThat(text(out)).contains("#   the deployment launches the market from " + directory.resolve("market.jar")
                        + "\n")
                .contains("#   market.yaml: every one of market 9.9.9's 7 settings: 2 set, 1 left out, 4 written by "
                        + "the simulator\n")
                .contains("# the market's configuration follows; a port of 0 is chosen when the market starts\n")
                .contains("    order-state-pool-size: 100000\n").doesNotContain("left-out")
                .contains("    symbol: \"BBB\"\n")
                .contains("  - target-comp-id: \"DESK2.OE\"\n")
                .contains("    acceptor-comp-id: \"VENUE\"\n")
                // Every market-data session bound to its protocol's dialect (T-0136, F-010 AC-28).
                .contains("    dialects:\n      '[DESK1.MD]': \"fix.4.4.standard\"\n"
                        + "      '[DESK2.MD]': \"fix.4.4.standard\"\n");
        assertThat(text(err)).isEmpty();
        assertThat(dialled).isEmpty();
    }

    @Test
    void validateShouldRefuseMarketSettingsTheSimulatorDerives() throws IOException {
        final Path bundle = bundle();
        Files.writeString(bundle.resolve("market.yaml"), "market:\n  instruments: []\n");

        assertThat(execute("validate", bundle.toString())).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(execute("up", bundle.toString())).isEqualTo(SimulatorCli.EXIT_FAILED);

        assertThat(text(err)).startsWith(bundle + ": 1 problem\n  market.yaml: market.instruments: the simulator "
                + "writes it, from the scenario's instruments; remove it\n");
        assertThat(dialled).isEmpty();
        assertThat(directory.resolve("runs")).doesNotExist();
    }

    @Test
    void validateAndUpShouldRefuseABundleThatLeavesAMarketSettingUnset() throws IOException {
        final Path bundle = bundle();
        launching(bundle);
        Files.writeString(bundle.resolve("market.yaml"), "market:\n  matching: { order-state-pool-size: 100000 }\n"
                + "  clock: { start: 2026-10-23T00:00:00Z }\n");

        assertThat(execute("validate", bundle.toString())).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(execute("up", bundle.toString(), "--runs", directory.resolve("runs").toString()))
                .isEqualTo(SimulatorCli.EXIT_FAILED);

        final String refusal = bundle + ": 1 problem\n  market.yaml: market.market-data.depth: not set; set it, or "
                + "name it under left-out: with the reason (market 9.9.9's default: 10)\n";
        assertThat(text(err)).isEqualTo(refusal + refusal);
        assertThat(dialled).isEmpty();
        assertThat(directory.resolve("runs")).doesNotExist();
    }

    @Test
    void validateAndUpShouldRefuseATickTheLaunchedMarketCannotHold() throws IOException {
        final Path bundle = bundle();
        launching(bundle);
        final Path scenario = bundle.resolve("scenario.yaml");
        Files.writeString(scenario, Files.readString(scenario).replace("tick_size: 0.01", "tick_size: 0.0000000001"));

        assertThat(execute("validate", bundle.toString())).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(execute("up", bundle.toString(), "--runs", directory.resolve("runs").toString()))
                .isEqualTo(SimulatorCli.EXIT_FAILED);

        final String refusal = bundle + ": 2 problems\n"
                + "  scenario.yaml: AAA: its tick_size, 0.0000000001, has more than the 9 decimals the market holds "
                + "prices to\n"
                + "  scenario.yaml: BBB: its tick_size, 0.0000000001, has more than the 9 decimals the market holds "
                + "prices to\n";
        assertThat(text(err)).isEqualTo(refusal + refusal);
        assertThat(dialled).isEmpty();
        assertThat(directory.resolve("runs")).doesNotExist();
    }

    @Test
    void validateShouldRefuseABundleWhoseMarketCannotBeChecked() throws IOException {
        final Path bundle = bundle();
        launching(bundle);
        Files.delete(directory.resolve("market.jar"));

        assertThat(execute("validate", bundle.toString())).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).isEqualTo(bundle + ": 1 problem\n  market.yaml: the market's jar "
                + directory.resolve("market.jar") + " does not exist, so its settings cannot be checked\n");

        Files.delete(bundle.resolve("market.yaml"));
        err.reset();
        assertThat(execute("validate", bundle.toString())).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).startsWith(bundle + ": 1 problem\n  market.yaml: is missing: a bundle that launches "
                + "the market sets every one of the market's settings in it");
    }

    @Test
    void marketConfigNeedsABundleThatLaunchesTheMarket() throws IOException {
        final Path bundle = bundle();

        assertThat(execute("validate", bundle.toString(), "--market-config")).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("the deployment connects to a market already running, so there is no "
                + "market configuration to print");
        assertUsage("--market-config needs a bundle directory", "validate", valid.toString(), "--market-config");
    }

    @Test
    void upShouldTakeOneBundle() throws IOException {
        final Path bundle = bundle();

        assertUsage("up takes a bundle directory, holding scenario.yaml and deployment.yaml; a scenario file is "
                + "run by run", "up", valid.toString());
        assertUsage("up takes one bundle directory, got 2 argument(s)", "up", bundle.toString(), "other");
        assertUsage("unknown option for up: --host", "up", bundle.toString(), "--host", "h");
        assertUsage("unknown option for run: --bundles", "run", valid.toString(), "--bundles", "r");
        assertUsage("--report-every must be a positive duration, like 30s or 5m, was: often", "up",
                bundle.toString(), "--report-every", "often");
        assertThat(dialled).isEmpty();
    }

    @Test
    void upShouldRunABundleAgainstAMarketAlreadyRunning() throws IOException {
        final Path bundle = bundle();

        assertThat(execute("up", bundle.toString(), "--runs", directory.resolve("runs").toString()))
                .isEqualTo(SimulatorCli.EXIT_FAILED);

        // The test's market link refuses every logon, after noting where it was sent.
        assertThat(dialled).singleElement().satisfies(address -> {
            assertThat(address.host()).isEqualTo("market.local");
            assertThat(address.orderEntryPort()).isEqualTo(9876);
        });
        assertThat(text(err)).startsWith("cannot run " + bundle + ": ");
        assertThat(directory.resolve("runs")).isDirectory();
    }

    @Test
    void serveShouldRunTheServiceUntilStoppedAndTakeOnlyItsOptions() throws Exception {
        final Path bundle = bundle();
        final StopSignal stop = new StopSignal();
        final java.util.concurrent.CompletableFuture<Integer> status = java.util.concurrent.CompletableFuture
                .supplyAsync(() -> SimulatorCli.execute(new String[] {"serve", "--port", "0", "--bundles",
                        bundle.getParent().toString(), "--runs", directory.resolve("runs").toString()}, print(out),
                        print(err), stop, address -> {
                            throw new ScenarioRunException("not used");
                        }));
        // A guard against a service that hangs, not a measure of how fast it starts: on a busy machine
        // its Spring application has taken more than 30 s (T-0070). The wait ends with the start line,
        // or with the command if it ends first.
        final long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(120);
        while (!text(out).contains("Orchestrator service on http://127.0.0.1:") && System.nanoTime() < deadline
                && !status.isDone()) {
            java.util.concurrent.locks.LockSupport.parkNanos(20_000_000L);
        }
        assertThat(text(out)).as(text(err)).contains("running bundles from " + bundle.getParent().toAbsolutePath());

        stop.request();

        assertThat(status.get(30, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(text(out)).contains("Stopping the orchestrator service and every run it holds");
        assertUsage("serve takes no files, got 1 argument(s)", "serve", bundle.toString());
        assertUsage("unknown option for serve: --expand", "serve", "--expand");
        assertUsage("--port must be a whole number from 0 to 65535, was: web", "serve", "--port", "web");
    }

    /**
     * Make the bundle launch the market from a jar beside it, which lists
     * the release's settings, and set every one in its {@code market.yaml}.
     */
    private void launching(final Path bundle) throws IOException {
        Files.writeString(bundle.resolve("deployment.yaml"), """
                schema_version: 1
                deployment:
                  sessions: { name_pattern: "DESK{n}" }
                  market:
                    launch: { jar: ../market.jar, comp_id: VENUE }
                """);
        try (OutputStream file = Files.newOutputStream(directory.resolve("market.jar"));
             JarOutputStream jar = new JarOutputStream(file)) {
            jar.putNextEntry(new JarEntry(MarketSettings.CATALOG));
            jar.write(SETTINGS.getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }
        Files.writeString(bundle.resolve("market.yaml"), """
                market:
                  matching: { order-state-pool-size: 100000 }
                  market-data: { depth: 5 }
                left-out:
                  market.clock.start: the machine's time
                """);
    }

    /** A bundle of two instruments from a table, with relative parameters and one agent on each. */
    private Path bundle() throws IOException {
        final Path bundle = Files.createDirectories(directory.resolve("bundle"));
        Files.writeString(bundle.resolve("scenario.yaml"), """
                schema_version: 1
                scenario: { id: cli-bundle, duration: 1s }
                instruments: { table: instruments.csv, tick_size: 0.01 }
                populations:
                  makers:
                    kind: MarketMakerAgent
                    count: 2
                    instruments: ALL
                    instruments_per_agent: 1
                    parameters:
                      half_spread_bps: { column: spread_bps }
                      quote_notional: 10000
                      inventory_limit_notional: 1000000
                """);
        Files.writeString(bundle.resolve("instruments.csv"), "symbol,price,spread_bps\nAAA,200.00,2.5\n"
                + "BBB,50.00,4\n");
        Files.writeString(bundle.resolve("deployment.yaml"), """
                schema_version: 1
                deployment:
                  topology: A
                  sessions: { name_pattern: "DESK{n}" }
                  market:
                    connect_to: { host: market.local, port_a: 9876, port_b: 9877, comp_id: VENUE }
                """);
        Files.writeString(bundle.resolve("market.yaml"), "market:\n  matching: { order-state-pool-size: 100000 }\n");
        return bundle;
    }

    // ---- the command line --------------------------------------------------

    @Test
    void shouldExplainABadCommandLine() {
        assertUsage("no command given");
        assertUsage("unknown command: launch", "launch", valid.toString());
        assertUsage("validate takes a scenario file and optionally a deployment file, got 0 file(s)",
                "validate");
        assertUsage("run takes a scenario file and optionally a deployment file, got 3 file(s)",
                "run", "a.yaml", "b.yaml", "c.yaml");
        assertUsage("unknown option for validate: --host", "validate", valid.toString(), "--host", "h");
        assertUsage("run needs --host, or a deployment file",
                "run", valid.toString(), "--oe-port", "1", "--md-port", "2");
        assertUsage("run needs --md-port, or a deployment file",
                "run", valid.toString(), "--host", "h", "--oe-port", "1");
        assertUsage("--oe-port must be a whole number from 1 to 65535, was: http",
                "run", valid.toString(), "--host", "h", "--oe-port", "http", "--md-port", "2");
        assertUsage("--md-port must be a whole number from 1 to 65535, was: 70000",
                "run", valid.toString(), "--host", "h", "--oe-port", "1", "--md-port", "70000");
        assertUsage("option --md-port needs a value", "run", valid.toString(), "--host", "h", "--md-port");
        assertUsage("option --host given twice", "run", valid.toString(), "--host", "h", "--host", "i");
        assertUsage("unknown option for run: --port", "run", valid.toString(), "--port", "1");
        assertUsage("--step-ms must be a whole number from 1 to 60000, was: 0",
                "run", valid.toString(), "--host", "h", "--oe-port", "1", "--md-port", "2", "--step-ms", "0");
        assertUsage("--md-requests must be per-instrument or combined, was: both",
                "run", valid.toString(), "--host", "h", "--oe-port", "1", "--md-port", "2", "--md-requests", "both");
        assertThat(dialled).isEmpty();
    }

    private void assertUsage(final String message, final String... args) {
        out.reset();
        err.reset();
        assertThat(execute(args)).as("%s", message).isEqualTo(SimulatorCli.EXIT_USAGE);
        assertThat(text(err)).contains(message).contains("usage:")
                .contains("simulator run <scenario.yaml> <deployment.yaml>");
        assertThat(text(out)).isEmpty();
    }

    // ---- helpers -----------------------------------------------------------

    /** Run a command against a market that records the address asked for and is then not there. */
    private int execute(final String... args) {
        return SimulatorCli.execute(args, print(out), print(err), new StopSignal(), address -> {
            dialled.add(address);
            throw new ScenarioRunException("stub market is not there");
        });
    }

    private Path deployment(final String yaml) throws IOException {
        final Path file = directory.resolve("deployment.yaml");
        Files.writeString(file, yaml);
        return file;
    }

    private static PrintStream print(final ByteArrayOutputStream bytes) {
        return new PrintStream(bytes, true, StandardCharsets.UTF_8);
    }

    private static String text(final ByteArrayOutputStream bytes) {
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static final class RecordingLink implements MarketLink {

        private int opened;
        private boolean closed;

        @Override
        public MarketConnector open(final AgentId agent, final KernelHandle kernel, final MailboxSink mailbox) {
            opened++;
            throw new ScenarioRunException("should not be asked");
        }

        @Override
        public boolean drop(final AgentId agent) {
            // Opens no connector, so has none to drop.
            return false;
        }

        @Override
        public boolean reconnects() {
            return true;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}

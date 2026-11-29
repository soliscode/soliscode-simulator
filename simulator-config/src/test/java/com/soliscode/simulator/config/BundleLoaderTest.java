/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * Unit tests for {@link BundleLoader} (F-010 R-02, AC-01): a bundle is
 * loaded as a whole, and a missing file, a stray file, and files that do
 * not fit each other are each refused, all in one attempt.
 */
final class BundleLoaderTest {

    private static final String PLAIN_DEPLOYMENT = """
            schema_version: 1
            deployment:
              topology: A
              market: { connect_to: { host: 127.0.0.1, port_a: 9876, port_b: 9877 } }
            """;
    private static final String LISTED = """
            schema_version: 1
            scenario: { id: listed }
            instruments: [ { id: AAA, starting_price: 10 } ]
            populations:
              noise:
                kind: NoiseAgent
                count: 1
                instruments: ALL
                parameters: { wakeup_rate_hz: 1, order_size: 1 }
            """;

    @TempDir
    private Path directory;

    @Test
    void shouldLoadEveryFileOfABundle() throws IOException {
        copyRelativeBundle();
        Files.writeString(directory.resolve(".DS_Store"), "left by a file manager");

        final Bundle bundle = TestProtocols.loadBundle(directory);

        assertThat(bundle.scenario()).isEqualTo(ScenarioLoader.load(resource("scenarios/relative-written-out.yaml")));
        assertThat(bundle.deployment().market().orderEntryPort()).isEqualTo(9876);
        assertThat(bundle.sessionNames()).hasSize(9).startsWith("MAKER_A", "SIM_AGENT2");
        assertThat(bundle.table()).isEqualTo(directory.toAbsolutePath().resolve(Bundle.INSTRUMENTS));
        assertThat(bundle.marketSettings()).isEqualTo(directory.resolve(Bundle.MARKET));
        assertThat(BundleLoader.isBundle(directory)).isTrue();
        assertThat(BundleLoader.isBundle(directory.resolve(Bundle.SCENARIO))).isFalse();
    }

    @Test
    void theTableAndTheMarketSettingsShouldBeOptional() throws IOException {
        Files.writeString(directory.resolve(Bundle.SCENARIO), """
                schema_version: 1
                scenario: { id: listed }
                instruments: [ { id: AAA, starting_price: 10 } ]
                populations:
                  noise:
                    kind: NoiseAgent
                    count: 1
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                """);
        Files.writeString(directory.resolve(Bundle.DEPLOYMENT), PLAIN_DEPLOYMENT);

        final Bundle bundle = TestProtocols.loadBundle(directory);

        assertThat(bundle.table()).isNull();
        assertThat(bundle.marketSettings()).isNull();
    }

    @Test
    void missingRequiredFilesShouldEachBeRefused() {
        final List<String> problems = problems();

        assertThat(problems).containsExactly(
                "scenario.yaml: missing; every bundle has one, holding the scenario: what runs",
                "deployment.yaml: missing; every bundle has one, holding the deployment: where the market is and "
                        + "what the sessions are called");
    }

    @Test
    void aStrayFileShouldBeRefused() throws IOException {
        copyRelativeBundle();
        Files.writeString(directory.resolve("senario.yaml"), "misspelt");
        Files.createDirectory(directory.resolve("notes"));

        assertThat(problems()).containsExactly(
                "notes: not a bundle file; a bundle holds deployment.yaml, instruments.csv, market.yaml, scenario.yaml",
                "senario.yaml: not a bundle file; a bundle holds deployment.yaml, instruments.csv, market.yaml, "
                        + "scenario.yaml");
    }

    @Test
    void aTableTheScenarioDoesNotReadShouldBeRefused() throws IOException {
        Files.writeString(directory.resolve(Bundle.SCENARIO), """
                schema_version: 1
                scenario: { id: listed }
                instruments: [ { id: AAA, starting_price: 10 } ]
                populations:
                  noise:
                    kind: NoiseAgent
                    count: 1
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                """);
        Files.writeString(directory.resolve(Bundle.DEPLOYMENT), PLAIN_DEPLOYMENT);
        copy("instruments.csv");

        assertThat(problems()).containsExactly("instruments.csv: the scenario does not take its instruments from "
                + "it; give instruments: { table: instruments.csv }, or remove it");
    }

    @Test
    void aStrayFileBesideAScenarioThatListsItsInstrumentsShouldBeRefusedNamingTheTableItMayHave()
            throws IOException {
        Files.writeString(directory.resolve(Bundle.SCENARIO), LISTED);
        Files.writeString(directory.resolve(Bundle.DEPLOYMENT), PLAIN_DEPLOYMENT);
        Files.writeString(directory.resolve("notes.txt"), "");

        assertThat(problems()).containsExactly("notes.txt: not a bundle file; a bundle holds deployment.yaml, "
                + "market.yaml, scenario.yaml, and the instrument table its scenario names");
    }

    @Test
    void aTableOutsideTheBundleShouldNotBeOneOfItsFiles() throws IOException {
        final Path bundle = Files.createDirectory(directory.resolve("bundle"));
        Files.writeString(directory.resolve("figures.csv"), "symbol,price\nAAA,10.00\n");
        Files.writeString(bundle.resolve(Bundle.SCENARIO), LISTED.replace(
                "instruments: [ { id: AAA, starting_price: 10 } ]",
                "instruments: { table: ../figures.csv, tick_size: 0.01 }"));
        Files.writeString(bundle.resolve(Bundle.DEPLOYMENT), PLAIN_DEPLOYMENT);
        Files.writeString(bundle.resolve("notes.txt"), "");

        final BundleException refused = catchThrowableOfType(BundleException.class,
                () -> TestProtocols.loadBundle(bundle));

        assertThat(refused.problems()).extracting(BundleException.Problem::toString).containsExactly(
                "notes.txt: not a bundle file; a bundle holds deployment.yaml, market.yaml, scenario.yaml");
    }

    @Test
    void aTableBesideAMissingScenarioShouldNotBeCalledAStray() throws IOException {
        Files.writeString(directory.resolve(Bundle.DEPLOYMENT), PLAIN_DEPLOYMENT);
        copy("instruments.csv");

        assertThat(problems()).containsExactly(
                "scenario.yaml: missing; every bundle has one, holding the scenario: what runs");
    }

    @Test
    void aTableBesideAScenarioThatCannotBeReadShouldNotBeCalledAStray() throws IOException {
        Files.writeString(directory.resolve(Bundle.SCENARIO), "schema_version: 1\nscenario: { id: broken }\n");
        Files.writeString(directory.resolve(Bundle.DEPLOYMENT), PLAIN_DEPLOYMENT);
        copy("instruments.csv");

        assertThat(problems()).isNotEmpty().allSatisfy(p -> assertThat(p).startsWith("scenario.yaml: "));
    }

    @Test
    void filesThatDoNotFitEachOtherShouldBeRefused() throws IOException {
        copyRelativeBundle();
        Files.writeString(directory.resolve(Bundle.DEPLOYMENT), """
                schema_version: 1
                deployment:
                  topology: A
                  sessions:
                    names: [ { population: market_makers, index: 0, name: MAKER_A } ]
                  market: { connect_to: { host: 127.0.0.1, port_a: 9876, port_b: 9877 } }
                """);

        assertThat(problems()).containsExactly("deployment.yaml (against scenario.yaml): "
                + "deployment.sessions.names[0].population: scenario relative has no population market_makers");
    }

    @Test
    void marketSettingsShouldBeAMapping() throws IOException {
        copyRelativeBundle();
        Files.writeString(directory.resolve(Bundle.MARKET), "- a list\n- not settings\n");

        assertThat(problems()).containsExactly(
                "market.yaml: market settings are a mapping of the market's own keys");
    }

    @Test
    void everyProblemInEveryFileShouldBeReportedAtOnce() throws IOException {
        copyRelativeBundle();
        Files.writeString(directory.resolve(Bundle.INSTRUMENTS), "symbol,price\nAAA,1.001\n");
        Files.writeString(directory.resolve(Bundle.DEPLOYMENT), "schema_version: 1\ndeployment: { topology: Q }\n");
        Files.writeString(directory.resolve(Bundle.MARKET), "key: [unclosed\n");
        Files.writeString(directory.resolve("extra.txt"), "");

        final List<String> problems = problems();

        assertThat(problems).anySatisfy(p -> assertThat(p).startsWith("scenario.yaml: instruments.table: "
                + "instruments.csv line 2 (AAA): the price 1.001 is not a positive whole number of ticks"));
        assertThat(problems).anySatisfy(p -> assertThat(p).startsWith("deployment.yaml: "));
        assertThat(problems).anySatisfy(p -> assertThat(p).startsWith("market.yaml: line "));
        assertThat(problems).anySatisfy(p -> assertThat(p).startsWith("extra.txt: not a bundle file"));
    }

    @Test
    void aLaunchedMarketShouldTakeTheBundlesFiles() throws IOException {
        copyRelativeBundle();
        Files.writeString(directory.resolve(Bundle.DEPLOYMENT), """
                schema_version: 1
                deployment:
                  market:
                    launch: { jar: ../jars/market-boot.jar }
                """);

        final Deployment.MarketLaunch launch = TestProtocols.loadBundle(directory).deployment().launch();

        assertThat(launch).isNotNull();
        assertThat(launch.jar()).isEqualTo(directory.resolve("../jars/market-boot.jar").normalize());
        assertThat(launch.settings()).isEqualTo(directory.resolve(Bundle.MARKET));
    }

    @Test
    void aLaunchedMarketShouldNotTakeSettingsFromOutsideTheBundle() throws IOException {
        copyRelativeBundle();
        Files.writeString(directory.resolve(Bundle.DEPLOYMENT), """
                schema_version: 1
                deployment:
                  market:
                    launch: { release: 0.1.13, settings: ../elsewhere.yaml }
                """);

        assertThat(problems()).containsExactly("deployment.yaml: deployment.market.launch.settings: in a bundle the "
                + "market's settings are the bundle's own market.yaml, not ../elsewhere.yaml");
    }

    @Test
    void aFileIsNotABundle() throws IOException {
        final Path file = Files.writeString(directory.resolve("scenario.yaml"), "x: 1\n");

        final BundleException refused =
                catchThrowableOfType(BundleException.class, () -> TestProtocols.loadBundle(file));

        assertThat(refused.getMessage()).isEqualTo(file + ": 1 problem" + System.lineSeparator()
                + "  is not a directory");
    }

    private List<String> problems() {
        final BundleException refused = catchThrowableOfType(BundleException.class,
                () -> TestProtocols.loadBundle(directory));
        assertThat(refused).as("refused").isNotNull();
        assertThat(refused.getMessage()).startsWith(directory + ": ");
        return refused.problems().stream().map(BundleException.Problem::toString).toList();
    }

    private void copyRelativeBundle() throws IOException {
        try (Stream<Path> files = Files.list(resource("bundles/relative"))) {
            for (final Path file : files.toList()) {
                Files.copy(file, directory.resolve(file.getFileName()));
            }
        }
    }

    private void copy(final String name) throws IOException {
        Files.copy(resource("bundles/relative/" + name), directory.resolve(name));
    }

    private static Path resource(final String name) {
        try {
            return Path.of(Objects.requireNonNull(BundleLoaderTest.class.getResource("/" + name), name).toURI());
        } catch (final URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }
}

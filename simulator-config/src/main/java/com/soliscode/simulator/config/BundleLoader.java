/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.simulator.config.ScenarioException.Problem;

/**
 * Reads a scenario bundle (F-010 R-02): a directory whose files have
 * fixed names, so that it needs no manifest. Every file is read and
 * checked, and the files are checked against each other, before
 * anything is reported, so that one attempt shows every problem:
 *
 * <ul>
 *   <li>{@code scenario.yaml} and {@code deployment.yaml} must be
 *       there and valid;</li>
 *   <li>the deployment must fit the scenario: every population and
 *       agent it names exists, and no two agents share a session;</li>
 *   <li>the instrument table the scenario names, if any, must be there
 *       and valid;</li>
 *   <li>{@code market.yaml}, if present, must be a YAML mapping;</li>
 *   <li>any other file is refused, so that a misspelt name is not
 *       silently ignored. Names starting with a dot, which file
 *       managers and editors leave behind, are not looked at.</li>
 * </ul>
 */
public final class BundleLoader {

    private BundleLoader() { }

    /**
     * Whether a path is a directory, and so to be read as a bundle rather than as a scenario file.
     *
     * @param path a path given to be run or checked
     * @return whether it is a directory
     */
    public static boolean isBundle(final Path path) {
        return Files.isDirectory(path);
    }

    /**
     * Load a bundle.
     *
     * @param directory the bundle's directory
     * @param catalog the protocols the build has, which the deployment's
     *                are checked against (F-009 R-11)
     * @return the bundle, each file valid and fitting the others
     * @throws BundleException if the bundle is not complete, a file in it
     *                         is not valid, or its files do not fit each
     *                         other
     */
    public static Bundle load(final Path directory, final ProtocolCatalog catalog) {
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(catalog, "catalog");
        final List<BundleException.Problem> problems = new ArrayList<>();
        if (!Files.isDirectory(directory)) {
            problems.add(new BundleException.Problem("", new Problem("", "is not a directory")));
            throw new BundleException(directory.toString(), problems);
        }
        final Path scenarioFile = directory.resolve(Bundle.SCENARIO);
        final Path deploymentFile = directory.resolve(Bundle.DEPLOYMENT);
        final Path marketFile = directory.resolve(Bundle.MARKET);

        final ScenarioLoader.Result read = readScenario(scenarioFile, problems);
        final Deployment given = readDeployment(deploymentFile, catalog, problems);
        final Scenario scenario = read == null ? null : read.scenario();
        final List<String> sessions = sessions(scenario, given, problems);
        final boolean hasMarket = Files.isRegularFile(marketFile);
        if (hasMarket) {
            marketSettings(marketFile, problems);
        }
        final Deployment deployment = given == null ? null : inBundle(directory, given, problems);
        final Path table = read == null ? null : read.tableFile();
        strays(directory, read, table, problems);

        if (!problems.isEmpty() || scenario == null || deployment == null) {
            throw new BundleException(directory.toString(), problems);
        }
        return new Bundle(directory, scenario, deployment, sessions, table, hasMarket ? marketFile : null);
    }

    /** The bundle's scenario file, read, or {@code null} if it is missing. */
    private static ScenarioLoader.@Nullable Result readScenario(final Path scenarioFile,
                                                                final List<BundleException.Problem> problems) {
        if (!required(scenarioFile, "the scenario: what runs", problems)) {
            return null;
        }
        final ScenarioLoader.Result read = ScenarioLoader.read(scenarioFile);
        add(Bundle.SCENARIO, read.problems(), problems);
        return read;
    }

    /** The bundle's deployment, or {@code null} if it is missing or not valid. */
    private static @Nullable Deployment readDeployment(final Path deploymentFile, final ProtocolCatalog catalog,
                                                       final List<BundleException.Problem> problems) {
        if (!required(deploymentFile, "the deployment: where the market is and what the sessions are called",
                problems)) {
            return null;
        }
        try {
            return DeploymentLoader.load(deploymentFile, catalog);
        } catch (final DeploymentException e) {
            add(Bundle.DEPLOYMENT, e.problems(), problems);
            return null;
        }
    }

    /** Each agent's session name, where both files could be read and fit each other; else none. */
    private static List<String> sessions(final @Nullable Scenario scenario, final @Nullable Deployment deployment,
                                         final List<BundleException.Problem> problems) {
        if (scenario == null || deployment == null) {
            return List.of();
        }
        try {
            return deployment.sessionNames(scenario);
        } catch (final DeploymentException e) {
            add(Bundle.DEPLOYMENT + " (against " + Bundle.SCENARIO + ")", e.problems(), problems);
            return List.of();
        }
    }

    /** The deployment as the bundle runs it: one that starts the market does so from the bundle. */
    private static Deployment inBundle(final Path directory, final Deployment deployment,
                                       final List<BundleException.Problem> problems) {
        final Deployment.MarketLaunch launch = deployment.launch();
        return launch == null ? deployment : launchedFrom(directory, deployment, launch, problems);
    }

    /**
     * A bundle's deployment that starts the market: the market's settings
     * can only be the bundle's own {@code market.yaml}, which may be
     * absent, and a relative jar is relative to the bundle.
     */
    private static Deployment launchedFrom(final Path directory, final Deployment deployment,
                                           final Deployment.MarketLaunch launch,
                                           final List<BundleException.Problem> problems) {
        if (!launch.settings().normalize().equals(Path.of(Bundle.MARKET))) {
            problems.add(new BundleException.Problem(Bundle.DEPLOYMENT, new Problem(
                    "deployment.market.launch.settings", "in a bundle the market's settings are the bundle's own "
                            + Bundle.MARKET + ", not " + launch.settings())));
        }
        final Path jar = launch.jar();
        return new Deployment(deployment.source(), deployment.sessionMode(), deployment.heartbeatIntervalSeconds(),
                deployment.unreachableLimitNanos(), deployment.market(), deployment.marketDataRequests(),
                deployment.statusRequests(), deployment.statusRequestType(), deployment.naming(),
                new Deployment.MarketLaunch(jar == null ? null : directory.resolve(jar).normalize(), launch.release(),
                        directory.resolve(Bundle.MARKET), launch.readyTimeoutNanos(), launch.stopTimeoutNanos(),
                        launch.heap()),
                deployment.protocols());
    }

    private static boolean required(final Path file, final String holds,
                                    final List<BundleException.Problem> problems) {
        if (Files.isRegularFile(file)) {
            return true;
        }
        problems.add(new BundleException.Problem(file.getFileName().toString(),
                new Problem("", "missing; every bundle has one, holding " + holds)));
        return false;
    }

    private static void marketSettings(final Path file, final List<BundleException.Problem> problems) {
        final List<Problem> found = new ArrayList<>();
        final String text = Documents.read(file, found);
        final JsonNode root = text == null ? null : Documents.readTree(text, found);
        if (root != null && !root.isObject()) {
            found.add(new Problem("", "market settings are a mapping of the market's own keys"));
        }
        add(Bundle.MARKET, found, problems);
    }

    /** Every file in the directory that is none of the bundle's. */
    private static void strays(final Path directory, final ScenarioLoader.@Nullable Result read,
                               final @Nullable Path table, final List<BundleException.Problem> problems) {
        final Set<String> known = new TreeSet<>(Set.of(Bundle.SCENARIO, Bundle.DEPLOYMENT, Bundle.MARKET));
        final Path absolute = directory.toAbsolutePath().normalize();
        if (table != null && absolute.equals(table.getParent())) {
            known.add(table.getFileName().toString());
        }
        // A scenario that could not be read may name a table we cannot see; do not call that table a stray.
        final boolean tableUnknown = read == null || (read.scenario() == null && table == null);
        final List<String> names = new ArrayList<>();
        try (Stream<Path> entries = Files.list(directory)) {
            entries.forEach(entry -> names.add(entry.getFileName().toString()));
        } catch (final IOException e) {
            problems.add(new BundleException.Problem("", new Problem("", "cannot be listed: " + e.getMessage())));
            return;
        }
        names.sort(String::compareTo);
        for (final String name : names) {
            if (name.startsWith(".") || known.contains(name)
                    || (tableUnknown && Bundle.INSTRUMENTS.equals(name))) {
                continue;
            }
            final String why = Bundle.INSTRUMENTS.equals(name)
                    ? "the scenario does not take its instruments from it; give instruments: { table: "
                            + Bundle.INSTRUMENTS + " }, or remove it"
                    : "not a bundle file; a bundle holds " + String.join(", ", known)
                            + (table == null ? ", and the instrument table its scenario names" : "");
            problems.add(new BundleException.Problem(name, new Problem("", why)));
        }
    }

    private static void add(final String file, final List<Problem> found,
                            final List<BundleException.Problem> problems) {
        for (final Problem problem : found) {
            problems.add(new BundleException.Problem(file, problem));
        }
    }
}

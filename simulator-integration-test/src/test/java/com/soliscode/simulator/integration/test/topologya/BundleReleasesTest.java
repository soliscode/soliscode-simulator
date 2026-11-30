/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.app.BuiltProtocols;
import com.soliscode.simulator.app.market.MarketProcess;
import com.soliscode.simulator.app.market.MarketSettings;
import com.soliscode.simulator.config.Bundle;
import com.soliscode.simulator.config.BundleLoader;
import com.soliscode.simulator.config.Deployment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every bundle in the repository's {@code scenarios/} that starts the
 * market from a release starts the release the build tests against
 * ({@code market.version}), and that release's jar is installed (T-0057).
 * So moving the build to a new release of the market fails here until
 * the bundles move with it. And each such bundle sets every setting of
 * that release, or names it as left out (T-0079), so moving to a new
 * release lists here the settings that are new and gone. The bundles are
 * found, not named (F-010 AC-11).
 */
final class BundleReleasesTest {

    @Test
    void everyBundleLaunchesTheReleaseTheBuildTestsAgainst() throws IOException {
        final String release = Objects.requireNonNull(System.getProperty("market.version"), "market.version");
        final List<String> found = new ArrayList<>();
        try (Stream<Path> entries = Files.list(repositoryRoot().resolve("scenarios"))) {
            for (final Path directory : entries.filter(BundleLoader::isBundle).sorted().toList()) {
                final Bundle bundle = BundleLoader.load(directory, BuiltProtocols.CATALOG);
                final Deployment.MarketLaunch launch = bundle.deployment().launch();
                if (launch == null || launch.release() == null) {
                    continue;
                }
                if (!release.equals(launch.release())) {
                    found.add(directory.getFileName() + " launches release " + launch.release() + ", the build "
                            + "tests against " + release);
                } else if (!Files.isRegularFile(MarketProcess.jar(launch))) {
                    found.add(directory.getFileName() + ": " + MarketProcess.jar(launch) + " is not installed");
                }
            }
        }
        assertThat(found).isEmpty();
    }

    /**
     * Every bundle that launches the market sets every setting the
     * launched release lists, or names it as left out with the reason
     * (T-0079), as {@code validate} and {@code up} check.
     */
    @Test
    void everyBundleThatLaunchesTheMarketSetsEverySetting() throws IOException {
        final List<String> found = new ArrayList<>();
        int launching = 0;
        try (Stream<Path> entries = Files.list(repositoryRoot().resolve("scenarios"))) {
            for (final Path directory : entries.filter(BundleLoader::isBundle).sorted().toList()) {
                final Bundle bundle = BundleLoader.load(directory, BuiltProtocols.CATALOG);
                final Deployment.MarketLaunch launch = bundle.deployment().launch();
                if (launch == null) {
                    continue;
                }
                launching++;
                final Path settings = bundle.marketSettings();
                MarketSettings.refusals(settings == null ? null : Files.readString(settings), launch,
                        BuiltProtocols.anyFixp(bundle.agentProtocols()))
                        .forEach(refusal -> found.add(directory.getFileName() + ": market.yaml: " + refusal));
            }
        }
        assertThat(launching).as("bundles that launch the market").isPositive();
        assertThat(found).isEmpty();
    }

    private static Path repositoryRoot() {
        for (@Nullable Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            if (Files.isDirectory(dir.resolve("scenarios"))) {
                return dir;
            }
        }
        throw new IllegalStateException("no directory above " + Path.of("").toAbsolutePath() + " holds scenarios/");
    }
}

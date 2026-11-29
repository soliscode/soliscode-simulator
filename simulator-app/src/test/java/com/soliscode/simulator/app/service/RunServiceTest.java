/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.app.ScenarioRunner;
import com.soliscode.simulator.config.Bundle;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RunService} checks a bundle as {@code validate} does (F-010
 * R-06): its {@code market.yaml} against what the simulator writes, and,
 * for a bundle that launches the market, against the launched release,
 * which must be there to check against.
 */
final class RunServiceTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-15T14:30:05Z"), ZoneOffset.UTC);
    private static final String CONNECT_TO = "{ connect_to: { host: 127.0.0.1, port_a: 9876, port_b: 9877 } }";

    @TempDir
    private Path directory;

    private RunService service;

    @BeforeEach
    void startService() {
        service = new RunService(directory.resolve("bundles"), directory.resolve("runs"),
                ScenarioRunner.Options.defaults(), address -> {
                    throw new AssertionError("nothing is run");
                }, CLOCK);
    }

    @AfterEach
    void closeService() {
        service.close();
    }

    @Test
    void aBundleWithNoMarketYamlThatConnectsToAMarketIsValid() throws IOException {
        bundle("plain", CONNECT_TO, null);

        final RunService.BundleInfo info = service.validate("plain");

        assertThat(info.valid()).isTrue();
        assertThat(info.problems()).isEmpty();
        assertThat(info.launches()).isFalse();
    }

    @Test
    void aMarketYamlThatSetsWhatTheSimulatorWritesIsAProblem() throws IOException {
        bundle("derived", CONNECT_TO, "market:\n  instruments: []\n");

        final RunService.BundleInfo info = service.validate("derived");

        assertThat(info.valid()).isFalse();
        assertThat(info.problems()).singleElement().asString()
                .startsWith(Bundle.MARKET + ": market.instruments: the simulator writes it");
        assertThat(info.scenarioId()).isNull();
    }

    @Test
    void aBundleThatLaunchesTheMarketNeedsAMarketYaml() throws IOException {
        bundle("launching", "{ launch: { jar: ../none.jar } }", null);

        final RunService.BundleInfo info = service.validate("launching");

        assertThat(info.valid()).isFalse();
        assertThat(info.problems()).singleElement().asString().startsWith(Bundle.MARKET + ": is missing: ");
    }

    private void bundle(final String name, final String market, final @Nullable String marketYaml)
            throws IOException {
        final Path bundle = Files.createDirectories(directory.resolve("bundles").resolve(name));
        Files.writeString(bundle.resolve(Bundle.SCENARIO), """
                schema_version: 1
                scenario: { id: %s, duration: 5s }
                instruments: [ { id: AAA, starting_price: 10 } ]
                populations:
                  noise:
                    kind: NoiseAgent
                    count: 1
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                """.formatted(name));
        Files.writeString(bundle.resolve(Bundle.DEPLOYMENT), """
                schema_version: 1
                deployment:
                  market: %s
                """.formatted(market));
        if (marketYaml != null) {
            Files.writeString(bundle.resolve(Bundle.MARKET), marketYaml);
        }
    }
}

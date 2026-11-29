/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs one scale measurement (T-0054, F-010) when asked to. It is not
 * part of the ordinary build: it runs only when {@code scale.run} is
 * set, takes what to run from {@code scale.*} system properties (see
 * {@link ScaleRun}), and writes what it found to the log and to {@code
 * target/scale/results.csv}, one row a run.
 *
 * <pre>
 * mvn -pl simulator-integration-test -Djacoco.skip=true -Dsurefire.failIfNoSpecifiedTests=false \
 *     -Dtest=ScaleMeasurementTest -Dscale.run=true -Dscale.instruments=100 -Dscale.makers=4 \
 *     -Dscale.value=40 -Dscale.momentum=20 -Dscale.noise=20 -Dscale.seconds=60 test
 * </pre>
 *
 * <p>{@code -Djacoco.skip=true} keeps JaCoCo's coverage agent out of the
 * test JVM, which it otherwise makes about three times slower (T-0062).
 * The connector's settings under test are {@code scale.libraries} (the
 * Artio libraries, four by default) and {@code scale.pollFragments} (the
 * fragments a poll reads at most, ten by default). Besides the rates, the
 * result says where the time went: how much of the scheduler thread's
 * time was spent in sends, how long polls and sends waited for and held
 * the library locks, and how long the market's first answer to an order
 * took to reach the agent.
 *
 * <p>It asserts only that the run completed and produced a result. A
 * run that falls over under its load is a finding, reported in the
 * result, and not a failed test.
 */
final class ScaleMeasurementTest {

    private static final Logger LOG = LoggerFactory.getLogger(ScaleMeasurementTest.class);
    private static final Path RESULTS = Path.of("target", "scale", "results.csv");

    @Test
    @EnabledIfSystemProperty(named = "scale.run", matches = "true")
    void measuresOneRun(@TempDir final Path workDirectory) throws IOException {
        final ScaleRun run = ScaleRun.fromSystemProperties();

        final ScaleResult result = new ScaleHarness(run).execute(workDirectory);

        LOG.info("{}", result.describe());
        Files.createDirectories(RESULTS.getParent());
        if (!Files.exists(RESULTS)) {
            Files.write(RESULTS, List.of(ScaleResult.CSV_HEADER), StandardCharsets.UTF_8);
        }
        Files.write(RESULTS, List.of(result.csvRow()), StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        assertThat(result.wallSeconds).as("the run took place").isPositive();
    }
}

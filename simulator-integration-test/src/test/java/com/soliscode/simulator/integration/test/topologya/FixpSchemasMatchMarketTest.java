/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-003 AC-84 (T-0138, R-33): the simulator's copies of the two SBE
 * schemas it generates its FIXP codecs from are, byte for byte, the ones
 * in the market release the build tests against ({@code market.version}),
 * read from that release's {@code market-session} jar on this module's
 * test classpath. A release that changes a schema fails here until the
 * copy, its checksum ({@code FixpSchemasTest}) and the code move with it.
 */
final class FixpSchemasMatchMarketTest {

    /** Where the simulator keeps its copies: in the connector's sources, not in any jar (F-003 design). */
    private static final Path COPIES = Path.of("..", "simulator-connector", "src", "main", "sbe");

    @ParameterizedTest
    @ValueSource(strings = {"fixp-session.xml", "oe-sbe-v1.xml"})
    void theSimulatorsCopyIsTheMarketReleasesByteForByte(final String schema) throws IOException {
        final List<URL> found = Collections.list(
                FixpSchemasMatchMarketTest.class.getClassLoader().getResources("sbe/" + schema));
        final List<URL> release = found.stream()
                .filter(url -> url.toString().contains("market-session-" + System.getProperty("market.version")))
                .toList();
        assertThat(release).as("sbe/%s in the release's market-session jar, among %s", schema, found).hasSize(1);
        final byte[] market;
        try (InputStream in = release.getFirst().openStream()) {
            market = in.readAllBytes();
        }
        final Path copy = COPIES.resolve(schema);
        assertThat(copy).as("the simulator's copy").isRegularFile();
        assertThat(Files.readAllBytes(copy)).as("%s against %s", copy, release.getFirst()).isEqualTo(market);
    }
}

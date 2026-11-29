/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * The {@code market.yaml} of a test's bundle that launches the market:
 * every setting of the release the build tests against, set or named as
 * left out, as a bundle that launches the market must have (T-0079). It
 * is the test resource {@value #RESOURCE}.
 */
final class LaunchedMarketSettings {

    static final String RESOURCE = "market/market.yaml";

    private LaunchedMarketSettings() {
    }

    /** Write the settings into a bundle as its {@code market.yaml}. */
    static void writeTo(final Path bundle) throws IOException {
        try (InputStream in = Objects.requireNonNull(
                LaunchedMarketSettings.class.getClassLoader().getResourceAsStream(RESOURCE), RESOURCE)) {
            Files.write(bundle.resolve("market.yaml"), in.readAllBytes());
        }
    }
}

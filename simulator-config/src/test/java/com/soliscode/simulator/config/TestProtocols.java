/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * A catalog of protocols for this module's tests, as the build's is
 * (F-009 R-11): {@code fix-4.4} for both roles and {@code fix-5.0sp2} for
 * market data, each taking {@code requests} for market data. The build's
 * own is the connector's, which this module does not see.
 */
final class TestProtocols {

    static final ProtocolCatalog CATALOG = new ProtocolCatalog() {
        @Override
        public List<String> names(final Deployment.Role role) {
            return role == Deployment.Role.ORDER_ENTRY ? List.of("fix-4.4") : List.of("fix-4.4", "fix-5.0sp2");
        }

        @Override
        public Set<String> settings(final Deployment.Role role, final String name) {
            return role == Deployment.Role.MARKET_DATA && names(role).contains(name)
                    ? Set.of(Deployment.Protocol.REQUESTS) : Set.of();
        }
    };

    private TestProtocols() { }

    static Deployment parse(final String source, final String yaml) {
        return DeploymentLoader.parse(source, yaml, CATALOG);
    }

    static Deployment load(final Path file) {
        return DeploymentLoader.load(file, CATALOG);
    }

    static Bundle loadBundle(final Path directory) {
        return BundleLoader.load(directory, CATALOG);
    }
}

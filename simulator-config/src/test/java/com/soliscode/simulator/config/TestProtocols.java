/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A catalog of protocols for this module's tests, as the build's is
 * (F-009 R-11): {@code fix-4.4} for both roles and {@code fix-5.0sp2} for
 * market data, each taking {@code requests} for market data; and {@code
 * fixp-1.1} for order entry (T-0138), taking {@code application}, which
 * is required and {@code oe-sbe-v1}, and {@code keepalive_interval}, and
 * carrying neither RFQ nor trading status, with symbols of 16 characters
 * and prices of 9 decimals. The build's own is the connector's, which
 * this module does not see.
 */
final class TestProtocols {

    static final String FIXP = "fixp-1.1";
    static final String OE_SBE_V1 = "oe-sbe-v1";
    /** {@code fixp-1.1}'s traits with {@code oe-sbe-v1}. */
    static final Deployment.Traits FIXP_TRAITS = new Deployment.Traits(false, false, 16, 9, true,
            Set.of(Deployment.Protocol.APPLICATION), "SIM-OE-CHECK", true);

    /** FIX 4.4's traits for order entry: FIX's, with its check's symbol, which no instrument may take. */
    static final Deployment.Traits FIX_ORDER_ENTRY = Deployment.Traits.FIX.withCheckSymbol("SIM-ORDER-ENTRY-CHECK");

    static final ProtocolCatalog CATALOG = new ProtocolCatalog() {
        @Override
        public List<String> names(final Deployment.Role role) {
            return role == Deployment.Role.ORDER_ENTRY ? List.of("fix-4.4", FIXP) : List.of("fix-4.4", "fix-5.0sp2");
        }

        @Override
        public Set<String> settings(final Deployment.Role role, final String name) {
            if (!names(role).contains(name)) {
                return Set.of();
            }
            if (role == Deployment.Role.MARKET_DATA) {
                return Set.of(Deployment.Protocol.REQUESTS);
            }
            return FIXP.equals(name)
                    ? Set.of(Deployment.Protocol.APPLICATION, Deployment.Protocol.KEEPALIVE_INTERVAL) : Set.of();
        }

        @Override
        public List<String> values(final Deployment.Role role, final String name, final String setting) {
            return FIXP.equals(name) && Deployment.Protocol.APPLICATION.equals(setting) ? List.of(OE_SBE_V1)
                    : List.of();
        }

        @Override
        public Deployment.Traits traits(final Deployment.Role role, final String name,
                                        final Map<String, String> settings) {
            if (FIXP.equals(name)) {
                return FIXP_TRAITS;
            }
            return role == Deployment.Role.ORDER_ENTRY ? FIX_ORDER_ENTRY : Deployment.Traits.FIX;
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

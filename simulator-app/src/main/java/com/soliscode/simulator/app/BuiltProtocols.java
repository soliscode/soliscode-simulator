/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.config.ProtocolCatalog;
import com.soliscode.simulator.connector.SessionRole;
import com.soliscode.simulator.connector.WireProtocol;

/**
 * The protocols this build has, as a deployment is checked against them
 * (F-009 R-11): the connector's registry, {@link WireProtocol}, answered
 * in the configuration's terms, so that a protocol cannot be accepted by
 * {@code validate} and lacked by the run.
 */
public final class BuiltProtocols {

    /** The build's protocols. */
    public static final ProtocolCatalog CATALOG = new ProtocolCatalog() {
        @Override
        public List<String> names(final Deployment.Role role) {
            final List<String> names = new ArrayList<>();
            for (final WireProtocol protocol : WireProtocol.values()) {
                if (protocol.serves(sessionRole(role))) {
                    names.add(protocol.wireName());
                }
            }
            return names;
        }

        @Override
        public Set<String> settings(final Deployment.Role role, final String name) {
            return WireProtocol.byName(name).map(p -> p.settings(sessionRole(role))).orElse(Set.of());
        }
    };

    private BuiltProtocols() { }

    /**
     * The connector's protocol a deployment's names; the loader has checked that the build has it.
     *
     * @param protocol the protocol as the deployment names it
     * @return the connector's protocol of that name
     * @throws IllegalArgumentException if the build has no protocol of that name
     */
    public static WireProtocol of(final Deployment.Protocol protocol) {
        return WireProtocol.byName(protocol.name()).orElseThrow(() -> new IllegalArgumentException(
                "this build has no protocol " + protocol.name()));
    }

    /** The connector's name for a role. */
    static SessionRole sessionRole(final Deployment.Role role) {
        return role == Deployment.Role.ORDER_ENTRY ? SessionRole.ORDER_ENTRY : SessionRole.MARKET_DATA;
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.config.ProtocolCatalog;
import com.soliscode.simulator.connector.FixpApplication;
import com.soliscode.simulator.connector.FixpApplications;
import com.soliscode.simulator.connector.FixpSettings;
import com.soliscode.simulator.connector.SessionRole;
import com.soliscode.simulator.connector.WireProtocol;

/**
 * The protocols this build has, as a deployment is checked against them
 * (F-009 R-11): the connector's registry, {@link WireProtocol}, answered
 * in the configuration's terms, so that a protocol cannot be accepted by
 * {@code validate} and lacked by the run. For {@code fixp-1.1} (T-0138)
 * the values of {@code application} are {@link FixpApplications#names},
 * and its traits the named schema's {@link FixpApplication#limits}: its
 * order entry carries neither RFQ nor requests for trading status, which
 * no FIXP session of the connector's sends.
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

        @Override
        public List<String> values(final Deployment.Role role, final String name, final String setting) {
            final boolean application = WireProtocol.APPLICATION.equals(setting) && WireProtocol.byName(name)
                    .map(p -> p.isFixp() && p.settings(sessionRole(role)).contains(setting)).orElse(false);
            return application ? FixpApplications.names() : List.of();
        }

        @Override
        public Deployment.Traits traits(final Deployment.Role role, final String name,
                                        final Map<String, String> settings) {
            final Optional<WireProtocol> protocol = WireProtocol.byName(name);
            final String checkSymbol = role == Deployment.Role.ORDER_ENTRY
                    ? protocol.map(WireProtocol::checkSymbol).orElse("") : "";
            if (!protocol.map(WireProtocol::isFixp).orElse(false)) {
                return Deployment.Traits.FIX.withCheckSymbol(checkSymbol);
            }
            final String application = settings.get(WireProtocol.APPLICATION);
            final Optional<FixpApplication.FieldLimits> limits = application == null ? Optional.empty()
                    : FixpApplications.byName(application).map(FixpApplication::limits);
            return new Deployment.Traits(false, false, limits.map(FixpApplication.FieldLimits::symbolLength).orElse(0),
                    limits.map(FixpApplication.FieldLimits::priceDecimals).orElse(0), true,
                    Set.of(WireProtocol.APPLICATION), checkSymbol,
                    limits.map(FixpApplication.FieldLimits::asciiText).orElse(false));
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

    /**
     * The FIXP settings a deployment's {@code fixp-1.1} protocol gives (T-0138, F-003 R-33): its application
     * schema, and its keepalive interval or the connector's default. The loader has checked both.
     *
     * @param protocol the order-entry protocol as the deployment gives it
     * @return the connector's settings for its sessions
     * @throws IllegalArgumentException if the protocol is not FIXP, or its settings do not fit the connector's
     */
    public static FixpSettings fixpSettings(final Deployment.Protocol protocol) {
        if (!of(protocol).isFixp()) {
            throw new IllegalArgumentException(protocol.name() + " is not a FIXP protocol");
        }
        final String application = protocol.settings().get(WireProtocol.APPLICATION);
        if (application == null) {
            throw new IllegalArgumentException(protocol.name() + " needs " + WireProtocol.APPLICATION);
        }
        return new FixpSettings(application,
                Duration.ofNanos(protocol.keepaliveNanos(FixpSettings.DEFAULT_KEEPALIVE.toNanos())));
    }

    /**
     * Whether any of the agents' order entry is a FIXP session, which a launched market must be told (T-0138).
     *
     * @param protocols every agent's protocols
     * @return true if one at least is on FIXP order entry
     */
    public static boolean anyFixp(final List<Deployment.AgentProtocols> protocols) {
        for (final Deployment.AgentProtocols agent : protocols) {
            if (of(agent.orderEntry()).isFixp()) {
                return true;
            }
        }
        return false;
    }

    /** The connector's name for a role. */
    static SessionRole sessionRole(final Deployment.Role role) {
        return role == Deployment.Role.ORDER_ENTRY ? SessionRole.ORDER_ENTRY : SessionRole.MARKET_DATA;
    }
}

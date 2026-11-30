/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.Optional;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.connector.artiogen.fix50sp2.FixDictionaryImpl;

import uk.co.real_logic.artio.dictionary.FixDictionary;

/**
 * The protocols this build's sessions can speak, by the name a
 * deployment gives them (F-003 R-32, F-009 R-11): the one list of them.
 * A connector's sessions are each given one ({@link
 * ArtioConnectorBootstrap.SessionEndpoint#protocol}), and a reconnect logs
 * the session on in the same one.
 */
public enum WireProtocol {

    /** FIX 4.4, for order entry and market data: what every session spoke before T-0136. */
    FIX_4_4("fix-4.4", true, true, null, null),

    /**
     * FIX 5.0 SP2 over FIXT.1.1, for market data: its sessions are
     * initiated with the FIXT.1.1 dictionary, and their Logon carries
     * {@code DefaultApplVerID} (1137) {@code 9}.
     */
    FIX_5_0_SP2("fix-5.0sp2", false, true, FixDictionaryImpl.class, "9"),

    /**
     * FIXP 1.1, the FIX Trading Community's session layer, with an SBE
     * application schema named by its {@value #APPLICATION} setting, for
     * order entry alone (F-003 R-33, T-0138). Its sessions are not Artio's:
     * it has no Artio dictionary and no {@code DefaultApplVerID}.
     */
    FIXP_1_1("fixp-1.1", true, false, null, null);

    /** The market-data setting that says one request per instrument or one for all (F-003 R-07). */
    public static final String REQUESTS = "requests";

    /** The {@code fixp-1.1} setting that names the application schema, required (F-003 R-33). */
    public static final String APPLICATION = "application";

    /** The {@code fixp-1.1} setting that gives the keepalive interval the session asks for (F-003 R-33). */
    public static final String KEEPALIVE_INTERVAL = "keepalive_interval";

    /** The symbol of the check of order entry on a FIXP session: it fits {@code oe-sbe-v1}'s 16 characters. */
    static final String FIXP_CHECK_SYMBOL = "SIM-OE-CHECK";

    private final String wireName;
    /** Whether its sessions can carry order entry. */
    private final boolean orderEntry;
    /** Whether its sessions can carry market data. */
    private final boolean marketData;
    private final @Nullable Class<? extends FixDictionary> dictionary;
    private final @Nullable String defaultApplVerId;

    WireProtocol(final String wireNameArg, final boolean orderEntryArg, final boolean marketDataArg,
                 final @Nullable Class<? extends FixDictionary> dictionaryArg,
                 final @Nullable String defaultApplVerIdArg) {
        this.wireName = wireNameArg;
        this.orderEntry = orderEntryArg;
        this.marketData = marketDataArg;
        this.dictionary = dictionaryArg;
        this.defaultApplVerId = defaultApplVerIdArg;
    }

    /**
     * The name a deployment gives it, such as {@code fix-4.4}.
     *
     * @return the protocol's name
     */
    public String wireName() {
        return wireName;
    }

    /**
     * Whether its sessions can play the role.
     *
     * @param role the role
     * @return true if it serves the role
     */
    public boolean serves(final SessionRole role) {
        return role == SessionRole.ORDER_ENTRY ? orderEntry : marketData;
    }

    /**
     * The settings it takes in a role it serves: {@value #REQUESTS} for market data; for order entry none on
     * FIX, and {@value #APPLICATION} and {@value #KEEPALIVE_INTERVAL} on FIXP.
     *
     * @param role the role
     * @return the names of the settings it takes
     */
    public Set<String> settings(final SessionRole role) {
        if (!serves(role)) {
            return Set.of();
        }
        if (role == SessionRole.MARKET_DATA) {
            return Set.of(REQUESTS);
        }
        return this == FIXP_1_1 ? Set.of(APPLICATION, KEEPALIVE_INTERVAL) : Set.of();
    }

    /**
     * Whether its sessions are FIXP's, not Artio's FIX sessions.
     *
     * @return true for {@link #FIXP_1_1}
     */
    public boolean isFixp() {
        return this == FIXP_1_1;
    }

    /**
     * The symbol of the check of order entry on its sessions (F-003 R-18): one no market lists, short enough
     * for the protocol's symbol field.
     *
     * @return the symbol
     */
    public String checkSymbol() {
        return isFixp() ? FIXP_CHECK_SYMBOL : ArtioMarketConnector.CHECK_SYMBOL;
    }

    /**
     * The dictionary its sessions are initiated with, or none for Artio's default, FIX 4.4.
     *
     * @return the dictionary's class, or null
     */
    public @Nullable Class<? extends FixDictionary> dictionary() {
        return dictionary;
    }

    /**
     * The {@code DefaultApplVerID} (1137) its Logon carries, or none for a protocol that is not FIXT.
     *
     * @return the value, or null
     */
    public @Nullable String defaultApplVerId() {
        return defaultApplVerId;
    }

    /**
     * The protocol a deployment names, if this build has it.
     *
     * @param name the name, such as {@code fix-4.4}
     * @return the protocol, or empty if this build has none of that name
     */
    public static Optional<WireProtocol> byName(final String name) {
        for (final WireProtocol protocol : values()) {
            if (protocol.wireName.equals(name)) {
                return Optional.of(protocol);
            }
        }
        return Optional.empty();
    }
}

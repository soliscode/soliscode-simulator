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
    FIX_4_4("fix-4.4", true, null, null),

    /**
     * FIX 5.0 SP2 over FIXT.1.1, for market data: its sessions are
     * initiated with the FIXT.1.1 dictionary, and their Logon carries
     * {@code DefaultApplVerID} (1137) {@code 9}.
     */
    FIX_5_0_SP2("fix-5.0sp2", false, FixDictionaryImpl.class, "9");

    /** The market-data setting that says one request per instrument or one for all (F-003 R-07). */
    public static final String REQUESTS = "requests";

    private final String wireName;
    /** Whether it serves order entry as well as market data, which every protocol here serves. */
    private final boolean orderEntry;
    private final @Nullable Class<? extends FixDictionary> dictionary;
    private final @Nullable String defaultApplVerId;

    WireProtocol(final String wireNameArg, final boolean orderEntryArg,
                 final @Nullable Class<? extends FixDictionary> dictionaryArg,
                 final @Nullable String defaultApplVerIdArg) {
        this.wireName = wireNameArg;
        this.orderEntry = orderEntryArg;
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
        return role == SessionRole.MARKET_DATA || orderEntry;
    }

    /**
     * The settings it takes in a role it serves: {@value #REQUESTS} for market data, none for order entry.
     *
     * @param role the role
     * @return the names of the settings it takes
     */
    public Set<String> settings(final SessionRole role) {
        return serves(role) && role == SessionRole.MARKET_DATA ? Set.of(REQUESTS) : Set.of();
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

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The FIXP application schemas this build has, by name: the values the
 * {@code fixp-1.1} protocol's {@code application} setting may take (F-003
 * R-33). Today one, {@code oe-sbe-v1}, the market project's order-entry
 * schema.
 */
public final class FixpApplications {

    private static final List<FixpApplication> ALL = List.of(OeSbeV1Application.INSTANCE);

    private FixpApplications() { }

    /**
     * The application schema of that name, if this build has it.
     *
     * @param name the name, such as {@code oe-sbe-v1}
     * @return the schema, or empty
     */
    public static Optional<FixpApplication> byName(final String name) {
        for (final FixpApplication application : ALL) {
            if (application.name().equals(name)) {
                return Optional.of(application);
            }
        }
        return Optional.empty();
    }

    /**
     * The names of every application schema this build has.
     *
     * @return the names, in the build's order
     */
    public static List<String> names() {
        final List<String> names = new ArrayList<>(ALL.size());
        for (final FixpApplication application : ALL) {
            names.add(application.name());
        }
        return List.copyOf(names);
    }
}

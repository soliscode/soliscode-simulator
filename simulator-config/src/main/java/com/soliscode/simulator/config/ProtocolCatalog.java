/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.List;
import java.util.Set;

/**
 * The protocols a build's sessions can speak, as a deployment is checked
 * against them (F-009 R-11): the connector keeps the list, and this
 * module, which does not depend on it, is given it through this.
 */
public interface ProtocolCatalog {

    /**
     * The names of the protocols the build has for a role, in the order to list them.
     *
     * @param role the kind of session
     * @return the protocols' names
     */
    List<String> names(Deployment.Role role);

    /**
     * The settings a protocol takes in a role; none for a protocol the build lacks there.
     *
     * @param role the kind of session
     * @param name the protocol's name
     * @return the settings' keys
     */
    Set<String> settings(Deployment.Role role, String name);
}

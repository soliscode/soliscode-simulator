/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.List;
import java.util.Map;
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

    /**
     * The values a setting of a protocol may take where the build fixes them (T-0138): for {@code fixp-1.1}'s
     * {@code application}, the application schemas the build has. Empty for a setting whose value is free, or
     * checked by the loader itself.
     *
     * @param role    the kind of session
     * @param name    the protocol's name
     * @param setting the setting's key
     * @return the values it may take, in the order to list them; empty if the build fixes none
     */
    List<String> values(Deployment.Role role, String name, String setting);

    /**
     * What a protocol carries and holds in a role with those settings (T-0138, F-009 R-11), for the checks of
     * a deployment against a scenario.
     *
     * @param role     the kind of session
     * @param name     the protocol's name, one the build has for the role
     * @param settings the settings given for it, by key
     * @return the protocol's traits
     */
    Deployment.Traits traits(Deployment.Role role, String name, Map<String, String> settings);
}

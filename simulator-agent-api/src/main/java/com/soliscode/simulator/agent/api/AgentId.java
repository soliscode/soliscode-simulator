/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.Objects;

/**
 * Identity of an agent inside its process. Stable for the lifetime of the
 * agent's registration; unique within a single agent process. Used as the
 * routing key by the kernel and the controller.
 */
public final class AgentId {
    private final String value;

    /**
     * An agent id.
     *
     * @param valueArg the id's text; not empty
     * @throws IllegalArgumentException if it is empty
     */
    public AgentId(final String valueArg) {
        this.value = Objects.requireNonNull(valueArg, "value");
        if (valueArg.isEmpty()) {
            throw new IllegalArgumentException("AgentId must not be empty");
        }
    }

    /**
     * The id's text.
     *
     * @return the text the id was made from
     */
    public String value() {
        return value;
    }

    @Override
    public boolean equals(final Object o) {
        return o instanceof AgentId that && this.value.equals(that.value);
    }

    @Override
    public int hashCode() {
        return value.hashCode();
    }

    @Override
    public String toString() {
        return value;
    }
}

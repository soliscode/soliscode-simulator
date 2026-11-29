/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

/**
 * FIX 4.4 order type. Wire values are the tag-40 enumeration; v1 ships
 * the four order types the market under test currently supports.
 * Other FIX order types (STOP, STOP_LIMIT, etc.) are deferred.
 */
public enum OrderType {
    /** Market (1). */
    MARKET('1'),
    /** Limit (2). */
    LIMIT('2'),
    /** Stop (3). */
    STOP('3'),
    /** Stop limit (4). */
    STOP_LIMIT('4');

    private final char wireValue;

    OrderType(final char wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /**
     * The value's character on the wire.
     *
     * @return tag 40's value for this constant
     */
    public char wireValue() {
        return wireValue;
    }

    /**
     * The constant a tag-40 value names.
     *
     * @param c the value on the wire
     * @return the constant
     * @throws IllegalArgumentException if no constant has that value
     */
    public static OrderType fromWire(final char c) {
        for (final OrderType t : values()) {
            if (t.wireValue == c) {
                return t;
            }
        }
        throw new IllegalArgumentException("Unknown OrderType wire value: " + c);
    }
}

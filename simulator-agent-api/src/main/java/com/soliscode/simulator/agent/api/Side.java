/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

/**
 * FIX 4.4 order side. Wire values are the tag-54 enumeration.
 */
public enum Side {
    /** Buy (1). */
    BUY('1'),
    /** Sell (2). */
    SELL('2'),
    /** Buy minus (3). */
    BUY_MINUS('3'),
    /** Sell plus (4). */
    SELL_PLUS('4'),
    /** Sell short (5). */
    SELL_SHORT('5'),
    /** Sell short exempt (6). */
    SELL_SHORT_EXEMPT('6'),
    /** Undisclosed (7). */
    UNDISCLOSED('7'),
    /** Cross (8). */
    CROSS('8'),
    /** Cross short (9). */
    CROSS_SHORT('9');

    private final char wireValue;

    Side(final char wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /**
     * The value's character on the wire.
     *
     * @return tag 54's value for this constant
     */
    public char wireValue() {
        return wireValue;
    }

    /**
     * The constant a tag-54 value names.
     *
     * @param c the value on the wire
     * @return the constant
     * @throws IllegalArgumentException if no constant has that value
     */
    public static Side fromWire(final char c) {
        for (final Side s : values()) {
            if (s.wireValue == c) {
                return s;
            }
        }
        throw new IllegalArgumentException("Unknown Side wire value: " + c);
    }
}

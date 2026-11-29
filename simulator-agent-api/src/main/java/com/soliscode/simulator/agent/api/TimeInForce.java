/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

/**
 * FIX 4.4 TimeInForce. Wire values are the tag-59 enumeration.
 */
public enum TimeInForce {
    /** Day (0). */
    DAY('0'),
    /** Good till cancel (1). */
    GOOD_TILL_CANCEL('1'),
    /** At the opening (2). */
    AT_THE_OPENING('2'),
    /** Immediate or cancel (3). */
    IMMEDIATE_OR_CANCEL('3'),
    /** Fill or kill (4). */
    FILL_OR_KILL('4'),
    /** Good till crossing (5). */
    GOOD_TILL_CROSSING('5'),
    /** Good till date (6). */
    GOOD_TILL_DATE('6'),
    /** At the close (7). */
    AT_THE_CLOSE('7');

    private final char wireValue;

    TimeInForce(final char wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /**
     * The value's character on the wire.
     *
     * @return tag 59's value for this constant
     */
    public char wireValue() {
        return wireValue;
    }

    /**
     * The constant a tag-59 value names.
     *
     * @param c the value on the wire
     * @return the constant
     * @throws IllegalArgumentException if no constant has that value
     */
    public static TimeInForce fromWire(final char c) {
        for (final TimeInForce t : values()) {
            if (t.wireValue == c) {
                return t;
            }
        }
        throw new IllegalArgumentException("Unknown TimeInForce wire value: " + c);
    }
}

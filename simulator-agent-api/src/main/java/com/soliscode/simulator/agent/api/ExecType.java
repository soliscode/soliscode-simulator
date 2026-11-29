/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

/**
 * FIX 4.4 {@code ExecType} (tag 150). Wire values are the FIX enumeration.
 * v1 ships the execution states the market under test produces; other
 * FIX execution types are deferred.
 */
public enum ExecType {
    /** New (0): the order was accepted. */
    NEW('0'),
    /** Partial fill (1), from FIX 4.2; FIX 4.4 reports fills as {@link #TRADE}. */
    PARTIAL_FILL('1'),
    /** Fill (2), from FIX 4.2; FIX 4.4 reports fills as {@link #TRADE}. */
    FILL('2'),
    /** Done for day (3). */
    DONE_FOR_DAY('3'),
    /** Canceled (4). */
    CANCELED('4'),
    /** Replaced (5). */
    REPLACED('5'),
    /** Pending cancel (6). */
    PENDING_CANCEL('6'),
    /** Stopped (7). */
    STOPPED('7'),
    /** Rejected (8). */
    REJECTED('8'),
    /** Suspended (9). */
    SUSPENDED('9'),
    /** Pending new (A). */
    PENDING_NEW('A'),
    /** Calculated (B). */
    CALCULATED('B'),
    /** Expired (C). */
    EXPIRED('C'),
    /** Restated (D). */
    RESTATED('D'),
    /** Pending replace (E). */
    PENDING_REPLACE('E'),
    /** Trade (F): a partial or full fill. */
    TRADE('F'),
    /** Trade correct (G). */
    TRADE_CORRECT('G'),
    /** Trade cancel (H). */
    TRADE_CANCEL('H'),
    /** Order status (I). */
    ORDER_STATUS('I');

    private final char wireValue;

    ExecType(final char wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /**
     * The value's character on the wire.
     *
     * @return tag 150's value for this constant
     */
    public char wireValue() {
        return wireValue;
    }

    /**
     * The constant a tag-150 value names.
     *
     * @param c the value on the wire
     * @return the constant
     * @throws IllegalArgumentException if no constant has that value
     */
    public static ExecType fromWire(final char c) {
        for (final ExecType t : values()) {
            if (t.wireValue == c) {
                return t;
            }
        }
        throw new IllegalArgumentException("Unknown ExecType wire value: " + c);
    }
}

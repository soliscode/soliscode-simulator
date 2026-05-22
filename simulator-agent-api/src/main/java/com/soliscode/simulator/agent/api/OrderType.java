package com.soliscode.simulator.agent.api;

/**
 * FIX 4.4 order type. Wire values are the tag-40 enumeration; v1 ships
 * the four order types the market under test currently supports.
 * Other FIX order types (STOP, STOP_LIMIT, etc.) are deferred.
 */
public enum OrderType {
    MARKET('1'),
    LIMIT('2'),
    STOP('3'),
    STOP_LIMIT('4');

    private final char wireValue;

    OrderType(final char wireValueArg) {
        this.wireValue = wireValueArg;
    }

    public char wireValue() {
        return wireValue;
    }

    public static OrderType fromWire(final char c) {
        for (final OrderType t : values()) {
            if (t.wireValue == c) {
                return t;
            }
        }
        throw new IllegalArgumentException("Unknown OrderType wire value: " + c);
    }
}

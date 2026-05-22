package com.soliscode.simulator.agent.api;

/**
 * FIX 4.4 order side. Wire values are the tag-54 enumeration.
 */
public enum Side {
    BUY('1'),
    SELL('2'),
    BUY_MINUS('3'),
    SELL_PLUS('4'),
    SELL_SHORT('5'),
    SELL_SHORT_EXEMPT('6'),
    UNDISCLOSED('7'),
    CROSS('8'),
    CROSS_SHORT('9');

    private final char wireValue;

    Side(final char wireValueArg) {
        this.wireValue = wireValueArg;
    }

    public char wireValue() {
        return wireValue;
    }

    public static Side fromWire(final char c) {
        for (final Side s : values()) {
            if (s.wireValue == c) {
                return s;
            }
        }
        throw new IllegalArgumentException("Unknown Side wire value: " + c);
    }
}

package com.soliscode.simulator.agent.api;

/**
 * FIX 4.4 TimeInForce. Wire values are the tag-59 enumeration.
 */
public enum TimeInForce {
    DAY('0'),
    GOOD_TILL_CANCEL('1'),
    AT_THE_OPENING('2'),
    IMMEDIATE_OR_CANCEL('3'),
    FILL_OR_KILL('4'),
    GOOD_TILL_CROSSING('5'),
    GOOD_TILL_DATE('6'),
    AT_THE_CLOSE('7');

    private final char wireValue;

    TimeInForce(final char wireValueArg) {
        this.wireValue = wireValueArg;
    }

    public char wireValue() {
        return wireValue;
    }

    public static TimeInForce fromWire(final char c) {
        for (final TimeInForce t : values()) {
            if (t.wireValue == c) {
                return t;
            }
        }
        throw new IllegalArgumentException("Unknown TimeInForce wire value: " + c);
    }
}

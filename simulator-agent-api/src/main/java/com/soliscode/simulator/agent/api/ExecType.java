package com.soliscode.simulator.agent.api;

/**
 * FIX 4.4 {@code ExecType} (tag 150). Wire values are the FIX enumeration.
 * v1 ships the execution states the market under test produces; other
 * FIX execution types are deferred.
 */
public enum ExecType {
    NEW('0'),
    PARTIAL_FILL('1'),
    FILL('2'),
    DONE_FOR_DAY('3'),
    CANCELED('4'),
    REPLACED('5'),
    PENDING_CANCEL('6'),
    STOPPED('7'),
    REJECTED('8'),
    SUSPENDED('9'),
    PENDING_NEW('A'),
    CALCULATED('B'),
    EXPIRED('C'),
    RESTATED('D'),
    PENDING_REPLACE('E'),
    TRADE('F'),
    TRADE_CORRECT('G'),
    TRADE_CANCEL('H'),
    ORDER_STATUS('I');

    private final char wireValue;

    ExecType(final char wireValueArg) {
        this.wireValue = wireValueArg;
    }

    public char wireValue() {
        return wireValue;
    }

    public static ExecType fromWire(final char c) {
        for (final ExecType t : values()) {
            if (t.wireValue == c) {
                return t;
            }
        }
        throw new IllegalArgumentException("Unknown ExecType wire value: " + c);
    }
}

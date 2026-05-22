package com.soliscode.simulator.agent.api;

/**
 * Unicast controller-generated private signal to a single agent. Must-
 * deliver — losing a fundamental observation silently desyncs a
 * {@code ValueAgent}'s belief state.
 *
 * <p>v1 carries category + scalar value; the F-006 FundamentalEngine
 * feature replaces this with a typed payload per ADR-006.
 */
public record PrivateSignal(long deliveredAt, String category, String instrument, double value)
        implements Event {
    @Override
    public boolean isMustDeliver() {
        return true;
    }
}

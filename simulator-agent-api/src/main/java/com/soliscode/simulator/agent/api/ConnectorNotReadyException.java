package com.soliscode.simulator.agent.api;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * Thrown when an outbound {@link MarketConnector} method is called while
 * the connector is not in {@link MarketConnectorState#READY}, or when an
 * outbound buffer cannot accept the message (back-pressure).
 */
public final class ConnectorNotReadyException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final MarketConnectorState observedState;

    public ConnectorNotReadyException(final MarketConnectorState observedStateArg) {
        this(observedStateArg, null);
    }

    public ConnectorNotReadyException(final MarketConnectorState observedStateArg,
                                      final @Nullable String detail) {
        super(buildMessage(observedStateArg, detail));
        this.observedState = Objects.requireNonNull(observedStateArg, "observedState");
    }

    public MarketConnectorState observedState() {
        return observedState;
    }

    private static String buildMessage(final MarketConnectorState s, final @Nullable String detail) {
        return detail == null
                ? "MarketConnector not ready (state=" + s + ")"
                : "MarketConnector not ready (state=" + s + "): " + detail;
    }
}

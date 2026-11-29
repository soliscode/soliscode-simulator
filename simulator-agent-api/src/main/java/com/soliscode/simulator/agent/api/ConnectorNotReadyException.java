/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * Thrown when an outbound {@link MarketConnector} method is called while
 * the connector is not in {@link MarketConnectorState#READY}, when an
 * outbound buffer cannot accept the message (back-pressure), or when the
 * underlying transport fails while sending. In every case the message
 * was not sent.
 */
public final class ConnectorNotReadyException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** The connector's state when the send was refused. */
    private final MarketConnectorState observedState;

    /**
     * The connector was in a state that sends nothing.
     *
     * @param observedStateArg the state it was in
     */
    public ConnectorNotReadyException(final MarketConnectorState observedStateArg) {
        this(observedStateArg, null);
    }

    /**
     * The message was not sent, for the reason {@code detail} gives.
     *
     * @param observedStateArg the connector's state at the time
     * @param detail           what stopped the send, or null
     */
    public ConnectorNotReadyException(final MarketConnectorState observedStateArg,
                                      final @Nullable String detail) {
        super(buildMessage(observedStateArg, detail));
        this.observedState = Objects.requireNonNull(observedStateArg, "observedState");
    }

    /**
     * The transport failed while sending; {@code cause} is the failure.
     *
     * @param observedStateArg the connector's state at the time
     * @param detail           what was being sent, or null
     * @param cause            the transport's failure
     */
    public ConnectorNotReadyException(final MarketConnectorState observedStateArg,
                                      final @Nullable String detail,
                                      final Throwable cause) {
        super(buildMessage(observedStateArg, detail), cause);
        this.observedState = Objects.requireNonNull(observedStateArg, "observedState");
    }

    /**
     * The connector's state when the send was refused.
     *
     * @return the state
     */
    public MarketConnectorState observedState() {
        return observedState;
    }

    private static String buildMessage(final MarketConnectorState s, final @Nullable String detail) {
        return detail == null
                ? "MarketConnector not ready (state=" + s + ")"
                : "MarketConnector not ready (state=" + s + "): " + detail;
    }
}

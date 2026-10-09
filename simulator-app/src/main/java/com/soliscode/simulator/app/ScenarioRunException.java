package com.soliscode.simulator.app;

import org.jspecify.annotations.Nullable;

/** A scenario that could not be run: the reason is the message, written for the person running it. */
public final class ScenarioRunException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ScenarioRunException(final String message) {
        super(message);
    }

    public ScenarioRunException(final String message, final @Nullable Throwable cause) {
        super(message, cause);
    }
}

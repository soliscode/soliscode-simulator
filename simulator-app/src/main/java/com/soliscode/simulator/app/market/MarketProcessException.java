package com.soliscode.simulator.app.market;

import java.io.Serial;
import java.util.List;

/**
 * A market the simulator started could not be started, was not ready in
 * time, or exited. The message says which; {@link #logTail} is the end
 * of the market's log, when there is one to show.
 */
public final class MarketProcessException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final List<String> logTail;

    public MarketProcessException(final String message, final List<String> logTailArg) {
        super(message);
        this.logTail = List.copyOf(logTailArg);
    }

    /** The last lines of the market's log, oldest first; empty if there is none. */
    public List<String> logTail() {
        return logTail;
    }
}

package com.soliscode.simulator.app.market;

import java.io.Serial;

/**
 * The list of a market release's settings ({@link MarketSettings}) could
 * not be read: the jar is missing, publishes no list, or the list is not
 * in the market's format. The message says which.
 */
public final class MarketSettingsException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public MarketSettingsException(final String message) {
        super(message);
    }
}

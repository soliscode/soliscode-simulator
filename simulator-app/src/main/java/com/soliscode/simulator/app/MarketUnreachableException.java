package com.soliscode.simulator.app;

/**
 * A run that failed because no agent could hold its sessions with the
 * market for longer than the deployment's limit (T-0071): the market
 * stopped answering, whether or not its process is still alive.
 */
public final class MarketUnreachableException extends ScenarioRunException {

    private static final long serialVersionUID = 1L;

    public MarketUnreachableException(final String message) {
        super(message);
    }
}

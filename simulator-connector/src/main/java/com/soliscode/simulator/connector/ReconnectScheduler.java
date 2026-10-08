package com.soliscode.simulator.connector;

/**
 * Narrow scheduling primitive the {@link Reconnector} uses to defer the
 * next reconnect attempt, and {@link ArtioMarketConnector} to time its
 * subscription-confirmation checks. Implementations adapt the simulator-kernel
 * {@code Scheduler} or a deterministic test driver.
 *
 * <p>Kept local to the connector module to avoid pulling {@code
 * simulator-kernel} into the connector's dependency graph.
 */
public interface ReconnectScheduler {

    /**
     * Execute {@code task} after {@code delayNanos} of simulated time
     * has elapsed. Implementations must respect the underlying clock
     * (wall-clock or simulated-time, per ADR-001).
     */
    void scheduleIn(long delayNanos, Runnable task);
}

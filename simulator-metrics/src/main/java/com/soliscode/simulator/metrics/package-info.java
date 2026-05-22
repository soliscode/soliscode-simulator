/**
 * Simulator metrics. Deferred to a later session.
 *
 * <p>{@code SimulatorAeronRegistry} — a Micrometer {@code MeterRegistry}
 * that snapshots periodically into SBE messages on the Aeron control
 * plane — plus the Prometheus + Actuator surface mirroring the market.
 * Per ADR-010.
 */
package com.soliscode.simulator.metrics;

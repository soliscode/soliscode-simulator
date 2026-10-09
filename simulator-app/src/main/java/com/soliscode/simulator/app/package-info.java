/**
 * Agent-process entry point. The Spring Boot application is deferred to
 * a later session.
 *
 * <p>Wires kernel, connector, agent SPI, metrics, and config-loading into
 * a runnable JVM. In Topology A, also embeds the {@code market-app} via
 * Spring (ADR-003). So far it holds {@link
 * com.soliscode.simulator.app.LocalScenario}, which assembles a loaded
 * scenario's fundamental engine and agents in one process (F-007).
 */
package com.soliscode.simulator.app;

/**
 * Agent-process Spring Boot entry. Deferred to a later session.
 *
 * <p>Wires kernel, connector, agent SPI, metrics, and config-loading into
 * a runnable JVM. In Topology A, also embeds the {@code market-app} via
 * Spring (ADR-003).
 */
package com.soliscode.simulator.app;

/**
 * Public agent SPI.
 *
 * <p>Hosts the {@link com.soliscode.simulator.agent.api.Agent} abstract
 * class, the lifecycle state machine, the event types delivered to agent
 * handlers, the context types passed alongside each handler, and the
 * {@code AgentFactory} {@link java.util.ServiceLoader} interface that
 * registers concrete agent kinds.
 *
 * <p>Per ADR-004 (Agent Architecture) and ADR-006 (the {@code
 * onPrivateSignal} handler extension). Annotation-free Java; no Spring
 * dependency — user-supplied agent kinds depend on this module only.
 */
@NullMarked
package com.soliscode.simulator.agent.api;

import org.jspecify.annotations.NullMarked;

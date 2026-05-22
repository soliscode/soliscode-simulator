/**
 * Built-in agent kinds.
 *
 * <p>Holds the {@code TradingAgent} base, the three behavioural bases
 * ({@code LiquidityProviderAgent}, {@code LiquidityTakerAgent}, {@code
 * ExecutionAlgoAgent}), and the eleven concrete starter kinds. See
 * ADR-005 for the taxonomy and per-kind behavioural contracts.
 *
 * <p>User-supplied agent kinds are registered separately via the
 * {@code AgentFactory} {@link java.util.ServiceLoader} SPI in
 * {@code simulator-agent-api} and are equal-status with the built-ins
 * here.
 */
package com.soliscode.simulator.agents.core;

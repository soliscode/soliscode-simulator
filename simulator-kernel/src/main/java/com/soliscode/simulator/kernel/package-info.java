/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * The agent kernel.
 *
 * <p>{@code DefaultScheduler} keeps simulated time and runs scheduled
 * tasks in order. {@code AgentKernel} gives each agent a mailbox of two
 * JCTools multi-producer queues, a must-deliver lane that grows and a
 * bounded best-effort lane, hands an agent one event at a time under a
 * per-agent {@link java.util.concurrent.atomic.AtomicBoolean} guard on
 * a {@link java.util.concurrent.ForkJoinPool}, drives the lifecycle,
 * and fails an agent whose handlers keep throwing or that stops
 * draining. {@code WallClockPacer} advances simulated time in step with
 * the wall clock.
 *
 * <p>Per ADR-001, ADR-002, and ADR-004, with the differences listed in
 * {@code architecture.md} section 9. The latency model of ADR-008 is
 * not built.
 */
@NullMarked
package com.soliscode.simulator.kernel;

import org.jspecify.annotations.NullMarked;

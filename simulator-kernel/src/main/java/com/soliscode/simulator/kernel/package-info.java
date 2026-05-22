/**
 * Per-agent-process kernel.
 *
 * <p>Hosts the discrete-event scheduler, per-agent mailbox over JCTools
 * {@code SpscArrayQueue}, the {@link java.util.concurrent.ForkJoinPool}-
 * based agent execution with per-agent {@link
 * java.util.concurrent.atomic.AtomicBoolean} guards, the agent lifecycle
 * controller, and the {@code LatencyApplier} that enforces per-{@code
 * parity_group} delivery timing.
 *
 * <p>Per ADR-001 (DES time model), ADR-002 (concurrency model), ADR-004
 * (agent base class + mailbox contract), and ADR-008 (latency model).
 */
@NullMarked
package com.soliscode.simulator.kernel;

import org.jspecify.annotations.NullMarked;

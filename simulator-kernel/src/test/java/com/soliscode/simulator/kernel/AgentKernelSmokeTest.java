/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.kernel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.LifecycleState;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Walking-skeleton smoke test for {@link AgentKernel}.
 *
 * <p>Wires a {@link DefaultScheduler} + a {@link ForkJoinPool} + a
 * single self-scheduling agent. Drives the scheduler forward and
 * asserts the agent processed at least five wakeups in non-decreasing
 * simulated-time order. Exercises F-001 (scheduler), F-002 (agent
 * lifecycle, mailbox guard, dispatch), and the {@link
 * com.soliscode.simulator.agent.api.AgentDriver} access pattern.
 *
 * <p>v1: scheduled wakeups dispatch synchronously on the scheduler
 * thread (DES semantics — simulated time advances event-by-event with
 * each handler completing before the next event fires). The FJP path
 * is exercised later when asynchronous event sources (connector,
 * control plane) are wired in.
 */
final class AgentKernelSmokeTest {

    private static final long ONE_MS_NS = 1_000_000L;
    private static final long ONE_SECOND_NS = 1_000_000_000L;

    @Test
    void agentProcessesScheduledWakeupsInOrder() {
        final DefaultScheduler scheduler = new DefaultScheduler();
        final ForkJoinPool fjp = new ForkJoinPool(2);
        final AgentKernel kernel = new AgentKernel(scheduler, fjp);

        final CountingAgent agent = new CountingAgent(new AgentId("agent-1"));
        kernel.register(agent);

        // Lifecycle reached READY via the v1 synchronous register() path.
        assertThat(agent.state()).isEqualTo(LifecycleState.READY);

        // Drive 1 second of simulated time. The agent self-schedules
        // every 100ms — 10 wakeups in 1s.
        scheduler.runUntil(ONE_SECOND_NS);

        assertThat(agent.wakeupsHandled.get()).isGreaterThanOrEqualTo(5);
        // Non-decreasing simulated time across observed wakeups.
        assertThat(agent.observedTimes).isSortedAccordingTo((a, b) -> Long.compare(a, b));

        fjp.shutdownNow();
    }

    @Test
    void requestStopFiresOnStopAndTransitionsToStopped() {
        final DefaultScheduler scheduler = new DefaultScheduler();
        final ForkJoinPool fjp = new ForkJoinPool(2);
        final AgentKernel kernel = new AgentKernel(scheduler, fjp);

        final CountingAgent agent = new CountingAgent(new AgentId("agent-2"));
        kernel.register(agent);
        assertThat(agent.state()).isEqualTo(LifecycleState.READY);

        kernel.requestStop(agent.id(), "test");

        // The stop event was enqueued; advance the scheduler so the
        // drain task runs.
        scheduler.runUntil(ONE_MS_NS);

        // Allow the async drain to complete.
        fjp.shutdown();
        try {
            final boolean terminated = fjp.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(terminated).isTrue();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        assertThat(agent.state()).isEqualTo(LifecycleState.STOPPED);
        assertThat(agent.stopSeen.get()).isTrue();
    }

    /** Self-scheduling agent that records the simulated time of each wakeup. */
    private static final class CountingAgent extends Agent {
        final AtomicInteger wakeupsHandled = new AtomicInteger();
        final java.util.concurrent.atomic.AtomicBoolean stopSeen =
                new java.util.concurrent.atomic.AtomicBoolean();
        final List<Long> observedTimes = Collections.synchronizedList(new ArrayList<>());

        CountingAgent(final AgentId idArg) {
            super(idArg);
        }

        @Override
        public void onStart(final StartContext ctx) {
            kernel().scheduleWakeup(100 * ONE_MS_NS, "first");
        }

        @Override
        public void onWakeup(final WakeupContext ctx) {
            wakeupsHandled.incrementAndGet();
            observedTimes.add(ctx.simulatedTime());
            kernel().scheduleWakeup(100 * ONE_MS_NS, "next");
        }

        @Override
        public void onStop(final com.soliscode.simulator.agent.api.StopContext ctx) {
            stopSeen.set(true);
        }
    }
}

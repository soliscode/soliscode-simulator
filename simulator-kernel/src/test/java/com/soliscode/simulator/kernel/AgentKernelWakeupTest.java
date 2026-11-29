/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.kernel;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ForkJoinPool;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.InitContext;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests that a wakeup is self-only (F-002 R-10, T-0049): an agent can
 * schedule a wakeup for itself and has no way to schedule one for
 * another agent, while the kernel's own method still can.
 */
final class AgentKernelWakeupTest {

    private static final long SECOND = 1_000_000_000L;
    private static final AgentId FIRST = new AgentId("first");
    private static final AgentId SECOND_AGENT = new AgentId("second");

    private final DefaultScheduler scheduler = new DefaultScheduler();
    private final ForkJoinPool pool = new ForkJoinPool(2);
    private final AgentKernel kernel = new AgentKernel(scheduler, pool);

    @AfterEach
    void shutDown() {
        pool.shutdownNow();
    }

    @Test
    void anAgentsWakeupsReachThatAgentAndNoOther() {
        final SelfWakingAgent first = new SelfWakingAgent(FIRST, 3);
        final SelfWakingAgent second = new SelfWakingAgent(SECOND_AGENT, 0);
        kernel.register(first);
        kernel.register(second);

        scheduler.runUntil(10 * SECOND);

        assertThat(first.wakeups).as("the agent that asked is woken, each time it asked")
                .containsExactly("start", "again", "again");
        assertThat(second.wakeups).as("the agent that asked for nothing is not woken").isEmpty();
    }

    @Test
    void everyHandleAnAgentIsGivenIsItsOwn() {
        final SelfWakingAgent first = new SelfWakingAgent(FIRST, 1);
        final SelfWakingAgent second = new SelfWakingAgent(SECOND_AGENT, 1);
        kernel.register(first);
        kernel.register(second);
        scheduler.runUntil(10 * SECOND);

        // In onInit, in onStart, in onWakeup, and from the base class: one handle each, never the other's.
        assertThat(first.handlesSeen).hasSize(4).containsOnly(first.handlesSeen.get(0));
        assertThat(second.handlesSeen).hasSize(4).containsOnly(second.handlesSeen.get(0));
        assertThat(first.handlesSeen.get(0)).isNotSameAs(second.handlesSeen.get(0));
    }

    @Test
    void agentCodeHasNoWayToNameAnotherAgent() {
        // The whole of what an agent can reach: no method takes an agent to act on.
        for (final Method method : KernelHandle.class.getMethods()) {
            assertThat(method.getParameterTypes())
                    .as("KernelHandle.%s takes no agent id", method.getName())
                    .doesNotContain(AgentId.class);
        }
        // And what it is given is not the kernel, whose own method can wake anyone.
        final SelfWakingAgent first = new SelfWakingAgent(FIRST, 0);
        kernel.register(first);
        assertThat(first.handlesSeen).isNotEmpty()
                .allSatisfy(handle -> assertThat(handle).isNotInstanceOf(AgentKernel.class));
        assertThat(KernelHandle.class.isAssignableFrom(AgentKernel.class))
                .as("the kernel itself is not something an agent-facing handle can be").isFalse();
    }

    @Test
    void aHandleWakesItsOwnAgentWhoeverCallsIt() {
        final SelfWakingAgent first = new SelfWakingAgent(FIRST, 0);
        final SelfWakingAgent second = new SelfWakingAgent(SECOND_AGENT, 0);
        kernel.register(first);
        kernel.register(second);

        kernel.handleFor(FIRST).scheduleWakeup(SECOND, "by-handle");
        scheduler.runUntil(10 * SECOND);

        assertThat(first.wakeups).containsExactly("by-handle");
        assertThat(second.wakeups).isEmpty();
    }

    @Test
    void theKernelCanStillWakeAnyAgent() {
        final SelfWakingAgent first = new SelfWakingAgent(FIRST, 0);
        final SelfWakingAgent second = new SelfWakingAgent(SECOND_AGENT, 0);
        kernel.register(first);
        kernel.register(second);

        kernel.scheduleWakeup(SECOND_AGENT, SECOND, "from-the-kernel");
        scheduler.runUntil(10 * SECOND);

        assertThat(second.wakeups).containsExactly("from-the-kernel");
        assertThat(first.wakeups).isEmpty();
    }

    @Test
    void aHandleTellsTheKernelsTime() {
        final KernelHandle handle = kernel.handleFor(FIRST);
        scheduler.runUntil(3 * SECOND);

        assertThat(handle.currentTime()).isEqualTo(kernel.currentTime()).isEqualTo(3 * SECOND);
    }

    /** Wakes itself a set number of times, and records its wakeups and every handle it is shown. */
    private static final class SelfWakingAgent extends Agent {
        private final List<String> wakeups = new ArrayList<>();
        private final List<KernelHandle> handlesSeen = new ArrayList<>();
        private int remaining;

        SelfWakingAgent(final AgentId id, final int wakeupsToAskFor) {
            super(id);
            this.remaining = wakeupsToAskFor;
        }

        @Override
        public void onInit(final InitContext ctx) {
            handlesSeen.add(ctx.kernel());
            handlesSeen.add(kernel());
        }

        @Override
        public void onStart(final StartContext ctx) {
            handlesSeen.add(ctx.kernel());
            if (remaining > 0) {
                remaining--;
                ctx.kernel().scheduleWakeup(SECOND, "start");
            }
        }

        @Override
        public void onWakeup(final WakeupContext ctx) {
            if (wakeups.isEmpty()) {
                handlesSeen.add(ctx.kernel());
            }
            wakeups.add(ctx.reasonTag());
            if (remaining > 0) {
                remaining--;
                kernel().scheduleWakeup(SECOND, "again");
            }
        }
    }
}

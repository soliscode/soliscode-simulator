/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.kernel;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ForkJoinPool;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.InitContext;
import com.soliscode.simulator.agent.api.LifecycleState;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.StopContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests the start drive's ways out: an agent failed for its backlog
 * before or during its start goes no further than it had got, and one
 * whose {@code onInit} throws is failed without being started.
 */
final class AgentKernelStartFailureTest {

    private static final AgentId ID = new AgentId("starting");
    private static final int CAPACITY = 4;
    private static final int CEILING = 4;

    private final DefaultScheduler scheduler = new DefaultScheduler();
    private final ForkJoinPool pool = new ForkJoinPool(2);
    private final AgentKernel kernel = new AgentKernel(scheduler, pool, CAPACITY, CAPACITY,
            AgentKernel.DEFAULT_ERROR_WINDOW_NANOS, CEILING);

    @AfterEach
    void shutDown() {
        pool.shutdownNow();
    }

    @Test
    void anAgentFailedForWhatWasHeldForItIsNeverInitialisedButIsStopped() {
        final StartingAgent agent = new StartingAgent();
        kernel.expect(ID);
        flood();

        kernel.register(agent);

        assertThat(agent.calls).containsExactly("onStop");
        assertThat(agent.state()).isEqualTo(LifecycleState.FAILED);
        assertThat(kernel.isDone(ID)).isTrue();
    }

    @Test
    void anAgentFailedForItsBacklogDuringOnInitIsNotStartedButIsStopped() {
        final StartingAgent agent = new StartingAgent() {
            @Override
            public void onInit(final InitContext ctx) {
                super.onInit(ctx);
                flood();
            }
        };

        kernel.register(agent);

        assertThat(agent.calls).containsExactly("onInit", "onStop");
        assertThat(agent.state()).isEqualTo(LifecycleState.FAILED);
        assertThat(kernel.isDone(ID)).isTrue();
    }

    @Test
    void anAgentWhoseOnInitThrowsIsFailedAndNotStarted() {
        final StartingAgent agent = new StartingAgent() {
            @Override
            public void onInit(final InitContext ctx) {
                super.onInit(ctx);
                throw new IllegalStateException("cannot initialise");
            }
        };

        kernel.register(agent);

        assertThat(agent.calls).containsExactly("onInit");
        assertThat(agent.state()).isEqualTo(LifecycleState.FAILED);
        assertThat(kernel.isDone(ID)).isTrue();
    }

    /** More must-deliver events for the agent than its ceiling allows. */
    private void flood() {
        for (int i = 0; i <= CEILING; i++) {
            kernel.enqueue(ID, new SessionStateEvent(1L, "READY"));
        }
    }

    /** Records which of its start and stop handlers ran. */
    private static class StartingAgent extends Agent {
        final List<String> calls = new CopyOnWriteArrayList<>();

        StartingAgent() {
            super(ID);
        }

        @Override
        public void onInit(final InitContext ctx) {
            calls.add("onInit");
        }

        @Override
        public void onStart(final StartContext ctx) {
            calls.add("onStart");
        }

        @Override
        public void onStop(final StopContext ctx) {
            calls.add("onStop");
        }
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.kernel;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.StartContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An agent the kernel is told to expect (T-0067, F-002 R-02): what is
 * sent to it before it is registered, as its connector's first state
 * reports are in a run, is held and handled after its {@code onStart},
 * in the order sent, each once. What is sent to an agent the kernel has
 * neither registered nor been told of is dropped and counted.
 */
final class AgentKernelExpectTest {

    private static final AgentId ID = new AgentId("expected");
    private static final long SETTLE_SECONDS = 5L;

    private final DefaultScheduler scheduler = new DefaultScheduler();
    private final ForkJoinPool pool = new ForkJoinPool(2);
    private final AgentKernel kernel = new AgentKernel(scheduler, pool);

    @AfterEach
    void shutDown() {
        pool.shutdownNow();
    }

    @Test
    void whatIsSentBeforeRegistrationShouldArriveAfterTheStartInOrder() throws InterruptedException {
        final Recording agent = new Recording(ID, 2);
        kernel.expect(ID);

        kernel.enqueue(ID, state("CONNECTING"));
        kernel.enqueue(ID, state("READY"));
        kernel.register(agent);

        assertThat(agent.done.await(SETTLE_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(agent.seen).containsExactly("start", "CONNECTING", "READY");
        assertThat(kernel.droppedForUnknownAgents()).isZero();
    }

    @Test
    void eventsSentWhileTheAgentIsBeingRegisteredShouldEachArriveOnce() throws InterruptedException {
        final int events = 20_000;
        final Recording agent = new Recording(ID, events);
        kernel.expect(ID);
        final CountDownLatch sending = new CountDownLatch(1);
        final Thread producer = new Thread(() -> {
            sending.countDown();
            for (int i = 0; i < events; i++) {
                kernel.enqueue(ID, state(Integer.toString(i)));
            }
        }, "producer");
        producer.start();
        assertThat(sending.await(SETTLE_SECONDS, TimeUnit.SECONDS)).isTrue();

        kernel.register(agent);
        producer.join(TimeUnit.SECONDS.toMillis(SETTLE_SECONDS));

        assertThat(agent.done.await(SETTLE_SECONDS, TimeUnit.SECONDS)).as("every event handled").isTrue();
        final List<String> states = agent.seen.subList(1, agent.seen.size());
        assertThat(states).as("each once, in the order sent").hasSize(events);
        for (int i = 0; i < events; i++) {
            assertThat(states.get(i)).isEqualTo(Integer.toString(i));
        }
    }

    @Test
    void anAgentNobodyAnnouncedShouldHaveItsEventsCountedAndDropped() {
        final AgentId stranger = new AgentId("stranger");

        kernel.enqueue(stranger, state("CONNECTING"));
        kernel.enqueue(stranger, state("READY"));
        kernel.scheduleWakeup(stranger, 0L, "tick");
        scheduler.runUntil(scheduler.currentTime());

        assertThat(kernel.droppedForUnknownAgents()).isEqualTo(3L);
    }

    @Test
    void expectingAnAgentAlreadyRegisteredShouldChangeNothing() throws InterruptedException {
        final Recording agent = new Recording(ID, 1);
        kernel.register(agent);

        kernel.expect(ID);
        kernel.enqueue(ID, state("READY"));

        assertThat(agent.done.await(SETTLE_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(agent.seen).containsExactly("start", "READY");
    }

    private static SessionStateEvent state(final String name) {
        return new SessionStateEvent(0L, name);
    }

    /** Records its start and every session state it is given. */
    private static final class Recording extends Agent {
        private final List<String> seen = new CopyOnWriteArrayList<>();
        private final CountDownLatch done;

        Recording(final AgentId idArg, final int expectedStates) {
            super(idArg);
            this.done = new CountDownLatch(expectedStates);
        }

        @Override
        public void onStart(final StartContext ctx) {
            seen.add("start");
        }

        @Override
        public void onSessionState(final SessionStateEvent e) {
            seen.add(e.newState());
            done.countDown();
        }
    }
}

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
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An agent's start handler is one of its handlers (T-0061, F-002 R-02):
 * an event or a wakeup that arrives for it while {@code onStart} runs
 * waits until {@code onStart} has returned, and is not handled on
 * another thread meanwhile. At scale a market maker subscribed in {@code
 * onStart}, and the snapshots that came back were handled on a pool
 * thread while {@code onStart} was still adding its first quotes to the
 * order tracker the market-data handler reads.
 */
final class AgentKernelStartTest {

    private static final AgentId ID = new AgentId("starting");
    /** How long an event is given to reach the agent while it is starting; it must not. */
    private static final long OVERLAP_WAIT_MILLIS = 500L;
    private static final long SETTLE_SECONDS = 5L;

    private final DefaultScheduler scheduler = new DefaultScheduler();
    private final ForkJoinPool pool = new ForkJoinPool(2);
    private final AgentKernel kernel = new AgentKernel(scheduler, pool);
    private final SlowStarter agent = new SlowStarter(ID);

    @AfterEach
    void shutDown() {
        agent.proceed.countDown();
        pool.shutdownNow();
    }

    @Test
    void anEventThatArrivesWhileTheAgentStartsShouldWaitForTheStartToFinish() throws InterruptedException {
        final Thread registering = new Thread(() -> kernel.register(agent), "registering");
        registering.start();
        assertThat(agent.starting.await(SETTLE_SECONDS, TimeUnit.SECONDS)).isTrue();

        kernel.enqueue(ID, new MarketDataEvent(0L, "AAA", List.of(), List.of(), 0L, 0L));
        kernel.scheduleWakeup(ID, 0L, "tick");
        scheduler.runUntil(scheduler.currentTime());
        final boolean handledWhileStarting = agent.handledAny.await(OVERLAP_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        agent.proceed.countDown();
        registering.join(TimeUnit.SECONDS.toMillis(SETTLE_SECONDS));
        assertThat(agent.handled.await(SETTLE_SECONDS, TimeUnit.SECONDS)).as("both handled after the start").isTrue();

        assertThat(handledWhileStarting).as("an event handled while onStart was still running").isFalse();
        assertThat(agent.overlapped).as("a handler that ran beside onStart").isFalse();
        assertThat(agent.order).containsExactly("start", "marketData", "wakeup");
    }

    @Test
    void aStartThatThrowsShouldStillLetLaterEventsBeDropped() throws InterruptedException {
        final ThrowingStarter thrower = new ThrowingStarter(new AgentId("thrower"));
        kernel.register(thrower);

        kernel.enqueue(thrower.id(), new MarketDataEvent(0L, "AAA", List.of(), List.of(), 0L, 0L));

        assertThat(thrower.handledAfterFailure.await(OVERLAP_WAIT_MILLIS, TimeUnit.MILLISECONDS))
                .as("a failed agent's events are dropped, not handled").isFalse();
    }

    /** Waits in {@code onStart} until told to go on, and records what ran and whether anything ran beside it. */
    private static final class SlowStarter extends Agent {
        private final CountDownLatch starting = new CountDownLatch(1);
        private final CountDownLatch proceed = new CountDownLatch(1);
        private final CountDownLatch handledAny = new CountDownLatch(1);
        private final CountDownLatch handled = new CountDownLatch(2);
        private final AtomicBoolean inStart = new AtomicBoolean();
        private final List<String> order = new CopyOnWriteArrayList<>();
        private volatile boolean overlapped;

        SlowStarter(final AgentId idArg) {
            super(idArg);
        }

        @Override
        public void onStart(final StartContext ctx) {
            inStart.set(true);
            starting.countDown();
            try {
                final boolean _ = proceed.await(SETTLE_SECONDS, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            order.add("start");
            inStart.set(false);
        }

        @Override
        public void onMarketData(final MarketDataEvent e) {
            record("marketData");
        }

        @Override
        public void onWakeup(final WakeupContext ctx) {
            record("wakeup");
        }

        private void record(final String what) {
            if (inStart.get()) {
                overlapped = true;
            }
            order.add(what);
            handledAny.countDown();
            handled.countDown();
        }
    }

    /** Throws from {@code onStart}, and notes any event it is handed afterwards. */
    private static final class ThrowingStarter extends Agent {
        private final CountDownLatch handledAfterFailure = new CountDownLatch(1);

        ThrowingStarter(final AgentId idArg) {
            super(idArg);
        }

        @Override
        public void onStart(final StartContext ctx) {
            throw new IllegalStateException("cannot start");
        }

        @Override
        public void onMarketData(final MarketDataEvent e) {
            handledAfterFailure.countDown();
        }
    }
}

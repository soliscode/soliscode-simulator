/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.kernel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.InitContext;
import com.soliscode.simulator.agent.api.LifecycleState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.StopContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests F-002 R-04: a must-deliver event is never dropped and never
 * blocks its producer, however far behind the agent is, until the
 * agent's backlog passes the ceiling and the agent is failed. A
 * best-effort event is still dropped, oldest first, when its lane is
 * full.
 *
 * <p>The agent here can be held inside a handler, which is how a
 * backlog is built without depending on timing.
 */
final class AgentKernelBacklogTest {

    private static final AgentId ID = new AgentId("slow");
    private static final int CAPACITY = 64;
    private static final int CEILING = 1_000;

    private final DefaultScheduler scheduler = new DefaultScheduler();
    private final ForkJoinPool pool = new ForkJoinPool(4);
    private final AgentKernel kernel = new AgentKernel(scheduler, pool, CAPACITY, CAPACITY,
            AgentKernel.DEFAULT_ERROR_WINDOW_NANOS, CEILING);
    private final HeldAgent agent = new HeldAgent(ID);

    @AfterEach
    void shutDown() {
        agent.release();
        pool.shutdownNow();
    }

    @Test
    void mustDeliverEventsPastTheLanesCapacityAreAllDeliveredInOrder() throws InterruptedException {
        kernel.register(agent);
        agent.hold();
        final int count = 10 * CAPACITY;

        for (int i = 0; i < count; i++) {
            kernel.enqueue(ID, signal(0, i));
        }
        agent.awaitEntered();
        assertThat(agent.signals).as("the agent is held in its first handler").hasSize(1);
        assertThat(kernel.mustDeliverBacklogHighWater(ID)).as("the backlog grew past the lane's capacity")
                .isGreaterThan(CAPACITY).isLessThanOrEqualTo(count);

        agent.release();
        settle();

        assertThat(agent.signals).hasSize(count);
        assertThat(agent.signals).extracting(s -> (int) s.value()).isSorted().doesNotHaveDuplicates();
        assertThat(agent.state()).isEqualTo(LifecycleState.READY);
        assertThat(kernel.droppedAfterFailure(ID)).isZero();
    }

    @Test
    void producersAreNotHeldUpByAnAgentThatIsNotDraining() {
        kernel.register(agent);
        agent.hold();

        // On the test's own thread, with the consumer stopped: this returns only if enqueue does not wait.
        final long started = System.nanoTime();
        for (int i = 0; i < 10 * CAPACITY; i++) {
            kernel.enqueue(ID, signal(0, i));
        }

        assertThat(System.nanoTime() - started).as("ten lanes' worth enqueued without waiting for room")
                .isLessThan(TimeUnit.SECONDS.toNanos(5));
    }

    @Test
    void severalProducersAtOnceLoseNothingAndKeepEachProducersOrder() throws InterruptedException {
        kernel.register(agent);
        agent.hold();
        final int producers = 4;
        final int each = 3 * CAPACITY;
        final List<Thread> threads = new ArrayList<>();
        for (int p = 0; p < producers; p++) {
            final int producer = p;
            threads.add(new Thread(() -> {
                for (int i = 0; i < each; i++) {
                    kernel.enqueue(ID, signal(producer, i));
                }
            }, "producer-" + p));
        }
        threads.forEach(Thread::start);
        for (final Thread thread : threads) {
            thread.join(TimeUnit.SECONDS.toMillis(10));
        }

        agent.release();
        settle();

        assertThat(agent.signals).hasSize(producers * each);
        for (int p = 0; p < producers; p++) {
            final String producer = "producer-" + p;
            assertThat(agent.signals).filteredOn(s -> s.instrument().equals(producer))
                    .extracting(s -> (int) s.value())
                    .as("%s's events, in the order it sent them", producer)
                    .hasSize(each).isSorted().doesNotHaveDuplicates();
        }
    }

    @Test
    void anAgentWhoseBacklogPassesTheCeilingIsFailedAndTakesNoMoreMemory() throws InterruptedException {
        kernel.register(agent);
        agent.hold();
        // Held in the first handler before the rest arrive: queued all at once, they could pass the
        // ceiling before a pool thread entered any handler, on a loaded machine (T-0077).
        kernel.enqueue(ID, signal(0, 0));
        agent.awaitEntered();

        for (int i = 1; i < CEILING + 500; i++) {
            kernel.enqueue(ID, signal(0, i));
        }

        assertThat(agent.state()).as("failed from the producer's side, while still held in a handler")
                .isEqualTo(LifecycleState.FAILED);
        // FAILED, but not done: it is still in a handler, with its stop to come (T-0155).
        assertThat(kernel.isDone(ID)).as("done while still held in a handler").isFalse();
        assertThat(kernel.mustDeliverBacklogHighWater(ID)).isGreaterThan(CEILING);
        final long droppedWhileStuck = kernel.droppedAfterFailure(ID);
        assertThat(droppedWhileStuck).as("events offered after the failure are dropped, not queued").isPositive();

        // The handler finally returns. The agent gets its stop once and nothing else.
        agent.release();
        settle();

        assertThat(agent.signals).as("only the one it was already handling").hasSize(1);
        assertThat(agent.stops).containsExactly("failed");
        assertThat(agent.state()).isEqualTo(LifecycleState.FAILED);
        assertThat(kernel.isDone(ID)).as("done once it has had its stop").isTrue();
        assertThat(kernel.droppedAfterFailure(ID)).as("what was queued is dropped too")
                .isGreaterThan(droppedWhileStuck);
        kernel.enqueue(ID, signal(0, -1));
        settle();
        assertThat(agent.signals).hasSize(1);
        assertThat(agent.stops).as("not stopped twice").containsExactly("failed");
    }

    @Test
    void anAgentFailedForItsBacklogInsideItsStopHandlerHasThatStopAsItsOneStop()
            throws InterruptedException {
        kernel.register(agent);
        agent.hold();
        kernel.requestStop(ID, "run-end");
        agent.awaitEntered();

        final ClOrdId order = new ClOrdId("ORDER-1");
        for (int i = 1; i < CEILING + 500; i++) {
            kernel.enqueue(ID, new ExecutionReportEvent(i, order, null, "AAPL", Side.BUY,
                    ExecType.TRADE, 0L, i, 1L, 100L, null));
        }
        assertThat(agent.state()).as("failed from the producer's side").isEqualTo(LifecycleState.FAILED);
        assertThat(kernel.isDone(ID)).as("done while still in its stop handler").isFalse();

        agent.release();
        settle();

        // The stop it was in is the one it was owed (T-0155): no second stop, and it stays FAILED.
        assertThat(agent.stops).as("one stop").containsExactly("run-end");
        assertThat(agent.state()).isEqualTo(LifecycleState.FAILED);
        assertThat(kernel.isDone(ID)).isTrue();
        assertThat(agent.reports).as("nothing after its failure").isEmpty();
    }

    @Test
    void anAgentFailedForItsBacklogWhileStartingAndThenThrowingStillHasItsStop() throws InterruptedException {
        final StartThrowingAgent starting = new StartThrowingAgent(ID);
        final Thread registering = new Thread(() -> kernel.register(starting), "registering");
        registering.start();
        starting.awaitStarting();

        for (int i = 1; i < CEILING + 500; i++) {
            kernel.enqueue(ID, signal(0, i));
        }
        assertThat(starting.state()).as("failed from the producer's side, while starting")
                .isEqualTo(LifecycleState.FAILED);
        assertThat(kernel.isDone(ID)).as("done while still in onStart").isFalse();

        starting.throwFromStart();
        registering.join(TimeUnit.SECONDS.toMillis(10));
        settle();

        // Its onStart threw, but it was owed its stop before then (T-0155).
        assertThat(starting.stops).as("its one stop").containsExactly("failed");
        assertThat(starting.state()).isEqualTo(LifecycleState.FAILED);
        assertThat(kernel.isDone(ID)).as("done once it has had its stop").isTrue();
        assertThat(starting.signals.get()).as("nothing after its failure").isZero();
    }

    @Test
    void anAgentFailedForItsBacklogWhileInitialisingIsNotStartedButHasItsStop() throws InterruptedException {
        final InitHoldingAgent initialising = new InitHoldingAgent(ID);
        final Thread registering = new Thread(() -> kernel.register(initialising), "registering");
        registering.start();
        initialising.awaitInitialising();

        for (int i = 1; i < CEILING + 500; i++) {
            kernel.enqueue(ID, signal(0, i));
        }
        assertThat(initialising.state()).as("failed from the producer's side, while initialising")
                .isEqualTo(LifecycleState.FAILED);

        initialising.finishInit();
        registering.join(TimeUnit.SECONDS.toMillis(10));
        settle();

        // Its onInit returned, but the failure stands: it is not started, and it has the stop it is owed (T-0155).
        assertThat(initialising.started).as("onStart is not called").isFalse();
        assertThat(initialising.stops).as("its one stop").containsExactly("failed");
        assertThat(initialising.state()).isEqualTo(LifecycleState.FAILED);
        assertThat(kernel.isDone(ID)).isTrue();
    }

    @Test
    void aStopAskedForAfterAFailureIsPublishedLeavesTheAgentFailed() throws InterruptedException {
        kernel.register(agent);
        agent.hold();
        kernel.enqueue(ID, signal(0, 0));
        agent.awaitEntered();
        // What a producer failing it has published by the time requestStop has looked at it and found it
        // live: its state, not yet the flag (T-0155).
        AgentDriver.setLifecycleState(agent, LifecycleState.FAILED);

        kernel.requestStop(ID, "run-end");

        assertThat(agent.state()).as("the failure is not overwritten").isEqualTo(LifecycleState.FAILED);
    }

    @Test
    void anAgentIsDoneOnceItsStopHasRun() throws InterruptedException {
        kernel.register(agent);
        assertThat(kernel.isDone(ID)).as("not done while it runs").isFalse();
        kernel.requestStop(ID, "run-end");
        settle();
        assertThat(agent.state()).isEqualTo(LifecycleState.STOPPED);
        assertThat(kernel.isDone(ID)).as("done once its stop has run").isTrue();
        assertThat(agent.stops).containsExactly("run-end");
    }

    @Test
    void aStopRequestedBehindABacklogOfOrderReportsIsHandledAfterThem() throws InterruptedException {
        kernel.register(agent);
        agent.hold();
        kernel.enqueue(ID, signal(0, 0));
        agent.awaitEntered();
        final int count = 3 * CAPACITY;
        final ClOrdId order = new ClOrdId("ORDER-1");
        for (int i = 1; i <= count; i++) {
            kernel.enqueue(ID, new ExecutionReportEvent(i, order, null, "AAPL", Side.BUY,
                    ExecType.TRADE, count - i, i, 1L, 100L, null));
        }

        kernel.requestStop(ID, "run-end");
        agent.release();
        settle();

        assertThat(agent.reports).as("every report queued before the stop was delivered first").hasSize(count);
        assertThat(agent.stops).containsExactly("run-end");
        assertThat(agent.state()).isEqualTo(LifecycleState.STOPPED);
    }

    @Test
    void aFullBestEffortLaneStillDropsItsOldestEvent() throws InterruptedException {
        kernel.register(agent);
        agent.hold();
        kernel.enqueue(ID, signal(0, 0));
        agent.awaitEntered();

        final int offered = 3 * CAPACITY;
        for (int i = 0; i < offered; i++) {
            kernel.enqueue(ID, new MarketDataEvent(i, "AAPL", List.of(), List.of(), 0L, 0L));
        }
        agent.release();
        settle();

        assertThat(kernel.overflowCount(ID)).as("the lane holds its capacity and drops the rest, oldest first")
                .isEqualTo(offered - CAPACITY);
        assertThat(agent.marketData).hasSize(CAPACITY);
        assertThat(agent.marketData.get(0).deliveredAt()).as("the newest survive").isEqualTo(offered - CAPACITY);
        assertThat(kernel.mustDeliverBacklogHighWater(ID)).isZero();
    }

    @Test
    void aFloodOfExecutionReportsFasterThanTheAgentDrainsThemAllArrives() throws InterruptedException {
        // Default lane capacity and ceiling, no latch: a consumer that is merely slower than its producers.
        final AgentKernel standard = new AgentKernel(scheduler, pool);
        final SlowReportAgent slow = new SlowReportAgent(ID);
        standard.register(slow);
        final int producers = 2;
        final int each = 15_000;
        final List<Thread> threads = new ArrayList<>();
        for (int p = 0; p < producers; p++) {
            final ClOrdId order = new ClOrdId("ORDER-" + p);
            threads.add(new Thread(() -> {
                for (int i = 1; i <= each; i++) {
                    standard.enqueue(ID, new ExecutionReportEvent(i, order, null, "AAPL", Side.BUY,
                            ExecType.TRADE, each - i, i, 1L, 100L, null));
                }
            }, "flood-" + p));
        }

        threads.forEach(Thread::start);
        for (final Thread thread : threads) {
            thread.join(TimeUnit.SECONDS.toMillis(30));
        }
        assertThat(pool.awaitQuiescence(60, TimeUnit.SECONDS)).isTrue();

        assertThat(slow.reports).as("every report arrived").isEqualTo((long) producers * each);
        assertThat(slow.outOfOrder).as("each order's reports arrived in the order they were sent").isZero();
        assertThat(standard.mustDeliverBacklogHighWater(ID)).as("the agent did fall behind")
                .isGreaterThan(AgentKernel.DEFAULT_LANE_CAPACITY);
        assertThat(standard.droppedAfterFailure(ID)).isZero();
        assertThat(slow.state()).isEqualTo(LifecycleState.READY);
    }

    @Test
    void theCeilingCannotBeBelowTheLanesCapacity() {
        assertThatThrownBy(() -> new AgentKernel(scheduler, pool, CAPACITY, CAPACITY,
                AgentKernel.DEFAULT_ERROR_WINDOW_NANOS, CAPACITY - 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static PrivateSignal signal(final int producer, final int sequence) {
        return new PrivateSignal(sequence, "TEST", "producer-" + producer, sequence);
    }

    private void settle() {
        assertThat(pool.awaitQuiescence(10, TimeUnit.SECONDS)).isTrue();
    }

    /** An agent whose {@code onInit} waits until it is told to finish. */
    private static final class InitHoldingAgent extends Agent {

        final List<@Nullable String> stops = new CopyOnWriteArrayList<>();
        volatile boolean started;
        private final CountDownLatch initialising = new CountDownLatch(1);
        private final CountDownLatch toFinish = new CountDownLatch(1);

        InitHoldingAgent(final AgentId id) {
            super(id);
        }

        void awaitInitialising() throws InterruptedException {
            assertThat(initialising.await(10, TimeUnit.SECONDS)).as("onInit was entered").isTrue();
        }

        void finishInit() {
            toFinish.countDown();
        }

        @Override
        public void onInit(final InitContext ctx) {
            initialising.countDown();
            try {
                toFinish.await(30, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void onStart(final StartContext ctx) {
            started = true;
        }

        @Override
        public void onStop(final StopContext ctx) {
            stops.add(ctx.reason());
        }
    }

    /** An agent whose {@code onStart} waits until it is told to throw. */
    private static final class StartThrowingAgent extends Agent {

        final List<@Nullable String> stops = new CopyOnWriteArrayList<>();
        final AtomicInteger signals = new AtomicInteger();
        private final CountDownLatch starting = new CountDownLatch(1);
        private final CountDownLatch toThrow = new CountDownLatch(1);

        StartThrowingAgent(final AgentId id) {
            super(id);
        }

        void awaitStarting() throws InterruptedException {
            assertThat(starting.await(10, TimeUnit.SECONDS)).as("onStart was entered").isTrue();
        }

        void throwFromStart() {
            toThrow.countDown();
        }

        @Override
        public void onStart(final StartContext ctx) {
            starting.countDown();
            try {
                toThrow.await(30, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("failed to start");
        }

        @Override
        public void onPrivateSignal(final PrivateSignal s) {
            signals.incrementAndGet();
        }

        @Override
        public void onStop(final StopContext ctx) {
            stops.add(ctx.reason());
        }
    }

    /** An agent that takes a little time over each execution report and checks they come in order. */
    private static final class SlowReportAgent extends Agent {

        volatile long reports;
        volatile long outOfOrder;
        private final Map<ClOrdId, Long> lastCumQty = new HashMap<>();

        SlowReportAgent(final AgentId id) {
            super(id);
        }

        @Override
        public void onExecutionReport(final ExecutionReportEvent e) {
            for (int spin = 0; spin < 2_000; spin++) {
                Thread.onSpinWait();
            }
            final Long previous = lastCumQty.put(e.clOrdId(), e.cumQty());
            if (previous != null && e.cumQty() != previous + 1L) {
                outOfOrder = outOfOrder + 1L;
            }
            reports = reports + 1L;
        }
    }

    /** An agent that can be made to wait inside whichever handler it is given next. */
    private static final class HeldAgent extends Agent {

        final List<PrivateSignal> signals = new CopyOnWriteArrayList<>();
        final List<MarketDataEvent> marketData = new CopyOnWriteArrayList<>();
        final List<ExecutionReportEvent> reports = new CopyOnWriteArrayList<>();
        final List<@Nullable String> stops = new CopyOnWriteArrayList<>();
        private final CountDownLatch entered = new CountDownLatch(1);
        private volatile @Nullable CountDownLatch gate;

        HeldAgent(final AgentId id) {
            super(id);
        }

        /** Make the next handler wait until {@link #release}. */
        void hold() {
            gate = new CountDownLatch(1);
        }

        void release() {
            final CountDownLatch g = gate;
            gate = null;
            if (g != null) {
                g.countDown();
            }
        }

        void awaitEntered() throws InterruptedException {
            assertThat(entered.await(10, TimeUnit.SECONDS)).as("a handler was entered").isTrue();
        }

        private void waitIfHeld() {
            entered.countDown();
            final CountDownLatch g = gate;
            if (g != null) {
                try {
                    g.await(30, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        public void onPrivateSignal(final PrivateSignal s) {
            signals.add(s);
            waitIfHeld();
        }

        @Override
        public void onMarketData(final MarketDataEvent e) {
            marketData.add(e);
        }

        @Override
        public void onExecutionReport(final ExecutionReportEvent e) {
            reports.add(e);
        }

        @Override
        public void onStop(final StopContext ctx) {
            stops.add(ctx.reason());
            waitIfHeld();
        }
    }
}

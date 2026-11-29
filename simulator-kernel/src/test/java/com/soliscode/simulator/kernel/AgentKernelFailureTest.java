/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.kernel;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ControlEvent;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.LifecycleState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionFailedEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.MarketEvent;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.StopContext;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests F-002 R-08: an error thrown from a handler is caught and
 * counted, and a second within the window fails the agent, which then
 * gets its stop handler once and nothing more.
 */
final class AgentKernelFailureTest {

    private static final long SECOND = 1_000_000_000L;
    private static final long WINDOW = 10 * SECOND;
    private static final AgentId ID = new AgentId("faulty");

    private final DefaultScheduler scheduler = new DefaultScheduler();
    private final ForkJoinPool pool = new ForkJoinPool(2);
    private final AgentKernel kernel = new AgentKernel(scheduler, pool);
    private final FaultyAgent agent = new FaultyAgent(ID);

    @AfterEach
    void shutDown() {
        pool.shutdownNow();
    }

    @Test
    void oneErrorIsCountedAndTheAgentCarriesOn() {
        kernel.register(agent);
        agent.failNext(1);

        wakeAt(1 * SECOND);
        wakeAt(2 * SECOND);

        assertThat(kernel.errorCount(ID)).isEqualTo(1L);
        assertThat(agent.state()).isEqualTo(LifecycleState.READY);
        assertThat(agent.handled).containsExactly("wakeup", "wakeup");
        assertThat(agent.stops).isEmpty();
    }

    @Test
    void aSecondErrorWithinTheWindowFailsTheAgent() {
        kernel.register(agent);
        agent.failNext(2);

        wakeAt(1 * SECOND);
        wakeAt(1 * SECOND + WINDOW);

        assertThat(kernel.errorCount(ID)).isEqualTo(2L);
        assertThat(agent.state()).isEqualTo(LifecycleState.FAILED);
        assertThat(agent.stops).as("the agent's stop handler runs once, so it can release what it holds")
                .containsExactly("failed");
    }

    @Test
    void successfulHandlersBetweenTwoErrorsDoNotSaveTheAgent() {
        kernel.register(agent);

        agent.failNext(1);
        wakeAt(1 * SECOND);
        wakeAt(2 * SECOND);
        wakeAt(3 * SECOND);
        agent.failNext(1);
        wakeAt(4 * SECOND);

        assertThat(agent.state()).isEqualTo(LifecycleState.FAILED);
    }

    @Test
    void twoErrorsFurtherApartThanTheWindowLeaveTheAgentRunning() {
        kernel.register(agent);

        agent.failNext(1);
        wakeAt(1 * SECOND);
        agent.failNext(1);
        wakeAt(1 * SECOND + WINDOW + 1L);

        assertThat(kernel.errorCount(ID)).isEqualTo(2L);
        assertThat(agent.state()).isEqualTo(LifecycleState.READY);

        // The window runs from the latest error, so a third soon after the second does fail it.
        agent.failNext(1);
        wakeAt(2 * SECOND + WINDOW);
        assertThat(agent.state()).isEqualTo(LifecycleState.FAILED);
    }

    @Test
    void theWindowIsSetWhenTheKernelIsBuilt() {
        final AgentKernel strict = new AgentKernel(scheduler, pool,
                AgentKernel.DEFAULT_LANE_CAPACITY, AgentKernel.DEFAULT_LANE_CAPACITY, SECOND);
        strict.register(agent);

        agent.failNext(1);
        scheduler.scheduleAt(1 * SECOND, () -> strict.scheduleWakeup(ID, 0L, "test"));
        scheduler.runUntil(1 * SECOND);
        agent.failNext(1);
        scheduler.scheduleAt(3 * SECOND, () -> strict.scheduleWakeup(ID, 0L, "test"));
        scheduler.runUntil(3 * SECOND);

        assertThat(strict.errorCount(ID)).isEqualTo(2L);
        assertThat(agent.state()).as("two seconds apart, with a one-second window").isEqualTo(LifecycleState.READY);
    }

    @Test
    void aFailedAgentReceivesNothingMore() {
        kernel.register(agent);
        agent.failNext(2);
        wakeAt(1 * SECOND);
        wakeAt(2 * SECOND);
        assertThat(agent.state()).isEqualTo(LifecycleState.FAILED);
        final int handledBefore = agent.handled.size();

        wakeAt(3 * SECOND);
        deliver(new PrivateSignal(3 * SECOND, "X", "AAPL", 1.0));
        deliver(new MarketDataEvent(3 * SECOND, "AAPL", List.of(), List.of(), 0L, 0L));
        kernel.requestStop(ID, "run-end");
        settle();

        assertThat(agent.handled).as("no handler ran after the failure").hasSize(handledBefore);
        assertThat(agent.stops).as("and it is not stopped a second time").containsExactly("failed");
        assertThat(agent.state()).isEqualTo(LifecycleState.FAILED);
        assertThat(kernel.droppedAfterFailure(ID)).isEqualTo(3L);
        assertThat(kernel.errorCount(ID)).as("dropping is not an error").isEqualTo(2L);
    }

    @Test
    void aFailedAgentsOwnWakeupsStop() {
        final FaultyAgent ticking = new FaultyAgent(ID) {
            @Override
            public void onWakeup(final WakeupContext ctx) {
                ctx.kernel().scheduleWakeup(SECOND, "tick");
                super.onWakeup(ctx);
            }
        };
        kernel.register(ticking);
        kernel.scheduleWakeup(ID, SECOND, "tick");
        scheduler.runUntil(3 * SECOND);
        ticking.failNext(2);

        scheduler.runUntil(60 * SECOND);

        assertThat(ticking.state()).isEqualTo(LifecycleState.FAILED);
        assertThat(ticking.handled).as("three before it was told to fail, and the two that failed").hasSize(5);
    }

    @ParameterizedTest
    @MethodSource("oneOfEachEvent")
    void anErrorInAnyKindOfHandlerCounts(final Event event) {
        kernel.register(agent);
        agent.failNext(2);

        deliver(event);
        settle();
        assertThat(kernel.errorCount(ID)).as("first %s", event.getClass().getSimpleName()).isEqualTo(1L);
        assertThat(agent.state()).isEqualTo(LifecycleState.READY);

        deliver(event);
        settle();
        assertThat(agent.state()).as("second %s", event.getClass().getSimpleName()).isEqualTo(LifecycleState.FAILED);
    }

    @Test
    void anErrorFromTheStopHandlerStillLeavesTheAgentStopped() {
        kernel.register(agent);
        agent.failStop = true;

        kernel.requestStop(ID, "run-end");
        settle();

        assertThat(agent.state()).as("not left in STOPPING, which would hold a run's shutdown up")
                .isEqualTo(LifecycleState.STOPPED);
        assertThat(agent.stops).containsExactly("run-end");
    }

    @Test
    void anErrorFromTheStopHandlerWhileFailingIsIgnored() {
        kernel.register(agent);
        agent.failNext(2);
        agent.failStop = true;

        wakeAt(1 * SECOND);
        wakeAt(2 * SECOND);

        assertThat(agent.state()).isEqualTo(LifecycleState.FAILED);
        assertThat(agent.stops).containsExactly("failed");
    }

    @Test
    void anErrorDuringStartFailsTheAgentAtOnce() {
        final FaultyAgent broken = new FaultyAgent(ID) {
            @Override
            public void onStart(final StartContext ctx) {
                throw new IllegalStateException("cannot start");
            }
        };

        kernel.register(broken);
        wakeAt(1 * SECOND);

        assertThat(broken.state()).isEqualTo(LifecycleState.FAILED);
        assertThat(broken.handled).isEmpty();
    }

    static Stream<Event> oneOfEachEvent() {
        final ClOrdId id = new ClOrdId("ORDER-1");
        return Stream.of(
                new MarketDataEvent(1L, "AAPL", List.of(), List.of(), 0L, 0L),
                new ExecutionReportEvent(1L, id, null, "AAPL", Side.BUY, ExecType.NEW, 10L, 0L, 0L, 0L, null),
                new OrderCancelRejectEvent(1L, id, id, OrderCancelRejectEvent.ResponseTo.CANCEL, 0, "no"),
                new MarketDataSubscriptionFailedEvent(1L,
                        new MarketDataSubscriptionRequest(List.of("AAPL"), 1, true, false),
                        MarketDataSubscriptionFailedEvent.Reason.REJECTED, "no"),
                new SessionStateEvent(1L, "DEGRADED"),
                new MarketEvent(1L, "NEWS", null),
                new PrivateSignal(1L, "X", "AAPL", 1.0),
                new ControlEvent(1L, "HALT", null));
    }

    /** Fire one wakeup for the agent at a simulated time, as the scheduler would. */
    private void wakeAt(final long when) {
        scheduler.scheduleAt(when, () -> kernel.scheduleWakeup(ID, 0L, "test"));
        scheduler.runUntil(when);
    }

    private void deliver(final Event event) {
        kernel.enqueue(ID, event);
    }

    /** Wait for the pool to finish whatever the last deliveries started. */
    private void settle() {
        assertThat(pool.awaitQuiescence(5, TimeUnit.SECONDS)).isTrue();
    }

    /** An agent whose handlers throw as many times as it is told to, and record what they were given. */
    private static class FaultyAgent extends Agent {

        final List<String> handled = new CopyOnWriteArrayList<>();
        final List<@Nullable String> stops = new CopyOnWriteArrayList<>(new ArrayList<>());
        volatile int failuresLeft;
        volatile boolean failStop;

        FaultyAgent(final AgentId id) {
            super(id);
        }

        void failNext(final int count) {
            failuresLeft = count;
        }

        private void handle(final String what) {
            handled.add(what);
            if (failuresLeft > 0) {
                failuresLeft--;
                throw new IllegalStateException("fault in " + what);
            }
        }

        @Override
        public void onWakeup(final WakeupContext ctx) {
            handle("wakeup");
        }

        @Override
        public void onMarketData(final MarketDataEvent e) {
            handle("marketData");
        }

        @Override
        public void onExecutionReport(final ExecutionReportEvent e) {
            handle("executionReport");
        }

        @Override
        public void onOrderCancelReject(final OrderCancelRejectEvent e) {
            handle("orderCancelReject");
        }

        @Override
        public void onMarketDataSubscriptionFailed(final MarketDataSubscriptionFailedEvent e) {
            handle("subscriptionFailed");
        }

        @Override
        public void onSessionState(final SessionStateEvent e) {
            handle("sessionState");
        }

        @Override
        public void onMarketEvent(final MarketEvent e) {
            handle("marketEvent");
        }

        @Override
        public void onPrivateSignal(final PrivateSignal s) {
            handle("privateSignal");
        }

        @Override
        public void onControl(final ControlEvent e) {
            handle("control");
        }

        @Override
        public void onStop(final StopContext ctx) {
            stops.add(ctx.reason());
            if (failStop) {
                throw new IllegalStateException("fault in stop");
            }
        }
    }
}

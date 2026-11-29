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

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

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
import com.soliscode.simulator.agent.api.StopContext;
import com.soliscode.simulator.agent.api.WakeupContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests what reaches an agent around a stop (F-002 R-05, AC-07). Once a
 * stop has been requested only reports on the agent's own orders still
 * reach it, then its stop handler runs once, and after that nothing
 * does.
 */
final class AgentKernelStopTest {

    private static final long SECOND = 1_000_000_000L;
    private static final AgentId ID = new AgentId("stopping");
    private static final ClOrdId ORDER = new ClOrdId("ORDER-1");

    private final DefaultScheduler scheduler = new DefaultScheduler();
    private final ForkJoinPool pool = new ForkJoinPool(2);
    private final AgentKernel kernel = new AgentKernel(scheduler, pool);
    private final RecordingAgent agent = new RecordingAgent(ID);

    @AfterEach
    void shutDown() {
        agent.release();
        pool.shutdownNow();
    }

    @Test
    void onceAStopIsRequestedNothingNewReachesTheAgentButTheStop() throws InterruptedException {
        kernel.register(agent);
        // Hold the agent in a handler, so that everything below is queued before its stop can run.
        agent.hold();
        kernel.enqueue(ID, report(1));
        agent.awaitEntered();

        kernel.requestStop(ID, "run-end");
        for (final Event event : oneOfEachKind()) {
            kernel.enqueue(ID, event);
        }
        // Order reports are still accepted, but these two are queued behind the stop itself.
        kernel.enqueue(ID, report(2));
        kernel.enqueue(ID, new OrderCancelRejectEvent(1L, ORDER, ORDER,
                OrderCancelRejectEvent.ResponseTo.CANCEL, 0, "late"));
        kernel.scheduleWakeup(ID, 0L, "tick");
        scheduler.runUntil(scheduler.currentTime());
        agent.release();
        settle();

        assertThat(agent.handled).as("the report it was holding, then the stop")
                .containsExactly("executionReport", "stop:run-end");
        assertThat(kernel.droppedAfterStop(ID)).as("six other kinds and the wakeup refused on arrival, "
                + "and the two order reports that came after the stop was queued").isEqualTo(9L);
        assertThat(agent.state()).isEqualTo(LifecycleState.STOPPED);
    }

    @Test
    void ofWhatIsQueuedAheadOfAStopOnlyReportsOnItsOwnOrdersReachTheAgent()
            throws InterruptedException {
        kernel.register(agent);
        agent.hold();
        kernel.enqueue(ID, report(1));
        agent.awaitEntered();
        // Queued while the agent is busy, and before anyone asks it to stop.
        kernel.enqueue(ID, new PrivateSignal(1L, "X", "AAPL", 1.0));
        kernel.enqueue(ID, new MarketDataEvent(1L, "AAPL", List.of(), List.of(), 0L, 0L));
        kernel.enqueue(ID, report(2));
        kernel.enqueue(ID, new OrderCancelRejectEvent(1L, ORDER, ORDER,
                OrderCancelRejectEvent.ResponseTo.CANCEL, 0, "late"));

        kernel.requestStop(ID, "run-end");
        agent.release();
        settle();

        assertThat(agent.handled).as("both fills are counted before it stops, the signal and the book are not")
                .containsExactly("executionReport", "executionReport", "orderCancelReject", "stop:run-end");
        assertThat(kernel.droppedAfterStop(ID)).isEqualTo(2L);
    }

    @Test
    void afterItsStopHandlerHasRunTheAgentReceivesNothing() {
        kernel.register(agent);
        kernel.requestStop(ID, "run-end");
        settle();
        assertThat(agent.handled).containsExactly("stop:run-end");

        for (final Event event : oneOfEachKind()) {
            kernel.enqueue(ID, event);
        }
        kernel.enqueue(ID, report(1));
        kernel.enqueue(ID, new OrderCancelRejectEvent(1L, ORDER, ORDER,
                OrderCancelRejectEvent.ResponseTo.CANCEL, 0, "late"));
        settle();

        assertThat(agent.handled).as("not even order reports, once stopped").containsExactly("stop:run-end");
        assertThat(kernel.droppedAfterStop(ID)).isEqualTo(8L);
        assertThat(kernel.errorCount(ID)).as("withholding is not an error").isZero();
    }

    @Test
    void aWakeupScheduledBeforeTheStopDoesNotRunAfterIt() {
        final RecordingAgent ticking = new RecordingAgent(ID) {
            @Override
            public void onWakeup(final WakeupContext ctx) {
                ctx.kernel().scheduleWakeup(SECOND, "tick");
                super.onWakeup(ctx);
            }
        };
        kernel.register(ticking);
        kernel.scheduleWakeup(ID, SECOND, "tick");
        scheduler.runUntil(3 * SECOND);
        assertThat(ticking.handled).containsExactly("wakeup", "wakeup", "wakeup");

        kernel.requestStop(ID, "run-end");
        settle();
        scheduler.runUntil(60 * SECOND);

        assertThat(ticking.handled).as("its fourth wakeup was already scheduled and does not run")
                .containsExactly("wakeup", "wakeup", "wakeup", "stop:run-end");
        assertThat(kernel.droppedAfterStop(ID)).isEqualTo(1L);
    }

    @Test
    void aWakeupThatFallsDueBetweenTheRequestAndTheStopDoesNotRun() throws InterruptedException {
        kernel.register(agent);
        agent.hold();
        kernel.enqueue(ID, report(1));
        agent.awaitEntered();
        kernel.scheduleWakeup(ID, SECOND, "tick");

        kernel.requestStop(ID, "run-end");
        scheduler.runUntil(2 * SECOND);
        agent.release();
        settle();

        assertThat(agent.handled).containsExactly("executionReport", "stop:run-end");
    }

    @Test
    void theStopHandlerRunsOnceHoweverOftenAStopIsRequested() {
        kernel.register(agent);

        kernel.requestStop(ID, "first");
        kernel.requestStop(ID, "second");
        settle();
        kernel.requestStop(ID, "third");
        settle();

        assertThat(agent.handled).containsExactly("stop:first");
        assertThat(agent.state()).isEqualTo(LifecycleState.STOPPED);
    }

    @Test
    void anAgentThatIsNotStoppingReceivesEveryKind() {
        kernel.register(agent);

        for (final Event event : oneOfEachKind()) {
            kernel.enqueue(ID, event);
            settle();
        }

        assertThat(agent.handled).containsExactlyInAnyOrder("marketData", "subscriptionFailed", "sessionState",
                "marketEvent", "privateSignal", "control");
        assertThat(kernel.droppedAfterStop(ID)).isZero();
    }

    /** One of each kind of event that is not a report on the agent's own orders. */
    private static List<Event> oneOfEachKind() {
        return List.of(
                new MarketDataEvent(1L, "AAPL", List.of(), List.of(), 0L, 0L),
                new MarketDataSubscriptionFailedEvent(1L,
                        new MarketDataSubscriptionRequest(List.of("AAPL"), 1, true, false),
                        MarketDataSubscriptionFailedEvent.Reason.REJECTED, "no"),
                new SessionStateEvent(1L, "DEGRADED"),
                new MarketEvent(1L, "NEWS", null),
                new PrivateSignal(1L, "X", "AAPL", 1.0),
                new ControlEvent(1L, "HALT", null));
    }

    private static ExecutionReportEvent report(final long cumQty) {
        return new ExecutionReportEvent(1L, ORDER, null, "AAPL", Side.BUY, ExecType.TRADE, 100L - cumQty, cumQty,
                1L, 100L, null);
    }

    private void settle() {
        assertThat(pool.awaitQuiescence(10, TimeUnit.SECONDS)).isTrue();
    }

    /** Records which handlers ran, in order, and can be held inside its next execution report. */
    private static class RecordingAgent extends Agent {

        final List<String> handled = new CopyOnWriteArrayList<>();
        private final CountDownLatch entered = new CountDownLatch(1);
        private volatile @Nullable CountDownLatch gate;

        RecordingAgent(final AgentId id) {
            super(id);
        }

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

        @Override
        public void onWakeup(final WakeupContext ctx) {
            handled.add("wakeup");
        }

        @Override
        public void onMarketData(final MarketDataEvent e) {
            handled.add("marketData");
        }

        @Override
        public void onExecutionReport(final ExecutionReportEvent e) {
            handled.add("executionReport");
            entered.countDown();
            final CountDownLatch g = gate;
            if (g != null) {
                try {
                    g.await(30, TimeUnit.SECONDS);
                } catch (final InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        public void onOrderCancelReject(final OrderCancelRejectEvent e) {
            handled.add("orderCancelReject");
        }

        @Override
        public void onMarketDataSubscriptionFailed(final MarketDataSubscriptionFailedEvent e) {
            handled.add("subscriptionFailed");
        }

        @Override
        public void onSessionState(final SessionStateEvent e) {
            handled.add("sessionState");
        }

        @Override
        public void onMarketEvent(final MarketEvent e) {
            handled.add("marketEvent");
        }

        @Override
        public void onPrivateSignal(final PrivateSignal s) {
            handled.add("privateSignal");
        }

        @Override
        public void onControl(final ControlEvent e) {
            handled.add("control");
        }

        @Override
        public void onStop(final StopContext ctx) {
            handled.add("stop:" + ctx.reason());
        }
    }
}

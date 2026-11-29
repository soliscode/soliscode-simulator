/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.MarketDataSubscriptionFailedEvent.Reason;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent.ResponseTo;
import com.soliscode.simulator.agent.api.QuoteResponseEvent.ResponseType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

/** Unit tests for {@link Agent#accept}: each event type reaches its own handler, and only that one. */
final class AgentDispatchTest {

    private final FixedKernel kernel = new FixedKernel();

    @Test
    void aWakeupReachesOnWakeupWithTheKernelTheTimeAndTheTag() {
        final RecordingAgent agent = wiredAgent();

        agent.accept(new WakeupEvent(42L, "tick"));

        assertThat(agent.calls).containsExactly("onWakeup");
        final WakeupContext ctx = (WakeupContext) agent.args.getFirst();
        assertThat(ctx.kernel()).isSameAs(kernel);
        assertThat(ctx.simulatedTime()).isEqualTo(42L);
        assertThat(ctx.reasonTag()).isEqualTo("tick");
    }

    @Test
    void aStopReachesOnStopWithTheKernelAndTheReason() {
        final RecordingAgent agent = wiredAgent();

        agent.accept(new StopEvent(7L, "done"));

        assertThat(agent.calls).containsExactly("onStop");
        final StopContext ctx = (StopContext) agent.args.getFirst();
        assertThat(ctx.kernel()).isSameAs(kernel);
        assertThat(ctx.reason()).isEqualTo("done");
    }

    @Test
    void aWakeupBeforeTheKernelIsWiredIsRefused() {
        final RecordingAgent agent = new RecordingAgent();

        assertThatNullPointerException().isThrownBy(() -> agent.accept(new WakeupEvent(1L, "tick")))
                .withMessageContaining("kernel handle not yet wired");
        assertThat(agent.calls).isEmpty();
    }

    @Test
    void eachMarketEventReachesItsOwnHandlerWithTheEventItself() {
        final ClOrdId order = new ClOrdId("o-1");
        assertDispatched(new MarketDataEvent(1L, "ABC", List.of(), List.of(), 0L, 0L), "onMarketData");
        assertDispatched(new ExecutionReportEvent(1L, order, null, "ABC", Side.BUY, ExecType.NEW, 10L, 0L, 0L, 0L,
                null), "onExecutionReport");
        assertDispatched(new OrderCancelRejectEvent(1L, order, null, ResponseTo.CANCEL, 0, null),
                "onOrderCancelReject");
        assertDispatched(new MarketDataSubscriptionFailedEvent(1L,
                new MarketDataSubscriptionRequest(List.of("ABC"), 0, false, false), Reason.REJECTED, null),
                "onMarketDataSubscriptionFailed");
        assertDispatched(new SessionStateEvent(1L, "READY", false), "onSessionState");
        assertDispatched(new MarketEvent(1L, "news", null), "onMarketEvent");
        assertDispatched(new TradingStatusEvent(1L, "ABC", 17, null), "onTradingStatus");
        assertDispatched(new BusinessRejectEvent(1L, "D", null, 0, null), "onBusinessReject");
    }

    @Test
    void eachSimulatorEventReachesItsOwnHandlerWithTheEventItself() {
        assertDispatched(new PrivateSignal(1L, "fundamental", "ABC", 100.0), "onPrivateSignal");
        assertDispatched(new ControlEvent(1L, "pause", null), "onControl");
    }

    @Test
    void everyRfqEventReachesOnRfq() {
        final QuoteReqId request = new QuoteReqId("r-1");
        assertDispatched(new QuoteRequestEvent(1L, request, "ABC", Side.BUY, 10L, true, null), "onRfq");
        assertDispatched(new QuoteRequestRejectEvent(1L, request, List.of("ABC"), 0, null), "onRfq");
        assertDispatched(new QuoteResponseEvent(1L, null, "ABC", ResponseType.PASS, 6, RfqEvent.NO_PRICE, null),
                "onRfq");
    }

    private void assertDispatched(final Event event, final String handler) {
        final RecordingAgent agent = wiredAgent();

        agent.accept(event);

        assertThat(agent.calls).as(event.getClass().getSimpleName()).containsExactly(handler);
        assertThat(agent.args).as(event.getClass().getSimpleName()).containsExactly(event);
    }

    private RecordingAgent wiredAgent() {
        final RecordingAgent agent = new RecordingAgent();
        agent.wireKernel(kernel);
        return agent;
    }

    /** A kernel handle whose time stands still and which schedules nothing. */
    private static final class FixedKernel implements KernelHandle {
        @Override
        public long currentTime() {
            return 0L;
        }

        @Override
        public void scheduleWakeup(final long delayNanos, final String reasonTag) {
            throw new UnsupportedOperationException("not used");
        }
    }

    /** Records which handler ran, and with what. */
    private static final class RecordingAgent extends Agent {
        private final List<String> calls = new ArrayList<>();
        private final List<@Nullable Object> args = new ArrayList<>();

        RecordingAgent() {
            super(new AgentId("recorder"));
        }

        @Override
        public void onWakeup(final WakeupContext ctx) {
            record("onWakeup", ctx);
        }

        @Override
        public void onMarketData(final MarketDataEvent e) {
            record("onMarketData", e);
        }

        @Override
        public void onExecutionReport(final ExecutionReportEvent e) {
            record("onExecutionReport", e);
        }

        @Override
        public void onOrderCancelReject(final OrderCancelRejectEvent e) {
            record("onOrderCancelReject", e);
        }

        @Override
        public void onMarketDataSubscriptionFailed(final MarketDataSubscriptionFailedEvent e) {
            record("onMarketDataSubscriptionFailed", e);
        }

        @Override
        public void onSessionState(final SessionStateEvent e) {
            record("onSessionState", e);
        }

        @Override
        public void onMarketEvent(final MarketEvent e) {
            record("onMarketEvent", e);
        }

        @Override
        public void onTradingStatus(final TradingStatusEvent e) {
            record("onTradingStatus", e);
        }

        @Override
        public void onRfq(final RfqEvent e) {
            record("onRfq", e);
        }

        @Override
        public void onBusinessReject(final BusinessRejectEvent e) {
            record("onBusinessReject", e);
        }

        @Override
        public void onPrivateSignal(final PrivateSignal s) {
            record("onPrivateSignal", s);
        }

        @Override
        public void onControl(final ControlEvent e) {
            record("onControl", e);
        }

        @Override
        public void onStop(final StopContext ctx) {
            record("onStop", ctx);
        }

        private void record(final String handler, final Object arg) {
            calls.add(handler);
            args.add(arg);
        }
    }
}

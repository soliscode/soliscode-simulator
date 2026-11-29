/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

/**
 * Base type for everything an {@link Agent} can be invoked with.
 *
 * <p>Sealed permits the concrete event types listed in ADRs 004 and
 * 006, plus {@link OrderCancelRejectEvent} and {@link
 * MarketDataSubscriptionFailedEvent}. The kernel's per-agent dispatcher pattern-matches over this
 * type and routes to the appropriate handler; Java 25's sealed type
 * exhaustiveness makes the dispatcher compile-time complete.
 */
public sealed interface Event
        permits WakeupEvent, MarketDataEvent, ExecutionReportEvent,
                OrderCancelRejectEvent, MarketDataSubscriptionFailedEvent,
                SessionStateEvent, MarketEvent, PrivateSignal, TradingStatusEvent,
                RfqEvent, BusinessRejectEvent, ControlEvent, StopEvent {

    /**
     * Simulated nanosecond timestamp at which this event was enqueued.
     *
     * @return the event's simulated time
     */
    long deliveredAt();

    /**
     * Whether this event is in the must-deliver lane of the mailbox. Per
     * ADR-004 R-04: ExecutionReport, OrderCancelReject,
     * MarketDataSubscriptionFailed, SessionState, Control, MarketEvent, the RFQ events and BusinessReject (T-0087),
     * PrivateSignal, and Stop are must-deliver; MarketData and Wakeup
     * are best-effort.
     *
     * @return true for the must-deliver lane, false for best-effort
     */
    boolean isMustDeliver();
}

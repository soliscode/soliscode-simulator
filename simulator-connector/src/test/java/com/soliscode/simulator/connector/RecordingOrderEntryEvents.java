/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;

/** An {@link OrderEntryEvents} that records what it is told, for the FIXP tests; safe across threads. */
final class RecordingOrderEntryEvents implements OrderEntryEvents {

    final List<ExecutionReportEvent> reports = new CopyOnWriteArrayList<>();
    final List<OrderCancelRejectEvent> cancelRejects = new CopyOnWriteArrayList<>();
    final List<BusinessRejectEvent> businessRejects = new CopyOnWriteArrayList<>();
    final List<Boolean> states = new CopyOnWriteArrayList<>();

    @Override
    public void onExecutionReport(final ExecutionReportEvent event) {
        reports.add(event);
    }

    @Override
    public void onOrderCancelReject(final ClOrdId clOrdId, final @Nullable ClOrdId origClOrdId,
                                    final OrderCancelRejectEvent.ResponseTo responseTo, final int rejectReason,
                                    final @Nullable String text) {
        cancelRejects.add(new OrderCancelRejectEvent(currentTime(), clOrdId, origClOrdId, responseTo, rejectReason,
                text));
    }

    @Override
    public void onBusinessReject(final BusinessRejectEvent event) {
        businessRejects.add(event);
    }

    @Override
    public void onSessionStateChange(final SessionRole role, final boolean nowLoggedOn) {
        states.add(nowLoggedOn);
    }

    @Override
    public long currentTime() {
        return 42L;
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;

/**
 * What an order-entry session's reader tells the connector, and the one
 * thing it reads from it: the events of order entry, the session going up
 * or down, and the time an inbound event is stamped with (F-003 R-33).
 * {@link ArtioMarketConnector} implements it; the FIXP session layer
 * reaches the connector through it alone. Each method enqueues into the
 * agent's mailbox and never blocks.
 */
public interface OrderEntryEvents {

    /**
     * An execution report for one of the agent's orders, or the answer to a check of order entry.
     *
     * @param event the report, decoded
     */
    void onExecutionReport(ExecutionReportEvent event);

    /**
     * A refused cancel or replace.
     *
     * @param clOrdId      the refused request's {@code ClOrdID}
     * @param origClOrdId  its {@code OrigClOrdID}, if the market sent one
     * @param responseTo   what was refused
     * @param rejectReason the market's reason, or {@link OrderCancelRejectEvent#NO_REASON}
     * @param text         the market's text, if any
     */
    void onOrderCancelReject(ClOrdId clOrdId, @Nullable ClOrdId origClOrdId,
                             OrderCancelRejectEvent.ResponseTo responseTo, int rejectReason, @Nullable String text);

    /**
     * A message the market refused at the business level.
     *
     * @param event the reject, decoded
     */
    void onBusinessReject(BusinessRejectEvent event);

    /**
     * One of the connector's sessions went up or down.
     *
     * @param role        the session's role
     * @param nowLoggedOn whether it is now up
     */
    void onSessionStateChange(SessionRole role, boolean nowLoggedOn);

    /**
     * The time an inbound event is stamped with: the agent's simulated time.
     *
     * @return the time, in the kernel's units
     */
    long currentTime();
}

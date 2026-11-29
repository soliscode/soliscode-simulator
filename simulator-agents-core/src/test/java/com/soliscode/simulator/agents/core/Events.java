/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataEvent.DepthLevel;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;

/** Builders for the events agent unit tests feed to an agent, shaped as the connector delivers them. */
final class Events {

    static final String AAPL = "AAPL";
    static final String MSFT = "MSFT";

    private Events() { }

    static ExecutionReportEvent acknowledged(final ClOrdId id, final Side side, final long leaves) {
        return report(id, null, side, ExecType.NEW, leaves, 0, 0, 0);
    }

    static ExecutionReportEvent fill(final ClOrdId id, final Side side, final long lastQty,
                                     final long price, final long cumQty, final long leaves) {
        return report(id, null, side, ExecType.TRADE, leaves, cumQty, lastQty, price);
    }

    static ExecutionReportEvent cancelled(final ClOrdId requestId, final ClOrdId orderId, final Side side) {
        return report(requestId, orderId, side, ExecType.CANCELED, 0, 0, 0, 0);
    }

    static ExecutionReportEvent replaced(final ClOrdId newId, final ClOrdId oldId, final Side side,
                                         final long leaves) {
        return report(newId, oldId, side, ExecType.REPLACED, leaves, 0, 0, 0);
    }

    static ExecutionReportEvent report(final ClOrdId id, final @Nullable ClOrdId origId, final Side side,
                                       final ExecType type, final long leaves, final long cumQty,
                                       final long lastQty, final long lastPrice) {
        return new ExecutionReportEvent(1L, id, origId, AAPL, side, type, leaves, cumQty, lastQty, lastPrice, null);
    }

    static OrderCancelRejectEvent cancelReject(final ClOrdId requestId, final ClOrdId orderId, final int reason) {
        return new OrderCancelRejectEvent(1L, requestId, orderId,
                OrderCancelRejectEvent.ResponseTo.CANCEL, reason, "rejected");
    }

    static SessionStateEvent state(final MarketConnectorState state) {
        return new SessionStateEvent(1L, state.name());
    }

    /** A book for {@code AAPL} from alternating price and size pairs: bids first, then asks, then no trade. */
    static MarketDataEvent book(final long[] bids, final long[] asks) {
        return new MarketDataEvent(1L, AAPL, levels(bids), levels(asks), 0L, 0L);
    }

    static MarketDataEvent bookWithTrade(final long[] bids, final long[] asks,
                                         final long tradePrice, final long tradeQty) {
        return new MarketDataEvent(1L, AAPL, levels(bids), levels(asks), tradePrice, tradeQty);
    }

    /** As {@link #book}, for any instrument. */
    static MarketDataEvent bookFor(final String instrument, final long[] bids, final long[] asks) {
        return new MarketDataEvent(1L, instrument, levels(bids), levels(asks), 0L, 0L);
    }

    /** As {@link #fill}, for any instrument. */
    static ExecutionReportEvent fillFor(final String instrument, final ClOrdId id, final Side side,
                                        final long lastQty, final long price, final long cumQty,
                                        final long leaves) {
        return new ExecutionReportEvent(1L, id, null, instrument, side, ExecType.TRADE, leaves, cumQty,
                lastQty, price, null);
    }

    private static List<DepthLevel> levels(final long[] priceSizePairs) {
        final List<DepthLevel> levels = new ArrayList<>();
        for (int i = 0; i < priceSizePairs.length; i += 2) {
            levels.add(new DepthLevel(priceSizePairs[i], priceSizePairs[i + 1]));
        }
        return levels;
    }
}

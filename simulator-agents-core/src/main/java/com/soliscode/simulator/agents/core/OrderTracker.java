/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.Arrays;

import org.agrona.collections.Object2ObjectHashMap;
import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.Side;

/**
 * An agent's working orders. Entries are pooled and the lookups are
 * open-addressing maps, so tracking an order through its life
 * allocates nothing once the tracker has grown to the agent's peak
 * number of working orders (ADR-002).
 *
 * <p>An order is findable three ways, because the market identifies it
 * differently over its life: by its current {@code ClOrdID}; by the
 * {@code OrigClOrdID} a cancel or replace confirmation carries; and by
 * the {@code ClOrdID} of a cancel or replace request still in flight,
 * under which the market may report a fill that races the request.
 *
 * <p>Not thread-safe. Owned by one agent and touched only from its
 * handlers, which the kernel runs one at a time.
 */
final class OrderTracker {

    private static final int INITIAL_CAPACITY = 16;

    private final Object2ObjectHashMap<ClOrdId, TrackedOrder> byId = new Object2ObjectHashMap<>();
    private final Object2ObjectHashMap<ClOrdId, TrackedOrder> byPendingRequest = new Object2ObjectHashMap<>();
    private TrackedOrder[] open = new TrackedOrder[INITIAL_CAPACITY];
    private int openCount;
    private TrackedOrder[] pool = new TrackedOrder[INITIAL_CAPACITY];
    private int poolSize;

    int openCount() {
        return openCount;
    }

    /** The {@code index}-th working order, in no particular order; {@code 0 <= index < openCount()}. */
    TrackedOrder openAt(final int index) {
        if (index < 0 || index >= openCount) {
            throw new IndexOutOfBoundsException("open order index " + index + " of " + openCount);
        }
        return open[index];
    }

    TrackedOrder add(final ClOrdId id,
                     final int instrumentIndex,
                     final String instrument,
                     final Side side,
                     final long priceTicks,
                     final long quantity) {
        final TrackedOrder order = poolSize > 0 ? pool[--poolSize] : new TrackedOrder();
        order.id = id;
        order.instrumentIndex = instrumentIndex;
        order.instrument = instrument;
        order.side = side;
        order.priceTicks = priceTicks;
        order.quantity = quantity;
        order.cumQty = 0L;
        order.leavesQty = quantity;
        order.pendingRequestId = null;
        order.reconciling = false;
        order.awaitingFinalReport = false;
        if (openCount == open.length) {
            open = Arrays.copyOf(open, openCount * 2);
        }
        order.slot = openCount;
        open[openCount++] = order;
        byId.put(id, order);
        return order;
    }

    /** The order an execution report is about, or {@code null} if this tracker does not hold it. */
    @Nullable TrackedOrder find(final ExecutionReportEvent report) {
        TrackedOrder order = byId.get(report.clOrdId());
        if (order == null && report.origClOrdId() != null) {
            order = byId.get(report.origClOrdId());
        }
        if (order == null) {
            order = byPendingRequest.get(report.clOrdId());
        }
        return order;
    }

    @Nullable TrackedOrder findById(final @Nullable ClOrdId id) {
        return id == null ? null : byId.get(id);
    }

    @Nullable TrackedOrder findByPendingRequest(final ClOrdId requestId) {
        return byPendingRequest.get(requestId);
    }

    /** Record a cancel or replace request sent for the order and not yet answered. */
    void setPending(final TrackedOrder order,
                    final ClOrdId requestId,
                    final boolean replace,
                    final long newQuantity,
                    final long newPriceTicks) {
        clearPending(order);
        order.pendingRequestId = requestId;
        order.pendingIsReplace = replace;
        order.pendingQuantity = newQuantity;
        order.pendingPriceTicks = newPriceTicks;
        byPendingRequest.put(requestId, order);
    }

    void clearPending(final TrackedOrder order) {
        final ClOrdId requestId = order.pendingRequestId;
        if (requestId != null) {
            byPendingRequest.remove(requestId);
            order.pendingRequestId = null;
        }
    }

    /** The market accepted a replace: the order continues under a new id with the restated terms. */
    void applyReplace(final TrackedOrder order, final ClOrdId newId, final long leavesQty) {
        if (order.pendingRequestId != null && order.pendingIsReplace) {
            order.quantity = order.pendingQuantity;
            order.priceTicks = order.pendingPriceTicks;
        }
        clearPending(order);
        byId.remove(order.id);
        order.id = newId;
        byId.put(newId, order);
        order.leavesQty = leavesQty;
    }

    /** Stop tracking the order and return its entry to the pool. */
    void close(final TrackedOrder order) {
        clearPending(order);
        byId.remove(order.id);
        final int last = --openCount;
        final TrackedOrder moved = open[last];
        open[order.slot] = moved;
        moved.slot = order.slot;
        // The slot past the end is left as it is: it holds an order that is still open (now also at its new slot)
        // or this one, which goes to the pool; neither is kept alive by it, and openAt never reads past openCount.
        order.leavesQty = 0L;
        if (poolSize == pool.length) {
            pool = Arrays.copyOf(pool, poolSize * 2);
        }
        pool[poolSize++] = order;
    }

    /** One working order. Mutable and pooled; exposed to agents only as {@link OpenOrder}. */
    static final class TrackedOrder implements OpenOrder {

        private ClOrdId id = new ClOrdId("unassigned");
        private String instrument = "";
        private Side side = Side.BUY;
        private int instrumentIndex;
        private long priceTicks;
        private long quantity;
        private long cumQty;
        private long leavesQty;
        private int slot;
        @Nullable private ClOrdId pendingRequestId;
        private boolean pendingIsReplace;
        private long pendingQuantity;
        private long pendingPriceTicks;
        /** Set when a cancel was sent after a reconnect to find out whether the order still exists. */
        private boolean reconciling;
        /** Set when the market has said the order is finished but the report that finished it has not arrived. */
        private boolean awaitingFinalReport;
        private long awaitingFinalReportSince;

        @Override
        public ClOrdId clOrdId() {
            return id;
        }

        @Override
        public String instrument() {
            return instrument;
        }

        @Override
        public Side side() {
            return side;
        }

        @Override
        public long priceTicks() {
            return priceTicks;
        }

        @Override
        public long quantity() {
            return quantity;
        }

        @Override
        public long cumQty() {
            return cumQty;
        }

        @Override
        public long leavesQty() {
            return leavesQty;
        }

        /** The price a replace in flight asks for, or zero if none is in flight. */
        long pendingReplacePriceTicks() {
            return pendingRequestId != null && pendingIsReplace ? pendingPriceTicks : 0L;
        }

        @Override
        public boolean hasPendingRequest() {
            return pendingRequestId != null || awaitingFinalReport;
        }

        @Override
        public boolean isFinalReportDue() {
            return (pendingRequestId != null && !pendingIsReplace) || awaitingFinalReport;
        }

        int instrumentIndex() {
            return instrumentIndex;
        }

        boolean isReconciling() {
            return reconciling;
        }

        void markReconciling() {
            this.reconciling = true;
        }

        void markAwaitingFinalReport(final long nowNanos) {
            if (!awaitingFinalReport) {
                this.awaitingFinalReport = true;
                this.awaitingFinalReportSince = nowNanos;
            }
        }

        /** Whether the order has been awaiting its final report for at least {@code patienceNanos}. */
        boolean isStranded(final long nowNanos, final long patienceNanos) {
            return awaitingFinalReport && nowNanos - awaitingFinalReportSince >= patienceNanos;
        }

        void fill(final long newCumQty, final long newLeavesQty) {
            this.cumQty = newCumQty;
            this.leavesQty = newLeavesQty;
        }

        void acknowledge(final long newLeavesQty) {
            this.leavesQty = newLeavesQty;
        }
    }
}

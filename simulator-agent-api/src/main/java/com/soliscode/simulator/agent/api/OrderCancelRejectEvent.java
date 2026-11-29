/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * The market refused a cancel or cancel-replace request. Must-deliver —
 * an agent that misses the reject believes its order is gone or
 * amended when it is still working unchanged.
 *
 * <p>Maps the FIX 4.4 {@code OrderCancelReject} (35=9). The order named
 * by {@code origClOrdId} continues under its pre-request terms.
 *
 * @param deliveredAt  simulated time the event was enqueued
 * @param clOrdId      the {@link ClOrdId} the connector returned from
 *                     the rejected {@code cancel} / {@code replace} call
 * @param origClOrdId  the order the request targeted; null only if the
 *                     market omitted it
 * @param responseTo   which kind of request was rejected
 * @param rejectReason FIX {@code CxlRejReason} (tag 102), or {@link
 *                     #NO_REASON} if the market sent none
 * @param text         optional FIX tag-58 free-form text
 */
public record OrderCancelRejectEvent(
        long deliveredAt,
        ClOrdId clOrdId,
        @Nullable ClOrdId origClOrdId,
        ResponseTo responseTo,
        int rejectReason,
        @Nullable String text
) implements Event {

    /** {@code rejectReason} value when the market supplied no {@code CxlRejReason}. */
    public static final int NO_REASON = -1;

    /**
     * Checks the request's id and kind are present.
     *
     * @param deliveredAt  simulated time the event was enqueued
     * @param clOrdId      the {@link ClOrdId} the connector returned from the rejected {@code cancel} / {@code
     *   replace} call
     * @param origClOrdId  the order the request targeted; null only if the market omitted it
     * @param responseTo   which kind of request was rejected
     * @param rejectReason FIX {@code CxlRejReason} (tag 102), or {@link #NO_REASON} if the market sent none
     * @param text         optional FIX tag-58 free-form text
     */
    public OrderCancelRejectEvent {
        Objects.requireNonNull(clOrdId, "clOrdId");
        Objects.requireNonNull(responseTo, "responseTo");
    }

    @Override
    public boolean isMustDeliver() {
        return true;
    }

    /** FIX 4.4 {@code CxlRejResponseTo} (tag 434). */
    public enum ResponseTo {
        /** The rejected request was an {@code OrderCancelRequest}. */
        CANCEL('1'),
        /** The rejected request was an {@code OrderCancelReplaceRequest}. */
        REPLACE('2');

        private final char wireValue;

        ResponseTo(final char wireValueArg) {
            this.wireValue = wireValueArg;
        }

        /**
         * The value's character on the wire.
         *
         * @return tag 434's value for this kind
         */
        public char wireValue() {
            return wireValue;
        }

        /**
         * The kind a tag-434 value names.
         *
         * @param c the value on the wire
         * @return the kind
         * @throws IllegalArgumentException if the value is not one FIX 4.4 defines
         */
        public static ResponseTo fromWire(final char c) {
            for (final ResponseTo r : values()) {
                if (r.wireValue == c) {
                    return r;
                }
            }
            throw new IllegalArgumentException("Unknown CxlRejResponseTo wire value: " + c);
        }
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.time.Instant;

import org.jspecify.annotations.Nullable;

/**
 * A FIX {@code QuoteStatusReport} (35=AI) (T-0087). To a dealer it is
 * about one of its quotes; to a requester, about a quote it was shown
 * when {@link #quote()} names one, and otherwise about the request.
 * FIX 4.4 requires the quote's id; the market project's venue leaves it
 * off to speak of a whole request, and the connector reads such a report
 * leniently (F-003 R-23, soliscode/soliscode-market#351).
 *
 * @param deliveredAt simulated time the event was enqueued
 * @param request     the request's id, if sent
 * @param quote       the quote's id, if sent
 * @param instrument  the instrument's symbol, if sent
 * @param status      {@code QuoteStatus} (297) by name
 * @param statusCode  {@code QuoteStatus} as sent
 * @param text        tag 58, if sent
 * @param statusRequest   tag 649, when the report answers the agent's {@code QuoteStatusRequest}
 *                        (T-0131, F-003 R-24); null on a report sent unasked
 * @param bidPriceTicks   tag 132 in ticks, or {@link RfqEvent#NO_PRICE}
 * @param bidSize         tag 134, or 0
 * @param offerPriceTicks tag 133 in ticks, or {@link RfqEvent#NO_PRICE}
 * @param offerSize       tag 135, or 0
 * @param tradeable       tag 537 absent or 1
 * @param validUntil      tag 62 on the market's clock, or null
 * @param responseId      tag 693, the {@code QuoteRespID} of the counter the report is about (T-0121, F-003 R-29);
 *                        null if not sent
 */
public record QuoteStatusEvent(
        long deliveredAt,
        @Nullable QuoteReqId request,
        @Nullable QuoteId quote,
        @Nullable String instrument,
        Status status,
        int statusCode,
        @Nullable String text,
        @Nullable QuoteStatusReqId statusRequest,
        long bidPriceTicks,
        long bidSize,
        long offerPriceTicks,
        long offerSize,
        boolean tradeable,
        @Nullable Instant validUntil,
        @Nullable String responseId
) implements RfqEvent {

    /**
     * A report sent unasked, with no prices (T-0087's fields).
     *
     * @param deliveredAtArg   simulated time the event was enqueued
     * @param requestArg       the request's id, if sent
     * @param quoteArg         the quote's id, if sent
     * @param instrumentArg    the instrument's symbol, if sent
     * @param statusArg        {@code QuoteStatus} (297) by name
     * @param statusCodeArg    {@code QuoteStatus} as sent
     * @param textArg          tag 58, if sent
     */
    public QuoteStatusEvent(final long deliveredAtArg, final @Nullable QuoteReqId requestArg,
                            final @Nullable QuoteId quoteArg, final @Nullable String instrumentArg,
                            final Status statusArg, final int statusCodeArg, final @Nullable String textArg) {
        this(deliveredAtArg, requestArg, quoteArg, instrumentArg, statusArg, statusCodeArg, textArg, null,
                NO_PRICE, 0, NO_PRICE, 0, true, null, null);
    }

    /**
     * A report about no counter (T-0131's fields).
     *
     * @param deliveredAtArg   simulated time the event was enqueued
     * @param requestArg       the request's id, if sent
     * @param quoteArg         the quote's id, if sent
     * @param instrumentArg    the instrument's symbol, if sent
     * @param statusArg        {@code QuoteStatus} (297) by name
     * @param statusCodeArg    {@code QuoteStatus} as sent
     * @param textArg          tag 58, if sent
     * @param statusRequestArg tag 649, when the report answers the agent's {@code QuoteStatusRequest}; else null
     * @param bidPriceTicksArg   tag 132 in ticks, or {@link RfqEvent#NO_PRICE}
     * @param bidSizeArg         tag 134, or 0
     * @param offerPriceTicksArg tag 133 in ticks, or {@link RfqEvent#NO_PRICE}
     * @param offerSizeArg       tag 135, or 0
     * @param tradeableArg       tag 537 absent or 1
     * @param validUntilArg      tag 62 on the market's clock, or null
     */
    public QuoteStatusEvent(final long deliveredAtArg, final @Nullable QuoteReqId requestArg,
                            final @Nullable QuoteId quoteArg, final @Nullable String instrumentArg,
                            final Status statusArg, final int statusCodeArg, final @Nullable String textArg,
                            final @Nullable QuoteStatusReqId statusRequestArg, final long bidPriceTicksArg,
                            final long bidSizeArg, final long offerPriceTicksArg, final long offerSizeArg,
                            final boolean tradeableArg, final @Nullable Instant validUntilArg) {
        this(deliveredAtArg, requestArg, quoteArg, instrumentArg, statusArg, statusCodeArg, textArg,
                statusRequestArg, bidPriceTicksArg, bidSizeArg, offerPriceTicksArg, offerSizeArg, tradeableArg,
                validUntilArg, null);
    }

    /**
     * Whether the report carries a price on either side.
     *
     * @return true if the bid or the offer is not {@link RfqEvent#NO_PRICE}
     */
    public boolean hasPrice() {
        return bidPriceTicks != NO_PRICE || offerPriceTicks != NO_PRICE;
    }

    /** FIX 4.4's {@code QuoteStatus} values the simulator acts on; any other is {@link #OTHER}. */
    public enum Status {
        /** Accepted (0). */
        ACCEPTED(0),
        /** Canceled for symbol (1). */
        CANCELED_FOR_SYMBOL(1),
        /** Canceled all (4). */
        CANCELED_ALL(4),
        /** Rejected (5). */
        REJECTED(5),
        /** Removed from market (6). */
        REMOVED_FROM_MARKET(6),
        /** Expired (7). */
        EXPIRED(7),
        /** Quote not found (9). */
        QUOTE_NOT_FOUND(9),
        /** Pass (11). */
        PASS(11),
        /** A value not listed here. */
        OTHER(-1);

        private final int code;

        Status(final int codeArg) {
            this.code = codeArg;
        }

        /**
         * The value of 297.
         *
         * @return the code on the wire; -1 for {@link #OTHER}
         */
        public int code() {
            return code;
        }

        /**
         * The status a 297 value names, or {@link #OTHER}.
         *
         * @param value the value on the wire
         * @return the status
         */
        public static Status fromWire(final int value) {
            for (final Status status : values()) {
                if (status.code == value && status != OTHER) {
                    return status;
                }
            }
            return OTHER;
        }
    }
}

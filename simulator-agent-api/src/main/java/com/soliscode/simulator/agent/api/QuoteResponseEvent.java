/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * What a dealer is told of a request's end, a FIX {@code QuoteResponse}
 * (35=AJ) (T-0087): traded elsewhere, expired, passed. FIX 4.4's {@code
 * QuoteResponse} names the dealer's quote, not the request: {@link
 * #quote()} is null when the dealer had none.
 *
 * @param deliveredAt  simulated time the event was enqueued
 * @param quote        the dealer's quote, if it had one
 * @param instrument   the instrument's symbol, if sent
 * @param responseType {@code QuoteRespType} (694) by name
 * @param responseCode {@code QuoteRespType} as sent
 * @param priceTicks   tag 44 in ticks, if sent; {@link RfqEvent#NO_PRICE} otherwise
 * @param text         tag 58, if sent
 * @param side         tag 54, buy or sell, if sent: on a counter, the side the requester would trade (T-0121,
 *                     F-003 R-29)
 * @param quantity     tag 38, a whole number, if sent; 0 otherwise
 * @param responseId   tag 693, the market's {@code QuoteRespID}, if sent: a counter's, which a re-quote names
 */
public record QuoteResponseEvent(
        long deliveredAt,
        @Nullable QuoteId quote,
        @Nullable String instrument,
        ResponseType responseType,
        int responseCode,
        long priceTicks,
        @Nullable String text,
        @Nullable Side side,
        long quantity,
        @Nullable String responseId
) implements RfqEvent {

    /**
     * Checks the response type is present.
     *
     * @param deliveredAt  simulated time the event was enqueued
     * @param quote        the dealer's quote, if it had one
     * @param instrument   the instrument's symbol, if sent
     * @param responseType {@code QuoteRespType} (694) by name
     * @param responseCode {@code QuoteRespType} as sent
     * @param priceTicks   tag 44 in ticks, if sent; {@link RfqEvent#NO_PRICE} otherwise
     * @param text         tag 58, if sent
     * @param side         tag 54, buy or sell, if sent: on a counter, the side the requester would trade (T-0121,
     *   F-003 R-29)
     * @param quantity     tag 38, a whole number, if sent; 0 otherwise
     * @param responseId   tag 693, the market's {@code QuoteRespID}, if sent: a counter's, which a re-quote names
     */
    public QuoteResponseEvent {
        Objects.requireNonNull(responseType, "responseType");
    }

    /**
     * A response without a counter's fields (T-0087's).
     *
     * @param deliveredAtArg  simulated time the event was enqueued
     * @param quoteArg        the dealer's quote, if it had one
     * @param instrumentArg   the instrument's symbol, if sent
     * @param responseTypeArg {@code QuoteRespType} (694) by name
     * @param responseCodeArg {@code QuoteRespType} as sent
     * @param priceTicksArg   tag 44 in ticks, if sent; {@link RfqEvent#NO_PRICE} otherwise
     * @param textArg         tag 58, if sent
     */
    public QuoteResponseEvent(final long deliveredAtArg, final @Nullable QuoteId quoteArg,
                              final @Nullable String instrumentArg, final ResponseType responseTypeArg,
                              final int responseCodeArg, final long priceTicksArg, final @Nullable String textArg) {
        this(deliveredAtArg, quoteArg, instrumentArg, responseTypeArg, responseCodeArg, priceTicksArg, textArg, null,
                0L, null);
    }

    /** FIX 4.4's {@code QuoteRespType} values; any other is {@link #OTHER}. */
    public enum ResponseType {
        /** Hit/Lift (1): the requester took the quote. */
        HIT_LIFT(1),
        /** Counter (2): the requester countered at its own price. */
        COUNTER(2),
        /** Expired (3): the request or the quote ran out of time. */
        EXPIRED(3),
        /** Cover (4). */
        COVER(4),
        /** Done away (5): the requester traded with another dealer. */
        DONE_AWAY(5),
        /** Pass (6): the requester declined. */
        PASS(6),
        /** A value FIX 4.4 does not define. */
        OTHER(-1);

        private final int code;

        ResponseType(final int codeArg) {
            this.code = codeArg;
        }

        /**
         * The value of 694.
         *
         * @return the code on the wire; -1 for {@link #OTHER}
         */
        public int code() {
            return code;
        }

        /**
         * The type a 694 value names, or {@link #OTHER}.
         *
         * @param value the value on the wire
         * @return the type
         */
        public static ResponseType fromWire(final int value) {
            for (final ResponseType type : values()) {
                if (type.code == value && type != OTHER) {
                    return type;
                }
            }
            return OTHER;
        }
    }
}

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
 */
public record QuoteResponseEvent(
        long deliveredAt,
        @Nullable QuoteId quote,
        @Nullable String instrument,
        ResponseType responseType,
        int responseCode,
        long priceTicks,
        @Nullable String text
) implements RfqEvent {

    public QuoteResponseEvent {
        Objects.requireNonNull(responseType, "responseType");
    }

    /** FIX 4.4's {@code QuoteRespType} values; any other is {@link #OTHER}. */
    public enum ResponseType {
        HIT_LIFT(1),
        COUNTER(2),
        EXPIRED(3),
        COVER(4),
        DONE_AWAY(5),
        PASS(6),
        OTHER(-1);

        private final int code;

        ResponseType(final int codeArg) {
            this.code = codeArg;
        }

        /** The value of 694. */
        public int code() {
            return code;
        }

        /** The type a 694 value names, or {@link #OTHER}. */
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

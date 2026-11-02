package com.soliscode.simulator.agent.api;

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
 */
public record QuoteStatusEvent(
        long deliveredAt,
        @Nullable QuoteReqId request,
        @Nullable QuoteId quote,
        @Nullable String instrument,
        Status status,
        int statusCode,
        @Nullable String text
) implements RfqEvent {

    /** FIX 4.4's {@code QuoteStatus} values the simulator acts on; any other is {@link #OTHER}. */
    public enum Status {
        ACCEPTED(0),
        CANCELED_FOR_SYMBOL(1),
        CANCELED_ALL(4),
        REJECTED(5),
        REMOVED_FROM_MARKET(6),
        EXPIRED(7),
        QUOTE_NOT_FOUND(9),
        OTHER(-1);

        private final int code;

        Status(final int codeArg) {
            this.code = codeArg;
        }

        /** The value of 297. */
        public int code() {
            return code;
        }

        /** The status a 297 value names, or {@link #OTHER}. */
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

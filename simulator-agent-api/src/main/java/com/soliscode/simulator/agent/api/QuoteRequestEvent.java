package com.soliscode.simulator.agent.api;

import java.time.Instant;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * An invitation to quote: a requester's request, passed to the dealer by
 * the market as a FIX {@code QuoteRequest} (35=R) under the market's own
 * id (T-0087). A dealer answers by {@link MarketConnector#sendQuote}
 * naming {@link #request()}, or declines it.
 *
 * @param deliveredAt simulated time the event was enqueued
 * @param request     the market's id of the request
 * @param instrument  the instrument's symbol
 * @param side        the requester's side; null for a two-way request
 * @param quantity    the size asked for; 0 where the market hides it
 * @param tradeable   whether firm quotes are asked for ({@code QuoteType} absent or 1)
 * @param expireTime  when quoting closes, on the market's clock; null if not sent
 */
public record QuoteRequestEvent(
        long deliveredAt,
        QuoteReqId request,
        String instrument,
        @Nullable Side side,
        long quantity,
        boolean tradeable,
        @Nullable Instant expireTime
) implements RfqEvent {

    public QuoteRequestEvent {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(instrument, "instrument");
        if (quantity < 0) {
            throw new IllegalArgumentException("quantity must not be negative, was: " + quantity);
        }
    }
}

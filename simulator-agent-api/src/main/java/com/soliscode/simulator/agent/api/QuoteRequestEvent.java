/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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
 * <p>An invitation of several lines (a {@code NoRelatedSym} entry each)
 * is delivered as one event a line, in order, each under the message's
 * {@code QuoteReqID}; {@link #list()} ties a list's lines together when
 * the market sends the whole list in one message (T-0119, F-003 R-26).
 *
 * @param deliveredAt simulated time the event was enqueued
 * @param request     the market's id of the request
 * @param instrument  the instrument's symbol
 * @param side        the requester's side; null for a two-way request
 * @param quantity    the size asked for; 0 where the market hides it
 * @param tradeable   whether firm quotes are asked for ({@code QuoteType} absent or 1)
 * @param expireTime  when quoting closes, on the market's clock; null if not sent
 * @param list        the list the line is on: the {@code QuoteReqID} of a message of two entries or more; null
 *                    for an invitation of one entry ({@code RFQReqID}, 644, is not read: F-003 R-26)
 * @param windowNanos the time left until {@code expireTime}, read on the market's clock as the message
 *                    arrived, at least 0; {@link RfqEvent#NO_WINDOW} without one (T-0129, F-003 R-31)
 */
public record QuoteRequestEvent(
        long deliveredAt,
        QuoteReqId request,
        String instrument,
        @Nullable Side side,
        long quantity,
        boolean tradeable,
        @Nullable Instant expireTime,
        @Nullable String list,
        long windowNanos
) implements RfqEvent {

    /**
     * Checks the invitation is complete and its quantity and window are not negative.
     *
     * @param deliveredAt simulated time the event was enqueued
     * @param request     the market's id of the request
     * @param instrument  the instrument's symbol
     * @param side        the requester's side; null for a two-way request
     * @param quantity    the size asked for; 0 where the market hides it
     * @param tradeable   whether firm quotes are asked for ({@code QuoteType} absent or 1)
     * @param expireTime  when quoting closes, on the market's clock; null if not sent
     * @param list        the list the line is on: the {@code QuoteReqID} of a message of two entries or more; null
     *   for an invitation of one entry ({@code RFQReqID}, 644, is not read: F-003 R-26)
     * @param windowNanos the time left until {@code expireTime}, read on the market's clock as the message arrived,
     *   at least 0; {@link RfqEvent#NO_WINDOW} without one (T-0129, F-003 R-31)
     * @throws IllegalArgumentException if the quantity, or a window other than {@link RfqEvent#NO_WINDOW}, is
     *   negative
     */
    public QuoteRequestEvent {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(instrument, "instrument");
        if (quantity < 0) {
            throw new IllegalArgumentException("quantity must not be negative, was: " + quantity);
        }
        if (windowNanos < 0L && windowNanos != NO_WINDOW) {
            throw new IllegalArgumentException("windowNanos must not be negative, was: " + windowNanos);
        }
    }

    /**
     * An invitation with no window read (T-0119's fields).
     *
     * @param deliveredAtArg simulated time the event was enqueued
     * @param requestArg     the market's id of the request
     * @param instrumentArg  the instrument's symbol
     * @param sideArg        the requester's side; null for a two-way request
     * @param quantityArg    the size asked for; 0 where the market hides it
     * @param tradeableArg   whether firm quotes are asked for
     * @param expireTimeArg  when quoting closes, on the market's clock; null if not sent
     * @param listArg        the list the line is on; null for an invitation of one entry
     */
    public QuoteRequestEvent(final long deliveredAtArg, final QuoteReqId requestArg, final String instrumentArg,
                             final @Nullable Side sideArg, final long quantityArg, final boolean tradeableArg,
                             final @Nullable Instant expireTimeArg, final @Nullable String listArg) {
        this(deliveredAtArg, requestArg, instrumentArg, sideArg, quantityArg, tradeableArg, expireTimeArg, listArg,
                NO_WINDOW);
    }

    /**
     * An invitation that is no list's line (T-0087's fields).
     *
     * @param deliveredAtArg simulated time the event was enqueued
     * @param requestArg     the market's id of the request
     * @param instrumentArg  the instrument's symbol
     * @param sideArg        the requester's side; null for a two-way request
     * @param quantityArg    the size asked for; 0 where the market hides it
     * @param tradeableArg   whether firm quotes are asked for
     * @param expireTimeArg  when quoting closes, on the market's clock; null if not sent
     */
    public QuoteRequestEvent(final long deliveredAtArg, final QuoteReqId requestArg, final String instrumentArg,
                             final @Nullable Side sideArg, final long quantityArg, final boolean tradeableArg,
                             final @Nullable Instant expireTimeArg) {
        this(deliveredAtArg, requestArg, instrumentArg, sideArg, quantityArg, tradeableArg, expireTimeArg, null);
    }
}

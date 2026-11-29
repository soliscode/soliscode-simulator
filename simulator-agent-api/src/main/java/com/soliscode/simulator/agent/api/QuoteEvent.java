/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.time.Instant;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * A dealer's quote shown to the requester, as a FIX {@code Quote} (35=S)
 * under the market's id (T-0087). The requester accepts it, or passes
 * on it, by {@link #quote()}.
 *
 * @param deliveredAt     simulated time the event was enqueued
 * @param request         the requester's id of the request
 * @param quote           the market's id of the quote
 * @param instrument      the instrument's symbol
 * @param bidPriceTicks   the bid, in ticks; {@link RfqEvent#NO_PRICE} if none
 * @param bidSize         the bid's size; 0 if none
 * @param offerPriceTicks the offer, in ticks; {@link RfqEvent#NO_PRICE} if none
 * @param offerSize       the offer's size; 0 if none
 * @param tradeable       whether it can be accepted ({@code QuoteType} absent or 1)
 * @param validUntil      when it expires, on the market's clock; null if not sent
 * @param dealer          the dealer's party id, the {@code PartyID} the market gave with {@code PartyRole} 35
 *                        (T-0122, F-003 R-27); null if the market named none
 * @param counter         tag 693, the {@code QuoteRespID} a re-quote carries: the requester's own counter it
 *                        answers (T-0121, F-003 R-29); null on any other quote
 */
public record QuoteEvent(
        long deliveredAt,
        QuoteReqId request,
        QuoteId quote,
        String instrument,
        long bidPriceTicks,
        long bidSize,
        long offerPriceTicks,
        long offerSize,
        boolean tradeable,
        @Nullable Instant validUntil,
        @Nullable String dealer,
        @Nullable String counter
) implements RfqEvent {

    /**
     * Checks the ids and the instrument are present.
     *
     * @param deliveredAt     simulated time the event was enqueued
     * @param request         the requester's id of the request
     * @param quote           the market's id of the quote
     * @param instrument      the instrument's symbol
     * @param bidPriceTicks   the bid, in ticks; {@link RfqEvent#NO_PRICE} if none
     * @param bidSize         the bid's size; 0 if none
     * @param offerPriceTicks the offer, in ticks; {@link RfqEvent#NO_PRICE} if none
     * @param offerSize       the offer's size; 0 if none
     * @param tradeable       whether it can be accepted ({@code QuoteType} absent or 1)
     * @param validUntil      when it expires, on the market's clock; null if not sent
     * @param dealer          the dealer's party id, the {@code PartyID} the market gave with {@code PartyRole} 35
     *   (T-0122, F-003 R-27); null if the market named none
     * @param counter         tag 693, the {@code QuoteRespID} a re-quote carries: the requester's own counter it
     *   answers (T-0121, F-003 R-29); null on any other quote
     */
    public QuoteEvent {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(quote, "quote");
        Objects.requireNonNull(instrument, "instrument");
    }

    /**
     * A quote that answers no counter (T-0122's fields).
     *
     * @param deliveredAtArg     simulated time the event was enqueued
     * @param requestArg         the requester's id of the request
     * @param quoteArg           the market's id of the quote
     * @param instrumentArg      the instrument's symbol
     * @param bidPriceTicksArg   the bid, in ticks; {@link RfqEvent#NO_PRICE} if none
     * @param bidSizeArg         the bid's size; 0 if none
     * @param offerPriceTicksArg the offer, in ticks; {@link RfqEvent#NO_PRICE} if none
     * @param offerSizeArg       the offer's size; 0 if none
     * @param tradeableArg       whether it can be accepted
     * @param validUntilArg      when it expires, on the market's clock; null if not sent
     * @param dealerArg          the dealer's party id; null if the market named none
     */
    public QuoteEvent(final long deliveredAtArg, final QuoteReqId requestArg, final QuoteId quoteArg,
                      final String instrumentArg, final long bidPriceTicksArg, final long bidSizeArg,
                      final long offerPriceTicksArg, final long offerSizeArg, final boolean tradeableArg,
                      final @Nullable Instant validUntilArg, final @Nullable String dealerArg) {
        this(deliveredAtArg, requestArg, quoteArg, instrumentArg, bidPriceTicksArg, bidSizeArg, offerPriceTicksArg,
                offerSizeArg, tradeableArg, validUntilArg, dealerArg, null);
    }

    /**
     * A quote whose dealer the market did not name.
     *
     * @param deliveredAtArg     simulated time the event was enqueued
     * @param requestArg         the requester's id of the request
     * @param quoteArg           the market's id of the quote
     * @param instrumentArg      the instrument's symbol
     * @param bidPriceTicksArg   the bid, in ticks; {@link RfqEvent#NO_PRICE} if none
     * @param bidSizeArg         the bid's size; 0 if none
     * @param offerPriceTicksArg the offer, in ticks; {@link RfqEvent#NO_PRICE} if none
     * @param offerSizeArg       the offer's size; 0 if none
     * @param tradeableArg       whether it can be accepted
     * @param validUntilArg      when it expires, on the market's clock; null if not sent
     */
    public QuoteEvent(final long deliveredAtArg, final QuoteReqId requestArg, final QuoteId quoteArg,
                      final String instrumentArg, final long bidPriceTicksArg, final long bidSizeArg,
                      final long offerPriceTicksArg, final long offerSizeArg, final boolean tradeableArg,
                      final @Nullable Instant validUntilArg) {
        this(deliveredAtArg, requestArg, quoteArg, instrumentArg, bidPriceTicksArg, bidSizeArg, offerPriceTicksArg,
                offerSizeArg, tradeableArg, validUntilArg, null, null);
    }

    /**
     * The price a requester on {@code side} can trade at: the offer to a buyer, the bid to a seller.
     *
     * @param side the requester's side
     * @return the offer for {@link Side#BUY}, otherwise the bid, in ticks
     */
    public long priceFor(final Side side) {
        return side == Side.BUY ? offerPriceTicks : bidPriceTicks;
    }
}

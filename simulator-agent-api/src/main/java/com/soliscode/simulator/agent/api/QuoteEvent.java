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
        @Nullable Instant validUntil
) implements RfqEvent {

    public QuoteEvent {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(quote, "quote");
        Objects.requireNonNull(instrument, "instrument");
    }

    /** The price a requester on {@code side} can trade at: the offer to a buyer, the bid to a seller. */
    public long priceFor(final Side side) {
        return side == Side.BUY ? offerPriceTicks : bidPriceTicks;
    }
}

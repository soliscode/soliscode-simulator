package com.soliscode.simulator.agent.api;

import java.util.Objects;

/**
 * A requester's acceptance of a quote shown, sent by {@link
 * MarketConnector#acceptQuote} as a FIX {@code QuoteResponse} (35=AJ,
 * {@code QuoteRespType} 1, Hit/Lift) naming the market's quote (T-0087).
 * FIX 4.4's {@code QuoteResponse} names the quote, not the request.
 *
 * @param quote      the market's id of the quote shown
 * @param instrument the instrument's symbol
 * @param side       the requester's side
 * @param quantity   positive
 */
public record QuoteAcceptance(QuoteId quote, String instrument, Side side, long quantity) {

    public QuoteAcceptance {
        Objects.requireNonNull(quote, "quote");
        Objects.requireNonNull(instrument, "instrument");
        RfqSides.requireBuyOrSell(side, "side");
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive, was: " + quantity);
        }
    }
}

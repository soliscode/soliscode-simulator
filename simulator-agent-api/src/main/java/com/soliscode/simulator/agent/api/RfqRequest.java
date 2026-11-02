package com.soliscode.simulator.agent.api;

import java.util.Objects;

/**
 * A request for quotes, sent by {@link MarketConnector#requestQuote} as
 * a FIX {@code QuoteRequest} (35=R): one instrument, the requester's
 * side, and a whole quantity (T-0087). One-way only.
 *
 * @param instrument the instrument's symbol
 * @param side       {@link Side#BUY} or {@link Side#SELL}, the requester's side
 * @param quantity   positive
 */
public record RfqRequest(String instrument, Side side, long quantity) {

    public RfqRequest {
        Objects.requireNonNull(instrument, "instrument");
        RfqSides.requireBuyOrSell(side, "side");
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive, was: " + quantity);
        }
    }
}

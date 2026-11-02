package com.soliscode.simulator.agent.api;

import java.util.Objects;

/**
 * A dealer's quote answering an invitation, sent by {@link
 * MarketConnector#sendQuote} as a FIX {@code Quote} (35=S) (T-0087): an
 * offer to a requester that buys, a bid to one that sells. Sent again
 * for the same request, it is a revision.
 *
 * @param request       the market's id of the request, from the invitation
 * @param instrument    the instrument's symbol
 * @param requesterSide the requester's side, {@link Side#BUY} or {@link Side#SELL}
 * @param priceTicks    the price, in whole ticks; positive
 * @param quantity      the size quoted; positive
 */
public record DealerQuote(QuoteReqId request, String instrument, Side requesterSide, long priceTicks,
                          long quantity) {

    public DealerQuote {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(instrument, "instrument");
        RfqSides.requireBuyOrSell(requesterSide, "requesterSide");
        if (priceTicks <= 0) {
            throw new IllegalArgumentException("priceTicks must be positive, was: " + priceTicks);
        }
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive, was: " + quantity);
        }
    }
}

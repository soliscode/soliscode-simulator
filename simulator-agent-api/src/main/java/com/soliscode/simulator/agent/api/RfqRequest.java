package com.soliscode.simulator.agent.api;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A request for quotes, sent by {@link MarketConnector#requestQuote} as
 * a FIX {@code QuoteRequest} (35=R): one instrument, the requester's
 * side, and a whole quantity (T-0087). One-way only.
 *
 * <p>It may name the dealers it asks (T-0122, F-003 R-27), each by the
 * id the market knows its firm by, sent as FIX 4.4's {@code Parties}
 * with {@code PartyRole} 35; none asks whom the market asks.
 *
 * @param instrument the instrument's symbol
 * @param side       {@link Side#BUY} or {@link Side#SELL}, the requester's side
 * @param quantity   positive
 * @param dealers    the party ids of the dealers to ask, in order, none repeated or blank; empty for none
 */
public record RfqRequest(String instrument, Side side, long quantity, List<String> dealers) {

    public RfqRequest {
        Objects.requireNonNull(instrument, "instrument");
        RfqSides.requireBuyOrSell(side, "side");
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive, was: " + quantity);
        }
        dealers = List.copyOf(dealers);
        final Set<String> seen = new HashSet<>();
        for (final String dealer : dealers) {
            if (dealer.isBlank()) {
                throw new IllegalArgumentException("a dealer's party id must not be blank");
            }
            if (!seen.add(dealer)) {
                throw new IllegalArgumentException("dealer " + dealer + " is named twice");
            }
        }
    }

    /** A request that names no dealer. */
    public RfqRequest(final String instrumentArg, final Side sideArg, final long quantityArg) {
        this(instrumentArg, sideArg, quantityArg, List.of());
    }
}

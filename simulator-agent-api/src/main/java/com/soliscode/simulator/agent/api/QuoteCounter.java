/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.Objects;

/**
 * A requester's counter to a quote shown, sent by {@link
 * MarketConnector#counterQuote} as a FIX {@code QuoteResponse} (35=AJ,
 * {@code QuoteRespType} 2, Counter) naming the market's quote, at the
 * requester's own price (T-0121, F-003 R-29).
 *
 * @param quote      the market's id of the quote shown
 * @param instrument the instrument's symbol
 * @param side       the requester's side, the one the counter would trade
 * @param quantity   the size the counter is for; positive
 * @param priceTicks the counter's price, in whole ticks; at least 1
 */
public record QuoteCounter(QuoteId quote, String instrument, Side side, long quantity, long priceTicks) {

    /**
     * Checks the counter is complete and its side, size and price are valid.
     *
     * @param quote      the market's id of the quote shown
     * @param instrument the instrument's symbol
     * @param side       the requester's side, the one the counter would trade
     * @param quantity   the size the counter is for; positive
     * @param priceTicks the counter's price, in whole ticks; at least 1
     * @throws IllegalArgumentException if the side is not buy or sell, or the size or price is not positive
     */
    public QuoteCounter {
        Objects.requireNonNull(quote, "quote");
        Objects.requireNonNull(instrument, "instrument");
        RfqSides.requireBuyOrSell(side, "side");
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive, was: " + quantity);
        }
        if (priceTicks <= 0) {
            throw new IllegalArgumentException("priceTicks must be positive, was: " + priceTicks);
        }
    }
}

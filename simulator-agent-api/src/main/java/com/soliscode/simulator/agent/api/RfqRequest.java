/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/**
 * A request for quotes, sent by {@link MarketConnector#requestQuote} as
 * a FIX {@code QuoteRequest} (35=R): one instrument, the requester's
 * side, and a whole quantity (T-0087).
 *
 * <p>It may name the dealers it asks (T-0122, F-003 R-27), each by the
 * id the market knows its firm by, sent as FIX 4.4's {@code Parties}
 * with {@code PartyRole} 35; none asks whom the market asks.
 *
 * <p>Without a side it is a two-way request (T-0124, F-003 R-28): the
 * dealers quote both a bid and an offer, and the requester names its side
 * when it accepts. FIX 4.4 sends it with no {@code Side}.
 *
 * <p>It may give the dealers a window to answer in (T-0129, F-003 R-31),
 * sent as {@code ExpireTime}: its {@code TransactTime} plus the window, on
 * the market's clock.
 *
 * @param instrument the instrument's symbol
 * @param side       {@link Side#BUY} or {@link Side#SELL}, the requester's side; null for a two-way request
 * @param quantity   positive
 * @param dealers    the party ids of the dealers to ask, in order, none repeated or blank; empty for none
 * @param windowNanos how long the dealers have to answer, in nanoseconds; 0 for none, the market's own window
 */
public record RfqRequest(String instrument, @Nullable Side side, long quantity, List<String> dealers,
                         long windowNanos) {

    /**
     * Checks the request is complete and valid, and copies the dealers.
     *
     * @param instrument the instrument's symbol
     * @param side       {@link Side#BUY} or {@link Side#SELL}, the requester's side; null for a two-way request
     * @param quantity   positive
     * @param dealers    the party ids of the dealers to ask, in order, none repeated or blank; empty for none
     * @param windowNanos how long the dealers have to answer, in nanoseconds; 0 for none, the market's own window
     * @throws IllegalArgumentException if the side is given and is not buy or sell, the quantity is not positive, a
     *   dealer is blank or named twice, or the window is negative
     */
    public RfqRequest {
        Objects.requireNonNull(instrument, "instrument");
        if (side != null) {
            RfqSides.requireBuyOrSell(side, "side");
        }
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
        if (windowNanos < 0L) {
            throw new IllegalArgumentException("windowNanos must not be negative, was: " + windowNanos);
        }
    }

    /**
     * A request with no window of its own.
     *
     * @param instrumentArg the instrument's symbol
     * @param sideArg       the requester's side; null for a two-way request
     * @param quantityArg   positive
     * @param dealersArg    the party ids of the dealers to ask; empty for none
     */
    public RfqRequest(final String instrumentArg, final @Nullable Side sideArg, final long quantityArg,
                      final List<String> dealersArg) {
        this(instrumentArg, sideArg, quantityArg, dealersArg, 0L);
    }

    /**
     * A request that names no dealer.
     *
     * @param instrumentArg the instrument's symbol
     * @param sideArg       the requester's side; null for a two-way request
     * @param quantityArg   positive
     */
    public RfqRequest(final String instrumentArg, final @Nullable Side sideArg, final long quantityArg) {
        this(instrumentArg, sideArg, quantityArg, List.of());
    }

    /**
     * A two-way request: no side (T-0124).
     *
     * @param instrument the instrument's symbol
     * @param quantity   positive
     * @param dealers    the party ids of the dealers to ask; empty for none
     * @return the request, with no window of its own
     */
    public static RfqRequest twoWay(final String instrument, final long quantity, final List<String> dealers) {
        return new RfqRequest(instrument, null, quantity, dealers);
    }

    /**
     * The same request with the window {@code nanos} (T-0129); 0 for none.
     *
     * @param nanos the window, in nanoseconds
     * @return a copy with that window
     */
    public RfqRequest withWindow(final long nanos) {
        return new RfqRequest(instrument, side, quantity, dealers, nanos);
    }

    /**
     * Whether it asks for both sides.
     *
     * @return true if it has no side
     */
    public boolean twoWay() {
        return side == null;
    }
}

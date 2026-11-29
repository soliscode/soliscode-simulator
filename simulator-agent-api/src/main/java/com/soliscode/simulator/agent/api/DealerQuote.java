/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * A dealer's quote answering an invitation, sent by {@link
 * MarketConnector#sendQuote} as a FIX {@code Quote} (35=S) (T-0087): an
 * offer to a requester that buys, a bid to one that sells. Sent again
 * for the same request, it is a revision.
 *
 * <p>A two-way quote (T-0124, F-003 R-28), answering a request without a
 * side, has no requester side and both prices, the bid below the offer,
 * for one size.
 *
 * <p>A re-quote answering a requester's counter (T-0121, F-003 R-29)
 * names the counter: it is sent with {@code QuoteType} 3 and the
 * counter's {@code QuoteRespID}.
 *
 * <p>It may say how long it is good (T-0129, F-003 R-31), sent as {@code
 * ValidUntilTime}: its {@code TransactTime} plus the life, on the market's
 * clock.
 *
 * @param request         the market's id of the request, from the invitation
 * @param instrument      the instrument's symbol
 * @param requesterSide   the requester's side, {@link Side#BUY} or {@link Side#SELL}; null for a two-way quote
 * @param bidPriceTicks   the bid, in whole ticks, at least 1; {@link RfqEvent#NO_PRICE} on a quote to a buyer
 * @param offerPriceTicks the offer, in whole ticks, at least 1; {@link RfqEvent#NO_PRICE} on a quote to a seller
 * @param quantity        the size quoted, for each side quoted; positive
 * @param counter         the market's {@code QuoteRespID} of the counter a re-quote answers; null on any other
 * @param lifeNanos       how long it is good from its sending, in nanoseconds; 0 for no {@code ValidUntilTime}
 */
public record DealerQuote(QuoteReqId request, String instrument, @Nullable Side requesterSide, long bidPriceTicks,
                          long offerPriceTicks, long quantity, @Nullable String counter, long lifeNanos) {

    /**
     * Checks the quote is complete and its prices, size, counter and life are valid.
     *
     * @param request         the market's id of the request, from the invitation
     * @param instrument      the instrument's symbol
     * @param requesterSide   the requester's side, {@link Side#BUY} or {@link Side#SELL}; null for a two-way quote
     * @param bidPriceTicks   the bid, in whole ticks, at least 1; {@link RfqEvent#NO_PRICE} on a quote to a buyer
     * @param offerPriceTicks the offer, in whole ticks, at least 1; {@link RfqEvent#NO_PRICE} on a quote to a
     *   seller
     * @param quantity        the size quoted, for each side quoted; positive
     * @param counter         the market's {@code QuoteRespID} of the counter a re-quote answers; null on any other
     * @param lifeNanos       how long it is good from its sending, in nanoseconds; 0 for no {@code ValidUntilTime}
     * @throws IllegalArgumentException if a price is missing or not positive where one is needed, a one-way quote
     *   has a price on both sides, a two-way quote's bid is not below its offer, the size is not positive, the
     *   counter is blank, or the life is negative
     */
    public DealerQuote {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(instrument, "instrument");
        if (requesterSide == null) {
            requirePrice(bidPriceTicks, "bidPriceTicks");
            requirePrice(offerPriceTicks, "offerPriceTicks");
            if (bidPriceTicks >= offerPriceTicks) {
                throw new IllegalArgumentException("a two-way quote's bid must be below its offer, were: "
                        + bidPriceTicks + " and " + offerPriceTicks);
            }
        } else {
            RfqSides.requireBuyOrSell(requesterSide, "requesterSide");
            final boolean buyer = requesterSide == Side.BUY;
            requirePrice(buyer ? offerPriceTicks : bidPriceTicks, buyer ? "offerPriceTicks" : "bidPriceTicks");
            if ((buyer ? bidPriceTicks : offerPriceTicks) != RfqEvent.NO_PRICE) {
                throw new IllegalArgumentException("a one-way quote has a price on the requester's side alone");
            }
        }
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive, was: " + quantity);
        }
        if (counter != null && counter.isBlank()) {
            throw new IllegalArgumentException("a counter's id must not be blank");
        }
        if (lifeNanos < 0L) {
            throw new IllegalArgumentException("lifeNanos must not be negative, was: " + lifeNanos);
        }
    }

    /**
     * A quote with no life of its own.
     *
     * @param requestArg         the market's id of the request, from the invitation
     * @param instrumentArg      the instrument's symbol
     * @param requesterSideArg   the requester's side; null for a two-way quote
     * @param bidPriceTicksArg   the bid, in whole ticks; {@link RfqEvent#NO_PRICE} on a quote to a buyer
     * @param offerPriceTicksArg the offer, in whole ticks; {@link RfqEvent#NO_PRICE} on a quote to a seller
     * @param quantityArg        the size quoted; positive
     * @param counterArg         the {@code QuoteRespID} of the counter a re-quote answers; null on any other
     */
    public DealerQuote(final QuoteReqId requestArg, final String instrumentArg, final @Nullable Side requesterSideArg,
                       final long bidPriceTicksArg, final long offerPriceTicksArg, final long quantityArg,
                       final @Nullable String counterArg) {
        this(requestArg, instrumentArg, requesterSideArg, bidPriceTicksArg, offerPriceTicksArg, quantityArg,
                counterArg, 0L);
    }

    /**
     * A quote that answers no counter.
     *
     * @param requestArg         the market's id of the request, from the invitation
     * @param instrumentArg      the instrument's symbol
     * @param requesterSideArg   the requester's side; null for a two-way quote
     * @param bidPriceTicksArg   the bid, in whole ticks; {@link RfqEvent#NO_PRICE} on a quote to a buyer
     * @param offerPriceTicksArg the offer, in whole ticks; {@link RfqEvent#NO_PRICE} on a quote to a seller
     * @param quantityArg        the size quoted; positive
     */
    public DealerQuote(final QuoteReqId requestArg, final String instrumentArg, final @Nullable Side requesterSideArg,
                       final long bidPriceTicksArg, final long offerPriceTicksArg, final long quantityArg) {
        this(requestArg, instrumentArg, requesterSideArg, bidPriceTicksArg, offerPriceTicksArg, quantityArg, null);
    }

    /**
     * A one-way quote: the price on the side the requester trades on.
     *
     * @param requestArg       the market's id of the request, from the invitation
     * @param instrumentArg    the instrument's symbol
     * @param requesterSideArg the requester's side, {@link Side#BUY} or {@link Side#SELL}
     * @param priceTicksArg    the offer to a buyer, the bid to a seller, in whole ticks; at least 1
     * @param quantityArg      the size quoted; positive
     */
    public DealerQuote(final QuoteReqId requestArg, final String instrumentArg, final Side requesterSideArg,
                       final long priceTicksArg, final long quantityArg) {
        this(requestArg, instrumentArg, requesterSideArg,
                requesterSideArg == Side.SELL ? priceTicksArg : RfqEvent.NO_PRICE,
                requesterSideArg == Side.SELL ? RfqEvent.NO_PRICE : priceTicksArg, quantityArg);
    }

    /**
     * A two-way quote (T-0124).
     *
     * @param request         the market's id of the request, from the invitation
     * @param instrument      the instrument's symbol
     * @param bidPriceTicks   the bid, in whole ticks; at least 1
     * @param offerPriceTicks the offer, in whole ticks; above the bid
     * @param quantity        the size quoted on each side; positive
     * @return the quote, answering no counter, with no life of its own
     */
    public static DealerQuote twoWay(final QuoteReqId request, final String instrument, final long bidPriceTicks,
                                     final long offerPriceTicks, final long quantity) {
        return new DealerQuote(request, instrument, null, bidPriceTicks, offerPriceTicks, quantity);
    }

    /**
     * The same quote as a re-quote answering the counter whose {@code QuoteRespID} is {@code counterId} (T-0121).
     *
     * @param counterId the counter's {@code QuoteRespID}
     * @return a copy naming that counter
     */
    public DealerQuote answering(final String counterId) {
        Objects.requireNonNull(counterId, "counterId");
        return new DealerQuote(request, instrument, requesterSide, bidPriceTicks, offerPriceTicks, quantity,
                counterId, lifeNanos);
    }

    /**
     * The same quote good for {@code nanos} from its sending (T-0129); 0 for no {@code ValidUntilTime}.
     *
     * @param nanos the life, in nanoseconds
     * @return a copy with that life
     */
    public DealerQuote withLife(final long nanos) {
        return new DealerQuote(request, instrument, requesterSide, bidPriceTicks, offerPriceTicks, quantity, counter,
                nanos);
    }

    /**
     * Whether it quotes both sides.
     *
     * @return true if it has no requester side
     */
    public boolean twoWay() {
        return requesterSide == null;
    }

    /**
     * A one-way quote's price, on the requester's side.
     *
     * @return the offer to a buyer, the bid to a seller, in ticks
     * @throws IllegalStateException for a two-way quote, which has two
     */
    public long priceTicks() {
        final Side side = requesterSide;
        if (side == null) {
            throw new IllegalStateException("a two-way quote has a bid and an offer");
        }
        return priceFor(side);
    }

    /**
     * The price a requester on {@code side} trades at: the offer to a buyer, the bid to a seller; may be none.
     *
     * @param side the requester's side
     * @return the price in ticks, or {@link RfqEvent#NO_PRICE}
     */
    public long priceFor(final Side side) {
        return side == Side.BUY ? offerPriceTicks : bidPriceTicks;
    }

    private static void requirePrice(final long priceTicks, final String name) {
        if (priceTicks <= 0) {
            throw new IllegalArgumentException(name + " must be positive, was: " + priceTicks);
        }
    }
}

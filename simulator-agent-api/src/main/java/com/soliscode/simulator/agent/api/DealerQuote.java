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
 * @param request         the market's id of the request, from the invitation
 * @param instrument      the instrument's symbol
 * @param requesterSide   the requester's side, {@link Side#BUY} or {@link Side#SELL}; null for a two-way quote
 * @param bidPriceTicks   the bid, in whole ticks, at least 1; {@link RfqEvent#NO_PRICE} on a quote to a buyer
 * @param offerPriceTicks the offer, in whole ticks, at least 1; {@link RfqEvent#NO_PRICE} on a quote to a seller
 * @param quantity        the size quoted, for each side quoted; positive
 */
public record DealerQuote(QuoteReqId request, String instrument, @Nullable Side requesterSide, long bidPriceTicks,
                          long offerPriceTicks, long quantity) {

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
    }

    /** A one-way quote: the price on the side the requester trades on. */
    public DealerQuote(final QuoteReqId requestArg, final String instrumentArg, final Side requesterSideArg,
                       final long priceTicksArg, final long quantityArg) {
        this(requestArg, instrumentArg, requesterSideArg,
                requesterSideArg == Side.SELL ? priceTicksArg : RfqEvent.NO_PRICE,
                requesterSideArg == Side.SELL ? RfqEvent.NO_PRICE : priceTicksArg, quantityArg);
    }

    /** A two-way quote (T-0124). */
    public static DealerQuote twoWay(final QuoteReqId request, final String instrument, final long bidPriceTicks,
                                     final long offerPriceTicks, final long quantity) {
        return new DealerQuote(request, instrument, null, bidPriceTicks, offerPriceTicks, quantity);
    }

    /** Whether it quotes both sides. */
    public boolean twoWay() {
        return requesterSide == null;
    }

    /**
     * A one-way quote's price, on the requester's side.
     *
     * @throws IllegalStateException for a two-way quote, which has two
     */
    public long priceTicks() {
        final Side side = requesterSide;
        if (side == null) {
            throw new IllegalStateException("a two-way quote has a bid and an offer");
        }
        return priceFor(side);
    }

    /** The price a requester on {@code side} trades at: the offer to a buyer, the bid to a seller; may be none. */
    public long priceFor(final Side side) {
        return side == Side.BUY ? offerPriceTicks : bidPriceTicks;
    }

    private static void requirePrice(final long priceTicks, final String name) {
        if (priceTicks <= 0) {
            throw new IllegalArgumentException(name + " must be positive, was: " + priceTicks);
        }
    }
}

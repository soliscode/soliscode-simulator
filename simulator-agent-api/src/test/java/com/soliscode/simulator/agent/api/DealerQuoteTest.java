/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

/** Unit tests for {@link DealerQuote}'s checks: a two-way quote, a one-way quote, and the fields both share. */
final class DealerQuoteTest {

    private static final QuoteReqId REQUEST = new QuoteReqId("r-1");
    private static final long NONE = RfqEvent.NO_PRICE;

    @Test
    void takesAWellFormedTwoWayQuote() {
        final DealerQuote quote = new DealerQuote(REQUEST, "ABC", null, 99L, 101L, 10L, "c-1", 5L);

        assertThat(quote.twoWay()).isTrue();
        assertThat(quote.bidPriceTicks()).isEqualTo(99L);
        assertThat(quote.offerPriceTicks()).isEqualTo(101L);
        assertThat(quote.counter()).isEqualTo("c-1");
        assertThat(quote.lifeNanos()).isEqualTo(5L);
    }

    @Test
    void refusesATwoWayQuoteWithoutAPositiveBidAndOffer() {
        assertThatIllegalArgumentException().isThrownBy(() -> twoWay(0L, 101L))
                .withMessage("bidPriceTicks must be positive, was: 0");
        assertThatIllegalArgumentException().isThrownBy(() -> twoWay(99L, -1L))
                .withMessage("offerPriceTicks must be positive, was: -1");
    }

    @Test
    void refusesATwoWayQuoteWhoseBidIsNotBelowItsOffer() {
        assertThatIllegalArgumentException().isThrownBy(() -> twoWay(100L, 100L))
                .withMessage("a two-way quote's bid must be below its offer, were: 100 and 100");
        assertThatIllegalArgumentException().isThrownBy(() -> twoWay(101L, 100L))
                .withMessage("a two-way quote's bid must be below its offer, were: 101 and 100");
    }

    @Test
    void takesAOneWayQuoteOnTheRequestersSideAlone() {
        final DealerQuote toBuyer = new DealerQuote(REQUEST, "ABC", Side.BUY, NONE, 101L, 10L);
        final DealerQuote toSeller = new DealerQuote(REQUEST, "ABC", Side.SELL, 99L, NONE, 10L);

        assertThat(toBuyer.twoWay()).isFalse();
        assertThat(toBuyer.priceTicks()).isEqualTo(101L);
        assertThat(toSeller.priceTicks()).isEqualTo(99L);
    }

    @Test
    void refusesAOneWayQuoteWithoutAPositivePriceForTheRequester() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new DealerQuote(REQUEST, "ABC", Side.BUY, NONE, 0L, 10L))
                .withMessage("offerPriceTicks must be positive, was: 0");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new DealerQuote(REQUEST, "ABC", Side.SELL, -5L, NONE, 10L))
                .withMessage("bidPriceTicks must be positive, was: -5");
    }

    @Test
    void refusesAOneWayQuoteWithAPriceOnTheOtherSide() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new DealerQuote(REQUEST, "ABC", Side.BUY, 99L, 101L, 10L))
                .withMessage("a one-way quote has a price on the requester's side alone");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new DealerQuote(REQUEST, "ABC", Side.SELL, 99L, 101L, 10L))
                .withMessage("a one-way quote has a price on the requester's side alone");
    }

    @Test
    void refusesARequesterSideThatIsNeitherBuyNorSell() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new DealerQuote(REQUEST, "ABC", Side.SELL_SHORT, 99L, NONE, 10L))
                .withMessage("requesterSide must be BUY or SELL, was: SELL_SHORT");
    }

    @Test
    void refusesAMissingRequestOrInstrument() {
        assertThatNullPointerException()
                .isThrownBy(() -> new DealerQuote(null, "ABC", null, 99L, 101L, 10L))
                .withMessage("request");
        assertThatNullPointerException()
                .isThrownBy(() -> new DealerQuote(REQUEST, null, null, 99L, 101L, 10L))
                .withMessage("instrument");
    }

    @Test
    void refusesAQuantityThatIsNotPositive() {
        assertThatIllegalArgumentException().isThrownBy(() -> new DealerQuote(REQUEST, "ABC", null, 99L, 101L, 0L))
                .withMessage("quantity must be positive, was: 0");
    }

    @Test
    void refusesABlankCounterAndANegativeLife() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new DealerQuote(REQUEST, "ABC", null, 99L, 101L, 10L, " ", 0L))
                .withMessage("a counter's id must not be blank");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new DealerQuote(REQUEST, "ABC", null, 99L, 101L, 10L, null, -1L))
                .withMessage("lifeNanos must not be negative, was: -1");
    }

    private static DealerQuote twoWay(final long bid, final long offer) {
        return new DealerQuote(REQUEST, "ABC", null, bid, offer, 10L);
    }
}

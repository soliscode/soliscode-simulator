/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.Side;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for {@link PositionBook}: average-cost position and P&amp;L accounting. */
final class PositionBookTest {

    private final PositionBook book = new PositionBook(2);

    @Test
    void shouldBuildLongPositionAtAverageCost() {
        book.applyFill(0, Side.BUY, 100, 10);
        book.applyFill(0, Side.BUY, 100, 12);

        assertThat(book.position(0)).isEqualTo(200L);
        assertThat(book.realisedPnl(0)).isZero();
        // 200 shares costing 2200, marked at 12: worth 2400.
        assertThat(book.unrealisedPnl(0, 24)).isEqualTo(200L);
    }

    @Test
    void shouldRealiseGainWhenLongPositionIsReduced() {
        book.applyFill(0, Side.BUY, 100, 10);
        book.applyFill(0, Side.BUY, 100, 12);

        book.applyFill(0, Side.SELL, 50, 15);

        // Average cost 11; 50 sold at 15 gains 4 each.
        assertThat(book.position(0)).isEqualTo(150L);
        assertThat(book.realisedPnl(0)).isEqualTo(200L);
    }

    @Test
    void shouldRealiseLossWhenLongPositionIsClosedBelowCost() {
        book.applyFill(0, Side.BUY, 100, 10);

        book.applyFill(0, Side.SELL, 100, 7);

        assertThat(book.position(0)).isZero();
        assertThat(book.realisedPnl(0)).isEqualTo(-300L);
        assertThat(book.unrealisedPnl(0, 14)).isZero();
    }

    @Test
    void shouldAccountForShortPosition() {
        book.applyFill(0, Side.SELL, 100, 20);
        assertThat(book.position(0)).isEqualTo(-100L);
        // Short at 20, marked at 18: 2 each in hand.
        assertThat(book.unrealisedPnl(0, 36)).isEqualTo(200L);

        book.applyFill(0, Side.BUY, 40, 17);

        assertThat(book.position(0)).isEqualTo(-60L);
        assertThat(book.realisedPnl(0)).isEqualTo(120L);
    }

    @Test
    void shouldCloseAndReopenWhenFillIsLargerThanPosition() {
        book.applyFill(0, Side.BUY, 100, 10);

        book.applyFill(0, Side.SELL, 250, 13);

        // 100 closed for a gain of 3 each; 150 opened short at 13.
        assertThat(book.position(0)).isEqualTo(-150L);
        assertThat(book.realisedPnl(0)).isEqualTo(300L);
        assertThat(book.unrealisedPnl(0, 26)).isZero();
        assertThat(book.unrealisedPnl(0, 24)).isEqualTo(150L);
    }

    @Test
    void shouldReleaseExactCostWhenPositionIsClosedInUnevenPieces() {
        // 3 shares costing 10: a third of the cost is not a whole number.
        book.applyFill(0, Side.BUY, 1, 3);
        book.applyFill(0, Side.BUY, 1, 3);
        book.applyFill(0, Side.BUY, 1, 4);

        book.applyFill(0, Side.SELL, 1, 5);
        book.applyFill(0, Side.SELL, 1, 5);
        book.applyFill(0, Side.SELL, 1, 5);

        // Sold for 15 in all against a cost of 10: rounding along the way must net out.
        assertThat(book.position(0)).isZero();
        assertThat(book.realisedPnl(0)).isEqualTo(5L);
    }

    @Test
    void shouldMarkAtAHalfTickMid() {
        book.applyFill(0, Side.BUY, 100, 10);

        // Bid 10, ask 11: mid 10.5, passed doubled as 21.
        assertThat(book.unrealisedPnl(0, 21)).isEqualTo(50L);
    }

    @Test
    void shouldKeepInstrumentsSeparateAndTotalBoughtAndSold() {
        book.applyFill(0, Side.BUY, 100, 10);
        book.applyFill(1, Side.SELL, 30, 50);
        book.applyFill(0, Side.SELL, 40, 10);

        assertThat(book.position(0)).isEqualTo(60L);
        assertThat(book.position(1)).isEqualTo(-30L);
        assertThat(book.boughtQuantity(0)).isEqualTo(100L);
        assertThat(book.soldQuantity(0)).isEqualTo(40L);
        assertThat(book.boughtQuantity(1)).isZero();
        assertThat(book.soldQuantity(1)).isEqualTo(30L);
    }
}

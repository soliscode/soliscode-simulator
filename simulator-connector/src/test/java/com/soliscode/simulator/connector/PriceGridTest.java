/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import uk.co.real_logic.artio.fields.DecimalFloat;
import uk.co.real_logic.artio.fields.ReadOnlyDecimalFloat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A price in ticks to the decimal a venue takes, and back (T-0086). */
final class PriceGridTest {

    private final List<String> offTicks = new ArrayList<>();
    private final PriceGrid.OffTickListener listener =
            (symbol, field, price, ticks) -> offTicks.add(price.toPlainString() + " " + ticks);

    @ParameterizedTest
    @CsvSource({
        "0.01,       1,      2",
        "0.010,      1,      2",
        "0.05,       5,      2",
        "0.00390625, 390625, 8",
        "1,          1,      0",
        "5,          5,      0",
        "10,         10,     0",
        "1E+1,       10,     0"
    })
    void aTickIsHeldAsItsDigitsAndScale(final String tick, final long unscaled, final int scale) {
        final PriceGrid.Tick held = PriceGrid.Tick.of("X", new BigDecimal(tick));

        assertThat(held.unscaled()).isEqualTo(unscaled);
        assertThat(held.scale()).isEqualTo(scale);
    }

    @ParameterizedTest
    @CsvSource({
        "0.01,       26501, 265.01",
        "0.05,       401,   20.05",
        "0.00390625, 25476, 99.515625",
        "0.00390625, 25472, 99.50000000",
        "5,          25,    125"
    })
    void ticksBecomeTheExactDecimalPrice(final String tick, final long ticks, final String price) {
        final PriceGrid.Tick held = PriceGrid.Tick.of("X", new BigDecimal(tick));

        final BigDecimal sent = BigDecimal.valueOf(held.priceDigits(ticks), held.scale());

        assertThat(sent).isEqualByComparingTo(price);
    }

    @ParameterizedTest
    @CsvSource({
        "0.01,       265.01,          26501",
        "0.01,       265.0100,        26501",
        "0.01,       -0.03,           -3",
        "0.05,       20.05,           401",
        "0.00390625, 99.515625,       25476",
        "0.00390625, 99.5,            25472",
        "5,          125,             25",
        "0.01,       0,               0"
    })
    void aPriceOnTheTickIsReadExactly(final String tick, final String price, final long ticks) {
        assertThat(read(tick, price)).isEqualTo(ticks);
        assertThat(offTicks).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
        "0.05,       20.07,     401",
        "0.05,       20.075,    402",
        "0.05,       20.025,    401",
        "0.05,       -20.075,   -402",
        "0.00390625, 99.517,    25476",
        "5,          127.5,     26",
        "0.01,       265.0149,  26501"
    })
    void aPriceOffTheTickIsTakenAtTheNearestHalfAwayFromZeroAndReported(final String tick, final String price,
                                                                       final long ticks) {
        assertThat(read(tick, price)).isEqualTo(ticks);
        assertThat(offTicks).containsExactly(new BigDecimal(price).toPlainString() + " " + ticks);
    }

    @Test
    void aPriceTooLargeToBringToTheTicksScaleInALongIsStillReadExactly() {
        // 92233720368547759 × 100 overflows a long; its ticks of 0.05 do not.
        assertThat(read("0.05", "92233720368547759")).isEqualTo(1_844_674_407_370_955_180L);
        assertThat(read("0.25", "92233720368547758.1")).isEqualTo(368_934_881_474_191_032L);
        assertThat(offTicks).containsExactly("92233720368547758.1 368934881474191032");
    }

    @Test
    void aTickThatIsNotPositiveOrHasTooManyDecimalsIsRefused() {
        assertThatThrownBy(() -> PriceGrid.Tick.of("X", BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("X").hasMessageContaining("positive");
        assertThatThrownBy(() -> PriceGrid.Tick.of("X", new BigDecimal("-0.01")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("positive");
        assertThatThrownBy(() -> PriceGrid.Tick.of("X", new BigDecimal("0.0000000000000000001")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("decimals");
    }

    @Test
    void anInstrumentTheGridDoesNotListCannotBePriced() {
        final PriceGrid grid = PriceGrid.of(Map.of("AAPL", new BigDecimal("0.01")));

        assertThat(grid.tick("MSFT")).isNull();
        assertThatThrownBy(() -> grid.require("MSFT"))
                .isInstanceOf(PriceGrid.UnpricedException.class)
                .hasMessageContaining("MSFT");
        assertThat(grid.require("AAPL").scale()).isEqualTo(2);
        assertThat(grid.size()).isEqualTo(1);
    }

    @Test
    void aNonNumericPriceIsRefused() {
        final PriceGrid.Tick tick = PriceGrid.Tick.of("X", new BigDecimal("0.01"));
        final DecimalFloat nan = new DecimalFloat().set(ReadOnlyDecimalFloat.NAN);

        assertThatThrownBy(() -> tick.ticks(nan, "LastPx (31)", listener))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("LastPx (31)");
    }

    private long read(final String tick, final String price) {
        final BigDecimal decimal = new BigDecimal(price);
        final DecimalFloat field = new DecimalFloat(decimal.unscaledValue().longValueExact(), decimal.scale());
        return PriceGrid.Tick.of("X", new BigDecimal(tick)).ticks(field, "Price (44)", listener);
    }
}

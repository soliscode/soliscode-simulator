/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import uk.co.real_logic.artio.fields.DecimalFloat;

/**
 * Each instrument's tick, for turning the whole ticks the agents work
 * in into the decimal prices a market takes on FIX, and back (F-003
 * R-19, T-0086).
 *
 * <p>A price goes on the wire as venues send it: a decimal in the
 * instrument's price unit, dollars a share or percent of par. {@code
 * 26501} ticks at a tick of {@code 0.01} is sent as {@code 265.01}, and
 * {@code 25476} ticks at {@code 0.00390625} as {@code 99.515625}, each
 * exactly, as the digits of {@code ticks × tick} at the tick's scale.
 *
 * <p>A price read back is divided by the tick. One that is not a whole
 * number of ticks, which a market on the same tick does not send, is
 * taken at the nearest tick, half away from zero, and reported to the
 * caller, which logs and counts it; it is not rounded silently.
 *
 * <p>Immutable and safe to share between threads.
 */
public final class PriceGrid {

    /** No instruments: every price is refused. For connectors that send no orders. */
    public static final PriceGrid NONE = new PriceGrid(Map.of());

    /** The most decimals a tick may have, so that its powers of ten fit a {@code long}. */
    static final int MAX_TICK_SCALE = 18;

    private static final long[] POWERS_OF_TEN = powersOfTen();

    private final Map<String, Tick> ticks;

    private PriceGrid(final Map<String, Tick> ticksArg) {
        this.ticks = ticksArg;
    }

    /**
     * A grid of the given ticks.
     *
     * @param ticksBySymbol each instrument's tick, in its price unit
     * @return the grid
     * @throws IllegalArgumentException if a tick is not positive, or has
     *         more than {@value #MAX_TICK_SCALE} decimals
     */
    public static PriceGrid of(final Map<String, BigDecimal> ticksBySymbol) {
        return grid(ticksBySymbol, false);
    }

    /**
     * As {@link #of}, for instruments whose prices are positive: whose
     * lowest price is one tick, as the scenario's instruments' are (T-0088).
     * A bid or offer below one tick is then no price an order could meet,
     * and market data showing one is not taken as a level ({@link
     * Tick#positive()}).
     *
     * @param ticksBySymbol each instrument's tick, in its price unit
     * @return the grid, every instrument's prices positive
     */
    public static PriceGrid positive(final Map<String, BigDecimal> ticksBySymbol) {
        return grid(ticksBySymbol, true);
    }

    private static PriceGrid grid(final Map<String, BigDecimal> ticksBySymbol, final boolean positive) {
        final Map<String, Tick> ticks = new HashMap<>();
        for (final Map.Entry<String, BigDecimal> e : ticksBySymbol.entrySet()) {
            ticks.put(Objects.requireNonNull(e.getKey(), "symbol"), Tick.of(e.getKey(), e.getValue(), positive));
        }
        return new PriceGrid(Map.copyOf(ticks));
    }

    /** The instrument's tick, or {@code null} if the grid does not list it. */
    @Nullable Tick tick(final String symbol) {
        return ticks.get(symbol);
    }

    /**
     * This grid with one more instrument, or one instrument's tick replaced. For the check of order
     * entry's symbol, which no market lists and which is priced at a tick of one.
     *
     * @param symbol the instrument
     * @param tick   its tick
     * @return a new grid
     */
    PriceGrid withTick(final String symbol, final BigDecimal tick) {
        final Map<String, Tick> all = new HashMap<>(ticks);
        all.put(symbol, Tick.of(symbol, tick));
        return new PriceGrid(Map.copyOf(all));
    }

    /** The instrument's tick; refused if the grid does not list it. */
    Tick require(final String symbol) {
        final Tick tick = ticks.get(symbol);
        if (tick == null) {
            throw new UnpricedException(symbol);
        }
        return tick;
    }

    /** An order for an instrument the grid does not list: it cannot be priced, and is not sent. */
    public static final class UnpricedException extends IllegalArgumentException {

        private static final long serialVersionUID = 1L;

        UnpricedException(final String symbol) {
            super("no tick is known for " + symbol + ": the connector prices only the scenario's instruments");
        }
    }

    /**
     * Whether the grid lists the instrument with positive prices (see {@link #positive}).
     *
     * @param symbol the instrument's symbol
     * @return true if it is listed and its prices are positive
     */
    public boolean isPositive(final String symbol) {
        final Tick tick = ticks.get(symbol);
        return tick != null && tick.positive();
    }

    /**
     * How many instruments the grid lists.
     *
     * @return the number of instruments
     */
    public int size() {
        return ticks.size();
    }

    /**
     * One instrument's tick, as the digits {@code unscaled} at {@code
     * scale} decimals: {@code 0.05} is 5 at 2, {@code 0.00390625} is
     * 390625 at 8, {@code 5} is 5 at 0; and whether its prices are
     * positive, its lowest price one tick.
     */
    record Tick(String symbol, long unscaled, int scale, boolean positive) {

        static Tick of(final String symbol, final BigDecimal tick) {
            return of(symbol, tick, false);
        }

        static Tick of(final String symbol, final BigDecimal tick, final boolean positive) {
            Objects.requireNonNull(tick, "tick");
            if (tick.signum() <= 0) {
                throw new IllegalArgumentException("the tick of " + symbol + " must be positive, was " + tick);
            }
            BigDecimal t = tick.stripTrailingZeros();
            if (t.scale() < 0) {
                t = t.setScale(0);
            }
            if (t.scale() > MAX_TICK_SCALE) {
                throw new IllegalArgumentException("the tick of " + symbol + ", " + tick.toPlainString()
                        + ", has more than " + MAX_TICK_SCALE + " decimals");
            }
            return new Tick(symbol, t.unscaledValue().longValueExact(), t.scale(), positive);
        }

        /**
         * The digits of the price {@code ticks} ticks make, at {@link
         * #scale()} decimals: what is written to a FIX price field.
         *
         * @throws ArithmeticException if the price does not fit a long
         */
        long priceDigits(final long priceTicks) {
            return Math.multiplyExact(priceTicks, unscaled);
        }

        /**
         * The whole number of ticks a FIX price makes: exact when it is
         * on the tick, else the nearest, half away from zero, with
         * {@code offTick} told of it.
         *
         * @param price   the decoded field
         * @param field   the field's name and tag, for messages
         * @param offTick told of a price that is not a whole number of ticks
         * @throws IllegalArgumentException if the field is not a number
         */
        long ticks(final DecimalFloat price, final String field, final OffTickListener offTick) {
            if (price.isNaNValue()) {
                throw new IllegalArgumentException(field + " is not numeric");
            }
            return ticks(price.value(), price.scale(), field, offTick);
        }

        /**
         * The mantissa of the price {@code ticks} ticks make, at a constant
         * exponent such as FIXP's -9 (F-003 R-33): the ticks times the tick
         * times {@code 10^-exponent}, exactly.
         *
         * @param priceTicks the price in ticks
         * @param exponent   the price's exponent, not positive
         * @throws IllegalArgumentException if the tick has more decimals than the exponent gives
         * @throws ArithmeticException if the mantissa does not fit a long
         */
        long mantissa(final long priceTicks, final int exponent) {
            final int decimals = -exponent;
            if (decimals < scale || decimals > MAX_TICK_SCALE) {
                throw new IllegalArgumentException("the tick of " + symbol + " has " + scale
                        + " decimals, more than a price at exponent " + exponent + " holds");
            }
            return Math.multiplyExact(priceDigits(priceTicks), POWERS_OF_TEN[decimals - scale]);
        }

        /**
         * The whole number of ticks a mantissa at a constant exponent
         * makes, by {@link #ticks(DecimalFloat, String, OffTickListener)}'s
         * rule: the nearest tick when it is off one, with {@code offTick}
         * told.
         *
         * @param mantissa the price's mantissa
         * @param exponent the price's exponent, not positive
         * @param field    the field's name and tag, for messages
         * @param offTick  told of a price that is not a whole number of ticks
         * @return the ticks
         */
        long ticksOfMantissa(final long mantissa, final int exponent, final String field,
                             final OffTickListener offTick) {
            return ticks(mantissa, -exponent, field, offTick);
        }

        /** The ticks of the price {@code digits} at {@code priceScale} decimals makes. */
        private long ticks(final long digits, final int priceScale, final String field,
                           final OffTickListener offTick) {
            // price / tick = (digits / 10^p) / (unscaled / 10^t), brought to one scale.
            final int common = Math.max(priceScale, scale);
            if (common - priceScale > MAX_TICK_SCALE || common - scale > MAX_TICK_SCALE) {
                return wide(digits, priceScale, field, offTick);
            }
            final long numerator;
            final long denominator;
            try {
                numerator = Math.multiplyExact(digits, POWERS_OF_TEN[common - priceScale]);
                denominator = Math.multiplyExact(unscaled, POWERS_OF_TEN[common - scale]);
            } catch (final ArithmeticException e) {
                return wide(digits, priceScale, field, offTick);
            }
            final long whole = numerator / denominator;
            final long remainder = numerator % denominator;
            if (remainder == 0L) {
                return whole;
            }
            final long rounded = Math.abs(remainder) >= denominator - Math.abs(remainder)
                    ? whole + Long.signum(numerator)
                    : whole;
            offTick.onOffTick(symbol, field, BigDecimal.valueOf(digits, priceScale), rounded);
            return rounded;
        }

        /** {@link #ticks} for a price whose digits do not fit a long at the common scale. */
        private long wide(final long digits, final int priceScale, final String field,
                          final OffTickListener offTick) {
            final BigDecimal price = new BigDecimal(BigInteger.valueOf(digits), priceScale);
            final BigDecimal exact = price.divide(BigDecimal.valueOf(unscaled, scale), 0, RoundingMode.HALF_UP);
            final long rounded = exact.longValueExact();
            if (BigDecimal.valueOf(unscaled, scale).multiply(BigDecimal.valueOf(rounded)).compareTo(price) != 0) {
                offTick.onOffTick(symbol, field, price, rounded);
            }
            return rounded;
        }
    }

    /** Told of a price read back that is not a whole number of its instrument's ticks. */
    @FunctionalInterface
    interface OffTickListener {

        /** Ignores them; for tests that send none. */
        OffTickListener IGNORE = (symbol, field, price, ticks) -> { };

        /**
         * Told of one price off its instrument's tick, after it was taken at the nearest.
         *
         * @param symbol the instrument
         * @param field  the field's name and tag
         * @param price  the price as it arrived
         * @param ticks  the nearest tick, taken in its place
         */
        void onOffTick(String symbol, String field, BigDecimal price, long ticks);
    }

    private static long[] powersOfTen() {
        final long[] powers = new long[MAX_TICK_SCALE + 1];
        powers[0] = 1L;
        for (int i = 1; i < powers.length; i++) {
            powers[i] = powers[i - 1] * 10L;
        }
        return powers;
    }
}

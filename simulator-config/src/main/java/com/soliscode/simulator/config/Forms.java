/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.simulator.config.Scenario.InstrumentSpec;
import com.soliscode.simulator.config.ScenarioException.Problem;

/**
 * The forms a parameter may be given in, and their expansion to one
 * value per instrument (F-010 R-04).
 *
 * <p>A parameter has an absolute key and, where it makes sense, a key
 * relative to the instrument's price: {@code half_spread_ticks} or
 * {@code half_spread_bps}, {@code quote_size} or {@code quote_notional}.
 * Either key's value is a number for every instrument, {@code
 * per_instrument} with a number for each, or {@code column} naming a
 * column of the instrument table, optionally {@code times} a factor.
 * Giving two keys of one parameter is a problem.
 *
 * <p>Where a value is computed — from a price, a notional amount, or the
 * table — a whole number of ticks is rounded to the nearest tick and a
 * size to the nearest lot, and neither goes below its minimum. A number
 * written in the file is taken as it is, and must already be whole where
 * the parameter is.
 */
final class Forms {

    static final String PER_INSTRUMENT = "per_instrument";
    static final String COLUMN = "column";
    static final String TIMES = "times";

    private static final double BASIS_POINTS = 10_000.0;
    private static final double WHOLE_TOLERANCE = 1e-9;

    private final @Nullable InstrumentTable table;
    private final List<Problem> problems;

    Forms(final @Nullable InstrumentTable tableArg, final List<Problem> problemsArg) {
        this.table = tableArg;
        this.problems = problemsArg;
    }

    /** Whether the key is given at all, in any form. */
    static boolean given(final JsonNode parameters, final String key) {
        final JsonNode node = parameters.path(key);
        return !node.isMissingNode() && !node.isNull();
    }

    /**
     * The one key of a parameter that is given, or {@code null} for none.
     * More than one is a problem, and the first is used.
     */
    @Nullable String chosen(final JsonNode parameters, final String at, final String... keys) {
        final List<String> present = new ArrayList<>();
        for (final String key : keys) {
            if (given(parameters, key)) {
                present.add(key);
            }
        }
        if (present.size() > 1) {
            problem(at + "." + present.get(1), "give " + String.join(" or ", present) + ", not both: they are "
                    + "two forms of one parameter");
        }
        return present.isEmpty() ? null : present.get(0);
    }

    // ---- typed parameters --------------------------------------------------

    /**
     * A parameter in whole ticks: {@code ticksKey} as written, or {@code
     * bpsKey} basis points of the instrument's price, rounded.
     *
     * @param minimum   the least number of ticks the parameter may be
     * @param otherwise the value when neither key is given, or {@code
     *                  null} if the parameter is required
     */
    Map<String, Long> wholeTicks(final JsonNode p, final String at, final String ticksKey,
                                 final @Nullable String bpsKey, final List<InstrumentSpec> traded,
                                 final long minimum, final @Nullable Function<String, Long> otherwise) {
        final String key = bpsKey == null ? chosen(p, at, ticksKey) : chosen(p, at, ticksKey, bpsKey);
        final Map<String, Long> result = new LinkedHashMap<>();
        final Raw raw = key == null ? null : raw(p.path(key), at + "." + key, traded);
        for (final InstrumentSpec instrument : traded) {
            final String symbol = instrument.id();
            final Double value = raw == null ? null : raw.number(symbol);
            // raw is null only where value is too: tested so that it is known not to be below.
            if (key == null || raw == null || value == null) {
                result.put(symbol, fallback(otherwise, symbol, minimum, at, ticksKey, bpsKey, key == null));
            } else if (key.equals(ticksKey) && !raw.computed()) {
                result.put(symbol, literalWhole(value, minimum, at + "." + key, symbol, "ticks", raw.scalar()));
            } else if (value < 0.0) {
                negative(at + "." + key, symbol, value);
                result.put(symbol, minimum);
            } else {
                final double ticks = key.equals(ticksKey)
                        ? value
                        : instrument.startingPriceTicks() * value / BASIS_POINTS;
                result.put(symbol, Math.max(minimum, Math.round(ticks)));
            }
        }
        return result;
    }

    /**
     * A parameter in ticks that need not be whole: {@code ticksKey} as
     * written, or {@code bpsKey} basis points of the instrument's price.
     * Not negative.
     */
    Map<String, Double> fractionalTicks(final JsonNode p, final String at, final String ticksKey,
                                        final String bpsKey, final List<InstrumentSpec> traded,
                                        final Function<String, Double> otherwise) {
        return fractional(p, at, ticksKey, false, bpsKey, traded, otherwise, false);
    }

    /**
     * A parameter that is a price, held in ticks that need not be whole:
     * {@code priceKey} in the scenario's prices, or {@code bpsKey} basis
     * points of the instrument's price.
     *
     * @param mayBeNegative whether a negative value is allowed
     */
    Map<String, Double> priceTicks(final JsonNode p, final String at, final String priceKey,
                                   final @Nullable String bpsKey, final List<InstrumentSpec> traded,
                                   final Function<String, Double> otherwise, final boolean mayBeNegative) {
        return fractional(p, at, priceKey, true, bpsKey, traded, otherwise, mayBeNegative);
    }

    private Map<String, Double> fractional(final JsonNode p, final String at, final String absoluteKey,
                                           final boolean absoluteIsPrice, final @Nullable String bpsKey,
                                           final List<InstrumentSpec> traded,
                                           final Function<String, Double> otherwise,
                                           final boolean mayBeNegative) {
        final String key = bpsKey == null ? chosen(p, at, absoluteKey) : chosen(p, at, absoluteKey, bpsKey);
        final Map<String, Double> result = new LinkedHashMap<>();
        final Raw raw = key == null ? null : raw(p.path(key), at + "." + key, traded);
        for (final InstrumentSpec instrument : traded) {
            final String symbol = instrument.id();
            final BigDecimal exact = raw == null ? null : raw.values().get(symbol);
            if (exact == null) {
                result.put(symbol, otherwise.apply(symbol));
                continue;
            }
            final double value = exact.doubleValue();
            if (value < 0.0 && !mayBeNegative) {
                negative(at + "." + key, symbol, value);
                result.put(symbol, otherwise.apply(symbol));
            } else if (!absoluteKey.equals(key)) {
                result.put(symbol, instrument.startingPriceTicks() * value / BASIS_POINTS);
            } else {
                result.put(symbol, absoluteIsPrice ? toTicks(exact, instrument.tickSize()) : value);
            }
        }
        return result;
    }

    /**
     * A size in shares: {@code sharesKey} as written, or {@code
     * notionalKey} worth of the instrument at its price, rounded to the
     * instrument's lot size and at least one lot.
     */
    Map<String, Long> shares(final JsonNode p, final String at, final String sharesKey, final String notionalKey,
                             final List<InstrumentSpec> traded, final @Nullable Function<String, Long> otherwise) {
        final String key = chosen(p, at, sharesKey, notionalKey);
        final Map<String, Long> result = new LinkedHashMap<>();
        final Raw raw = key == null ? null : raw(p.path(key), at + "." + key, traded);
        for (final InstrumentSpec instrument : traded) {
            final String symbol = instrument.id();
            final Double value = raw == null ? null : raw.number(symbol);
            if (key == null || raw == null || value == null) {
                result.put(symbol, fallback(otherwise, symbol, 1L, at, sharesKey, notionalKey, key == null));
            } else if (key.equals(sharesKey) && !raw.computed()) {
                result.put(symbol, literalWhole(value, 1L, at + "." + key, symbol, "shares", raw.scalar()));
            } else if (value < 0.0) {
                negative(at + "." + key, symbol, value);
                result.put(symbol, instrument.lotSize());
            } else {
                final double size = key.equals(sharesKey)
                        ? value
                        : value / instrument.notional(instrument.startingPriceTicks() * instrument.tickSize());
                result.put(symbol, toLots(size, instrument.lotSize()));
            }
        }
        return result;
    }

    /**
     * A plain number for each instrument, such as a reversion rate,
     * taking only the absolute and table forms; {@code null} if the key
     * is not given.
     */
    @Nullable Map<String, Double> number(final JsonNode p, final String at, final String key,
                                         final List<InstrumentSpec> traded) {
        if (!given(p, key)) {
            return null;
        }
        final Raw raw = raw(p.path(key), at + "." + key, traded);
        if (raw == null) {
            return null;
        }
        final Map<String, Double> values = new LinkedHashMap<>();
        raw.values().forEach((symbol, value) -> values.put(symbol, value.doubleValue()));
        return values;
    }

    // ---- reading a value ---------------------------------------------------

    /**
     * The value of one key for each instrument, before conversion. An
     * instrument whose value cannot be had is left out, with a problem
     * added; a node of a shape the schema refuses yields {@code null}
     * with none, since the schema has said so.
     */
    @Nullable Raw raw(final JsonNode node, final String at, final List<InstrumentSpec> traded) {
        if (node.isNumber()) {
            final Map<String, BigDecimal> values = new LinkedHashMap<>();
            for (final InstrumentSpec instrument : traded) {
                values.put(instrument.id(), node.decimalValue());
            }
            return new Raw(values, false, true);
        }
        if (!node.isObject()) {
            return null;
        }
        if (node.has(PER_INSTRUMENT)) {
            if (node.size() != 1) {
                problem(at, PER_INSTRUMENT + " stands alone; it takes no " + COLUMN + " or " + TIMES);
                return null;
            }
            return perInstrument(node.path(PER_INSTRUMENT), at + "." + PER_INSTRUMENT, traded);
        }
        if (node.path(COLUMN).isTextual()) {
            return column(node.path(COLUMN).asText(), node.path(TIMES), at, traded);
        }
        return null;
    }

    private @Nullable Raw perInstrument(final JsonNode map, final String at, final List<InstrumentSpec> traded) {
        if (!map.isObject()) {
            return null;
        }
        final Map<String, BigDecimal> values = new LinkedHashMap<>();
        final List<String> symbols = new ArrayList<>();
        for (final InstrumentSpec instrument : traded) {
            symbols.add(instrument.id());
            final JsonNode value = map.path(instrument.id());
            if (value.isNumber()) {
                values.put(instrument.id(), value.decimalValue());
            } else if (value.isMissingNode()) {
                problem(at, "no value for " + instrument.id() + "; give one for each instrument the population "
                        + "trades: " + symbols(traded));
            }
        }
        final Iterator<String> names = map.fieldNames();
        while (names.hasNext()) {
            final String name = names.next();
            if (!symbols.contains(name)) {
                problem(at + "." + name, "the population does not trade " + name);
            }
        }
        return new Raw(values, false, false);
    }

    private @Nullable Raw column(final String column, final JsonNode times, final String at,
                                 final List<InstrumentSpec> traded) {
        final InstrumentTable from = table;
        if (from == null) {
            problem(at + "." + COLUMN, "a column can be read only when the scenario's instruments come from "
                    + "a table (instruments: { table: ... })");
            return null;
        }
        if (!from.columns().contains(column)) {
            problem(at + "." + COLUMN, from.name() + " has no column " + column + "; its columns are "
                    + from.columns());
            return null;
        }
        final BigDecimal factor = times.isNumber() ? times.decimalValue() : BigDecimal.ONE;
        final Map<String, BigDecimal> values = new LinkedHashMap<>();
        for (final InstrumentSpec instrument : traded) {
            final InstrumentTable.Row row = from.row(instrument.id());
            if (row == null) {
                continue;
            }
            final BigDecimal figure = row.decimal(column);
            if (figure == null) {
                problem(at + "." + COLUMN, from.name() + " line " + row.line() + " (" + row.symbol() + "): column "
                        + column + " is not a number: '" + row.figures().getOrDefault(column, "") + "'");
            } else {
                values.put(instrument.id(), figure.multiply(factor));
            }
        }
        return new Raw(values, true, false);
    }

    // ---- conversions -------------------------------------------------------

    /**
     * A price in ticks, divided in decimal so that a price written as a
     * whole number of ticks gives exactly that number, and a value
     * written back as {@link #toPrice} reads back as the same double.
     */
    static double toTicks(final BigDecimal price, final double tick) {
        return price.divide(BigDecimal.valueOf(tick), MathContext.DECIMAL128).doubleValue();
    }

    /** {@link #toTicks(BigDecimal, double)} for a price already read as a double. */
    static double toTicks(final double price, final double tick) {
        return toTicks(BigDecimal.valueOf(price), tick);
    }

    /** A number of ticks as a price, exactly, for writing out. */
    static BigDecimal toPrice(final double ticks, final double tick) {
        return BigDecimal.valueOf(ticks).multiply(BigDecimal.valueOf(tick)).stripTrailingZeros();
    }

    /** A size rounded to the nearest whole lot, and at least one. */
    static long toLots(final double size, final long lot) {
        return Math.max(1L, Math.round(size / lot)) * lot;
    }

    /** Whether a number is whole, to within rounding error. */
    static boolean isWhole(final double value) {
        return Math.abs(value - Math.rint(value)) <= WHOLE_TOLERANCE * Math.max(1.0, Math.abs(value));
    }

    /** A number written in the file; one written once for every instrument has been checked by the schema. */
    private long literalWhole(final double value, final long minimum, final String at, final String symbol,
                              final String unit, final boolean checked) {
        if (!isWhole(value) || Math.rint(value) < minimum) {
            if (!checked) {
                problem(at, "the value " + value + " for " + symbol + " is not a whole number of " + unit
                        + " of at least " + minimum);
            }
            return minimum;
        }
        return Math.round(value);
    }

    private long fallback(final @Nullable Function<String, Long> otherwise, final String symbol, final long minimum,
                          final String at, final String key, final @Nullable String otherKey,
                          final boolean absent) {
        if (otherwise != null) {
            return otherwise.apply(symbol);
        }
        if (absent) {
            problem(at, "needs " + key + (otherKey == null ? "" : " or " + otherKey));
            return minimum;
        }
        return minimum;
    }

    private void negative(final String at, final String symbol, final double value) {
        problem(at, "the value " + value + " for " + symbol + " is negative");
    }

    private static List<String> symbols(final List<InstrumentSpec> traded) {
        final List<String> symbols = new ArrayList<>();
        for (final InstrumentSpec instrument : traded) {
            symbols.add(instrument.id());
        }
        return symbols;
    }

    private void problem(final String location, final String message) {
        for (final Problem known : problems) {
            if (known.location().equals(location) && known.message().equals(message)) {
                return;
            }
        }
        problems.add(new Problem(location, message));
    }

    /**
     * One key's values before conversion.
     *
     * @param values   by symbol, for each instrument whose value could
     *                 be had, exactly as written
     * @param computed whether they came from the table, and so are
     *                 rounded rather than required to be whole
     * @param scalar   whether one number was written for every
     *                 instrument, which the schema has already checked
     */
    record Raw(Map<String, BigDecimal> values, boolean computed, boolean scalar) {

        /** One instrument's value as a double, or {@code null} if it could not be had. */
        @Nullable Double number(final String symbol) {
            final BigDecimal value = values.get(symbol);
            return value == null ? null : value.doubleValue();
        }
    }
}

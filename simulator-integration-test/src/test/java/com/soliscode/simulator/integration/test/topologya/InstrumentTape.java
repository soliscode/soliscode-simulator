/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketDataEvent;

/**
 * What each instrument did during a scale run (T-0056): its price,
 * spread, size at the top of the book, trading, and volatility, from
 * the market data and fills the agents receive on their way to the
 * kernel. A stand-in for F-010's report (T-0058), kept in the test
 * harness and naming no scenario.
 *
 * <p>The best bid and offer of an instrument is the latest any agent
 * was sent. It is sampled once a wall-clock second, after the settling
 * period: the spread and size are the means of those samples, and the
 * volatility is the standard deviation of the mid's log returns over
 * {@value #RETURN_SECONDS} s, scaled to the scenario's trading day,
 * its {@code session_length} or 6h30m. Every trade is between two agents and is
 * reported to both, so trades and volume are half of the fills seen.
 */
final class InstrumentTape {

    static final int RETURN_SECONDS = 30;
    /** The trading day of a scenario that gives none: 6h30m, as the scenario loader takes it. */
    static final long DEFAULT_SESSION_NANOS = 23_400_000_000_000L;
    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private static final double BASIS_POINTS = 10_000.0;
    private static final double PERCENT = 100.0;

    private final List<String> symbols;
    /** The day the volatility is scaled to, in seconds. */
    private final double sessionSeconds;
    private final Map<String, long[]> best = new ConcurrentHashMap<>();
    private final Map<String, Figures> figures = new LinkedHashMap<>();
    private volatile boolean settled;

    /**
     * A tape of the scenario's instruments, its volatility scaled to the
     * scenario's day, as the report's is (T-0088).
     *
     * @param symbolsArg     the scenario's instruments
     * @param sessionNanosArg the scenario's trading day ({@code
     *                       Scenario.sessionNanos()}), or {@code null}
     *                       for the default of 6h30m
     */
    InstrumentTape(final List<String> symbolsArg, final @Nullable Long sessionNanosArg) {
        this.symbols = List.copyOf(symbolsArg);
        this.sessionSeconds = (sessionNanosArg == null ? DEFAULT_SESSION_NANOS : sessionNanosArg) / NANOS_PER_SECOND;
        for (final String symbol : symbols) {
            figures.put(symbol, new Figures());
        }
    }

    /** A book: kept as the instrument's latest if it has both sides. */
    void quote(final MarketDataEvent event) {
        if (event.bids().isEmpty() || event.asks().isEmpty()) {
            return;
        }
        final MarketDataEvent.DepthLevel bid = event.bids().get(0);
        final MarketDataEvent.DepthLevel ask = event.asks().get(0);
        best.put(event.instrument(),
                new long[] {bid.priceTicks(), bid.quantity(), ask.priceTicks(), ask.quantity()});
    }

    /** A fill reported to one of the two agents in a trade. */
    void fill(final ExecutionReportEvent report) {
        final Figures of = figures.get(report.instrument());
        if (settled && of != null) {
            of.fill(report.lastQty(), report.lastPriceTicks());
        }
    }

    /**
     * Take one sample of every instrument's book.
     *
     * @param isSettled  whether the settling period is over
     * @param takeReturn whether this sample also ends a return interval
     */
    void sample(final boolean isSettled, final boolean takeReturn) {
        settled = isSettled;
        if (!isSettled) {
            return;
        }
        for (final String symbol : symbols) {
            final long[] book = best.get(symbol);
            if (book != null && book[2] > book[0]) {
                figures.get(symbol).sample(book, takeReturn);
            }
        }
    }

    /** How many instruments have had a two-sided book since the settling period ended, and it never changed. */
    int unchangedInstruments() {
        int unchanged = 0;
        for (final Figures of : figures.values()) {
            unchanged += of.changes() == 0 ? 1 : 0;
        }
        return unchanged;
    }

    /** How many instruments have had a two-sided book since the settling period ended. */
    int quotedInstruments() {
        int quoted = 0;
        for (final Figures of : figures.values()) {
            quoted += of.samples() > 0 ? 1 : 0;
        }
        return quoted;
    }

    /**
     * Write one row an instrument, with its targets beside the
     * measurements where a table gives them, and return a summary.
     *
     * @param table the instrument table to take targets from, or {@code null}
     */
    String write(final Path file, final @Nullable Path table) throws IOException {
        final Map<String, Map<String, String>> targets = table == null ? Map.of() : readTable(table);
        final List<String> lines = new ArrayList<>();
        lines.add("symbol,price_target,mid_first,mid_last,mid_vs_target_pct,spread_ticks,spread_bps,"
                + "spread_bps_target,top_size,trades,volume,vwap,volatility_daily_pct,volatility_target_pct,"
                + "returns,samples,book_changes");
        final List<Double> priceMoves = new ArrayList<>();
        final List<Double> spreadRatios = new ArrayList<>();
        final List<Double> volRatios = new ArrayList<>();
        int unquoted = 0;
        int untraded = 0;
        for (final String symbol : symbols) {
            final Figures of = figures.get(symbol);
            final Map<String, String> row = targets.getOrDefault(symbol, Map.of());
            final double priceTarget = number(row.get("price")) * PERCENT;
            final double spreadTarget = number(row.get("spread_bps"));
            final double volTarget = number(row.get("daily_volatility_pct"));
            final Line line = of.line(sessionSeconds);
            if (line.samples() == 0) {
                unquoted++;
            }
            if (line.trades() == 0L) {
                untraded++;
            }
            final double move = priceTarget > 0.0 && line.samples() > 0
                    ? (line.midLast() / priceTarget - 1.0) * PERCENT : Double.NaN;
            add(priceMoves, Math.abs(move));
            add(spreadRatios, spreadTarget > 0.0 ? line.spreadBps() / spreadTarget : Double.NaN);
            add(volRatios, volTarget > 0.0 ? line.volatilityPct() / volTarget : Double.NaN);
            lines.add(String.format(Locale.ROOT, "%s,%.0f,%.1f,%.1f,%.3f,%.3f,%.3f,%s,%.0f,%d,%d,%.2f,%.3f,%s,%d,%d,%d",
                    symbol, priceTarget, line.midFirst(), line.midLast(), move, line.spreadTicks(),
                    line.spreadBps(), text(spreadTarget), line.topSize(), line.trades(), line.volume(), line.vwap(),
                    line.volatilityPct(), text(volTarget), line.returns(), line.samples(), line.changes()));
        }
        Files.createDirectories(file.toAbsolutePath().getParent());
        Files.write(file, lines, StandardCharsets.UTF_8);
        return String.format(Locale.ROOT, "%d instruments, %d never quoted on both sides, %d whose book never "
                        + "changed, and %d never traded after settling; |mid vs table price| %%: %s; "
                        + "spread / table spread: %s; volatility / table volatility: %s",
                symbols.size(), unquoted, unchangedInstruments(), untraded, quantiles(priceMoves),
                quantiles(spreadRatios), quantiles(volRatios));
    }

    /** The table's rows by symbol, each a map of column to text. Lines starting with # are skipped. */
    private static Map<String, Map<String, String>> readTable(final Path table) throws IOException {
        final Map<String, Map<String, String>> rows = new LinkedHashMap<>();
        String[] header = null;
        for (final String line : Files.readAllLines(table, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            final String[] fields = line.split(",", -1);
            if (header == null) {
                header = fields;
                continue;
            }
            final Map<String, String> row = new LinkedHashMap<>();
            for (int i = 0; i < Math.min(header.length, fields.length); i++) {
                row.put(header[i].trim(), fields[i].trim());
            }
            rows.put(row.getOrDefault("symbol", ""), row);
        }
        return rows;
    }

    private static double number(final @Nullable String text) {
        try {
            return text == null ? Double.NaN : Double.parseDouble(text);
        } catch (final NumberFormatException _) {
            return Double.NaN;
        }
    }

    private static String text(final double value) {
        return Double.isNaN(value) ? "" : String.format(Locale.ROOT, "%.3f", value);
    }

    private static void add(final List<Double> values, final double value) {
        if (!Double.isNaN(value) && !Double.isInfinite(value)) {
            values.add(value);
        }
    }

    /** Minimum, quartiles, and maximum, or "none". */
    private static String quantiles(final List<Double> values) {
        if (values.isEmpty()) {
            return "none";
        }
        final double[] sorted = values.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        return String.format(Locale.ROOT, "min %.2f, q1 %.2f, median %.2f, q3 %.2f, max %.2f",
                sorted[0], at(sorted, 0.25), at(sorted, 0.5), at(sorted, 0.75), sorted[sorted.length - 1]);
    }

    private static double at(final double[] sorted, final double quantile) {
        return sorted[(int) Math.min(sorted.length - 1, Math.round(quantile * (sorted.length - 1)))];
    }

    /**
     * One instrument's row.
     *
     * @param midFirst      the mid at the first sample
     * @param midLast       the mid at the last sample
     * @param spreadTicks   mean spread, in ticks
     * @param spreadBps     mean spread, in basis points of the mid
     * @param topSize       mean of the sizes at the best bid and the best offer
     * @param trades        trades
     * @param volume        shares traded
     * @param vwap          volume-weighted average price, in ticks
     * @param volatilityPct the daily volatility the returns imply, in percent
     * @param returns       how many returns it is from
     * @param samples       how many samples of the book
     * @param changes       how many samples found the best bid or offer, or a size at it, changed
     */
    private record Line(double midFirst, double midLast, double spreadTicks, double spreadBps, double topSize,
                        long trades, long volume, double vwap, double volatilityPct, int returns, int samples,
                        int changes) { }

    /** One instrument's running figures; written by the sampler and by the threads delivering fills. */
    private static final class Figures {
        private double spreadTicksSum;
        private double spreadBpsSum;
        private double sizeSum;
        private int samples;
        private int changes;
        private long @Nullable [] previous;
        private double midFirst = Double.NaN;
        private double midLast = Double.NaN;
        private final List<Double> returnMids = new ArrayList<>();
        private long fills;
        private long filledQty;
        private double filledNotional;

        synchronized void sample(final long[] book, final boolean takeReturn) {
            final double mid = (book[0] + book[2]) / 2.0;
            spreadTicksSum += book[2] - book[0];
            spreadBpsSum += (book[2] - book[0]) / mid * BASIS_POINTS;
            sizeSum += (book[1] + book[3]) / 2.0;
            samples++;
            if (previous != null && !Arrays.equals(previous, book)) {
                changes++;
            }
            previous = book.clone();
            if (Double.isNaN(midFirst)) {
                midFirst = mid;
            }
            midLast = mid;
            if (takeReturn) {
                returnMids.add(mid);
            }
        }

        synchronized void fill(final long quantity, final long priceTicks) {
            fills++;
            filledQty += quantity;
            filledNotional += (double) quantity * priceTicks;
        }

        synchronized int samples() {
            return samples;
        }

        /** Zero also for an instrument never quoted on both sides. */
        synchronized int changes() {
            return changes;
        }

        synchronized Line line(final double daySeconds) {
            final double[] returns = new double[Math.max(0, returnMids.size() - 1)];
            for (int i = 1; i < returnMids.size(); i++) {
                returns[i - 1] = Math.log(returnMids.get(i) / returnMids.get(i - 1));
            }
            final double mean = Arrays.stream(returns).average().orElse(0.0);
            final double variance = returns.length < 2 ? Double.NaN
                    : Arrays.stream(returns).map(r -> (r - mean) * (r - mean)).sum() / (returns.length - 1);
            final double daily = Math.sqrt(variance * daySeconds / RETURN_SECONDS) * PERCENT;
            return new Line(midFirst, midLast,
                    samples == 0 ? Double.NaN : spreadTicksSum / samples,
                    samples == 0 ? Double.NaN : spreadBpsSum / samples,
                    samples == 0 ? Double.NaN : sizeSum / samples,
                    fills / 2, filledQty / 2, filledQty == 0L ? Double.NaN : filledNotional / filledQty,
                    daily, returns.length, samples, changes);
        }
    }
}

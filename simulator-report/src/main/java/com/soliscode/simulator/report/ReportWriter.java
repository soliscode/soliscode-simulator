package com.soliscode.simulator.report;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.config.InstrumentFigures;

/**
 * Writes a {@link Report} to a run directory (F-010 R-08):
 *
 * <ul>
 *   <li>{@value #INSTRUMENTS}: one row per instrument over the whole run,
 *       rewritten each time, with the instrument table's targets beside
 *       what was measured where the table gives them ({@code price},
 *       {@code spread_bps}, {@code daily_volatility_pct});</li>
 *   <li>{@value #INTERVALS}: one row per instrument per interval, appended
 *       each time an interval ends;</li>
 *   <li>{@value #SUMMARY}: a short text summary, rewritten each time.</li>
 * </ul>
 *
 * <p>A file is written whole and then moved into place, so a reader never
 * sees half of one. A failure to write is logged and reported as {@code
 * false}: a run is never stopped by its report.
 */
public final class ReportWriter {

    /** The whole run, one row per instrument. */
    public static final String INSTRUMENTS = "report.csv";
    /** Each interval, one row per instrument per interval. */
    public static final String INTERVALS = "report-intervals.csv";
    /** The summary. */
    public static final String SUMMARY = "report.txt";

    private static final Logger LOG = LoggerFactory.getLogger(ReportWriter.class);
    private static final double NANOS_PER_SECOND = 1e9;
    private static final double PERCENT = 100.0;
    private static final String COLUMNS = "symbol,observed,trades,volume,last_price,price_target,"
            + "price_vs_target_pct,vwap,spread_ticks,spread_bps,spread_bps_target,spread_vs_target,top_size,"
            + "quoted_pct,volatility_daily_pct,volatility_target_pct,volatility_vs_target,returns";

    private final Path directory;
    private final Map<String, Map<String, String>> targets;

    /**
     * @param directoryArg where the files go; created if missing
     * @param targetsArg   the instrument table's figures by symbol, or
     *                     empty if the scenario has no table
     */
    public ReportWriter(final Path directoryArg, final Map<String, Map<String, String>> targetsArg) {
        this.directory = Objects.requireNonNull(directoryArg, "directory");
        this.targets = Map.copyOf(targetsArg);
    }

    /**
     * Write a report: the whole run and the summary, and, if it ended an
     * interval, the interval's rows.
     *
     * @return whether everything was written
     */
    public boolean write(final Report report, final boolean endsInterval) {
        try {
            Files.createDirectories(directory);
            final List<String> whole = new ArrayList<>();
            whole.add("from_s,to_s," + COLUMNS);
            for (final InstrumentLine line : report.run()) {
                whole.add(seconds(report.startNanos()) + "," + seconds(report.atNanos()) + "," + row(line));
            }
            replace(directory.resolve(INSTRUMENTS), whole);
            if (endsInterval) {
                final Path intervals = directory.resolve(INTERVALS);
                final List<String> rows = new ArrayList<>();
                if (!Files.exists(intervals)) {
                    rows.add("from_s,to_s," + COLUMNS);
                }
                for (final InstrumentLine line : report.interval()) {
                    rows.add(seconds(report.intervalStartNanos()) + "," + seconds(report.atNanos()) + ","
                            + row(line));
                }
                Files.write(intervals, rows, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
            }
            replace(directory.resolve(SUMMARY), summary(report));
            return true;
        } catch (final IOException | RuntimeException e) {
            LOG.warn("Cannot write the report to {}: {}; the run goes on", directory, e.toString());
            return false;
        }
    }

    private String row(final InstrumentLine line) {
        final Double price = InstrumentFigures.number(targets, line.symbol(), "price");
        final Double spread = InstrumentFigures.number(targets, line.symbol(), "spread_bps");
        final Double volatility = InstrumentFigures.number(targets, line.symbol(), "daily_volatility_pct");
        return String.join(",", line.symbol(), Boolean.toString(line.observed()), Long.toString(line.trades()),
                Long.toString(line.volume()), number(line.lastPrice(), 4), number(price, 4),
                number(price == null ? Double.NaN : (line.lastPrice() / price - 1.0) * PERCENT, 3),
                number(line.vwap(), 4), number(line.spreadTicks(), 3), number(line.spreadBps(), 3),
                number(spread, 3), number(spread == null ? Double.NaN : line.spreadBps() / spread, 3),
                number(line.topSize(), 1), number(line.quotedFraction() * PERCENT, 1),
                number(line.volatilityDailyPct(), 3), number(volatility, 3),
                number(volatility == null ? Double.NaN : line.volatilityDailyPct() / volatility, 3),
                Long.toString(line.returns()));
    }

    private List<String> summary(final Report report) {
        final List<String> lines = new ArrayList<>();
        long trades = 0L;
        long volume = 0L;
        final List<String> unobserved = new ArrayList<>();
        final List<String> untraded = new ArrayList<>();
        final List<Double> priceMoves = new ArrayList<>();
        final List<Double> spreadRatios = new ArrayList<>();
        final List<Double> volatilityRatios = new ArrayList<>();
        for (final InstrumentLine line : report.run()) {
            trades += line.trades();
            volume += line.volume();
            if (!line.observed()) {
                unobserved.add(line.symbol());
            } else if (line.trades() == 0L) {
                untraded.add(line.symbol());
            }
            final Double price = InstrumentFigures.number(targets, line.symbol(), "price");
            final Double spread = InstrumentFigures.number(targets, line.symbol(), "spread_bps");
            final Double volatility = InstrumentFigures.number(targets, line.symbol(), "daily_volatility_pct");
            add(priceMoves, price == null ? Double.NaN : Math.abs(line.lastPrice() / price - 1.0) * PERCENT);
            add(spreadRatios, spread == null ? Double.NaN : line.spreadBps() / spread);
            add(volatilityRatios, volatility == null ? Double.NaN : line.volatilityDailyPct() / volatility);
        }
        lines.add(String.format(Locale.ROOT, "Report from %s s to %s s of simulated time: %d instrument(s), "
                + "%d trade(s), %d traded.", seconds(report.startNanos()), seconds(report.atNanos()),
                report.run().size(), trades, volume));
        lines.add(String.format(Locale.ROOT, "Spread and top size are weighted by time while the book had both "
                        + "sides; volatility is from mid returns every %s s, scaled to a %s s day.",
                seconds(report.returnIntervalNanos()), seconds(report.sessionNanos())));
        lines.add("Unobserved (nobody subscribed): " + (unobserved.isEmpty() ? "none" : String.join(" ", unobserved)));
        lines.add("Observed but not traded: " + (untraded.isEmpty() ? "none" : String.join(" ", untraded)));
        if (!spreadRatios.isEmpty() || !priceMoves.isEmpty() || !volatilityRatios.isEmpty()) {
            lines.add("Against the instrument table, over the instruments that have both:");
            lines.add("  |last price vs table price| %: " + quantiles(priceMoves));
            lines.add("  spread / table spread:        " + quantiles(spreadRatios));
            lines.add("  volatility / table volatility: " + quantiles(volatilityRatios));
        }
        return lines;
    }

    private void replace(final Path file, final List<String> lines) throws IOException {
        final Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(temporary, lines, StandardCharsets.UTF_8);
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void add(final List<Double> values, final double value) {
        if (!Double.isNaN(value) && !Double.isInfinite(value)) {
            values.add(value);
        }
    }

    /** Minimum, median, 90th percentile, and maximum; or "none". */
    static String quantiles(final List<Double> values) {
        if (values.isEmpty()) {
            return "none";
        }
        final double[] sorted = values.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        return String.format(Locale.ROOT, "min %.2f, median %.2f, p90 %.2f, max %.2f (%d instrument(s))",
                sorted[0], at(sorted, 0.5), at(sorted, 0.9), sorted[sorted.length - 1], sorted.length);
    }

    private static double at(final double[] sorted, final double quantile) {
        return sorted[(int) Math.min(sorted.length - 1, Math.round(quantile * (sorted.length - 1)))];
    }

    private static String seconds(final long nanos) {
        return String.format(Locale.ROOT, "%.3f", nanos / NANOS_PER_SECOND);
    }

    private static String number(final @Nullable Double value, final int decimals) {
        return value == null || value.isNaN() || value.isInfinite() ? ""
                : String.format(Locale.ROOT, "%." + decimals + "f", value);
    }
}

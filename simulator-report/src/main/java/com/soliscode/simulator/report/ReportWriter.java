/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.report;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
    /** Each agent's protocols and book updates (T-0136). */
    public static final String AGENTS = "report-agents.csv";

    /** RFQ over the whole run, one row per instrument (#116); only for a scenario with RFQ. */
    public static final String RFQ = "report-rfq.csv";
    /** RFQ over each interval. */
    public static final String RFQ_INTERVALS = "report-rfq-intervals.csv";
    /** RFQ by dealer over the whole run (T-0122). */
    public static final String RFQ_DEALERS = "report-rfq-dealers.csv";
    /** RFQ by client and the dealers it named, over the whole run (T-0122). */
    public static final String RFQ_PANELS = "report-rfq-panels.csv";
    /** RFQ by dealer over each interval (T-0123). */
    public static final String RFQ_DEALER_INTERVALS = "report-rfq-dealer-intervals.csv";
    private static final String AGENT_COLUMNS = "agent,population,index,kind,order_entry,market_data,book_updates";
    private static final String RFQ_DEALER_COLUMNS = "dealer,population,party_id,invitations,list_lines,quoted,"
            + "declined,won,quote_ratio,hit_ratio,covered,traded_away,spread_to_value_bps";
    private static final String RFQ_DEALER_INTERVAL_COLUMNS = "from_s,to_s,dealer,population,quotes,won,covered,"
            + "traded_away,spread_to_value_bps";
    private static final String RFQ_PANEL_COLUMNS = "client,client_population,dealer,named,client_requests,share";

    private static final Logger LOG = LoggerFactory.getLogger(ReportWriter.class);
    /** The table's typical RFQ bid-offer, in bp of the price; half of it is the target for a spread to value. */
    private static final String RFQ_SPREAD_COLUMN = "rfq_spread_bps";
    private static final String RFQ_COLUMNS = "symbol,sent,refused,traded,passed,expired,forgotten,open,quoted,"
            + "quotes_shown,quotes_per_request,drew_0,drew_1,drew_2,drew_3,drew_4,drew_5_plus,hit_ratio,accepted,"
            + "acceptances_refused,invitations,dealer_quoted,dealer_declined,revisions,withdrawals,"
            + "quoted_to_value_bps,traded_to_value_bps,to_value_target_bps,quoted_vs_target,traded_vs_target,"
            + "rfq_volume,requests_recovered,requests_lost,quotes_recovered,quotes_lost,list_lines_sent,"
            + "list_lines_refused,list_lines_quoted,list_lines_traded,list_lines_passed,list_lines_expired,"
            + "list_lines_forgotten,list_quotes_shown,list_accepted,list_acceptances_refused,list_quotes_per_line,"
            + "list_hit_ratio,list_quoted_edge_bps,list_traded_edge_bps,dealer_list_lines,two_way_sent,"
            + "two_way_refused,two_way_quoted,two_way_traded,two_way_hit_ratio,two_way_quotes_shown,"
            + "two_way_dealer_quoted,two_way_width_bps,two_way_traded_to_value_bps,one_way_spread_bps,"
            + "counters_sent,counters_accepted,counters_requoted,counters_declined,counters_unanswered,"
            + "countered_share,counter_improvement_bps,requote_improvement_bps,covered_trades,cover_distance_bps,"
            + "timed_requests,window_s,ended_unquoted,ended_quotes_expired,timed_quotes,quotes_expired";
    private static final double NANOS_PER_SECOND = 1e9;
    private static final double PERCENT = 100.0;
    private static final String COLUMNS = "symbol,observed,trades,volume,last_price,price_target,"
            + "price_vs_target_pct,vwap,spread_ticks,spread_bps,spread_bps_target,spread_vs_target,top_size,"
            + "quoted_pct,volatility_daily_pct,volatility_target_pct,volatility_vs_target,returns";

    private final Path directory;
    private final Map<String, Map<String, String>> targets;

    /**
     * A writer to {@code directoryArg}, comparing with the table's targets.
     *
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
     * @param report       the report to write
     * @param endsInterval whether it ends an interval, so that its interval rows are added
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
            if (!report.rfqRun().isEmpty()) {
                final List<String> rfqWhole = new ArrayList<>();
                rfqWhole.add("from_s,to_s," + RFQ_COLUMNS);
                for (final RfqLine line : report.rfqRun()) {
                    rfqWhole.add(seconds(report.startNanos()) + "," + seconds(report.atNanos()) + ","
                            + rfqRow(line, true));
                }
                replace(directory.resolve(RFQ), rfqWhole);
                if (endsInterval) {
                    final Path intervals = directory.resolve(RFQ_INTERVALS);
                    final List<String> rows = new ArrayList<>();
                    if (!Files.exists(intervals)) {
                        rows.add("from_s,to_s," + RFQ_COLUMNS);
                    }
                    for (final RfqLine line : report.rfqInterval()) {
                        rows.add(seconds(report.intervalStartNanos()) + "," + seconds(report.atNanos()) + ","
                                + rfqRow(line, false));
                    }
                    Files.write(intervals, rows, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                            StandardOpenOption.APPEND);
                }
                writeDealers(report.rfqDealers());
                if (endsInterval) {
                    writeDealerInterval(report);
                }
            }
            if (!report.agents().isEmpty()) {
                writeAgents(report);
            }
            replace(directory.resolve(SUMMARY), summary(report));
            return true;
        } catch (final IOException | RuntimeException e) {
            LOG.warn("Cannot write the report to {}: {}; the run goes on", directory, e.toString());
            return false;
        }
    }

    /** Each agent's protocols and book updates over the whole run (T-0136), rewritten each time. */
    private void writeAgents(final Report report) throws IOException {
        final List<String> rows = new ArrayList<>();
        rows.add(AGENT_COLUMNS);
        for (final AgentRow a : report.agents()) {
            rows.add(String.join(",", csv(a.agent()), csv(a.population()), Integer.toString(a.index()),
                    csv(a.kind()), csv(a.orderEntry()), csv(a.marketData()), Long.toString(a.bookUpdates())));
        }
        replace(directory.resolve(AGENTS), rows);
    }

    /** A text field as CSV writes it: quoted, its quotes doubled, if it holds a comma, a quote or a line break. */
    static String csv(final String text) {
        if (text.indexOf(',') < 0 && text.indexOf('"') < 0 && text.indexOf('\n') < 0 && text.indexOf('\r') < 0) {
            return text;
        }
        return '"' + text.replace("\"", "\"\"") + '"';
    }

    /** {@code Protocols:}: how many agents spoke each pair, most first, a tie in the order first met (T-0136). */
    private static String protocolsLine(final List<AgentRow> agents) {
        final Map<String, Integer> pairs = new LinkedHashMap<>();
        for (final AgentRow a : agents) {
            pairs.merge("order entry " + a.orderEntry() + ", market data " + a.marketData(), 1, Integer::sum);
        }
        final List<Map.Entry<String, Integer>> sorted = new ArrayList<>(pairs.entrySet());
        sorted.sort((x, y) -> Integer.compare(y.getValue(), x.getValue()));
        final List<String> parts = new ArrayList<>();
        for (final Map.Entry<String, Integer> pair : sorted) {
            parts.add(pair.getValue() + " agent(s) " + pair.getKey());
        }
        return "Protocols: " + String.join("; ", parts);
    }

    /** By dealer, and by client and dealer (T-0122), over the whole run. */
    private void writeDealers(final RfqDealers dealers) throws IOException {
        final List<String> rows = new ArrayList<>();
        rows.add(RFQ_DEALER_COLUMNS);
        for (final RfqDealers.Dealer d : dealers.dealers()) {
            final String party = d.partyId();
            rows.add(String.join(",", d.dealer(), d.population(), party == null ? "" : party,
                    Long.toString(d.invitations()), Long.toString(d.listLines()), Long.toString(d.quoted()),
                    Long.toString(d.declined()), Long.toString(d.won()), number(d.quoteRatio(), 3),
                    number(d.hitRatio(), 3), Long.toString(d.covered()), Long.toString(d.tradedAway()),
                    number(d.spreadToValueBps(), 3)));
        }
        replace(directory.resolve(RFQ_DEALERS), rows);
        final List<String> panels = new ArrayList<>();
        panels.add(RFQ_PANEL_COLUMNS);
        for (final RfqDealers.Panel p : dealers.panels()) {
            panels.add(String.join(",", p.client(), p.clientPopulation(), p.dealer(), Long.toString(p.named()),
                    Long.toString(p.clientRequests()), number(p.share(), 3)));
        }
        replace(directory.resolve(RFQ_PANELS), panels);
    }

    /** Each dealer's quotes, outcomes and spread to value over the interval just ended (T-0123), appended. */
    private void writeDealerInterval(final Report report) throws IOException {
        final Path intervals = directory.resolve(RFQ_DEALER_INTERVALS);
        final List<String> rows = new ArrayList<>();
        if (!Files.exists(intervals)) {
            rows.add(RFQ_DEALER_INTERVAL_COLUMNS);
        }
        for (final RfqDealers.Dealer d : report.rfqDealers().interval()) {
            rows.add(String.join(",", seconds(report.intervalStartNanos()), seconds(report.atNanos()), d.dealer(),
                    d.population(), Long.toString(d.quotes()), Long.toString(d.won()), Long.toString(d.covered()),
                    Long.toString(d.tradedAway()), number(d.spreadToValueBps(), 3)));
        }
        Files.write(intervals, rows, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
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

    /**
     * One instrument's RFQ row; {@code whole} for the whole run's file, which
     * alone has {@code counters_unanswered} (T-0121): over an interval a
     * counter sent in one and answered in the next would count wrong in both.
     */
    private String rfqRow(final RfqLine line, final boolean whole) {
        final Double spread = InstrumentFigures.number(targets, line.symbol(), RFQ_SPREAD_COLUMN);
        final double target = spread == null ? Double.NaN : spread / 2.0;
        final List<String> cells = new ArrayList<>(List.of(line.symbol(), Long.toString(line.sent()),
                Long.toString(line.refused()), Long.toString(line.traded()), Long.toString(line.passed()),
                Long.toString(line.expired()), Long.toString(line.forgotten()), Long.toString(line.open()),
                Long.toString(line.quoted()), Long.toString(line.quotesShown()), number(line.quotesPerRequest(), 3)));
        for (final long count : line.drew()) {
            cells.add(Long.toString(count));
        }
        cells.addAll(List.of(number(line.hitRatio(), 3), Long.toString(line.accepted()),
                Long.toString(line.acceptancesRefused()), Long.toString(line.invitations()),
                Long.toString(line.dealerQuoted()), Long.toString(line.dealerDeclined()),
                Long.toString(line.revisions()), Long.toString(line.withdrawals()),
                number(line.quotedToValueBps(), 3), number(line.tradedToValueBps(), 3), number(target, 3),
                number(line.quotedToValueBps() / target, 3), number(line.tradedToValueBps() / target, 3),
                Long.toString(line.rfqVolume()), Long.toString(line.requestsRecovered()),
                Long.toString(line.requestsLost()), Long.toString(line.quotesRecovered()),
                Long.toString(line.quotesLost())));
        final RfqLine.Lists lists = line.lists();
        cells.addAll(List.of(Long.toString(lists.linesSent()), Long.toString(lists.linesRefused()),
                Long.toString(lists.linesQuoted()), Long.toString(lists.linesTraded()),
                Long.toString(lists.linesPassed()), Long.toString(lists.linesExpired()),
                Long.toString(lists.linesForgotten()), Long.toString(lists.quotesShown()),
                Long.toString(lists.accepted()), Long.toString(lists.acceptancesRefused()),
                number(lists.quotesPerLine(), 3), number(lists.hitRatio(), 3), number(lists.quotedToValueBps(), 3),
                number(lists.tradedToValueBps(), 3), Long.toString(lists.dealerListLines())));
        final RfqLine.TwoWay two = line.twoWay();
        cells.addAll(List.of(Long.toString(two.sent()), Long.toString(two.refused()), Long.toString(two.quoted()),
                Long.toString(two.traded()), number(two.hitRatio(), 3), Long.toString(two.quotesShown()),
                Long.toString(two.dealerQuoted()), number(two.widthBps(), 3), number(two.tradedToValueBps(), 3),
                number(2.0 * line.quotedToValueBps(), 3)));
        final RfqLine.Counters counters = line.counters();
        cells.addAll(List.of(Long.toString(counters.sent()), Long.toString(counters.accepted()),
                Long.toString(counters.requoted()), Long.toString(counters.declined()),
                whole ? Long.toString(counters.unanswered()) : "", number(line.counteredShare(), 4),
                number(counters.improvementBps(), 3), number(counters.requoteImprovementBps(), 3)));
        final RfqLine.Covers covers = line.covers();
        cells.addAll(List.of(Long.toString(covers.trades()), number(covers.distanceBps(), 3)));
        // Timers (T-0129): empty where nothing was timed.
        final RfqLine.Timers timers = line.timers();
        cells.addAll(timers.any()
                ? List.of(Long.toString(timers.requests()), number(timers.windowSeconds(), 3),
                        Long.toString(timers.endedUnquoted()), Long.toString(timers.endedQuotesExpired()),
                        Long.toString(timers.quotes()), Long.toString(timers.quotesExpired()))
                : List.of("", "", "", "", "", ""));
        return String.join(",", cells);
    }

    private void rfqSummary(final Report report, final List<String> lines) {
        if (report.rfqRun().isEmpty()) {
            return;
        }
        final RfqTotals t = new RfqTotals();
        for (final RfqLine line : report.rfqRun()) {
            t.add(line, InstrumentFigures.number(targets, line.symbol(), RFQ_SPREAD_COLUMN));
        }
        lines.add(requestsLine(t));
        lines.add(listsLine(t, report.rfqLists()));
        twoWayLines(t, lines);
        counterLines(t, lines);
        final RfqDealers dealers = report.rfqDealers();
        lines.add(coversLine(t, dealers));
        lines.add("  cover distance by instrument, bp: " + quantiles(t.coverDistances));
        timersLine(t, lines);
        dealerLines(dealers, lines);
        lines.add("  hit ratio by instrument:          " + quantiles(t.hits));
        lines.add("  quoted to value / half the table's RFQ spread: " + quantiles(t.quotedRatios));
        lines.add("  traded to value / half the table's RFQ spread: " + quantiles(t.tradedRatios));
        lines.add(String.format(Locale.ROOT, "  unmatched: %d request record(s), %d report(s) or reject(s)",
                report.unmatchedRequests(), report.unmatchedFills()));
    }

    /** The summary's {@code RFQ:} line: the single requests' outcomes, and the recoveries at reconnects. */
    private static String requestsLine(final RfqTotals t) {
        return String.format(Locale.ROOT, "RFQ: %d request(s) sent; %d refused, %d traded, %d passed, %d expired, "
                        + "%d forgotten, %d open; %d quoted, %s quote(s) a request, hit ratio %s. At reconnects: "
                        + "%d request(s) recovered, %d lost; %d dealer quote(s) recovered, %d lost.", t.sent,
                t.refused, t.traded, t.passed, t.expired, t.forgotten, t.open, t.quoted,
                t.answered == 0L ? "no" : String.format(Locale.ROOT, "%.2f", (double) t.drawn / t.answered),
                t.quoted == 0L ? "none" : String.format(Locale.ROOT, "%.3f", (double) t.traded / t.quoted),
                t.requestsRecovered, t.requestsLost, t.quotesRecovered, t.quotesLost);
    }

    /** The summary's lists line (T-0119): the lists sent, their lines' outcomes, and the dealers they traded with. */
    private static String listsLine(final RfqTotals t, final RfqLists lists) {
        return String.format(Locale.ROOT, "  lists: %d sent, %s line(s) a list; their lines %d refused, %d traded, "
                        + "%d passed, %d expired, %d forgotten; %d quoted, hit ratio %s; %s.", lists.listsSent(),
                lists.listsSent() == 0L ? "no" : String.format(Locale.ROOT, "%.2f", lists.meanLength()),
                t.linesRefused, t.linesTraded, t.linesPassed, t.linesExpired, t.linesForgotten, t.linesQuoted,
                t.linesQuoted == 0L ? "none"
                        : String.format(Locale.ROOT, "%.3f", (double) t.linesTraded / t.linesQuoted),
                tradedWith(lists));
    }

    /** Two-way (T-0124): its share of single requests, and its hit ratio against the one-way requests'. */
    private static void twoWayLines(final RfqTotals t, final List<String> lines) {
        final long oneWayQuoted = t.quoted - t.twoWayQuoted;
        lines.add(String.format(Locale.ROOT, "  two-way: %d of %d single request(s) (%s); hit ratio %s, one-way %s.",
                t.twoWaySent, t.sent,
                t.sent == 0L ? "none" : String.format(Locale.ROOT, "%.1f%%", PERCENT * t.twoWaySent / t.sent),
                t.twoWayQuoted == 0L ? "none"
                        : String.format(Locale.ROOT, "%.3f", (double) t.twoWayTraded / t.twoWayQuoted),
                oneWayQuoted == 0L ? "none"
                        : String.format(Locale.ROOT, "%.3f", (double) (t.traded - t.twoWayTraded) / oneWayQuoted)));
        lines.add("  two-way width, bp of value:       " + quantiles(t.widths));
        lines.add("  two-way width / one-way spread:   " + quantiles(t.widthRatios));
    }

    /** Counters (T-0121): how many, their share of requests and lines, the dealers' answers. */
    private static void counterLines(final RfqTotals t, final List<String> lines) {
        final long asked = t.sent + t.linesSent;
        lines.add(String.format(Locale.ROOT, "  counters: %d of %d request(s) and line(s) (%s); %d accepted, "
                        + "%d re-quoted, %d declined, %d unanswered.", t.countersSent, asked,
                asked == 0L ? "none" : String.format(Locale.ROOT, "%.2f%%", PERCENT * t.countersSent / asked),
                t.countersAccepted, t.countersRequoted, t.countersDeclined, t.countersUnanswered));
        lines.add("  countered share by instrument:    " + quantiles(t.counterShares));
        lines.add("  counter improvement, bp of value: " + quantiles(t.improvements));
        lines.add("  re-quote improvement, bp:         " + quantiles(t.requoteImprovements));
    }

    /** Covers (T-0123): the clients' trades with one, and what the dealers were told. */
    private static String coversLine(final RfqTotals t, final RfqDealers dealers) {
        long dealersCovered = 0L;
        long dealersTradedAway = 0L;
        for (final RfqDealers.Dealer d : dealers.dealers()) {
            dealersCovered += d.covered();
            dealersTradedAway += d.tradedAway();
        }
        return String.format(Locale.ROOT, "  covers: %d trade(s) with a cover; dealers told %d cover(s) and %d "
                + "traded away.", t.coveredTrades, dealersCovered, dealersTradedAway);
    }

    /** Timers (T-0129): the windows asked and what ended by them, and the quotes' lives; nothing if none was timed. */
    private static void timersLine(final RfqTotals t, final List<String> lines) {
        final long requestsAndLines = t.sent + t.linesSent;
        if (t.timedRequests > 0L || t.timedQuotes > 0L) {
            lines.add(String.format(Locale.ROOT, "  timers: %d of %d request(s) and line(s) with a window (%s), %s s "
                    + "on average; %s ended with no quote, %s after their quotes expired; %d of %d timed quote(s) "
                    + "expired (%s).", t.timedRequests, requestsAndLines, percent(t.timedRequests, requestsAndLines),
                    t.timedRequests == 0L ? "none"
                            : String.format(Locale.ROOT, "%.2f", t.windowSeconds / t.timedRequests),
                    percent(t.endedUnquoted, t.timedRequests), percent(t.endedQuotesExpired, t.timedRequests),
                    t.quotesExpired, t.timedQuotes, percent(t.quotesExpired, t.timedQuotes)));
        }
    }

    /** The dealers' spreads to value, over the run and the last interval quoted, and how many a request named. */
    private static void dealerLines(final RfqDealers dealers, final List<String> lines) {
        final List<Double> dealerSpreads = new ArrayList<>();
        for (final RfqDealers.Dealer d : dealers.dealers()) {
            add(dealerSpreads, d.spreadToValueBps());
        }
        final List<Double> lastSpreads = new ArrayList<>();
        for (final RfqDealers.Dealer d : dealers.quotedInterval()) {
            add(lastSpreads, d.spreadToValueBps());
        }
        lines.add("  dealer spread to value, bp, run:  " + quantiles(dealerSpreads));
        lines.add("  the same, last interval quoted:   " + quantiles(lastSpreads));
        lines.add(String.format(Locale.ROOT, "  dealers named: %s a request, %s a list; invitations by dealer %s.",
                Double.isNaN(dealers.meanRequestDealers()) ? "none"
                        : String.format(Locale.ROOT, "%.2f", dealers.meanRequestDealers()),
                Double.isNaN(dealers.meanListDealers()) ? "none"
                        : String.format(Locale.ROOT, "%.2f", dealers.meanListDealers()),
                invitationRange(dealers)));
    }

    /** The fewest and most invitations a dealer had, or none. */
    private static String invitationRange(final RfqDealers dealers) {
        long fewest = Long.MAX_VALUE;
        long most = Long.MIN_VALUE;
        for (final RfqDealers.Dealer d : dealers.dealers()) {
            fewest = Math.min(fewest, d.invitations());
            most = Math.max(most, d.invitations());
        }
        return dealers.dealers().isEmpty() ? "none" : fewest + " to " + most;
    }

    /** How many lists traded with 1 to 5 or more dealers, or that the market invited none whole. */
    private static String tradedWith(final RfqLists lists) {
        if (lists.invitedWhole() == 0L) {
            return "no list invited whole";
        }
        return String.format(Locale.ROOT, "of %d list(s) invited whole, traded with 1 dealer %d, 2 dealers %d, "
                        + "3 dealers %d, 4 dealers %d, 5 or more %d", lists.invitedWhole(), lists.tradedWithDealers(1),
                lists.tradedWithDealers(2), lists.tradedWithDealers(3), lists.tradedWithDealers(4),
                lists.tradedWithDealers(5));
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
        lines.add("Unobserved (nobody subscribed): " + symbolsOrNone(unobserved));
        lines.add("Observed but not traded: " + symbolsOrNone(untraded));
        if (!spreadRatios.isEmpty() || !priceMoves.isEmpty() || !volatilityRatios.isEmpty()) {
            lines.add("Against the instrument table, over the instruments that have both:");
            lines.add("  |last price vs table price| %: " + quantiles(priceMoves));
            lines.add("  spread / table spread:        " + quantiles(spreadRatios));
            lines.add("  volatility / table volatility: " + quantiles(volatilityRatios));
        }
        if (!report.agents().isEmpty()) {
            lines.add(protocolsLine(report.agents()));
        }
        rfqSummary(report, lines);
        return lines;
    }

    /** The symbols, space-separated; or "none". */
    private static String symbolsOrNone(final List<String> symbols) {
        return symbols.isEmpty() ? "none" : String.join(" ", symbols);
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

    /** {@code part} of {@code whole} as a percentage to two places; "none" of none. */
    private static String percent(final long part, final long whole) {
        return whole == 0L ? "none" : String.format(Locale.ROOT, "%.2f%%", PERCENT * part / whole);
    }

    private static String number(final @Nullable Double value, final int decimals) {
        return value == null || value.isNaN() || value.isInfinite() ? ""
                : String.format(Locale.ROOT, "%." + decimals + "f", value);
    }

    /**
     * The RFQ figures of the whole run's lines, summed over the instruments or
     * gathered one by instrument, for the summary.
     */
    private static final class RfqTotals {

        long sent;
        long refused;
        long traded;
        long passed;
        long expired;
        long forgotten;
        long open;
        long quoted;
        long drawn;
        long answered;
        long requestsRecovered;
        long requestsLost;
        long quotesRecovered;
        long quotesLost;
        long linesRefused;
        long linesTraded;
        long linesPassed;
        long linesExpired;
        long linesForgotten;
        long linesQuoted;
        final List<Double> hits = new ArrayList<>();
        final List<Double> quotedRatios = new ArrayList<>();
        final List<Double> tradedRatios = new ArrayList<>();
        long twoWaySent;
        long twoWayQuoted;
        long twoWayTraded;
        final List<Double> widths = new ArrayList<>();
        final List<Double> widthRatios = new ArrayList<>();
        long countersSent;
        long countersAccepted;
        long countersRequoted;
        long countersDeclined;
        long countersUnanswered;
        long linesSent;
        final List<Double> counterShares = new ArrayList<>();
        final List<Double> improvements = new ArrayList<>();
        final List<Double> requoteImprovements = new ArrayList<>();
        long coveredTrades;
        final List<Double> coverDistances = new ArrayList<>();
        long timedRequests;
        double windowSeconds;
        long endedUnquoted;
        long endedQuotesExpired;
        long timedQuotes;
        long quotesExpired;

        /** Take in one instrument's line; {@code spread} is the table's RFQ spread for it, or null. */
        void add(final RfqLine line, final @Nullable Double spread) {
            addTimers(line.timers());
            coveredTrades += line.covers().trades();
            ReportWriter.add(coverDistances, line.covers().distanceBps());
            addCounters(line);
            twoWaySent += line.twoWay().sent();
            twoWayQuoted += line.twoWay().quoted();
            twoWayTraded += line.twoWay().traded();
            ReportWriter.add(widths, line.twoWay().widthBps());
            ReportWriter.add(widthRatios, line.twoWay().widthBps() / (2.0 * line.quotedToValueBps()));
            sent += line.sent();
            refused += line.refused();
            traded += line.traded();
            passed += line.passed();
            expired += line.expired();
            forgotten += line.forgotten();
            open += line.open();
            quoted += line.quoted();
            drawn += line.drawnQuotes();
            answered += line.settledAnswered();
            requestsRecovered += line.requestsRecovered();
            requestsLost += line.requestsLost();
            quotesRecovered += line.quotesRecovered();
            quotesLost += line.quotesLost();
            addLists(line.lists());
            ReportWriter.add(hits, line.hitRatio());
            if (spread != null) {
                ReportWriter.add(quotedRatios, line.quotedToValueBps() / (spread / 2.0));
                ReportWriter.add(tradedRatios, line.tradedToValueBps() / (spread / 2.0));
            }
        }

        /** The timed requests and quotes, and the windows weighted by the requests they were asked for. */
        private void addTimers(final RfqLine.Timers timers) {
            timedRequests += timers.requests();
            if (timers.requests() > 0L) {
                windowSeconds += timers.windowSeconds() * timers.requests();
            }
            endedUnquoted += timers.endedUnquoted();
            endedQuotesExpired += timers.endedQuotesExpired();
            timedQuotes += timers.quotes();
            quotesExpired += timers.quotesExpired();
        }

        /** The counters and their answers, and the lines sent they are a share of. */
        private void addCounters(final RfqLine line) {
            final RfqLine.Counters counters = line.counters();
            countersSent += counters.sent();
            countersAccepted += counters.accepted();
            countersRequoted += counters.requoted();
            countersDeclined += counters.declined();
            countersUnanswered += counters.unanswered();
            linesSent += line.lists().linesSent();
            ReportWriter.add(counterShares, line.counteredShare());
            ReportWriter.add(improvements, counters.improvementBps());
            ReportWriter.add(requoteImprovements, counters.requoteImprovementBps());
        }

        /** The lists' lines' outcomes. */
        private void addLists(final RfqLine.Lists lists) {
            linesRefused += lists.linesRefused();
            linesTraded += lists.linesTraded();
            linesPassed += lists.linesPassed();
            linesExpired += lists.linesExpired();
            linesForgotten += lists.linesForgotten();
            linesQuoted += lists.linesQuoted();
        }
    }
}

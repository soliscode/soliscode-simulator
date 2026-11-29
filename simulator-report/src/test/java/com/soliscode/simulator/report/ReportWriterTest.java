/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.report;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ReportWriter}: the whole run with the table's
 * targets beside it, interval rows appended, the summary, and a failure
 * to write that does not throw.
 */
final class ReportWriterTest {

    private static final long SECOND = 1_000_000_000L;

    @TempDir
    private Path directory;

    @Test
    void shouldWriteEachInstrumentBesideItsTargets() throws IOException {
        final ReportWriter writer = new ReportWriter(directory, Map.of(
                "AAA", Map.of("symbol", "AAA", "price", "100.00", "spread_bps", "2", "daily_volatility_pct", "1.5")));

        assertThat(writer.write(report(SECOND, 2 * SECOND), true)).isTrue();
        assertThat(writer.write(report(2 * SECOND, 3 * SECOND), true)).isTrue();

        final List<String> run = Files.readAllLines(directory.resolve(ReportWriter.INSTRUMENTS));
        assertThat(run).hasSize(3);
        assertThat(run.get(0)).startsWith("from_s,to_s,symbol,observed,trades,volume,last_price,price_target,");
        assertThat(run.get(1)).isEqualTo("0.000,3.000,AAA,true,4,400,101.0000,100.0000,1.000,100.5000,2.000,"
                + "3.000,2.000,1.500,50.0,90.0,3.000,1.500,2.000,12");
        assertThat(run.get(2)).isEqualTo("0.000,3.000,BBB,false,0,0,,,,,,,,,,0.0,,,,0");
        final List<String> intervals = Files.readAllLines(directory.resolve(ReportWriter.INTERVALS));
        assertThat(intervals).hasSize(5);
        assertThat(intervals.get(1)).startsWith("1.000,2.000,AAA,");
        assertThat(intervals.get(3)).startsWith("2.000,3.000,AAA,");
        assertThat(Files.readString(directory.resolve(ReportWriter.SUMMARY)))
                .contains("Report from 0.000 s to 3.000 s of simulated time: 2 instrument(s), 4 trade(s), 400 traded.")
                .contains("Unobserved (nobody subscribed): BBB")
                .contains("spread / table spread:        min 1.50, median 1.50");
    }

    @Test
    void shouldWriteRfqBesideHalfTheTablesSpreadOnlyForAScenarioWithRfq() throws IOException {
        final ReportWriter writer = new ReportWriter(directory, Map.of(
                "AAA", Map.of("symbol", "AAA", "price", "100.00", "rfq_spread_bps", "10")));
        assertThat(writer.write(report(0L, SECOND), true)).isTrue();
        assertThat(directory.resolve(ReportWriter.RFQ)).as("no RFQ in the scenario").doesNotExist();

        final RfqLine aaa = new RfqLine("AAA", 10, 1, 4, 3, 1, 0, 1, 7, 20, List.of(1L, 1L, 2L, 3L, 1L, 0L), 18,
                5, 1, 45, 20, 25, 2, 1, 6.0, 5.0, 40, 3, 2, 4, 1,
                new RfqLine.Lists(6, 1, 3, 2, 1, 1, 0, 9, 7, 3, 1, 4.0, 3.0, 12),
                new RfqLine.TwoWay(3, 1, 2, 1, 4, 5, 3.0, 4.0), new RfqLine.Counters(4, 2, 1, 0, 8.0, 5.0),
                new RfqLine.Covers(6, 0.4), new RfqLine.Timers(16, 5.5, 1, 2, 40, 3));
        final RfqLine bbb = new RfqLine("BBB", 0, 0, 0, 0, 0, 0, 0, 0, 0, List.of(0L, 0L, 0L, 0L, 0L, 0L), 0,
                0, 0, 0, 0, 0, 0, 0, Double.NaN, Double.NaN, 0, 0, 1, 0, 0);
        final Report base = report(SECOND, 3 * SECOND);
        final Report withRfq = new Report(base.startNanos(), base.intervalStartNanos(), base.atNanos(),
                base.returnIntervalNanos(), base.sessionNanos(), base.run(), base.interval(), List.of(aaa, bbb),
                List.of(aaa, bbb), 2, 3, new RfqLists(2, 6, 3, List.of(1L, 1L, 0L, 0L, 0L)));
        assertThat(writer.write(withRfq, true)).isTrue();

        final List<String> rfq = Files.readAllLines(directory.resolve(ReportWriter.RFQ));
        assertThat(rfq).hasSize(3);
        assertThat(rfq.get(0)).isEqualTo("from_s,to_s,symbol,sent,refused,traded,passed,expired,forgotten,open,"
                + "quoted,quotes_shown,quotes_per_request,drew_0,drew_1,drew_2,drew_3,drew_4,drew_5_plus,hit_ratio,"
                + "accepted,acceptances_refused,invitations,dealer_quoted,dealer_declined,revisions,withdrawals,"
                + "quoted_to_value_bps,traded_to_value_bps,to_value_target_bps,quoted_vs_target,traded_vs_target,"
                + "rfq_volume,requests_recovered,requests_lost,quotes_recovered,quotes_lost,list_lines_sent,"
                + "list_lines_refused,list_lines_quoted,list_lines_traded,list_lines_passed,list_lines_expired,"
                + "list_lines_forgotten,list_quotes_shown,list_accepted,list_acceptances_refused,"
                + "list_quotes_per_line,list_hit_ratio,list_quoted_edge_bps,list_traded_edge_bps,dealer_list_lines,"
                + "two_way_sent,two_way_refused,two_way_quoted,two_way_traded,two_way_hit_ratio,two_way_quotes_shown,"
                + "two_way_dealer_quoted,two_way_width_bps,two_way_traded_to_value_bps,one_way_spread_bps,"
                + "counters_sent,counters_accepted,counters_requoted,counters_declined,counters_unanswered,"
                + "countered_share,counter_improvement_bps,requote_improvement_bps,covered_trades,cover_distance_bps,"
                + "timed_requests,window_s,ended_unquoted,ended_quotes_expired,timed_quotes,quotes_expired");
        // 18 quotes over 8 settled requests; 4 traded of 7 quoted; 6 and 5 bp against half of 10.
        // The lines: 7 quotes over 4 settled lines; 2 traded of 3 quoted.
        // Two-way: 1 traded of 2 quoted; the one-way spread twice the 6 bp quoted to value.
        assertThat(rfq.get(1)).isEqualTo("0.000,3.000,AAA,10,1,4,3,1,0,1,7,20,2.250,1,1,2,3,1,0,0.571,5,1,45,20,25,"
                + "2,1,6.000,5.000,5.000,1.200,1.000,40,3,2,4,1,6,1,3,2,1,1,0,9,3,1,1.750,0.667,4.000,3.000,12,"
                + "3,1,2,1,0.500,4,5,3.000,4.000,12.000,"
                // Counters (T-0121): 4 sent, 1 without an answer, over 10 requests and 6 lines.
                + "4,2,1,0,1,0.2500,8.000,5.000,"
                // Covers (T-0123): 6 trades with one, 0.4 bp behind.
                + "6,0.400,"
                // Timers (T-0129): 16 timed at 5.5 s, 1 ended unquoted and 2 after their quotes expired; 3 of 40.
                + "16,5.500,1,2,40,3");
        assertThat(rfq.get(2)).isEqualTo("0.000,3.000,BBB,0,0,0,0,0,0,0,0,0,,0,0,0,0,0,0,,0,0,0,0,0,0,0,,,,,,0,"
                + "0,1,0,0,0,0,0,0,0,0,0,0,0,0,,,,,0,0,0,0,0,,0,0,,,,0,0,0,0,0,,,,0,,,,,,,");
        assertThat(Files.readAllLines(directory.resolve(ReportWriter.RFQ_INTERVALS))).hasSize(3)
                .element(1).asString().startsWith("1.000,3.000,AAA,10,")
                .as("counters_unanswered left empty in an interval")
                .endsWith(",4,2,1,0,,0.2500,8.000,5.000,6,0.400,16,5.500,1,2,40,3");
        assertThat(Files.readString(directory.resolve(ReportWriter.SUMMARY)))
                .contains("RFQ: 10 request(s) sent; 1 refused, 4 traded, 3 passed, 1 expired, 0 forgotten, 1 open; "
                        + "7 quoted, 2.25 quote(s) a request, hit ratio 0.571. At reconnects: 3 request(s) recovered, "
                        + "3 lost; 4 dealer quote(s) recovered, 1 lost.")
                .contains("  lists: 2 sent, 3.00 line(s) a list; their lines 1 refused, 2 traded, 1 passed, 1 expired, "
                        + "0 forgotten; 3 quoted, hit ratio 0.667; of 3 list(s) invited whole, traded with 1 dealer 1, "
                        + "2 dealers 1, 3 dealers 0, 4 dealers 0, 5 or more 0.")
                // 3 of 10 two-way; one-way 3 traded of 5 quoted; a width of 3 bp, a quarter of the 12 bp spread.
                .contains("  two-way: 3 of 10 single request(s) (30.0%); hit ratio 0.500, one-way 0.600.")
                .contains("  two-way width, bp of value:       min 3.00, median 3.00")
                .contains("  two-way width / one-way spread:   min 0.25, median 0.25")
                .contains("  counters: 4 of 16 request(s) and line(s) (25.00%); 2 accepted, 1 re-quoted, 0 declined, "
                        + "1 unanswered.")
                .contains("  counter improvement, bp of value: min 8.00, median 8.00")
                .contains("  re-quote improvement, bp:         min 5.00, median 5.00")
                .contains("  covers: 6 trade(s) with a cover; dealers told 0 cover(s) and 0 traded away.")
                .contains("  cover distance by instrument, bp: min 0.40, median 0.40")
                // Timers (T-0129): 16 of the 10 requests and 6 lines, at 5.5 s; 1 and 2 of 16; 3 of 40 quotes.
                .contains("  timers: 16 of 16 request(s) and line(s) with a window (100.00%), 5.50 s on average; "
                        + "6.25% ended with no quote, 12.50% after their quotes expired; 3 of 40 timed quote(s) "
                        + "expired (7.50%).")
                .contains("unmatched: 2 request record(s), 3 report(s) or reject(s)");
    }

    @Test
    void eachDealersCoversTradedAwaysAndSpreadAreWrittenOverTheRunAndEachIntervalAppended() throws IOException {
        final ReportWriter writer = new ReportWriter(directory, Map.of());
        final RfqLine aaa = new RfqLine("AAA", 1, 0, 1, 0, 0, 0, 0, 1, 2, List.of(0L, 0L, 1L, 0L, 0L, 0L), 2,
                1, 0, 2, 2, 0, 0, 0, 1.0, 1.0, 5, 0, 0, 0, 0);
        final RfqDealers.Dealer run = new RfqDealers.Dealer("D1", "keen", "11", 9, 0, 8, 1, 3, 2, 3, 10, 1.25);
        final RfqDealers.Dealer lately = new RfqDealers.Dealer("D1", "keen", "11", 0, 0, 0, 0, 1, 1, 0, 4, 0.75);
        final Report base = report(SECOND, 3 * SECOND);

        for (int k = 0; k < 2; k++) {
            assertThat(writer.write(new Report(base.startNanos(), base.intervalStartNanos(), base.atNanos(),
                    base.returnIntervalNanos(), base.sessionNanos(), base.run(), base.interval(), List.of(aaa),
                    List.of(aaa), 0, 0, RfqLists.NONE, new RfqDealers(List.of(run), List.of(), 1, 2, 0, 0,
                    List.of(lately))), true)).isTrue();
        }
        // The run's last report: an interval in which nobody quoted. Its file rows are its own (none), and the
        // summary gives the last interval quoted in.
        assertThat(writer.write(new Report(base.startNanos(), base.intervalStartNanos(), base.atNanos(),
                base.returnIntervalNanos(), base.sessionNanos(), base.run(), base.interval(), List.of(aaa),
                List.of(aaa), 0, 0, RfqLists.NONE, new RfqDealers(List.of(run), List.of(), 1, 2, 0, 0, List.of(),
                List.of(lately))), true)).isTrue();
        // An interval not ended appends nothing.
        assertThat(writer.write(new Report(base.startNanos(), base.intervalStartNanos(), base.atNanos(),
                base.returnIntervalNanos(), base.sessionNanos(), base.run(), base.interval(), List.of(aaa),
                List.of(aaa), 0, 0, RfqLists.NONE, new RfqDealers(List.of(run), List.of(), 1, 2, 0, 0,
                List.of(lately))), false)).isTrue();

        assertThat(Files.readAllLines(directory.resolve(ReportWriter.RFQ_DEALERS))).containsExactly(
                "dealer,population,party_id,invitations,list_lines,quoted,declined,won,quote_ratio,hit_ratio,"
                        + "covered,traded_away,spread_to_value_bps",
                "D1,keen,11,9,0,8,1,3,0.889,0.375,2,3,1.250");
        assertThat(Files.readAllLines(directory.resolve(ReportWriter.RFQ_DEALER_INTERVALS))).containsExactly(
                "from_s,to_s,dealer,population,quotes,won,covered,traded_away,spread_to_value_bps",
                "1.000,3.000,D1,keen,4,1,1,0,0.750",
                "1.000,3.000,D1,keen,4,1,1,0,0.750");
        assertThat(Files.readString(directory.resolve(ReportWriter.SUMMARY)))
                .contains("  covers: 0 trade(s) with a cover; dealers told 2 cover(s) and 3 traded away.")
                .contains("  dealer spread to value, bp, run:  min 1.25, median 1.25")
                .contains("  the same, last interval quoted:   min 0.75, median 0.75");
    }

    /** F-009 AC-18 (T-0136): each agent's protocols and book updates, rewritten with each report. */
    @Test
    void eachAgentsProtocolsAndBookUpdatesAreRewrittenWithEachReport() throws IOException {
        final ReportWriter writer = new ReportWriter(directory, Map.of());
        final Report base = report(0L, 60 * SECOND);
        final List<AgentRow> first = List.of(
                new AgentRow("SIM_AGENT1", "makers", 0, "MarketMakerAgent", "fix-4.4", "fix-4.4", 3),
                new AgentRow("SIM_AGENT2", "takers", 0, "NoiseAgent", "fix-4.4", "fix-5.0sp2", 5),
                new AgentRow("SIM_AGENT3", "takers", 1, "NoiseAgent", "fix-4.4", "fix-5.0sp2", 4));
        assertThat(writer.write(withAgents(base, first), true)).isTrue();
        assertThat(Files.readAllLines(directory.resolve(ReportWriter.AGENTS))).containsExactly(
                "agent,population,index,kind,order_entry,market_data,book_updates",
                "SIM_AGENT1,makers,0,MarketMakerAgent,fix-4.4,fix-4.4,3",
                "SIM_AGENT2,takers,0,NoiseAgent,fix-4.4,fix-5.0sp2,5",
                "SIM_AGENT3,takers,1,NoiseAgent,fix-4.4,fix-5.0sp2,4");
        assertThat(Files.readAllLines(directory.resolve(ReportWriter.SUMMARY))).contains(
                "Protocols: 2 agent(s) order entry fix-4.4, market data fix-5.0sp2; "
                        + "1 agent(s) order entry fix-4.4, market data fix-4.4");

        final List<AgentRow> later = List.of(
                new AgentRow("SIM_AGENT1", "makers", 0, "MarketMakerAgent", "fix-4.4", "fix-4.4", 9),
                new AgentRow("SIM_AGENT2", "takers", 0, "NoiseAgent", "fix-4.4", "fix-5.0sp2", 11),
                new AgentRow("SIM_AGENT3", "takers", 1, "NoiseAgent", "fix-4.4", "fix-5.0sp2", 10));
        assertThat(writer.write(withAgents(base, later), false)).isTrue();
        assertThat(Files.readAllLines(directory.resolve(ReportWriter.AGENTS))).as("rewritten, over the whole run")
                .hasSize(4).element(2).isEqualTo("SIM_AGENT2,takers,0,NoiseAgent,fix-4.4,fix-5.0sp2,11");
    }

    @Test
    void aPopulationNameHoldingACommaOrAQuoteIsQuotedInTheAgentsFile() throws IOException {
        final ReportWriter writer = new ReportWriter(directory, Map.of());
        assertThat(writer.write(withAgents(report(0L, SECOND), List.of(
                new AgentRow("SIM_AGENT1", "value,large \"A\"", 0, "ValueAgent", "fix-4.4", "fix-4.4", 1))),
                true)).isTrue();

        assertThat(Files.readAllLines(directory.resolve(ReportWriter.AGENTS)).get(1))
                .isEqualTo("SIM_AGENT1,\"value,large \"\"A\"\"\",0,ValueAgent,fix-4.4,fix-4.4,1");
    }

    @Test
    void noAgentsFileIsWrittenWhenNoAgentWasDescribed() throws IOException {
        assertThat(new ReportWriter(directory, Map.of()).write(report(0L, SECOND), true)).isTrue();

        assertThat(directory.resolve(ReportWriter.AGENTS)).doesNotExist();
        assertThat(Files.readString(directory.resolve(ReportWriter.SUMMARY))).doesNotContain("Protocols:");
    }

    @Test
    void aFailureToWriteShouldBeReportedNotThrown() throws IOException {
        final Path file = Files.writeString(directory.resolve("not-a-directory"), "x");

        assertThat(new ReportWriter(file, Map.of()).write(report(0L, SECOND), true)).isFalse();
    }

    private static Report withAgents(final Report base, final List<AgentRow> agents) {
        return new Report(base.startNanos(), base.intervalStartNanos(), base.atNanos(), base.returnIntervalNanos(),
                base.sessionNanos(), base.run(), base.interval(), base.rfqRun(), base.rfqInterval(),
                base.unmatchedRequests(), base.unmatchedFills(), base.rfqLists(), base.rfqDealers(), agents);
    }

        private static Report report(final long intervalStart, final long at) {
        final InstrumentLine aaa = new InstrumentLine("AAA", true, 4, 400, 101.0, 100.5, 2.0, 3.0, 50.0, 0.9, 3.0,
                12);
        final InstrumentLine bbb = new InstrumentLine("BBB", false, 0, 0, Double.NaN, Double.NaN, Double.NaN,
                Double.NaN, Double.NaN, 0.0, Double.NaN, 0);
        return new Report(0L, intervalStart, at, 30 * SECOND, ReportSettings.DEFAULT_SESSION_NANOS,
                List.of(aaa, bbb), List.of(aaa, bbb));
    }
}

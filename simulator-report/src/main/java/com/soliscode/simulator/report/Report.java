/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.report;

import java.util.List;
import java.util.Objects;

/**
 * Every instrument's figures as of one moment (F-010 R-08), over the
 * whole run and over the interval since the last report that ended one.
 * Times are simulated, in nanoseconds.
 *
 * @param startNanos          when the tape started
 * @param intervalStartNanos  when the interval started
 * @param atNanos             the moment reported
 * @param returnIntervalNanos how far apart the mid was sampled for volatility
 * @param sessionNanos        the trading day volatility is scaled to
 * @param run                 each instrument, since the tape started
 * @param interval            each instrument, over the interval
 * @param rfqRun              each instrument's RFQ figures since the tape
 *                            started; empty for a scenario without RFQ (#116)
 * @param rfqInterval         the same over the interval
 * @param unmatchedRequests   RFQ records no client's call confirmed
 * @param unmatchedFills      RFQ reports and rejects to a client that no
 *                            call claimed
 * @param rfqLists            RFQ lists over the whole run (T-0119)
 * @param rfqDealers          RFQ by dealer and by client over the whole run (T-0122)
 * @param agents              each agent described to the tape, in the
 *                            order it was described: its protocols and
 *                            book updates (T-0136); none if none was
 */
public record Report(long startNanos, long intervalStartNanos, long atNanos, long returnIntervalNanos,
                     long sessionNanos, List<InstrumentLine> run, List<InstrumentLine> interval,
                     List<RfqLine> rfqRun, List<RfqLine> rfqInterval, long unmatchedRequests,
                     long unmatchedFills, RfqLists rfqLists, RfqDealers rfqDealers, List<AgentRow> agents) {

    /** Copies the lists and checks that the RFQ lists and dealers are given. */
    public Report {
        agents = List.copyOf(agents);
        run = List.copyOf(run);
        interval = List.copyOf(interval);
        rfqRun = List.copyOf(rfqRun);
        rfqInterval = List.copyOf(rfqInterval);
        Objects.requireNonNull(rfqLists, "rfqLists");
        Objects.requireNonNull(rfqDealers, "rfqDealers");
    }

    /**
     * A report with nothing by agent (T-0122's fields).
     *
     * @param startNanosArg          when the tape started
     * @param intervalStartNanosArg  when the interval started
     * @param atNanosArg             the moment reported
     * @param returnIntervalNanosArg how far apart the mid was sampled for volatility
     * @param sessionNanosArg        the trading day volatility is scaled to
     * @param runArg                 each instrument, since the tape started
     * @param intervalArg            each instrument, over the interval
     * @param rfqRunArg              each instrument's RFQ figures since the tape started
     * @param rfqIntervalArg         the same over the interval
     * @param unmatchedRequestsArg   RFQ records no client's call confirmed
     * @param unmatchedFillsArg      RFQ reports and rejects to a client that no call claimed
     * @param rfqListsArg            RFQ lists over the whole run
     * @param rfqDealersArg          RFQ by dealer and by client over the whole run
     */
    public Report(final long startNanosArg, final long intervalStartNanosArg, final long atNanosArg,
                  final long returnIntervalNanosArg, final long sessionNanosArg, final List<InstrumentLine> runArg,
                  final List<InstrumentLine> intervalArg, final List<RfqLine> rfqRunArg,
                  final List<RfqLine> rfqIntervalArg, final long unmatchedRequestsArg, final long unmatchedFillsArg,
                  final RfqLists rfqListsArg, final RfqDealers rfqDealersArg) {
        this(startNanosArg, intervalStartNanosArg, atNanosArg, returnIntervalNanosArg, sessionNanosArg, runArg,
                intervalArg, rfqRunArg, rfqIntervalArg, unmatchedRequestsArg, unmatchedFillsArg, rfqListsArg,
                rfqDealersArg, List.of());
    }

    /**
     * A report with RFQ lists and nothing by dealer (T-0119's fields).
     *
     * @param startNanosArg          when the tape started
     * @param intervalStartNanosArg  when the interval started
     * @param atNanosArg             the moment reported
     * @param returnIntervalNanosArg how far apart the mid was sampled for volatility
     * @param sessionNanosArg        the trading day volatility is scaled to
     * @param runArg                 each instrument, since the tape started
     * @param intervalArg            each instrument, over the interval
     * @param rfqRunArg              each instrument's RFQ figures since the tape started
     * @param rfqIntervalArg         the same over the interval
     * @param unmatchedRequestsArg   RFQ records no client's call confirmed
     * @param unmatchedFillsArg      RFQ reports and rejects to a client that no call claimed
     * @param rfqListsArg            RFQ lists over the whole run
     */
    public Report(final long startNanosArg, final long intervalStartNanosArg, final long atNanosArg,
                  final long returnIntervalNanosArg, final long sessionNanosArg, final List<InstrumentLine> runArg,
                  final List<InstrumentLine> intervalArg, final List<RfqLine> rfqRunArg,
                  final List<RfqLine> rfqIntervalArg, final long unmatchedRequestsArg, final long unmatchedFillsArg,
                  final RfqLists rfqListsArg) {
        this(startNanosArg, intervalStartNanosArg, atNanosArg, returnIntervalNanosArg, sessionNanosArg, runArg,
                intervalArg, rfqRunArg, rfqIntervalArg, unmatchedRequestsArg, unmatchedFillsArg, rfqListsArg,
                RfqDealers.NONE);
    }

    /**
     * A report with RFQ and no list (#116's fields).
     *
     * @param startNanosArg          when the tape started
     * @param intervalStartNanosArg  when the interval started
     * @param atNanosArg             the moment reported
     * @param returnIntervalNanosArg how far apart the mid was sampled for volatility
     * @param sessionNanosArg        the trading day volatility is scaled to
     * @param runArg                 each instrument, since the tape started
     * @param intervalArg            each instrument, over the interval
     * @param rfqRunArg              each instrument's RFQ figures since the tape started
     * @param rfqIntervalArg         the same over the interval
     * @param unmatchedRequestsArg   RFQ records no client's call confirmed
     * @param unmatchedFillsArg      RFQ reports and rejects to a client that no call claimed
     */
    public Report(final long startNanosArg, final long intervalStartNanosArg, final long atNanosArg,
                  final long returnIntervalNanosArg, final long sessionNanosArg, final List<InstrumentLine> runArg,
                  final List<InstrumentLine> intervalArg, final List<RfqLine> rfqRunArg,
                  final List<RfqLine> rfqIntervalArg, final long unmatchedRequestsArg, final long unmatchedFillsArg) {
        this(startNanosArg, intervalStartNanosArg, atNanosArg, returnIntervalNanosArg, sessionNanosArg, runArg,
                intervalArg, rfqRunArg, rfqIntervalArg, unmatchedRequestsArg, unmatchedFillsArg, RfqLists.NONE);
    }

    /**
     * A report without RFQ.
     *
     * @param startNanosArg          when the tape started
     * @param intervalStartNanosArg  when the interval started
     * @param atNanosArg             the moment reported
     * @param returnIntervalNanosArg how far apart the mid was sampled for volatility
     * @param sessionNanosArg        the trading day volatility is scaled to
     * @param runArg                 each instrument, since the tape started
     * @param intervalArg            each instrument, over the interval
     */
    public Report(final long startNanosArg, final long intervalStartNanosArg, final long atNanosArg,
                  final long returnIntervalNanosArg, final long sessionNanosArg, final List<InstrumentLine> runArg,
                  final List<InstrumentLine> intervalArg) {
        this(startNanosArg, intervalStartNanosArg, atNanosArg, returnIntervalNanosArg, sessionNanosArg, runArg,
                intervalArg, List.of(), List.of(), 0L, 0L);
    }
}

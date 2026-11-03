package com.soliscode.simulator.report;

import java.util.List;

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
 */
public record Report(long startNanos, long intervalStartNanos, long atNanos, long returnIntervalNanos,
                     long sessionNanos, List<InstrumentLine> run, List<InstrumentLine> interval,
                     List<RfqLine> rfqRun, List<RfqLine> rfqInterval, long unmatchedRequests,
                     long unmatchedFills) {

    public Report {
        run = List.copyOf(run);
        interval = List.copyOf(interval);
        rfqRun = List.copyOf(rfqRun);
        rfqInterval = List.copyOf(rfqInterval);
    }

    /** A report without RFQ. */
    public Report(final long startNanosArg, final long intervalStartNanosArg, final long atNanosArg,
                  final long returnIntervalNanosArg, final long sessionNanosArg, final List<InstrumentLine> runArg,
                  final List<InstrumentLine> intervalArg) {
        this(startNanosArg, intervalStartNanosArg, atNanosArg, returnIntervalNanosArg, sessionNanosArg, runArg,
                intervalArg, List.of(), List.of(), 0L, 0L);
    }
}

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
 */
public record Report(long startNanos, long intervalStartNanos, long atNanos, long returnIntervalNanos,
                     long sessionNanos, List<InstrumentLine> run, List<InstrumentLine> interval) {

    public Report {
        run = List.copyOf(run);
        interval = List.copyOf(interval);
    }
}

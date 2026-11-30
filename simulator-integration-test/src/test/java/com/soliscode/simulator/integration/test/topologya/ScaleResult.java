/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.connector.LibraryLockTimes;
import com.soliscode.simulator.kernel.WallClockPacer;

/** What one scale measurement found (T-0054). Filled in by {@link ScaleHarness}; plain fields, one writer. */
final class ScaleResult {

    static final String CSV_HEADER = "instruments,agents,makers,value,momentum,noise,per_trader,requote_ms,"
            + "rate_hz,kernel_threads,seconds,wall_s,connect_ms,sent,sent_per_s,peak_sent_per_s,send_failures,"
            + "mean_send_us,slowest_send_ms,received_per_s,peak_received_per_s,market_data,exec_reports,fills,"
            + "order_rejects,cancel_rejects,sub_failures,session_drops,decode_failures,agents_failed,"
            + "connectors_not_ready,worst_backlog,be_dropped,worst_be_dropped,handler_errors,mean_lock_queue,"
            + "peak_lock_queue,heap_mb,gc_ms,cores_kernel,cores_poll,cores_scheduler,cores_market_jvm,"
            + "makers_sent_per_s_each,market_resting_orders,market_order_pool,system_load,"
            + "market_queue,sched_working_s,sched_sends,sched_send_s,most_behind_s,busy_polls,poll_fragments,"
            + "poll_held_s,poll_wait_s,longest_poll_held_ms,lock_sends,send_wait_s,send_held_s,"
            + "longest_send_wait_ms,acked,mean_ack_us,slowest_ack_ms,acks_over_10ms";
    private static final double NANOS_PER_SECOND = 1_000_000_000.0;
    private static final double NANOS_PER_MILLI = 1_000_000.0;

    long marketStartMillis;
    long connectMillis;
    double simulatedSeconds;
    double wallSeconds;
    long sent;
    long makersSent;
    double systemLoadAverage;
    long sendFailures;
    double meanSendMicros;
    double slowestSendMillis;
    long peakSentPerSecond;
    long peakReceivedPerSecond;
    long marketDataEvents;
    long executionReports;
    long fills;
    long orderRejects;
    long cancelRejects;
    long subscriptionFailures;
    long sessionDrops;
    long decodeFailures;
    int agentsFailed;
    int connectorsNotReady;
    long worstMustDeliverBacklog;
    long bestEffortDropped;
    long worstBestEffortDropped;
    long handlerErrors;
    double meanLockQueue;
    int peakLockQueue;
    long heapUsedMegabytes;
    long gcMillis;
    Map<String, Double> cpuCoresByGroup = new LinkedHashMap<>();
    String rejectReasons = "";
    /** Progress intervals ({@value ScaleHarness#PROGRESS_SECONDS} s) in which no market data arrived. */
    int marketDataStalls;
    /** Market data events in the progress interval that had the fewest. */
    long fewestMarketDataInInterval = -1L;
    /** Instruments with a two-sided book whose book never changed after settling, or none quoted. */
    int unchangedInstruments;
    /** How the scheduler's thread kept pace with the wall clock. */
    WallClockPacer.@Nullable Pacing pacing;
    /** Sends made on the scheduler's thread, from wakeups, and their time, lock wait included. */
    long schedulerSends;
    double schedulerSendSeconds;
    /** The library lock over the run. */
    LibraryLockTimes.@Nullable Snapshot locks;
    /** Orders, cancels, and replaces whose first report came back, and how long that took. */
    long acknowledged;
    double meanAckMicros;
    double slowestAckMillis;
    long acksOver10Millis;
    /** The round trips of the calls made in the measured window, by type, in nanoseconds, sorted (T-0138). */
    Map<ScaleHarness.CallType, long[]> roundTrips = Map.of();
    /** Calls still unanswered after the run's final wait. */
    long unanswered;
    /** Answers to ids no call returned, after the run's final wait. */
    long unpaired;
    /** The FIXP sessions' {@code fixpNotApplied} and {@code fixpUnrecovered} at the end. */
    long fixpNotApplied;
    long fixpUnrecovered;

    private final ScaleRun run;

    ScaleResult(final ScaleRun runArg) {
        this.run = runArg;
    }

    /**
     * Whether the run held together: everyone logged on throughout, nobody failed, nothing lost or
     * undecodable, market data arrived in every progress interval, and every instrument's book moved.
     */
    boolean healthy() {
        return agentsFailed == 0 && connectorsNotReady == 0 && sessionDrops == 0L && decodeFailures == 0L
                && sendFailures == 0L && subscriptionFailures == 0L && marketDataStalls == 0
                && unchangedInstruments == 0;
    }

    double sentPerSecond() {
        return wallSeconds == 0.0 ? 0.0 : sent / wallSeconds;
    }

    double receivedPerSecond() {
        return wallSeconds == 0.0 ? 0.0 : (marketDataEvents + executionReports + cancelRejects) / wallSeconds;
    }

    String csvRow() {
        return String.format(Locale.ROOT,
                "%d,%d,%d,%d,%d,%d,%d,%d,%.2f,%d,%d,%.1f,%d,%d,%.0f,%d,%d,%.1f,%.1f,%.0f,%d,%d,%d,%d,%d,%d,%d,%d,%d,"
                        + "%d,%d,%d,%d,%d,%d,%.2f,%d,%d,%d,%.2f,%.2f,%.2f,%.2f,%.1f,%d,%d,%.1f,%d",
                run.instruments(), run.agents(), run.makers(), run.valueTraders(), run.momentumTraders(),
                run.noiseTraders(), run.instrumentsPerTrader(), run.requoteMillis(), run.traderRateHz(),
                run.kernelThreads(), run.seconds(), wallSeconds, connectMillis, sent, sentPerSecond(),
                peakSentPerSecond, sendFailures, meanSendMicros, slowestSendMillis, receivedPerSecond(),
                peakReceivedPerSecond, marketDataEvents, executionReports, fills, orderRejects, cancelRejects,
                subscriptionFailures, sessionDrops, decodeFailures, agentsFailed, connectorsNotReady,
                worstMustDeliverBacklog, bestEffortDropped, worstBestEffortDropped, handlerErrors, meanLockQueue,
                peakLockQueue, heapUsedMegabytes, gcMillis, cores("sim-kernel"), cores("sim-poll"),
                cores("sim-scheduler"), cores("market-and-jvm"), makerSentPerSecondEach(),
                run.marketRestingOrders(), run.marketOrderPool(), systemLoadAverage, run.marketQueue())
                + String.format(Locale.ROOT,
                ",%.2f,%d,%.2f,%.2f,%d,%d,%.2f,%.2f,%.2f,%d,%.2f,%.2f,%.2f,%d,%.1f,%.1f,%d",
                schedulerWorkingSeconds(), schedulerSends, schedulerSendSeconds, mostBehindSeconds(),
                lock().busyPolls(), lock().pollFragments(), lock().busyPollHeldNanos() / NANOS_PER_SECOND,
                lock().pollWaitNanos() / NANOS_PER_SECOND, lock().longestPollHeldNanos() / NANOS_PER_MILLI,
                lock().sends(), lock().sendWaitNanos() / NANOS_PER_SECOND, lock().sendHeldNanos() / NANOS_PER_SECOND,
                lock().longestSendWaitNanos() / NANOS_PER_MILLI, acknowledged, meanAckMicros, slowestAckMillis,
                acksOver10Millis);
    }

    private double schedulerWorkingSeconds() {
        final WallClockPacer.Pacing p = pacing;
        return p == null ? 0.0 : p.workingNanos() / NANOS_PER_SECOND;
    }

    private double mostBehindSeconds() {
        final WallClockPacer.Pacing p = pacing;
        return p == null ? 0.0 : p.mostBehindNanos() / NANOS_PER_SECOND;
    }

    private LibraryLockTimes.Snapshot lock() {
        final LibraryLockTimes.Snapshot l = locks;
        return l == null ? new LibraryLockTimes.Snapshot(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L) : l;
    }

    /** Where the time went: the scheduler's thread, the library lock, and the market's answers. */
    String describeTime() {
        final LibraryLockTimes.Snapshot l = lock();
        return String.format(Locale.ROOT,
                "  scheduler thread: %.1f s of %.1f wall s running steps, %.1f s of it in %d sends (%.0f us each);"
                        + " furthest behind %.1f s%n"
                        + "  library lock, polls: %d that read %d fragments (%.1f each), held %.1f s (%.0f%% of wall,"
                        + " %.0f us a poll, %.1f us a fragment, longest %.1f ms), waited %.1f s%n"
                        + "  library lock, sends: %d, waited %.1f s (%.0f us each, longest %.1f ms), held %.1f s"
                        + " (%.1f us each)%n"
                        + "  market's first answer: %d, mean %.0f us, slowest %.1f ms, %d over 10 ms",
                schedulerWorkingSeconds(), wallSeconds, schedulerSendSeconds, schedulerSends,
                schedulerSends == 0L ? 0.0 : schedulerSendSeconds * 1e6 / schedulerSends, mostBehindSeconds(),
                l.busyPolls(), l.pollFragments(),
                l.busyPolls() == 0L ? 0.0 : l.pollFragments() / (double) l.busyPolls(),
                l.busyPollHeldNanos() / NANOS_PER_SECOND,
                wallSeconds == 0.0 ? 0.0 : 100.0 * l.busyPollHeldNanos() / NANOS_PER_SECOND / wallSeconds,
                l.busyPolls() == 0L ? 0.0 : l.busyPollHeldNanos() / 1_000.0 / l.busyPolls(),
                l.pollFragments() == 0L ? 0.0 : l.busyPollHeldNanos() / 1_000.0 / l.pollFragments(),
                l.longestPollHeldNanos() / NANOS_PER_MILLI, l.pollWaitNanos() / NANOS_PER_SECOND,
                l.sends(), l.sendWaitNanos() / NANOS_PER_SECOND,
                l.sends() == 0L ? 0.0 : l.sendWaitNanos() / 1_000.0 / l.sends(),
                l.longestSendWaitNanos() / NANOS_PER_MILLI,
                l.sendHeldNanos() / NANOS_PER_SECOND, l.sends() == 0L ? 0.0 : l.sendHeldNanos() / 1_000.0 / l.sends(),
                acknowledged, meanAckMicros, slowestAckMillis, acksOver10Millis);
    }

    /** Messages a second from one market maker, averaged over the makers. */
    double makerSentPerSecondEach() {
        return run.makers() == 0 || wallSeconds == 0.0 ? 0.0 : makersSent / wallSeconds / run.makers();
    }

    String describe() {
        return String.format(Locale.ROOT,
                "Scale run: %d instruments, %d agents (%d makers, %d value, %d momentum, %d noise), %d s%n"
                        + "  healthy: %s%n"
                        + "  market start %d ms, logons %d ms, ran %.1f simulated s in %.1f wall s%n"
                        + "  sent     %d (%.0f/s, peak %d/s), failures %d, mean send %.1f us, slowest %.1f ms;"
                        + " each maker %.1f/s at a %d ms requote interval%n"
                        + "  received %.0f/s (peak %d/s): market data %d, reports %d of which fills %d%n"
                        + "  market data: %d of the %d s intervals had none, the fewest in one was %d;"
                        + " instruments whose book never changed %d%n"
                        + "  refused: orders %d, cancels and replaces %d, subscriptions %d%s%n"
                        + "  agents failed %d, connectors not ready %d, session drops %d, decode failures %d,"
                        + " handler errors %d%n"
                        + "  must-deliver backlog, worst agent %d; best-effort dropped %d (worst agent %d)%n"
                        + "  library lock: %.2f threads waiting on average, %d at most%n"
                        + "  heap %d MB, GC %d ms, machine load %.1f, cores: %s%n%s",
                run.instruments(), run.agents(), run.makers(), run.valueTraders(), run.momentumTraders(),
                run.noiseTraders(), run.seconds(), healthy(), marketStartMillis, connectMillis, simulatedSeconds,
                wallSeconds, sent, sentPerSecond(), peakSentPerSecond, sendFailures, meanSendMicros,
                slowestSendMillis, makerSentPerSecondEach(), run.requoteMillis(), receivedPerSecond(),
                peakReceivedPerSecond, marketDataEvents, executionReports,
                fills, marketDataStalls, ScaleHarness.PROGRESS_SECONDS, fewestMarketDataInInterval,
                unchangedInstruments, orderRejects, cancelRejects, subscriptionFailures, rejectReasons, agentsFailed,
                connectorsNotReady, sessionDrops, decodeFailures, handlerErrors, worstMustDeliverBacklog,
                bestEffortDropped, worstBestEffortDropped, meanLockQueue, peakLockQueue, heapUsedMegabytes,
                gcMillis, systemLoadAverage, coresText(), describeTime());
    }

    private double cores(final String group) {
        return cpuCoresByGroup.getOrDefault(group, 0.0);
    }

    private String coresText() {
        final StringBuilder text = new StringBuilder();
        for (final Map.Entry<String, Double> entry : cpuCoresByGroup.entrySet()) {
            text.append(String.format(Locale.ROOT, "%s %.2f  ", entry.getKey(), entry.getValue()));
        }
        return text.toString().trim();
    }
}

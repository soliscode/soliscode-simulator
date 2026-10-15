package com.soliscode.simulator.integration.test.topologya;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** What one scale measurement found (T-0054). Filled in by {@link ScaleHarness}; plain fields, one writer. */
final class ScaleResult {

    static final String CSV_HEADER = "instruments,agents,makers,value,momentum,noise,per_trader,requote_ms,"
            + "rate_hz,kernel_threads,seconds,wall_s,connect_ms,sent,sent_per_s,peak_sent_per_s,send_failures,"
            + "mean_send_us,slowest_send_ms,received_per_s,peak_received_per_s,market_data,exec_reports,fills,"
            + "order_rejects,cancel_rejects,sub_failures,session_drops,decode_failures,agents_failed,"
            + "connectors_not_ready,worst_backlog,be_dropped,worst_be_dropped,handler_errors,mean_lock_queue,"
            + "peak_lock_queue,heap_mb,gc_ms,cores_kernel,cores_poll,cores_scheduler,cores_market_jvm,"
            + "makers_sent_per_s_each,market_resting_orders,market_order_pool,system_load,"
            + "market_queue";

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
                run.marketRestingOrders(), run.marketOrderPool(), systemLoadAverage, run.marketQueue());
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
                        + "  heap %d MB, GC %d ms, machine load %.1f, cores: %s",
                run.instruments(), run.agents(), run.makers(), run.valueTraders(), run.momentumTraders(),
                run.noiseTraders(), run.seconds(), healthy(), marketStartMillis, connectMillis, simulatedSeconds,
                wallSeconds, sent, sentPerSecond(), peakSentPerSecond, sendFailures, meanSendMicros,
                slowestSendMillis, makerSentPerSecondEach(), run.requoteMillis(), receivedPerSecond(),
                peakReceivedPerSecond, marketDataEvents, executionReports,
                fills, marketDataStalls, ScaleHarness.PROGRESS_SECONDS, fewestMarketDataInInterval,
                unchangedInstruments, orderRejects, cancelRejects, subscriptionFailures, rejectReasons, agentsFailed,
                connectorsNotReady, sessionDrops, decodeFailures, handlerErrors, worstMustDeliverBacklog,
                bestEffortDropped, worstBestEffortDropped, meanLockQueue, peakLockQueue, heapUsedMegabytes,
                gcMillis, systemLoadAverage, coresText());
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

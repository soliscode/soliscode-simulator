/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.app.BuiltProtocols;
import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.connector.TradingStatusRequests;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-003 AC-86 (T-0138, R-33): the round trip of new orders, cancels and
 * replaces, from just before the agent's call to the first report or
 * cancel reject for its ClOrdID reaching the agent's mailbox, on FIXP 1.1
 * and on FIX 4.4, against a fresh embedded market (release 0.1.35) for each
 * run, with the same load. On demand only (the F-003 design, "Latency"):
 * <pre>
 * mvn -pl simulator-integration-test -Djacoco.skip=true -Dlatency.run=true \
 *     -Dsimulator.test.extra.flags=-Xmx4g -Dtest=OrderEntryLatencyTest \
 *     -Dsurefire.failIfNoSpecifiedTests=false test
 * </pre>
 * Two loads, and for each six runs, the protocols alternated: a light one,
 * a maker and one {@link LatencyProbeAgent} at 40 orders a second; and a
 * loaded one, the harness's generated run of 39 agents on 20 instruments
 * with the same trader beside them, 40 in all. Each run settles for 10 s
 * and is measured for 60 s, and appends its figures to {@value #CSV}. A run
 * that left a call unanswered or an answer unpaired, measured fewer than
 * 1,000 calls of a type, or counted a decode failure or a FIXP message not
 * applied or unrecovered, fails the test: its figures are not taken.
 */
final class OrderEntryLatencyTest {

    private static final Logger LOG = LoggerFactory.getLogger(OrderEntryLatencyTest.class);
    private static final String CSV = "target/latency/order-entry.csv";
    private static final String HEADER = "protocol,load,run,type,count,mean_us,p50_us,p90_us,p99_us,max_us";
    /** Runs of each protocol and load; {@code latency.runs} sets fewer, for a look at the harness alone. */
    private static final int RUNS = Integer.getInteger("latency.runs", 3);
    private static final int SETTLE_SECONDS = 10;
    /** The measured time of a run; {@code latency.seconds} sets another, for a look at the harness alone. */
    private static final int MEASURED_SECONDS = Integer.getInteger("latency.seconds", 60);
    private static final int SAMPLE_FLOOR = 1_000;
    private static final double PROBE_RATE_HZ = 40.0;
    /** $95.00: five dollars under where every instrument starts, so the trader's orders rest. */
    private static final long PROBE_PRICE_TICKS = 9_500L;
    private static final double NANOS_PER_MICRO = 1_000.0;
    /**
     * Lines under {@code market:} for a FIXP run: binary order entry on the loopback, and each FIXP session's
     * retained messages held to 2 MB, as the embedded market shares the test's heap (the F-003 design).
     */
    private static final String FIXP_MARKET_SETTINGS = """
              order-entry:
                fixp:
                  bind-host: 127.0.0.1
                  retention:
                    memory-max-bytes: 2MB
            """;

    @Test
    @EnabledIfSystemProperty(named = "latency.run", matches = "true")
    void measuresTheRoundTripOnFixpAndOnFix44(@TempDir final Path work) throws IOException {
        final Path csv = Path.of(CSV);
        Files.createDirectories(csv.getParent());
        if (!Files.exists(csv)) {
            Files.write(csv, List.of(HEADER), StandardCharsets.UTF_8);
        }
        final Map<String, List<double[]>> byProtocolLoadType = new LinkedHashMap<>();
        for (final Load load : Load.values()) {
            for (int run = 1; run <= RUNS; run++) {
                for (final Deployment.Protocol protocol : List.of(Deployment.Protocol.FIX_4_4, fixp())) {
                    final Path directory = Files.createDirectories(
                            work.resolve(load.label + "-" + protocol.name() + "-" + run));
                    final ScaleResult result = new ScaleHarness(load.run(), options(protocol))
                            .execute(directory);
                    final List<String> rows = new ArrayList<>();
                    for (final ScaleHarness.CallType type : ScaleHarness.CallType.values()) {
                        final long[] trips = result.roundTrips.getOrDefault(type, new long[0]);
                        final double[] figures = figures(trips);
                        rows.add(String.format(Locale.ROOT, "%s,%s,%d,%s,%d,%.1f,%.1f,%.1f,%.1f,%.1f",
                                protocol.name(), load.label, run, type.name().toLowerCase(Locale.ROOT),
                                trips.length, figures[1], figures[2], figures[3], figures[4], figures[5]));
                        byProtocolLoadType.computeIfAbsent(protocol.name() + "," + load.label + ","
                                + type.name().toLowerCase(Locale.ROOT), _ -> new ArrayList<>()).add(figures);
                    }
                    Files.write(csv, rows, StandardCharsets.UTF_8, StandardOpenOption.APPEND);
                    LOG.info("Latency run {} {} {}: load average {}, {}", load.label, protocol.name(), run,
                            ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage(),
                            String.join(" | ", rows));
                    checkTaken(result, protocol.name() + " " + load.label + " run " + run);
                }
            }
        }
        LOG.info("Latency, the means over {} runs:\n{}", RUNS, table(byProtocolLoadType));
    }

    /** A run whose figures can be taken: nothing lost, unanswered or unpaired, and enough of each type. */
    private static void checkTaken(final ScaleResult result, final String run) {
        assertThat(result.unanswered).as("%s: calls unanswered after the final wait", run).isZero();
        assertThat(result.unpaired).as("%s: answers no call returned the id of", run).isZero();
        assertThat(result.decodeFailures).as("%s: inboundDecodeFailures", run).isZero();
        assertThat(result.fixpNotApplied).as("%s: fixpNotApplied", run).isZero();
        assertThat(result.fixpUnrecovered).as("%s: fixpUnrecovered", run).isZero();
        for (final ScaleHarness.CallType type : ScaleHarness.CallType.values()) {
            assertThat(result.roundTrips.getOrDefault(type, new long[0]).length)
                    .as("%s: %s round trips measured", run, type).isGreaterThanOrEqualTo(SAMPLE_FLOOR);
        }
    }

    /** Count, mean, p50, p90, p99 and max, in microseconds but the count, of sorted round trips in nanoseconds. */
    private static double[] figures(final long[] sorted) {
        if (sorted.length == 0) {
            return new double[6];
        }
        double sum = 0.0;
        for (final long trip : sorted) {
            sum += trip;
        }
        return new double[] {sorted.length, sum / sorted.length / NANOS_PER_MICRO,
            percentile(sorted, 0.50), percentile(sorted, 0.90), percentile(sorted, 0.99),
            sorted[sorted.length - 1] / NANOS_PER_MICRO};
    }

    private static double percentile(final long[] sorted, final double q) {
        final int rank = (int) Math.ceil(q * sorted.length);
        return sorted[Math.max(0, rank - 1)] / NANOS_PER_MICRO;
    }

    /** The F-003 design's table: each protocol, load and type, its figures the means over the runs. */
    private static String table(final Map<String, List<double[]>> runs) {
        final StringBuilder text = new StringBuilder(
                "| Protocol | Load | Type | Count | Mean µs | p50 µs | p90 µs | p99 µs | Max µs |\n"
                        + "|----------|------|------|-------|---------|--------|--------|--------|--------|\n");
        for (final Map.Entry<String, List<double[]>> entry : runs.entrySet()) {
            final double[] mean = new double[6];
            for (final double[] figures : entry.getValue()) {
                for (int i = 0; i < mean.length; i++) {
                    mean[i] += figures[i] / entry.getValue().size();
                }
            }
            final String[] key = entry.getKey().split(",");
            text.append(String.format(Locale.ROOT, "| %s | %s | %s | %.0f | %.0f | %.0f | %.0f | %.0f | %.0f |%n",
                    key[0], key[1], key[2], mean[0], mean[1], mean[2], mean[3], mean[4], mean[5]));
        }
        return text.toString();
    }

    private static Deployment.Protocol fixp() {
        final Map<String, String> settings = Map.of(Deployment.Protocol.APPLICATION, TopologyAFixture.FIXP_APPLICATION);
        return new Deployment.Protocol("fixp-1.1", settings,
                BuiltProtocols.CATALOG.traits(Deployment.Role.ORDER_ENTRY, "fixp-1.1", settings));
    }

    private static ScaleHarness.Options options(final Deployment.Protocol protocol) {
        return new ScaleHarness.Options(protocol, TradingStatusRequests.MARKET_DATA,
                SETTLE_SECONDS * 1_000_000_000L, 1, PROBE_PRICE_TICKS, PROBE_RATE_HZ,
                BuiltProtocols.of(protocol).isFixp() ? FIXP_MARKET_SETTINGS : "");
    }

    /** The two loads. */
    private enum Load {
        /** A maker and the latency trader on one instrument: the protocols' own cost. */
        LIGHT("light", new ScaleRun(1, 1, 0, 0, 0, 1, SETTLE_SECONDS + MEASURED_SECONDS, 100, 2.0, 2, 5, 5,
                512, 1_024, 128, null, SETTLE_SECONDS)),
        /**
         * 39 of the harness's generated agents on 20 instruments of at most 6 characters, and the latency
         * trader, whose cancels the generated agents seldom send: the cost under load.
         */
        LOADED("loaded", new ScaleRun(20, 3, 12, 12, 12, 5, SETTLE_SECONDS + MEASURED_SECONDS, 100, 2.0, 4, 10, 5,
                2_048, 16_384, 1_024, null, SETTLE_SECONDS));

        private final String label;
        private final ScaleRun scaleRun;

        Load(final String labelArg, final ScaleRun runArg) {
            this.label = labelArg;
            this.scaleRun = runArg;
        }

        ScaleRun run() {
            return scaleRun;
        }
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.MarketLink;
import com.soliscode.simulator.app.StopSignal;
import com.soliscode.simulator.cli.SimulatorCli;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Run-command smoke (F-008): scenario files run end to end through
 * {@link SimulatorCli}, exactly as the command line runs them, against
 * the embedded market. The fixture supplies only the market; the run
 * builds its own kernel, FIX runtime, and sessions.
 */
final class ScenarioRunSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(ScenarioRunSmokeTest.class);
    private static final Pattern FILLS = Pattern.compile("fills=(\\d+)");
    private static final Pattern TRADED = Pattern.compile("traded=(\\d+)");
    /** How long a run's agents may take to log on, with room for a loaded machine. */
    private static final long SESSIONS_OPEN_WITHIN_SECONDS = 60L;

    @TempDir
    private Path directory;
    @Nullable private TopologyAFixture fixture;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    /// The simulator's directories in the temporary folder before the test ran.
    private List<String> directoriesBefore = List.of();

    @BeforeEach
    void startMarket() throws IOException {
        directoriesBefore = simulatorDirectories();
        fixture = TopologyAFixture.startWithoutConnectors(ArtioConnectorBootstrap.BootstrapConfig.defaults());
    }

    @AfterEach
    void stopMarket() throws IOException {
        final TopologyAFixture f = fixture;
        if (f != null) {
            f.close();
        }
        // However the run ended (its duration, a stop, a logon that failed, no market at all),
        // the connector removed what it wrote (T-0048).
        assertThat(simulatorDirectories()).as("the simulator's directories in the temporary folder")
                .isEqualTo(directoriesBefore);
    }

    private static List<String> simulatorDirectories() throws IOException {
        try (Stream<Path> entries = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            return entries.map(entry -> entry.getFileName().toString())
                    .filter(name -> name.startsWith("simulator-artio-") || name.startsWith("simulator-aeron-"))
                    .sorted()
                    .toList();
        }
    }

    @Test
    void runsABoundedScenarioToItsDurationAndLeavesCleanly() throws IOException {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();

        final Queue<String> reports = ObservedMarketLink.newRecord();
        final long started = System.nanoTime();
        final int status = run(f, scenarioFile("scenarios/short-run.yaml"), new StopSignal(),
                ObservedMarketLink.observing(reports, _ -> { }));
        final double wallSeconds = (System.nanoTime() - started) / 1e9;
        final String printed = out.toString(StandardCharsets.UTF_8);
        LOG.info("Run-command smoke: exit={} wall={}s output:\n{}{}", status, String.format("%.1f", wallSeconds),
                printed, err.toString(StandardCharsets.UTF_8));

        assertThat(status).isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(err.toString(StandardCharsets.UTF_8)).isEmpty();
        assertThat(printed).containsPattern(
                "Scenario short-run ran 5\\.000 s of simulated time in \\d+\\.\\d{3} s and reached its duration\\.");
        assertThat(wallSeconds).as("five simulated seconds take five on the wall clock").isGreaterThanOrEqualTo(5.0);
        assertThat(printed).contains("SIM_AGENT1").contains("market_maker[0]")
                .contains("SIM_AGENT2").contains("momentum[0]")
                .contains("SIM_AGENT3").contains("noise[0]");
        assertThat(totalFills(printed)).as("fill reports across the three agents").isPositive();
        // The report (F-010 R-08), in the run's own directory; its trades count each trade once.
        final Path run;
        try (Stream<Path> runs = Files.list(directory.resolve("runs"))) {
            run = runs.findFirst().orElseThrow();
        }
        assertThat(run.getFileName().toString()).startsWith("short-run-");
        final List<String> report = Files.readAllLines(run.resolve("report.csv"));
        assertThat(report.get(0)).startsWith("from_s,to_s,symbol,observed,trades,volume,");
        assertThat(report).hasSize(2);
        final String[] aapl = report.get(1).split(",", -1);
        final long[] traded = tradedQuantities(printed);
        assertThat(traded).hasSize(3);
        assertThat(traded[0]).as("everything the takers traded, they traded with the maker; the market's trades: %s "
                + "in %s, and the reports each agent was given:%n%s", aapl[5], aapl[4], String.join("\n", reports))
                .isEqualTo(traded[1] + traded[2]);
        assertThat(aapl[2]).isEqualTo("AAPL");
        assertThat(aapl[3]).isEqualTo("true");
        assertThat(Long.parseLong(aapl[4]) * 2).as("trades, against the fill reports the summary counts")
                .isEqualTo(totalFills(printed));
        assertThat(Long.parseLong(aapl[5])).as("volume").isEqualTo(traded[0]);
        assertThat(run.resolve("report.txt")).content().contains("Report from 0.000 s to 5.");

        // A clean exit: the market has no session of ours left to drop.
        f.awaitNoOrderEntrySession("SIM_AGENT1.OE");
        assertThat(f.dropSessionFromMarket("SIM_AGENT1.OE")).as("order-entry session still logged on").isFalse();
        assertThat(f.dropMarketDataSessionFromMarket("SIM_AGENT1.MD")).as("market-data session still logged on")
                .isFalse();
    }

    @Test
    void runsAnOngoingScenarioUntilStopped() throws IOException {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();
        final StopSignal stop = new StopSignal();
        final Thread operator = new Thread(() -> {
            final long until = System.nanoTime() + 3_000_000_000L;
            while (System.nanoTime() < until) {
                LockSupport.parkNanos(50_000_000L);
            }
            stop.request();
        }, "operator");
        operator.start();

        // The agent-behaviours scenario gives no duration: it runs until stopped.
        final int status = run(f, scenarioFile("scenarios/agent-behaviours.yaml"), stop);
        final String printed = out.toString(StandardCharsets.UTF_8);

        assertThat(status).isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(printed).contains("Scenario agent-behaviours ran").contains("and was stopped.");
        assertThat(totalFills(printed)).isPositive();
        f.awaitNoOrderEntrySession("SIM_AGENT3.OE");
        assertThat(f.dropSessionFromMarket("SIM_AGENT3.OE")).as("order-entry session still logged on").isFalse();
    }

    @Test
    void aSessionDroppedByTheMarketDoesNotFailTheRun() throws IOException {
        // T-0071: the run fails only when no agent holds its sessions for longer than the limit. Here
        // the market drops one agent's order-entry session; the others stay on, so the run goes on past
        // the 2 s limit to its stop, and the dropped agent reconnects (F-003 R-10).
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();
        final Path deployment = directory.resolve("deployment.yaml");
        Files.writeString(deployment, """
                schema_version: 1
                deployment:
                  market:
                    unreachable_limit: 2s
                    connect_to: { host: 127.0.0.1, port_a: %d, port_b: %d }
                """.formatted(f.orderEntryPort(), f.marketDataPort()));
        final StopSignal stop = new StopSignal();
        final CountDownLatch holding = new CountDownLatch(1);
        final boolean[] dropped = new boolean[1];
        // Dropped once the agent holds its sessions, however long logging on takes (T-0077): at a fixed
        // time it could still be logging on, on a loaded machine.
        final Thread operator = new Thread(() -> {
            try {
                if (holding.await(SESSIONS_OPEN_WITHIN_SECONDS, TimeUnit.SECONDS)) {
                    dropped[0] = f.dropSessionFromMarket("SIM_AGENT1.OE");
                    pause(6_000_000_000L);
                }
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            } finally {
                stop.request();
            }
        }, "operator");
        operator.start();

        final int status = SimulatorCli.execute(
                new String[] {"run", scenarioFile("scenarios/agent-behaviours.yaml").toString(), deployment.toString(),
                        "--runs", directory.resolve("runs").toString()},
                print(out), print(err), stop, ObservedMarketLink.observing(ObservedMarketLink.newRecord(), agent -> {
                    if ("SIM_AGENT1".equals(agent.value())) {
                        holding.countDown();
                    }
                }));
        joinQuietly(operator);

        assertThat(dropped[0]).as("the market had the session to drop").isTrue();
        assertThat(status).as(err.toString(StandardCharsets.UTF_8)).isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("Scenario agent-behaviours ran")
                .contains("and was stopped.");
        assertThat(f.dropSessionFromMarket("SIM_AGENT1.OE"))
                .as("the dropped agent reconnected and was logged out at the end").isFalse();
    }

    @Test
    void startsNoAgentWhenASessionCannotLogOn() throws IOException {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();
        // Something that accepts a connection on the market-data port and never speaks FIX.
        try (ServerSocket mute = new ServerSocket(0)) {
            final int status = SimulatorCli.execute(
                    new String[] {"run", scenarioFile("scenarios/short-run.yaml").toString(), "--host", "127.0.0.1",
                            "--oe-port", Integer.toString(f.orderEntryPort()),
                            "--md-port", Integer.toString(mute.getLocalPort())},
                    print(out), print(err), new StopSignal(), ArtioMarketLink::connect);
            final String complaint = err.toString(StandardCharsets.UTF_8);

            assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
            assertThat(complaint).contains("cannot run")
                    .contains("could not log on the sessions of SIM_AGENT1")
                    .contains("SIM_AGENT1.MD");
            assertThat(out.toString(StandardCharsets.UTF_8)).as("no run, so no summary").isEmpty();
            assertThat(f.dropSessionFromMarket("SIM_AGENT1.OE"))
                    .as("the order-entry session that did log on was logged out again").isFalse();
        }
    }

    @Test
    void saysSoWhenTheMarketIsNotThere() throws IOException {
        final int nothingListening = FreePort.allocate();

        final int status = SimulatorCli.execute(
                new String[] {"run", scenarioFile("scenarios/short-run.yaml").toString(), "--host", "127.0.0.1",
                        "--oe-port", Integer.toString(nothingListening),
                        "--md-port", Integer.toString(nothingListening)},
                print(out), print(err), new StopSignal(), ArtioMarketLink::connect);

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(err.toString(StandardCharsets.UTF_8))
                .contains("cannot reach the market's order-entry port at 127.0.0.1:" + nothingListening);
    }

    private static void pause(final long nanos) {
        final long until = System.nanoTime() + nanos;
        while (System.nanoTime() < until) {
            LockSupport.parkNanos(50_000_000L);
        }
    }

    private static void joinQuietly(final Thread thread) {
        try {
            thread.join();
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private int run(final TopologyAFixture f, final Path scenario, final StopSignal stop) {
        return run(f, scenario, stop, ArtioMarketLink::connect);
    }

    private int run(final TopologyAFixture f, final Path scenario, final StopSignal stop,
                    final Function<ArtioMarketLink.Address, MarketLink> markets) {
        return SimulatorCli.execute(
                new String[] {"run", scenario.toString(), "--host", "127.0.0.1",
                        "--oe-port", Integer.toString(f.orderEntryPort()),
                        "--md-port", Integer.toString(f.marketDataPort()), "--runs",
                        directory.resolve("runs").toString()},
                print(out), print(err), stop, markets);
    }

    /** Copy a scenario from the test classpath to a file, since the command takes a path. */
    private Path scenarioFile(final String resource) throws IOException {
        final Path file = directory.resolve(Path.of(resource).getFileName().toString());
        try (InputStream in = ScenarioRunSmokeTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as("scenario resource %s", resource).isNotNull();
            Files.copy(in, file);
        }
        return file;
    }

    private static long[] tradedQuantities(final String summary) {
        return TRADED.matcher(summary).results().mapToLong(m -> Long.parseLong(m.group(1))).toArray();
    }

    private static long totalFills(final String summary) {
        final Matcher fills = FILLS.matcher(summary);
        long total = 0L;
        while (fills.find()) {
            total += Long.parseLong(fills.group(1));
        }
        return total;
    }

    private static PrintStream print(final ByteArrayOutputStream bytes) {
        return new PrintStream(bytes, true, StandardCharsets.UTF_8);
    }
}

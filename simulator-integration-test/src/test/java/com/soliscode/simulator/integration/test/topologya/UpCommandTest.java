/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.MarketLink;
import com.soliscode.simulator.app.ScenarioRunException;
import com.soliscode.simulator.app.StopSignal;
import com.soliscode.simulator.app.market.MarketProcess;
import com.soliscode.simulator.cli.SimulatorCli;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code up} on a bundle whose deployment launches the market (F-010
 * R-05 to R-07, AC-07, AC-08): the market's release jar is started as a
 * separate process, the scenario runs against it over FIX, and nothing
 * the command started is left running however the run ends. Each test
 * checks for the market's process itself, by the id it recorded.
 *
 * <p>The jar is the release the build tests against ({@code
 * market.version}), from the local Maven repository.
 */
final class UpCommandTest {

    private static final Logger LOG = LoggerFactory.getLogger(UpCommandTest.class);
    private static final String RELEASE = Objects.requireNonNull(System.getProperty("market.version"),
            "market.version, which the build passes to the tests");
    /**
     * How long a launched market may take to be ready. It usually takes about 10 s; on a machine loaded
     * to an average of 55 (12 cores) one took 87 s, and others more than 60 s (T-0077). Twice the slowest
     * seen: a test waits only until the market is ready, so the margin costs nothing when it starts.
     */
    private static final String READY_TIMEOUT = "ready_timeout: 180s";
    /** How long a run may take to start the market, log its agents on, and end after being stopped. */
    private static final Duration RUN_LIMIT = Duration.ofSeconds(300);
    private static final long TRADING_SECONDS = 4L;
    /** The agents in the test's bundle: a market maker and two noise traders. */
    private static final int AGENTS = 3;

    @TempDir
    private Path directory;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    /** Agents whose sessions the market has accepted, counted by {@link OpenCounting}. */
    private final AtomicInteger opened = new AtomicInteger();

    @AfterEach
    void nothingIsLeftRunning() throws IOException {
        assertThat(marketProcesses()).as("market processes this JVM started").isEmpty();
        final Path pid = pidFile();
        if (pid != null) {
            final long marketPid = Long.parseLong(Files.readString(pid).trim());
            assertThat(ProcessHandle.of(marketPid).map(ProcessHandle::isAlive).orElse(false))
                    .as("the market's process %d", marketPid).isFalse();
        }
    }

    @Test
    void runsToTheScenarioDurationAndStopsTheMarket() throws IOException {
        final Path bundle = bundle("duration: 5s", READY_TIMEOUT);

        final int status = up(bundle, new StopSignal(), ArtioMarketLink::connect);

        assertThat(status).as(text(err)).isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(text(out))
                .containsPattern("Scenario up-test ran 5\\.000 s of simulated time in \\d+\\.\\d{3} s"
                        + " and reached its duration\\.")
                .contains("SIM_AGENT1").contains("fills=");
        assertThat(text(err)).isEmpty();
        final Path run = runDirectory();
        assertThat(run.resolve(MarketProcess.LOG)).content().contains("VENUE_READY");
        assertThat(run.resolve(MarketProcess.CONFIGURATION)).content().contains("symbol: \"ON\"")
                .contains("target-comp-id: \"SIM_AGENT2.MD\"");
        assertThat(run.resolve("summary.txt")).content().contains("reached its duration");
        // The report (F-010 R-08): each instrument observed and traded, with no table to set targets.
        final List<String> report = Files.readAllLines(run.resolve("report.csv"));
        assertThat(report).hasSize(3);
        assertThat(report.get(1)).startsWith("0.000,5.000,AAA,true,");
        assertThat(report.get(2)).startsWith("0.000,5.000,ON,true,");
        assertThat(Long.parseLong(report.get(1).split(",")[4])).as("AAA trades").isPositive();
        assertThat(run.resolve("report.txt")).content().contains("Unobserved (nobody subscribed): none")
                .contains("Protocols: 3 agent(s) order entry fix-4.4, market data fix-4.4");
        // F-009 AC-18 (T-0136): each agent's protocols and the books given to it.
        final List<String> agents = Files.readAllLines(run.resolve("report-agents.csv"));
        assertThat(agents).hasSize(AGENTS + 1);
        assertThat(agents.get(1)).startsWith("SIM_AGENT1,makers,0,MarketMakerAgent,fix-4.4,fix-4.4,");
    }

    /**
     * F-010 AC-28, F-009 AC-18 (T-0136): a bundle whose noise traders'
     * market data is FIX 5.0 SP2 over FIXT.1.1. The launched market is told
     * so in md-fix.dialects, refuses a BeginString other than its
     * binding's, and the noise traders are given books, which only their
     * FIXT.1.1 sessions carry.
     */
    @Test
    void runsABundleWhoseNoiseTradersMarketDataIsFix50Sp2() throws IOException {
        final Path bundle = bundle("duration: 5s", READY_TIMEOUT, """
                  protocols:
                    populations:
                      - { population: noise, market_data: { protocol: fix-5.0sp2 } }
                """, "", "30s");

        final int status = up(bundle, new StopSignal(), ArtioMarketLink::connect);

        assertThat(status).as(text(err)).isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(text(out)).contains(" oe=fix-4.4 md=fix-5.0sp2 ");
        // The noise traders trade, on the FIXT.1.1 sessions' market data and the FIX 4.4 order entry beside them.
        final List<String> noise = text(out).lines().filter(line -> line.contains(" noise[")).toList();
        assertThat(noise).hasSize(2).allSatisfy(line -> {
            assertThat(line).contains(" oe=fix-4.4 md=fix-5.0sp2 ");
            final Matcher traded = Pattern.compile("traded=(\\d+)").matcher(line);
            assertThat(traded.find()).as(line).isTrue();
            assertThat(Long.parseLong(traded.group(1))).as("traded by %s", line).isPositive();
        });
        final Path run = runDirectory();
        assertThat(run.resolve(MarketProcess.CONFIGURATION)).content()
                .contains("'[SIM_AGENT1.MD]': \"fix.4.4.standard\"")
                .contains("'[SIM_AGENT2.MD]': \"fix.5.0sp2.standard\"")
                .contains("'[SIM_AGENT3.MD]': \"fix.5.0sp2.standard\"");
        final List<String> agents = Files.readAllLines(run.resolve("report-agents.csv"));
        assertThat(agents).hasSize(AGENTS + 1);
        for (final String row : agents.subList(2, AGENTS + 1)) {
            assertThat(row).contains(",noise,").contains(",fix-4.4,fix-5.0sp2,");
            assertThat(Long.parseLong(row.substring(row.lastIndexOf(',') + 1)))
                    .as("books given to %s over FIXT.1.1", row).isPositive();
        }
        assertThat(run.resolve("report.txt")).content().contains("Protocols: 2 agent(s) order entry fix-4.4, "
                + "market data fix-5.0sp2; 1 agent(s) order entry fix-4.4, market data fix-4.4");
    }

    /**
     * F-010 AC-29, F-009 R-11 (T-0138): a bundle whose noise traders'
     * order entry is FIXP 1.1 with the market's SBE schema. The launched
     * market is told to turn binary order entry on, on a port of its
     * choosing, which the simulator reads from its readiness file, and to
     * take the noise traders' order-entry sessions as FIXP; the noise
     * traders trade over it.
     */
    @Test
    void runsABundleWhoseNoiseTradersOrderEntryIsFixp() throws IOException {
        final Path bundle = bundle("duration: 5s", READY_TIMEOUT, """
                  sessions: { status_requests: market_data }
                  protocols:
                    populations:
                      - { population: noise, order_entry: { protocol: fixp-1.1, application: oe-sbe-v1 } }
                """, "", "30s");

        final int status = up(bundle, new StopSignal(), ArtioMarketLink::connect);

        assertThat(status).as(text(err)).isEqualTo(SimulatorCli.EXIT_OK);
        final List<String> noise = text(out).lines().filter(line -> line.contains(" noise[")).toList();
        assertThat(noise).hasSize(2).allSatisfy(line -> {
            assertThat(line).contains(" oe=fixp-1.1 md=fix-4.4 ");
            final Matcher traded = Pattern.compile("traded=(\\d+)").matcher(line);
            assertThat(traded.find()).as(line).isTrue();
            assertThat(Long.parseLong(traded.group(1))).as("traded over FIXP by %s", line).isPositive();
        });
        final Path run = runDirectory();
        final String configuration = Files.readString(run.resolve(MarketProcess.CONFIGURATION));
        // Binary order entry on, on a port of the market's choosing, beside the settings market.yaml gives.
        assertThat(configuration).contains("    fixp:\n").contains("\n      enabled: true\n      port: 0\n")
                .containsPattern("target-comp-id: \"SIM_AGENT2.OE\"\\s+protocol: \"FIXP\"")
                .containsPattern("target-comp-id: \"SIM_AGENT3.OE\"\\s+protocol: \"FIXP\"")
                .containsPattern("target-comp-id: \"SIM_AGENT1.OE\"\\s+heartbeat-interval");
        final List<String> agents = Files.readAllLines(run.resolve("report-agents.csv"));
        assertThat(agents).hasSize(AGENTS + 1);
        assertThat(agents.get(1)).contains(",makers,").contains(",fix-4.4,fix-4.4,");
        for (final String row : agents.subList(2, AGENTS + 1)) {
            assertThat(row).contains(",noise,").contains(",fixp-1.1,fix-4.4,");
        }
    }

    /**
     * A market whose clock the bundle sets nine hours behind this
     * machine's runs and trades: the simulator writes the anchor its
     * time counts from, and the market's time is the bundle's (T-0080).
     * The orders are stamped in the market's time
     * ({@code ArtioSessionSenderLockingTest}); release 0.1.23 does not
     * read an order's {@code TransactTime}, so this run cannot show it
     * (market request M-20).
     */
    @Test
    void aMarketWhoseClockIsMovedRunsOnTheBundlesTime() throws IOException {
        final Path bundle = bundle("duration: 5s", READY_TIMEOUT);
        final Path settings = bundle.resolve("market.yaml");
        final String start = Instant.now().minus(Duration.ofHours(9)).truncatedTo(ChronoUnit.SECONDS).toString();
        Files.writeString(settings, Files.readString(settings)
                .replace("  config:\n", "  clock:\n    start: \"" + start + "\"\n  config:\n")
                .replaceAll("(?m)^  market\\.clock\\.(anchor|start): .*\n", ""));

        final int status = up(bundle, new StopSignal(), ArtioMarketLink::connect);

        assertThat(status).as(text(err)).isEqualTo(SimulatorCli.EXIT_OK);
        final Path run = runDirectory();
        assertThat(run.resolve(MarketProcess.CONFIGURATION)).content().contains("start: \"" + start + "\"")
                .contains("anchor: ");
        assertThat(run.resolve(MarketProcess.LOG)).content().contains("CUSTOM CLOCK");
        final List<String> report = Files.readAllLines(run.resolve("report.csv"));
        assertThat(Long.parseLong(report.get(1).split(",")[4])).as("AAA trades").isPositive();
    }

    /**
     * An accelerated scenario runs its simulated time at its rate, and the
     * market's clock runs as fast (T-0081): 30 s of the scenario in about
     * 3 s, with the market told the rate, from the start market.yaml gives.
     */
    @Test
    void anAcceleratedScenarioRunsItsTimeAndTheMarketsClockAtItsRate() throws IOException {
        final Path bundle = bundle("duration: 30s, time_mode: ACCELERATED, time_rate: 10", READY_TIMEOUT);
        final Path settings = bundle.resolve("market.yaml");
        final String start = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        Files.writeString(settings, Files.readString(settings)
                .replace("  config:\n", "  clock:\n    start: \"" + start + "\"\n  config:\n")
                .replaceAll("(?m)^  market\\.clock\\.(anchor|start): .*\n", ""));

        final long began = System.nanoTime();
        final int status = up(bundle, new StopSignal(), ArtioMarketLink::connect);

        assertThat(status).as(text(err)).isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(text(out)).containsPattern("Scenario up-test ran 30\\.000 s of simulated time in [0-9]\\.\\d{3} s"
                + " and reached its duration\\.");
        assertThat(Duration.ofNanos(System.nanoTime() - began)).as("far less than 30 s, start-up included")
                .isLessThan(Duration.ofSeconds(28));
        final Path run = runDirectory();
        assertThat(run.resolve(MarketProcess.CONFIGURATION)).content().contains("rate: 10.0").contains("anchor: ");
        assertThat(run.resolve(MarketProcess.LOG)).content().contains("rate=10.0");
        final List<String> report = Files.readAllLines(run.resolve("report.csv"));
        assertThat(Long.parseLong(report.get(1).split(",")[4])).as("AAA trades").isPositive();
    }

    @Test
    void aStopEndsAnOpenEndedRunInOrder() {
        final Path bundle = bundle("duration: ongoing", READY_TIMEOUT);
        final StopSignal stop = new StopSignal();

        final CompletableFuture<Integer> status = CompletableFuture.supplyAsync(
                () -> up(bundle, stop, this::counting));
        awaitTrading(status);
        stop.request();

        assertThat(status.orTimeout(RUN_LIMIT.toSeconds(), TimeUnit.SECONDS).join()).as(text(err))
                .isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(text(out)).contains("Scenario up-test ran").contains("and was stopped");
    }

    @Test
    void aFailedLogonStopsTheMarket() {
        final Path bundle = bundle("duration: 5s", READY_TIMEOUT);

        final int status = up(bundle, new StopSignal(), _ -> new RefusingLink());

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("cannot run").contains("refused by the test");
    }

    @Test
    void anInvalidBundleStartsNothing() throws IOException {
        final Path bundle = bundle("duration: 5s", READY_TIMEOUT);
        Files.writeString(bundle.resolve("market.yaml"), "market:\n  instruments: []\n");

        final int status = up(bundle, new StopSignal(), ArtioMarketLink::connect);

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("market.yaml: market.instruments: the simulator writes it");
        assertThat(directory.resolve("runs")).doesNotExist();
    }

    @Test
    void aBundleThatLeavesAMarketSettingUnsetStartsNothing() throws IOException {
        // T-0079: every setting of the release is set or left out, checked before the market starts.
        final Path bundle = bundle("duration: 5s", READY_TIMEOUT);
        final Path settings = bundle.resolve("market.yaml");
        Files.writeString(settings, Files.readString(settings).replace("    depth: 10\n", "")
                .replace("  topology: \"SINGLE_PROCESS\"\n", "  topology: \"SINGLE_PROCESS\"\n  no-such-setting: 1\n"));

        final int status = up(bundle, new StopSignal(), ArtioMarketLink::connect);

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains(bundle + ": 2 problems")
                .contains("market.yaml: market.no-such-setting: market " + RELEASE + " has no such setting")
                .contains("market.yaml: market.market-data.depth: not set; set it, or name it under left-out: with "
                        + "the reason (market " + RELEASE + "'s default: 10)");
        assertThat(directory.resolve("runs")).doesNotExist();
    }

    @Test
    void aMarketNotReadyInTimeFailsTheRunAndShowsItsLog() {
        // 1 s: the market can be ready in 3 s, the timeout this test had until T-0134.
        final Path bundle = bundle("duration: 5s", "ready_timeout: 1s");

        final int status = up(bundle, new StopSignal(), ArtioMarketLink::connect);

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        // The market's log is shown: its end, or, on a machine too busy for the market to have
        // written anything in 1 s, that it is empty (T-0070).
        assertThat(text(err)).contains("the market was not ready within 1 s")
                .containsPattern("the end of the market's log|the market's log, .*, has nothing in it");
    }

    @Test
    void aMarketThatExitsDuringTheRunFailsTheRunAndShowsItsLog() throws IOException {
        final Path bundle = bundle("duration: ongoing", READY_TIMEOUT);

        final CompletableFuture<Integer> status = CompletableFuture.supplyAsync(
                () -> up(bundle, new StopSignal(), this::counting));
        awaitTrading(status);
        final long marketPid = Long.parseLong(Files.readString(Objects.requireNonNull(pidFile())).trim());
        ProcessHandle.of(marketPid).ifPresent(ProcessHandle::destroyForcibly);

        assertThat(status.orTimeout(RUN_LIMIT.toSeconds(), TimeUnit.SECONDS).join())
                .isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("the market exited during the run, with status 137")
                .contains("the end of the market's log");
    }

    @Test
    void aMarketThatStopsAnsweringFailsTheRunAndShowsItsLog() throws IOException, InterruptedException {
        // The market's process stays alive but answers nothing, as one out of heap did in T-0059 (T-0071).
        // The agents propose a 2 s heartbeat, so they find the silence within seconds, and the run gives
        // them 5 s to reach the market again.
        final Path bundle = bundle("duration: ongoing", READY_TIMEOUT,
                "  sessions: { heartbeat_interval: 2s }\n", "    unreachable_limit: 5s\n", "5s");

        final CompletableFuture<Integer> status = CompletableFuture.supplyAsync(
                () -> up(bundle, new StopSignal(), this::counting));
        awaitTrading(status);
        final long marketPid = Long.parseLong(Files.readString(Objects.requireNonNull(pidFile())).trim());
        assertThat(new ProcessBuilder("kill", "-STOP", Long.toString(marketPid)).start().waitFor()).isZero();

        assertThat(status.orTimeout(RUN_LIMIT.toSeconds(), TimeUnit.SECONDS).join())
                .isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("no agent has held its sessions with the market for more than 5 s "
                        + "(deployment.market.unreachable_limit): the market is not answering")
                .contains("the end of the market's log");
        assertThat(ProcessHandle.of(marketPid).map(ProcessHandle::isAlive).orElse(false))
                .as("the stopped market was killed after its stop timeout").isFalse();
    }

    private int up(final Path bundle, final StopSignal stop,
                   final Function<ArtioMarketLink.Address, MarketLink> markets) {
        final int status = SimulatorCli.execute(new String[] {"up", bundle.toString(), "--runs",
                directory.resolve("runs").toString()}, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), stop, markets);
        LOG.info("up exited {}:\n{}{}", status, text(out), text(err));
        return status;
    }

    /**
     * Wait until every agent's sessions are logged on, then a few seconds
     * more, in which they trade. Not a fixed time after the market is
     * ready: on a busy machine the agents can take longer than that to log
     * on (T-0070). Fails at once if the run ends first.
     */
    private void awaitTrading(final CompletableFuture<Integer> status) {
        Awaitility.await("every agent logged on").atMost(RUN_LIMIT)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> opened.get() == AGENTS || status.isDone());
        assertThat(status).as("the run ended before every agent logged on: %s", text(err)).isNotDone();
        Awaitility.await("the agents trading").pollDelay(Duration.ofSeconds(TRADING_SECONDS))
                .atMost(Duration.ofSeconds(TRADING_SECONDS + 1)).until(() -> true);
    }

    /** The real link to the market, counting the agents it has opened. */
    private MarketLink counting(final ArtioMarketLink.Address address) {
        return new OpenCounting(ArtioMarketLink.connect(address), opened);
    }

    /**
     * A bundle of two instruments, one named ON so that the market's YAML
     * would read it as a boolean were it not quoted, a market maker, and
     * two noise traders, launching the market's release.
     */
    private Path bundle(final String duration, final String readyTimeout) {
        return bundle(duration, readyTimeout, "", "", "30s");
    }

    /**
     * As {@link #bundle(String, String)}, with lines added to the
     * deployment: under {@code deployment} and under {@code market}, each
     * indented and ending in a newline; and the market's stop timeout.
     */
    private Path bundle(final String duration, final String readyTimeout, final String deploymentLines,
                        final String marketLines, final String stopTimeout) {
        final Path bundle = directory.resolve("bundle");
        try {
            Files.createDirectories(bundle);
            Files.writeString(bundle.resolve("scenario.yaml"), """
                    schema_version: 1
                    scenario: { id: up-test, %s, seed: 57 }
                    instruments:
                      - { id: AAA, starting_price: 100.00, tick_size: 0.01 }
                      - { id: "ON", starting_price: 50.00, tick_size: 0.01 }
                    populations:
                      makers:
                        kind: MarketMakerAgent
                        count: 1
                        instruments: ALL
                        parameters: { half_spread_ticks: 2, quote_size: 100, inventory_limit: 5000,
                                      requote_interval: 250ms }
                      noise:
                        kind: NoiseAgent
                        count: 2
                        instruments: ALL
                        parameters: { wakeup_rate_hz: 4, order_size: 10, order_type: MARKET }
                    """.formatted(duration));
            Files.writeString(bundle.resolve("deployment.yaml"), """
                    schema_version: 1
                    deployment:
                    %s  market:
                    %s    launch: { release: %s, %s, stop_timeout: %s }
                    """.formatted(deploymentLines, marketLines, RELEASE, readyTimeout, stopTimeout));
            LaunchedMarketSettings.writeTo(bundle);
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }
        return bundle;
    }

    private Path runDirectory() throws IOException {
        return Objects.requireNonNull(runDirectoryOrNull(), "no run directory");
    }

    private @Nullable Path runDirectoryOrNull() throws IOException {
        final Path runs = directory.resolve("runs");
        if (!Files.isDirectory(runs)) {
            return null;
        }
        try (Stream<Path> entries = Files.list(runs)) {
            return entries.findFirst().orElse(null);
        }
    }

    private @Nullable Path pidFile() throws IOException {
        final Path run = runDirectoryOrNull();
        return run == null || !Files.exists(run.resolve(MarketProcess.PID)) ? null : run.resolve(MarketProcess.PID);
    }

    private static List<ProcessHandle> marketProcesses() {
        return ProcessHandle.current().descendants()
                .filter(ProcessHandle::isAlive)
                .filter(p -> p.info().commandLine().orElse("").contains("market-app-"))
                .toList();
    }

    private static String text(final ByteArrayOutputStream stream) {
        return stream.toString(StandardCharsets.UTF_8);
    }

    /** A link that counts the agents whose sessions it has opened. */
    private static final class OpenCounting implements MarketLink {

        private final MarketLink link;
        private final AtomicInteger count;

        OpenCounting(final MarketLink linkArg, final AtomicInteger countArg) {
            this.link = linkArg;
            this.count = countArg;
        }

        @Override
        public MarketConnector open(final AgentId agent, final KernelHandle kernel, final MailboxSink mailbox) {
            final MarketConnector connector = link.open(agent, kernel, mailbox);
            count.incrementAndGet();
            return connector;
        }

        @Override
        public void onLost(final Consumer<String> listener) {
            link.onLost(listener);
        }

        @Override
        public boolean awaitDisconnected() {
            return link.awaitDisconnected();
        }

        @Override
        public boolean drop(final AgentId agent) {
            return link.drop(agent);
        }

        @Override
        public boolean reconnects() {
            return link.reconnects();
        }

        @Override
        public void close() {
            link.close();
        }
    }

    /** A market that refuses every logon. */
    private static final class RefusingLink implements MarketLink {

        @Override
        public MarketConnector open(final AgentId agent, final KernelHandle kernel, final MailboxSink mailbox) {
            throw new ScenarioRunException("the logon of " + agent.value() + " was refused by the test");
        }

        @Override
        public boolean drop(final AgentId agent) {
            // Opens no connector, so has none to drop.
            return false;
        }

        @Override
        public boolean reconnects() {
            return true;
        }

        @Override
        public void close() {
            // Nothing held.
        }
    }
}

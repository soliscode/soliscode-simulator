/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.simulator.agent.api.SessionMode;
import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.BuiltProtocols;
import com.soliscode.simulator.app.MarketLink;
import com.soliscode.simulator.app.RunSummary;
import com.soliscode.simulator.app.ScenarioRunException;
import com.soliscode.simulator.app.ScenarioRunner;
import com.soliscode.simulator.app.StopSignal;
import com.soliscode.simulator.app.market.MarketConfiguration;
import com.soliscode.simulator.app.market.MarketProcess;
import com.soliscode.simulator.app.market.MarketSettings;
import com.soliscode.simulator.app.orchestrator.BundleRun;
import com.soliscode.simulator.app.orchestrator.RunDirectories;
import com.soliscode.simulator.app.orchestrator.RunState;
import com.soliscode.simulator.app.service.OrchestratorApplication;
import com.soliscode.simulator.config.Bundle;
import com.soliscode.simulator.config.BundleException;
import com.soliscode.simulator.config.BundleLoader;
import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.config.DeploymentException;
import com.soliscode.simulator.config.DeploymentLoader;
import com.soliscode.simulator.config.Durations;
import com.soliscode.simulator.config.InstrumentFigures;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.ScenarioException;
import com.soliscode.simulator.config.ScenarioLoader;
import com.soliscode.simulator.config.ScenarioWriter;
import com.soliscode.simulator.report.ReportSettings;

/**
 * The simulator's command line (ADR-009, F-008):
 *
 * <pre>
 * simulator validate &lt;scenario.yaml&gt; [&lt;deployment.yaml&gt;] [--expand]
 * simulator validate &lt;bundle directory&gt; [--expand] [--market-config]
 * simulator up &lt;bundle directory&gt; [--step-ms 50] [--runs runs]
 * simulator serve [--port 8095] [--bundles scenarios] [--runs runs] [--step-ms 50]
 * simulator run &lt;scenario.yaml&gt; &lt;deployment.yaml&gt; [--step-ms 50] [--runs runs] [--report-every 5m]
 * simulator run &lt;scenario.yaml&gt; --host H --oe-port N --md-port N
 *               [--market-comp-id MARKET] [--session-prefix SIM_AGENT]
 *               [--first-session 1] [--step-ms 50]
 *               [--md-requests per-instrument|combined]
 * </pre>
 *
 * <p>{@code validate} reads the files and connects to nothing; given a
 * directory, it reads it as a scenario bundle (F-010), and with {@code
 * --expand} it also prints the scenario written out in full, and with
 * {@code --market-config} the configuration the market would be started
 * with. {@code up} runs a bundle from nothing to nothing (F-010 R-07):
 * it starts the market when the bundle's deployment launches it, runs
 * the scenario, and stops everything it started. {@code serve} runs the
 * orchestrator service the admin interface talks to (T-0065) until it is
 * interrupted. {@code
 * run} connects to a market that is already up and runs the scenario to
 * its duration, or until interrupted. Where the market is and what the
 * agents' sessions are called come from the deployment file (F-009),
 * or, without one, from the options.
 */
public final class SimulatorCli {

    /** The command did what was asked. */
    public static final int EXIT_OK = 0;
    /** The scenario is not valid, or could not be run. */
    public static final int EXIT_FAILED = 1;
    /** The command line itself is wrong. */
    public static final int EXIT_USAGE = 2;

    private static final long SERVE_POLL_NANOS = 100_000_000L;
    private static final String USAGE = """
            usage:
              simulator validate <scenario.yaml> [<deployment.yaml>] [--expand]
              simulator validate <bundle directory> [--expand] [--market-config]
                            [--expand]                  also print the scenario written out in full: every
                                                        instrument, and every parameter in ticks and shares
                            [--market-config]           also print the configuration a market the bundle
                                                        launches is started with (0 for ports it chooses)
              simulator up <bundle directory> [--step-ms <n>] [--runs <dir>] [--report-every <duration>]
                            [--runs <dir>]              where the run's directory is made (default runs)
                            [--report-every <duration>] how often the report is written while the run goes on
                                                        (default 5m); it is written at the end as well
              simulator serve [--port <n>] [--bundles <dir>] [--runs <dir>] [--step-ms <n>]
                            [--port <n>]                the HTTP port, on 127.0.0.1 (default 8095)
                            [--bundles <dir>]           the bundles it may run, by name (default scenarios)
              simulator run <scenario.yaml> <deployment.yaml> [--step-ms <n>] [--runs <dir>] [--report-every <d>]
              simulator run <scenario.yaml> --host <host> --oe-port <port> --md-port <port>
                            [--market-comp-id <id>]     the market's CompID (default MARKET)
                            [--session-prefix <text>]   agents' session names are this plus a number
                                                        (default SIM_AGENT: SIM_AGENT1.OE, SIM_AGENT1.MD, ...)
                            [--first-session <n>]       the first agent's number (default 1)
                            [--step-ms <n>]             simulated time per pacing step (default 50)
                            [--md-requests <mode>]      per-instrument (default): one market-data request
                                                        for each instrument; combined: one for all
            """;

    private SimulatorCli() { }

    /**
     * Run a command.
     *
     * @param args    the command line
     * @param out     where results go
     * @param err     where problems go
     * @param stop    ends a {@code run} early when requested
     * @param markets opens the link to the market at an address
     * @return the exit status
     */
    public static int execute(final String[] args, final PrintStream out, final PrintStream err,
                              final StopSignal stop,
                              final Function<ArtioMarketLink.Address, MarketLink> markets) {
        final Arguments arguments;
        try {
            arguments = Arguments.parse(args);
        } catch (final UsageException e) {
            err.println(e.getMessage());
            err.print(USAGE);
            return EXIT_USAGE;
        }
        if (arguments.command() == Command.UP) {
            return up(arguments, out, err, stop, markets);
        }
        if (arguments.command() == Command.SERVE) {
            return serve(arguments, out, err, stop, markets);
        }
        if (arguments.bundle()) {
            return validateBundle(arguments, out, err);
        }
        return validateOrRunFiles(arguments, out, err, stop, markets);
    }

    /** {@code validate} or {@code run} given a scenario file, and a deployment file or the options. */
    private static int validateOrRunFiles(final Arguments arguments, final PrintStream out, final PrintStream err,
                                          final StopSignal stop,
                                          final Function<ArtioMarketLink.Address, MarketLink> markets) {
        final LoadedFiles loaded = LoadedFiles.load(arguments);
        final @Nullable Scenario scenario = loaded.scenario();
        if (!loaded.refusals().isEmpty() || scenario == null) {
            loaded.refusals().forEach(err::println);
            return EXIT_FAILED;
        }
        final @Nullable Deployment deployment = loaded.deployment();
        if (arguments.command() == Command.VALIDATE) {
            final List<String> lines = new ArrayList<>();
            lines.add(arguments.scenario() + ": valid (" + describe(scenario) + ")");
            final @Nullable Path deploymentFile = arguments.deploymentFile();
            if (deploymentFile != null && deployment != null) {
                lines.add(deploymentFile + ": valid, and fits the scenario (" + describe(deployment)
                        + "; sessions " + String.join(", ", loaded.sessions()) + protocols(deployment, scenario)
                        + ")");
            }
            report(lines, scenario, arguments.expand(), out);
            return EXIT_OK;
        }
        if (deployment == null) {
            // Unreachable: run without a deployment file always has a local deployment.
            return EXIT_USAGE;
        }
        return run(arguments, scenario, deployment, out, err, stop, markets);
    }

    /** {@code run}: connect to the market the deployment names and run the scenario to its end. */
    private static int run(final Arguments arguments, final Scenario scenario, final Deployment deployment,
                           final PrintStream out, final PrintStream err, final StopSignal stop,
                           final Function<ArtioMarketLink.Address, MarketLink> markets) {
        try {
            final ScenarioRunner.Options options = ScenarioRunner.Options.defaults()
                    .withSessionNames(deployment::sessionNames)
                    .withParties(deployment::partyIds)
                    .withProtocols(deployment::protocols)
                    .withStepNanos(arguments.stepNanos())
                    .withReport(runReport(arguments, scenario))
                    .withUnreachableLimitNanos(deployment.unreachableLimitNanos());
            final RunSummary summary = new ScenarioRunner(options)
                    .run(scenario, markets.apply(ArtioMarketLink.Address.of(deployment, scenario)), stop);
            out.print(summary.describe());
            return EXIT_OK;
        } catch (final ScenarioRunException e) {
            err.println("cannot run " + arguments.scenario() + ": " + e.getMessage());
            return EXIT_FAILED;
        }
    }

    /**
     * {@code run}'s report (F-010 R-08): into a run directory of its own,
     * beside the scenario's instrument table if it reads one. What {@code
     * run} prints is unchanged; the directory is in the log.
     */
    private static ReportSettings runReport(final Arguments arguments, final Scenario scenario) {
        // Named now, made when the report is first written: a run refused before it starts leaves nothing.
        final Path directory = RunDirectories.next(arguments.runs(), scenario.id(),
                Clock.system(ZoneId.systemDefault()));
        Map<String, Map<String, String>> targets = Map.of();
        final Path table = ScenarioLoader.tableOf(arguments.scenario());
        if (table != null) {
            try {
                targets = InstrumentFigures.read(table);
            } catch (final IOException e) {
                targets = Map.of();
            }
        }
        final ReportSettings settings = ReportSettings.in(directory, targets)
                .withIntervalNanos(arguments.reportEveryNanos());
        // Volatility scaled to the scenario's trading day, its session_length, if it sets one (T-0088).
        final Long day = scenario.sessionNanos();
        return day == null ? settings : settings.withSessionNanos(day);
    }

    /**
     * Load a bundle and check what loading it cannot: that its {@code
     * market.yaml} can be passed to the market. Reports to {@code err}
     * and returns {@code null} if anything is wrong.
     */
    private static @Nullable Bundle loadBundle(final Path directory, final PrintStream err) {
        final Bundle bundle;
        try {
            bundle = BundleLoader.load(directory, BuiltProtocols.CATALOG);
        } catch (final BundleException e) {
            err.println(e.getMessage());
            return null;
        }
        final Path settings = bundle.marketSettings();
        final List<String> refusals;
        final @Nullable String marketYaml;
        try {
            marketYaml = settings == null ? null : Files.readString(settings, StandardCharsets.UTF_8);
            refusals = MarketSettings.refusals(marketYaml, bundle.deployment().launch(),
                    BuiltProtocols.anyFixp(bundle.agentProtocols()));
        } catch (final IOException e) {
            err.println(directory + ": " + Bundle.MARKET + " cannot be read: " + e.getMessage());
            return null;
        }
        final List<String> problems = new ArrayList<>();
        refusals.forEach(refusal -> problems.add(Bundle.MARKET + ": " + refusal));
        if (bundle.deployment().launch() != null) {
            problems.addAll(MarketConfiguration.scenarioRefusals(bundle.scenario(), bundle.agentProtocols(),
                    marketYaml));
        }
        if (!problems.isEmpty()) {
            err.println(directory + ": " + problems.size() + " problem" + (problems.size() == 1 ? "" : "s"));
            problems.forEach(problem -> err.println("  " + problem));
            return null;
        }
        return bundle;
    }

    private static int up(final Arguments arguments, final PrintStream out, final PrintStream err,
                          final StopSignal stop, final Function<ArtioMarketLink.Address, MarketLink> markets) {
        final Bundle bundle = loadBundle(arguments.scenario(), err);
        if (bundle == null) {
            return EXIT_FAILED;
        }
        final BundleRun run;
        try {
            run = new BundleRun(bundle, arguments.runs(),
                    ScenarioRunner.Options.defaults().withStepNanos(arguments.stepNanos())
                            .withReport(ReportSettings.in(arguments.runs(), Map.of())
                                    .withIntervalNanos(arguments.reportEveryNanos())),
                    markets, stop, Clock.system(ZoneId.systemDefault()));
        } catch (final IllegalStateException e) {
            err.println("cannot run " + arguments.scenario() + ": " + e.getMessage());
            return EXIT_FAILED;
        }
        final BundleRun.RunResult result = run.run();
        final RunSummary summary = result.summary();
        if (result.status().state() == RunState.FINISHED && summary != null) {
            out.print(summary.describe());
            return EXIT_OK;
        }
        err.println("cannot run " + arguments.scenario() + ": " + result.status().failure());
        if (result.marketFailed()) {
            final Path log = run.runDirectory().resolve(MarketProcess.LOG);
            if (result.marketLogTail().isEmpty()) {
                err.println("  the market's log, " + log + ", has nothing in it");
            } else {
                err.println("  the end of the market's log, " + log + ":");
                result.marketLogTail().forEach(line -> err.println("    " + line));
            }
        }
        return EXIT_FAILED;
    }

    /** Run the orchestrator service until asked to stop, then stop every run it holds. */
    private static int serve(final Arguments arguments, final PrintStream out, final PrintStream err,
                             final StopSignal stop, final Function<ArtioMarketLink.Address, MarketLink> markets) {
        final ConfigurableApplicationContext service;
        try {
            service = OrchestratorApplication.start(arguments.port(), arguments.bundles(), arguments.runs(),
                    arguments.stepNanos() / Arguments.NANOS_PER_MILLI, arguments.reportEveryNanos(), markets);
        } catch (final RuntimeException e) {
            err.println("cannot start the orchestrator service on port " + arguments.port() + ": " + rootMessage(e));
            return EXIT_FAILED;
        }
        final int port = Objects.requireNonNull(((WebServerApplicationContext) service).getWebServer(),
                "the orchestrator service started without a web server").getPort();
        out.println("Orchestrator service on http://127.0.0.1:" + port + "/api, running bundles from "
                + arguments.bundles().toAbsolutePath() + "; interrupt to stop");
        while (!stop.isRequested()) {
            LockSupport.parkNanos(SERVE_POLL_NANOS);
        }
        out.println("Stopping the orchestrator service and every run it holds");
        service.close();
        return EXIT_OK;
    }

    private static String rootMessage(final Throwable e) {
        Throwable cause = e;
        // Throwable's equals is identity: this stops at a cause that names itself.
        for (Throwable next = cause.getCause(); next != null && !next.equals(cause); next = cause.getCause()) {
            cause = next;
        }
        return cause.getMessage() == null ? cause.toString() : cause.getMessage();
    }

    private static int validateBundle(final Arguments arguments, final PrintStream out, final PrintStream err) {
        final Bundle bundle = loadBundle(arguments.scenario(), err);
        if (bundle == null) {
            return EXIT_FAILED;
        }
        final Path table = bundle.table();
        final List<String> lines = new ArrayList<>();
        lines.add(arguments.scenario() + ": a valid bundle");
        lines.add("  " + Bundle.SCENARIO + ": " + describe(bundle.scenario())
                + (table == null ? "" : ", instruments from " + table.getFileName()));
        lines.add("  " + Bundle.DEPLOYMENT + ": fits the scenario (" + describe(bundle.deployment())
                + "; sessions " + String.join(", ", bundle.sessionNames())
                + protocols(bundle.deployment(), bundle.scenario()) + ")");
        if (!describeMarket(arguments, bundle, lines, err)) {
            return EXIT_FAILED;
        }
        if (arguments.marketConfig()) {
            return printMarketConfiguration(arguments, bundle, lines, out, err);
        }
        report(lines, bundle.scenario(), arguments.expand(), out);
        return EXIT_OK;
    }

    /**
     * Add {@code validate}'s lines on the bundle's market: where it is
     * launched from and how {@code market.yaml} covers the release's
     * settings. Reports to {@code err} and returns false if {@code
     * market.yaml} cannot be read.
     */
    private static boolean describeMarket(final Arguments arguments, final Bundle bundle, final List<String> lines,
                                          final PrintStream err) {
        final Deployment.MarketLaunch launch = bundle.deployment().launch();
        final Path marketYaml = bundle.marketSettings();
        if (launch != null && marketYaml != null) {
            // loadBundle has checked market.yaml against the release's settings, so both can be read.
            final MarketSettings settings = MarketSettings.of(MarketProcess.jar(launch));
            final MarketSettings.Check check;
            try {
                check = settings.check(Files.readString(marketYaml, StandardCharsets.UTF_8),
                        BuiltProtocols.anyFixp(bundle.agentProtocols()));
            } catch (final IOException e) {
                err.println(arguments.scenario() + ": " + Bundle.MARKET + " cannot be read: " + e.getMessage());
                return false;
            }
            lines.add("  the deployment launches the market from " + MarketProcess.jar(launch));
            lines.add("  " + Bundle.MARKET + ": every one of " + settings.release() + "'s " + settings.size()
                    + " settings: " + check.set() + " set, " + check.leftOut() + " left out, " + check.owned()
                    + " written by the simulator");
        } else if (marketYaml != null) {
            lines.add("  " + Bundle.MARKET + ": settings passed through to the market when the simulator starts it "
                    + "(this deployment connects to a market already running)");
        }
        return true;
    }

    /**
     * {@code validate --market-config}: the lines so far as YAML comments,
     * the scenario in full with {@code --expand}, then the configuration a
     * market the bundle launches is started with.
     */
    private static int printMarketConfiguration(final Arguments arguments, final Bundle bundle,
                                                final List<String> lines, final PrintStream out,
                                                final PrintStream err) {
        if (bundle.deployment().launch() == null) {
            err.println(arguments.scenario() + ": the deployment connects to a market already running, so "
                    + "there is no market configuration to print");
            return EXIT_FAILED;
        }
        final String configuration;
        try {
            final Path settings = bundle.marketSettings();
            configuration = MarketConfiguration.write(bundle.scenario(), bundle.sessionNames(),
                    bundle.agentProtocols(), bundle.deployment().market().compId(),
                    settings == null ? null : Files.readString(settings, StandardCharsets.UTF_8),
                    new MarketConfiguration.Ports(bundle.deployment().market().orderEntryPort(),
                            bundle.deployment().market().marketDataPort(), 0, 0,
                            bundle.deployment().market().fixpPort()),
                    Path.of("<run directory>", MarketProcess.VENUE, "market.ready"),
                    Path.of("<run directory>", MarketProcess.VENUE, "work"), Instant.now());
        } catch (final IOException e) {
            err.println(arguments.scenario() + ": " + Bundle.MARKET + " cannot be read: " + e.getMessage());
            return EXIT_FAILED;
        }
        lines.add("the market's configuration follows; a port of 0 is chosen when the market starts");
        lines.forEach(line -> out.println("# " + line));
        if (arguments.expand()) {
            report(new ArrayList<>(), bundle.scenario(), true, out);
            out.println("---");
        }
        out.print(configuration);
        return EXIT_OK;
    }

    /**
     * What {@code validate} prints. With {@code --expand} the scenario
     * follows, written out in full, and the lines before it are YAML
     * comments, so that the whole output loads as a scenario.
     */
    private static void report(final List<String> lines, final Scenario scenario, final boolean expand,
                               final PrintStream out) {
        if (!expand) {
            lines.forEach(out::println);
            return;
        }
        lines.forEach(line -> out.println("# " + line));
        out.print(ScenarioWriter.write(scenario));
        for (final Scenario.PopulationSpec population : scenario.populations()) {
            if (population.instrumentsPerAgent() == 0) {
                continue;
            }
            out.println("# " + population.name() + ": each agent's instruments");
            for (int index = 0; index < population.count(); index++) {
                out.println("#   " + index + ": " + String.join(", ", population.instrumentsOf(index)));
            }
        }
    }

    private static String describe(final Scenario scenario) {
        return "scenario " + scenario.id() + ", " + scenario.instruments().size() + " instrument(s), "
                + agentCount(scenario) + " agent(s) in " + scenario.populations().size() + " population(s)";
    }

    private static int agentCount(final Scenario scenario) {
        int agents = 0;
        for (final Scenario.PopulationSpec population : scenario.populations()) {
            agents += population.count();
        }
        return agents;
    }

    /**
     * Each population's protocols, in the scenario's order, for {@code
     * validate}'s line of a deployment that gives any protocol other than
     * {@code fix-4.4}, or any setting (T-0136, api-contracts 6.4); nothing
     * for one whose agents all speak plain {@code fix-4.4}.
     */
    private static String protocols(final Deployment deployment, final Scenario scenario) {
        final Deployment.Protocols given = deployment.protocols();
        final List<Deployment.Protocol> declared = new ArrayList<>(List.of(given.orderEntry(), given.marketData()));
        for (final Deployment.PopulationProtocols population : given.populations()) {
            // A role a population leaves out takes the default, which is listed already.
            if (population.orderEntry() != null) {
                declared.add(population.orderEntry());
            }
            if (population.marketData() != null) {
                declared.add(population.marketData());
            }
        }
        // What the deployment declares, not what each agent ends with: a default it overrides everywhere still shows.
        if (declared.stream().allMatch(Deployment.Protocol.FIX_4_4::equals)) {
            return "";
        }
        final List<Deployment.AgentProtocols> each = deployment.protocols(scenario);
        final List<String> parts = new ArrayList<>();
        int agent = 0;
        for (final Scenario.PopulationSpec population : scenario.populations()) {
            if (population.count() > 0) {
                final Deployment.AgentProtocols spoken = each.get(agent);
                parts.add(population.name() + " oe=" + spoken.orderEntry().name() + " md="
                        + spoken.marketData().name());
            }
            agent += population.count();
        }
        return "; protocols " + String.join(", ", parts);
    }

    private static String describe(final Deployment deployment) {
        final Deployment.MarketAddress market = deployment.market();
        if (deployment.launch() != null) {
            return deployment.sessionMode().name().toLowerCase(Locale.ROOT) + " sessions to " + market.compId()
                    + ", a market the simulator starts on this machine"
                    + (market.orderEntryPort() == 0 ? ", on ports the market chooses"
                    : " on ports " + market.orderEntryPort() + " and " + market.marketDataPort())
                    + (market.fixpPort() == 0 ? "" : ", binary order entry on " + market.fixpPort());
        }
        return deployment.sessionMode().name().toLowerCase(Locale.ROOT) + " sessions to " + market.compId() + " at "
                + market.host() + ":" + market.orderEntryPort()
                + (deployment.sessionMode() == SessionMode.SPLIT ? " and :" + market.marketDataPort() : "")
                + (market.fixpPort() == 0 ? "" : ", binary order entry at :" + market.fixpPort());
    }

    /**
     * The scenario file and the deployment, read before anything is
     * reported, so that one attempt shows every problem in each.
     *
     * @param scenario   the scenario, unless it was refused
     * @param deployment the deployment file's, or the options', unless it was refused
     * @param sessions   the agents' session names, when both were read and fit
     * @param refusals   what was wrong, in the order found
     */
    private record LoadedFiles(@Nullable Scenario scenario, @Nullable Deployment deployment, List<String> sessions,
                               List<String> refusals) {

        static LoadedFiles load(final Arguments arguments) {
            final List<String> refusals = new ArrayList<>();
            Scenario scenario = null;
            try {
                scenario = ScenarioLoader.load(arguments.scenario());
            } catch (final ScenarioException e) {
                refusals.add(e.getMessage());
            }
            Deployment deployment = arguments.local();
            final Path deploymentFile = arguments.deploymentFile();
            if (deploymentFile != null) {
                try {
                    deployment = DeploymentLoader.load(deploymentFile, BuiltProtocols.CATALOG);
                } catch (final DeploymentException e) {
                    refusals.add(e.getMessage());
                }
            }
            List<String> sessions = List.of();
            if (scenario != null && deployment != null && refusals.isEmpty()) {
                try {
                    sessions = deployment.sessionNames(scenario);
                } catch (final DeploymentException e) {
                    refusals.add(e.getMessage() + System.lineSeparator() + "  (checked against "
                            + arguments.scenario() + ")");
                }
            }
            return new LoadedFiles(scenario, deployment, sessions, refusals);
        }
    }

    private enum Command {
        VALIDATE,
        RUN,
        UP,
        SERVE
    }

    /** A command line that cannot be understood; the message says why. */
    private static final class UsageException extends Exception {

        private static final long serialVersionUID = 1L;

        UsageException(final String message) {
            super(message);
        }
    }

    /**
     * A parsed command line.
     *
     * @param command        what to do
     * @param scenario       the scenario file
     * @param deploymentFile the deployment file, if one was given
     * @param local          the deployment the options describe, when a
     *                       {@code run} was given no deployment file
     * @param stepNanos      simulated time per pacing step
     * @param bundle         whether {@code scenario} is a bundle's
     *                       directory rather than a scenario file
     * @param expand         whether {@code validate} prints the scenario
     *                       written out in full
     * @param marketConfig   whether {@code validate} prints the market's
     *                       configuration
     * @param runs           where {@code up} and {@code serve} make run directories
     * @param port           the port {@code serve} listens on
     * @param bundles        where {@code serve} finds bundles
     * @param reportEveryNanos how often {@code run}, {@code up}, and the
     *                       runs of {@code serve} write their report
     */
    private record Arguments(Command command, Path scenario, @Nullable Path deploymentFile,
                             @Nullable Deployment local, long stepNanos, boolean bundle, boolean expand,
                             boolean marketConfig, Path runs, int port, Path bundles, long reportEveryNanos) {

        static final long NANOS_PER_MILLI = 1_000_000L;
        private static final List<String> MARKET_OPTIONS = List.of("--host", "--oe-port", "--md-port",
                "--market-comp-id", "--session-prefix", "--first-session", "--md-requests");
        private static final String STEP_OPTION = "--step-ms";
        private static final String EXPAND_OPTION = "--expand";
        private static final String MARKET_CONFIG_OPTION = "--market-config";
        private static final String RUNS_OPTION = "--runs";
        private static final String DEFAULT_RUNS = "runs";
        private static final String PORT_OPTION = "--port";
        private static final String BUNDLES_OPTION = "--bundles";
        private static final String DEFAULT_BUNDLES = "scenarios";
        private static final String REPORT_OPTION = "--report-every";
        private static final String DEFAULT_SESSION_PREFIX = "SIM_AGENT";
        private static final int MAX_PORT = 65_535;
        /** The options that take a value, besides the market's, for {@code run} and {@code up}. */
        private static final List<String> RUN_OPTIONS = List.of(STEP_OPTION, RUNS_OPTION, REPORT_OPTION);
        /** The options {@code serve} takes, each with a value. */
        private static final List<String> SERVE_OPTIONS = List.of(STEP_OPTION, RUNS_OPTION, PORT_OPTION,
                BUNDLES_OPTION, REPORT_OPTION);

        static Arguments parse(final String[] args) throws UsageException {
            if (args.length == 0) {
                throw new UsageException("no command given");
            }
            final Command command = command(args[0]);
            final Tokens tokens = tokens(command, args);
            final Map<String, String> named = tokens.named();
            final long reportEvery = duration(named, REPORT_OPTION, ReportSettings.DEFAULT_INTERVAL_NANOS);
            if (command == Command.SERVE) {
                if (!tokens.positional().isEmpty()) {
                    throw new UsageException("serve takes no files, got " + tokens.positional().size()
                            + " argument(s)");
                }
                return new Arguments(command, Path.of(""), null, null,
                        number(named, STEP_OPTION, 50, 1, 60_000) * NANOS_PER_MILLI, false, false, false,
                        Path.of(named.getOrDefault(RUNS_OPTION, DEFAULT_RUNS)),
                        number(named, PORT_OPTION, OrchestratorApplication.DEFAULT_PORT, 0, MAX_PORT),
                        Path.of(named.getOrDefault(BUNDLES_OPTION, DEFAULT_BUNDLES)), reportEvery);
            }
            return withFiles(command, args[0], tokens, reportEvery);
        }

        private static Command command(final String name) throws UsageException {
            return switch (name) {
                case "validate" -> Command.VALIDATE;
                case "run" -> Command.RUN;
                case "up" -> Command.UP;
                case "serve" -> Command.SERVE;
                default -> throw new UsageException("unknown command: " + name);
            };
        }

        /** Sort the words after the command into files, options with their values, and flags. */
        private static Tokens tokens(final Command command, final String[] args) throws UsageException {
            final List<String> positional = new ArrayList<>();
            final Map<String, String> named = new LinkedHashMap<>();
            boolean expand = false;
            boolean marketConfig = false;
            for (int i = 1; i < args.length; i++) {
                if (!args[i].startsWith("--")) {
                    positional.add(args[i]);
                } else if (command == Command.VALIDATE && EXPAND_OPTION.equals(args[i])) {
                    expand = true;
                } else if (command == Command.VALIDATE && MARKET_CONFIG_OPTION.equals(args[i])) {
                    marketConfig = true;
                } else if (!takesValue(command, args[i])) {
                    throw new UsageException("unknown option for " + args[0] + ": " + args[i]);
                } else if (i + 1 >= args.length) {
                    throw new UsageException("option " + args[i] + " needs a value");
                } else if (named.put(args[i], args[i + 1]) != null) {
                    throw new UsageException("option " + args[i] + " given twice");
                } else {
                    i++;
                }
            }
            return new Tokens(positional, named, expand, marketConfig);
        }

        /** Whether the command takes the option, followed by its value. */
        private static boolean takesValue(final Command command, final String option) {
            return switch (command) {
                case RUN -> MARKET_OPTIONS.contains(option) || RUN_OPTIONS.contains(option);
                case UP -> RUN_OPTIONS.contains(option);
                case SERVE -> SERVE_OPTIONS.contains(option);
                case VALIDATE -> false;
            };
        }

        /** The arguments of a command given a bundle directory, or a scenario file and perhaps a deployment file. */
        private static Arguments withFiles(final Command command, final String name, final Tokens tokens,
                                           final long reportEvery) throws UsageException {
            final List<String> positional = tokens.positional();
            final Map<String, String> named = tokens.named();
            refuseFileCount(command, name, positional.size());
            final Path scenario = Path.of(positional.get(0));
            final @Nullable Path deploymentFile = positional.size() == 2 ? Path.of(positional.get(1)) : null;
            final long stepNanos = number(named, STEP_OPTION, 50, 1, 60_000) * NANOS_PER_MILLI;
            final Path runs = Path.of(named.getOrDefault(RUNS_OPTION, DEFAULT_RUNS));
            final boolean bundle = BundleLoader.isBundle(scenario);
            if (command == Command.UP && !bundle) {
                throw new UsageException("up takes a bundle directory, holding scenario.yaml and deployment.yaml; "
                        + "a scenario file is run by run");
            }
            if (tokens.marketConfig() && !bundle) {
                throw new UsageException(MARKET_CONFIG_OPTION + " needs a bundle directory");
            }
            if (bundle) {
                refuseWithBundle(command, deploymentFile);
                return new Arguments(command, scenario, null, null, stepNanos, true, tokens.expand(),
                        tokens.marketConfig(), runs, 0, Path.of(""), reportEvery);
            }
            if (deploymentFile != null) {
                refuseMarketOptions(named);
                return new Arguments(command, scenario, deploymentFile, null, stepNanos, false, tokens.expand(),
                        false, runs, 0, Path.of(""), reportEvery);
            }
            if (command == Command.VALIDATE) {
                return new Arguments(command, scenario, null, null, stepNanos, false, tokens.expand(), false, runs, 0,
                        Path.of(""), reportEvery);
            }
            return withOptions(command, scenario, named, stepNanos, runs, reportEvery);
        }

        /** Refuse a number of files the command does not take. */
        private static void refuseFileCount(final Command command, final String name, final int files)
                throws UsageException {
            if (command == Command.UP && files != 1) {
                throw new UsageException("up takes one bundle directory, got " + files + " argument(s)");
            }
            if (files == 0 || files > 2) {
                throw new UsageException(name + " takes a scenario file and optionally a deployment file, got "
                        + files + " file(s)");
            }
        }

        /** Refuse the options that say where the market is, which a deployment file says instead. */
        private static void refuseMarketOptions(final Map<String, String> named) throws UsageException {
            for (final String option : MARKET_OPTIONS) {
                if (named.containsKey(option)) {
                    throw new UsageException(option + " cannot be given with a deployment file, which says "
                            + "where the market is and what the sessions are called");
                }
            }
        }

        /** Refuse what a bundle directory cannot be given with. */
        private static void refuseWithBundle(final Command command, final @Nullable Path deploymentFile)
                throws UsageException {
            if (command == Command.RUN) {
                throw new UsageException("run takes a scenario file; a bundle directory is run by up");
            }
            if (deploymentFile != null) {
                throw new UsageException("a bundle holds its own deployment.yaml; give the directory alone");
            }
        }

        /** The arguments of a {@code run} whose market and sessions the options describe. */
        private static Arguments withOptions(final Command command, final Path scenario,
                                             final Map<String, String> named, final long stepNanos, final Path runs,
                                             final long reportEvery) throws UsageException {
            final String prefix = named.getOrDefault("--session-prefix", DEFAULT_SESSION_PREFIX);
            if (prefix.isBlank()) {
                throw new UsageException("--session-prefix must not be blank");
            }
            final Deployment local = Deployment.local(
                    new Deployment.MarketAddress(
                            required(named, "--host"),
                            port(named, "--oe-port"),
                            port(named, "--md-port"),
                            named.getOrDefault("--market-comp-id", Deployment.DEFAULT_MARKET_COMP_ID)),
                    requestMode(named.getOrDefault("--md-requests", "per-instrument")),
                    prefix,
                    number(named, "--first-session", 1, 0, Integer.MAX_VALUE));
            return new Arguments(command, scenario, null, local, stepNanos, false, false, false, runs, 0, Path.of(""),
                    reportEvery);
        }

        private static long duration(final Map<String, String> named, final String option, final long otherwise)
                throws UsageException {
            final String text = named.get(option);
            if (text == null) {
                return otherwise;
            }
            final long nanos = Durations.parseNanos(text);
            if (nanos <= 0L) {
                throw new UsageException(option + " must be a positive duration, like 30s or 5m, was: " + text);
            }
            return nanos;
        }

        private static Deployment.MarketDataRequests requestMode(final String text) throws UsageException {
            return switch (text) {
                case "per-instrument" -> Deployment.MarketDataRequests.PER_INSTRUMENT;
                case "combined" -> Deployment.MarketDataRequests.COMBINED;
                default -> throw new UsageException("--md-requests must be per-instrument or combined, was: " + text);
            };
        }

        private static String required(final Map<String, String> named, final String option) throws UsageException {
            final String value = named.get(option);
            if (value == null || value.isBlank()) {
                throw new UsageException("run needs " + option + ", or a deployment file");
            }
            return value;
        }

        private static int port(final Map<String, String> named, final String option) throws UsageException {
            required(named, option);
            return number(named, option, 0, 1, MAX_PORT);
        }

        private static int number(final Map<String, String> named, final String option, final int otherwise,
                                  final int min, final int max) throws UsageException {
            final String text = named.get(option);
            if (text == null) {
                return otherwise;
            }
            try {
                final int value = Integer.parseInt(text.trim());
                if (value >= min && value <= max) {
                    return value;
                }
            } catch (final NumberFormatException e) {
                // Reported below, with the range.
            }
            throw new UsageException(option + " must be a whole number from " + min + " to " + max + ", was: " + text);
        }
    }

    /**
     * The words of a command line after the command.
     *
     * @param positional   the files, in order
     * @param named        each option given with a value, by name
     * @param expand       whether {@code --expand} was given
     * @param marketConfig whether {@code --market-config} was given
     */
    private record Tokens(List<String> positional, Map<String, String> named, boolean expand,
                          boolean marketConfig) {
    }
}

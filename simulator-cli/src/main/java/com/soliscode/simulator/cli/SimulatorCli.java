package com.soliscode.simulator.cli;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.SessionMode;
import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.MarketLink;
import com.soliscode.simulator.app.RunSummary;
import com.soliscode.simulator.app.ScenarioRunException;
import com.soliscode.simulator.app.ScenarioRunner;
import com.soliscode.simulator.app.StopSignal;
import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.config.DeploymentException;
import com.soliscode.simulator.config.DeploymentLoader;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.ScenarioException;
import com.soliscode.simulator.config.ScenarioLoader;

/**
 * The simulator's command line (ADR-009, F-008):
 *
 * <pre>
 * simulator validate &lt;scenario.yaml&gt; [&lt;deployment.yaml&gt;]
 * simulator run &lt;scenario.yaml&gt; &lt;deployment.yaml&gt; [--step-ms 50]
 * simulator run &lt;scenario.yaml&gt; --host H --oe-port N --md-port N
 *               [--market-comp-id MARKET] [--session-prefix SIM_AGENT]
 *               [--first-session 1] [--step-ms 50]
 *               [--md-requests per-instrument|combined]
 * </pre>
 *
 * <p>{@code validate} reads the files and connects to nothing. {@code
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

    private static final long SHUTDOWN_WAIT_SECONDS = 30L;
    private static final String USAGE = """
            usage:
              simulator validate <scenario.yaml> [<deployment.yaml>]
              simulator run <scenario.yaml> <deployment.yaml> [--step-ms <n>]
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
     * Run a command and exit with its status. An interrupt or
     * termination signal during {@code run} ends the run in order and
     * still exits with the run's own status.
     */
    public static void main(final String[] args) {
        final StopSignal stop = new StopSignal();
        final CountDownLatch finished = new CountDownLatch(1);
        final AtomicInteger status = new AtomicInteger(EXIT_FAILED);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> awaitOrderlyEnd(stop, finished, status),
                "simulator-shutdown"));
        status.set(execute(args, System.out, System.err, stop, ArtioMarketLink::connect));
        finished.countDown();
        System.exit(status.get());
    }

    /**
     * On a signal the JVM starts shutting down while the run is still
     * going. Ask the run to stop, wait for it to finish its own
     * shutdown, then end the process with the run's status rather than
     * the signal's.
     */
    private static void awaitOrderlyEnd(final StopSignal stop, final CountDownLatch finished,
                                        final AtomicInteger status) {
        if (finished.getCount() == 0L) {
            return;
        }
        stop.request();
        try {
            if (finished.await(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                Runtime.getRuntime().halt(status.get());
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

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
        // Both files are read before anything is reported, so one attempt shows every problem in each.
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
                deployment = DeploymentLoader.load(deploymentFile);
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
        if (!refusals.isEmpty() || scenario == null) {
            refusals.forEach(err::println);
            return EXIT_FAILED;
        }
        if (arguments.command() == Command.VALIDATE) {
            out.println(arguments.scenario() + ": valid (scenario " + scenario.id() + ", "
                    + scenario.instruments().size() + " instrument(s), " + agentCount(scenario) + " agent(s) in "
                    + scenario.populations().size() + " population(s))");
            if (deploymentFile != null && deployment != null) {
                out.println(deploymentFile + ": valid, and fits the scenario (" + describe(deployment)
                        + "; sessions " + String.join(", ", sessions) + ")");
            }
            return EXIT_OK;
        }
        if (deployment == null) {
            // Unreachable: run without a deployment file always has a local deployment.
            return EXIT_USAGE;
        }
        try {
            final ScenarioRunner.Options options = ScenarioRunner.Options.defaults()
                    .withSessionNames(deployment::sessionNames)
                    .withStepNanos(arguments.stepNanos());
            final RunSummary summary = new ScenarioRunner(options)
                    .run(scenario, markets.apply(ArtioMarketLink.Address.of(deployment)), stop);
            out.print(summary.describe());
            return EXIT_OK;
        } catch (final ScenarioRunException e) {
            err.println("cannot run " + arguments.scenario() + ": " + e.getMessage());
            return EXIT_FAILED;
        }
    }

    private static int agentCount(final Scenario scenario) {
        int agents = 0;
        for (final Scenario.PopulationSpec population : scenario.populations()) {
            agents += population.count();
        }
        return agents;
    }

    private static String describe(final Deployment deployment) {
        final Deployment.MarketAddress market = deployment.market();
        return deployment.sessionMode().name().toLowerCase(Locale.ROOT) + " sessions to " + market.compId() + " at "
                + market.host() + ":" + market.orderEntryPort()
                + (deployment.sessionMode() == SessionMode.SPLIT ? " and :" + market.marketDataPort() : "");
    }

    private enum Command {
        VALIDATE,
        RUN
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
     */
    private record Arguments(Command command, Path scenario, @Nullable Path deploymentFile,
                             @Nullable Deployment local, long stepNanos) {

        private static final List<String> MARKET_OPTIONS = List.of("--host", "--oe-port", "--md-port",
                "--market-comp-id", "--session-prefix", "--first-session", "--md-requests");
        private static final String STEP_OPTION = "--step-ms";
        private static final String DEFAULT_SESSION_PREFIX = "SIM_AGENT";
        private static final int MAX_PORT = 65_535;
        private static final long NANOS_PER_MILLI = 1_000_000L;

        static Arguments parse(final String[] args) throws UsageException {
            if (args.length == 0) {
                throw new UsageException("no command given");
            }
            final Command command = switch (args[0]) {
                case "validate" -> Command.VALIDATE;
                case "run" -> Command.RUN;
                default -> throw new UsageException("unknown command: " + args[0]);
            };
            final List<String> positional = new ArrayList<>();
            final Map<String, String> named = new LinkedHashMap<>();
            for (int i = 1; i < args.length; i++) {
                if (!args[i].startsWith("--")) {
                    positional.add(args[i]);
                } else if (command != Command.RUN
                        || !(MARKET_OPTIONS.contains(args[i]) || STEP_OPTION.equals(args[i]))) {
                    throw new UsageException("unknown option for " + args[0] + ": " + args[i]);
                } else if (i + 1 >= args.length) {
                    throw new UsageException("option " + args[i] + " needs a value");
                } else if (named.put(args[i], args[i + 1]) != null) {
                    throw new UsageException("option " + args[i] + " given twice");
                } else {
                    i++;
                }
            }
            if (positional.isEmpty() || positional.size() > 2) {
                throw new UsageException(args[0] + " takes a scenario file and optionally a deployment file, got "
                        + positional.size() + " file(s)");
            }
            final Path scenario = Path.of(positional.get(0));
            final Path deploymentFile = positional.size() == 2 ? Path.of(positional.get(1)) : null;
            final long stepNanos = number(named, STEP_OPTION, 50, 1, 60_000) * NANOS_PER_MILLI;
            if (deploymentFile != null) {
                for (final String option : MARKET_OPTIONS) {
                    if (named.containsKey(option)) {
                        throw new UsageException(option + " cannot be given with a deployment file, which says "
                                + "where the market is and what the sessions are called");
                    }
                }
                return new Arguments(command, scenario, deploymentFile, null, stepNanos);
            }
            if (command == Command.VALIDATE) {
                return new Arguments(command, scenario, null, null, stepNanos);
            }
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
            return new Arguments(command, scenario, null, local, stepNanos);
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
}

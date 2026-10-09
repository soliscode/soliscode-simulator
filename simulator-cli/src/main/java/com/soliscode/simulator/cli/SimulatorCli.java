package com.soliscode.simulator.cli;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.MarketLink;
import com.soliscode.simulator.app.RunSummary;
import com.soliscode.simulator.app.ScenarioRunException;
import com.soliscode.simulator.app.ScenarioRunner;
import com.soliscode.simulator.app.StopSignal;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.ScenarioException;
import com.soliscode.simulator.config.ScenarioLoader;
import com.soliscode.simulator.connector.SubscriptionRequestMode;

/**
 * The simulator's command line (ADR-009, F-008):
 *
 * <pre>
 * simulator validate &lt;scenario.yaml&gt;
 * simulator run &lt;scenario.yaml&gt; --host H --oe-port N --md-port N
 *               [--market-comp-id MARKET] [--session-prefix SIM_AGENT]
 *               [--first-session 1] [--step-ms 50]
 *               [--md-requests per-instrument|combined]
 * </pre>
 *
 * <p>{@code validate} reads the file and connects to nothing. {@code
 * run} connects to a market that is already up and runs the scenario to
 * its duration, or until interrupted.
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
              simulator validate <scenario.yaml>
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
        final Scenario scenario;
        try {
            scenario = ScenarioLoader.load(arguments.scenario());
        } catch (final ScenarioException e) {
            err.println(e.getMessage());
            return EXIT_FAILED;
        }
        if (arguments.command() == Command.VALIDATE) {
            out.println(arguments.scenario() + ": valid (scenario " + scenario.id() + ", "
                    + scenario.instruments().size() + " instrument(s), " + agentCount(scenario) + " agent(s) in "
                    + scenario.populations().size() + " population(s))");
            return EXIT_OK;
        }
        try {
            final RunSummary summary = new ScenarioRunner(arguments.options())
                    .run(scenario, markets.apply(arguments.address()), stop);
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

    /** A parsed command line. The address and options are meaningful for {@code run} only. */
    private record Arguments(Command command, Path scenario, ArtioMarketLink.Address address,
                             ScenarioRunner.Options options) {

        private static final List<String> RUN_OPTIONS = List.of("--host", "--oe-port", "--md-port",
                "--market-comp-id", "--session-prefix", "--first-session", "--step-ms", "--md-requests");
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
                } else if (command != Command.RUN || !RUN_OPTIONS.contains(args[i])) {
                    throw new UsageException("unknown option for " + args[0] + ": " + args[i]);
                } else if (i + 1 >= args.length) {
                    throw new UsageException("option " + args[i] + " needs a value");
                } else if (named.put(args[i], args[i + 1]) != null) {
                    throw new UsageException("option " + args[i] + " given twice");
                } else {
                    i++;
                }
            }
            if (positional.size() != 1) {
                throw new UsageException(args[0] + " takes one scenario file, got " + positional.size());
            }
            final Path scenario = Path.of(positional.get(0));
            if (command == Command.VALIDATE) {
                return new Arguments(command, scenario,
                        new ArtioMarketLink.Address("", 0, 0, "", SubscriptionRequestMode.PER_INSTRUMENT),
                        ScenarioRunner.Options.defaults());
            }
            final ArtioMarketLink.Address address = new ArtioMarketLink.Address(
                    required(named, "--host"),
                    port(named, "--oe-port"),
                    port(named, "--md-port"),
                    named.getOrDefault("--market-comp-id", "MARKET"),
                    requestMode(named.getOrDefault("--md-requests", "per-instrument")));
            final String prefix = named.getOrDefault("--session-prefix", ScenarioRunner.Options.DEFAULT_SESSION_PREFIX);
            if (prefix.isBlank()) {
                throw new UsageException("--session-prefix must not be blank");
            }
            final ScenarioRunner.Options options = ScenarioRunner.Options.defaults()
                    .withSessions(prefix, number(named, "--first-session", 1, 0, Integer.MAX_VALUE))
                    .withStepNanos(number(named, "--step-ms", 50, 1, 60_000) * NANOS_PER_MILLI);
            return new Arguments(command, scenario, address, options);
        }

        private static SubscriptionRequestMode requestMode(final String text) throws UsageException {
            return switch (text) {
                case "per-instrument" -> SubscriptionRequestMode.PER_INSTRUMENT;
                case "combined" -> SubscriptionRequestMode.COMBINED;
                default -> throw new UsageException("--md-requests must be per-instrument or combined, was: " + text);
            };
        }

        private static String required(final Map<String, String> named, final String option) throws UsageException {
            final String value = named.get(option);
            if (value == null || value.isBlank()) {
                throw new UsageException("run needs " + option);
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

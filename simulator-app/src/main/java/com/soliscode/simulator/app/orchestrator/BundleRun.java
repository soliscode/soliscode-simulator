/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.orchestrator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.app.AgentStatus;
import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.BuiltProtocols;
import com.soliscode.simulator.app.MarketLink;
import com.soliscode.simulator.app.MarketUnreachableException;
import com.soliscode.simulator.app.RunSummary;
import com.soliscode.simulator.app.ScenarioRunException;
import com.soliscode.simulator.app.ScenarioRunner;
import com.soliscode.simulator.app.StopSignal;
import com.soliscode.simulator.app.market.MarketConfiguration;
import com.soliscode.simulator.app.market.MarketProcess;
import com.soliscode.simulator.app.market.MarketProcessException;
import com.soliscode.simulator.config.Bundle;
import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.config.InstrumentFigures;
import com.soliscode.simulator.connector.VenueClock;
import com.soliscode.simulator.report.ReportSettings;

/**
 * One run of a scenario bundle, from nothing to nothing (F-010 R-07):
 *
 * <ol>
 *   <li>if the deployment launches the market, derive its configuration
 *       from the bundle, start it as a separate process, and wait until
 *       it is ready;</li>
 *   <li>run the scenario as {@code run} does (F-008), to its duration or
 *       until stopped;</li>
 *   <li>stop the agents, log their sessions out, and stop the market it
 *       started, waiting for it to exit.</li>
 * </ol>
 *
 * <p>Nothing it started is left running however the run ends. A market
 * that is not ready in time, or that exits during the run, fails the run
 * with the cause and the end of the market's log. A market it did not
 * start it never stops.
 *
 * <p>The run's files go in a directory of its own under the runs
 * directory, named by its id: the market's configuration, output, and
 * process id ({@link MarketProcess}), and the summary ({@value #SUMMARY}).
 *
 * <p>{@link #run} blocks the calling thread until the run ends. {@link
 * #stop} and {@link #status} may be called from any thread, and
 * listeners are told of every change of status, on the thread that made
 * it.
 */
public final class BundleRun {

    /** The run's summary, in its directory. */
    public static final String SUMMARY = "summary.txt";

    private static final Logger LOG = LoggerFactory.getLogger(BundleRun.class);

    private final Bundle bundle;
    private final ScenarioRunner.Options options;
    private final Function<ArtioMarketLink.Address, MarketLink> markets;
    private final StopSignal stop;
    private final Clock clock;
    private final Path runDirectory;
    private final AtomicReference<RunStatus> status;
    private final List<Consumer<RunStatus>> listeners = new CopyOnWriteArrayList<>();
    private final AtomicReference<@Nullable MarketProcessException> marketExit = new AtomicReference<>();
    private final AtomicReference<Supplier<List<AgentStatus>>> agentStatuses = new AtomicReference<>(List::of);
    /** How far the launched market's clock is ahead of this machine's; set as it is started (T-0080). */
    private VenueClock venueClock = VenueClock.MACHINE;

    /**
     * A run, not yet started. Its directory is created now.
     *
     * @param bundleArg        a loaded bundle
     * @param runsDirectory    where run directories go
     * @param optionsArg       how the scenario is run; its session names
     *                         are replaced by the deployment's
     * @param marketsArg       opens the link to the market at an address
     * @param stopArg          ends the run early when requested
     * @param clockArg         for the times in the run's id and status
     * @throws IllegalStateException if the run directory cannot be made
     */
    public BundleRun(final Bundle bundleArg, final Path runsDirectory, final ScenarioRunner.Options optionsArg,
                     final Function<ArtioMarketLink.Address, MarketLink> marketsArg, final StopSignal stopArg,
                     final Clock clockArg) {
        this.bundle = Objects.requireNonNull(bundleArg, "bundle");
        Objects.requireNonNull(optionsArg, "options");
        this.markets = Objects.requireNonNull(marketsArg, "markets");
        this.stop = Objects.requireNonNull(stopArg, "stop");
        this.clock = Objects.requireNonNull(clockArg, "clock");
        final String scenarioId = bundle.scenario().id();
        this.runDirectory = RunDirectories.create(runsDirectory, scenarioId, clock);
        this.options = optionsArg.withSessionNames(scenario -> bundle.sessionNames())
                .withParties(scenario -> bundle.deployment().partyIds(scenario))
                .withProtocols(scenario -> bundle.agentProtocols())
                .withReport(reportSettings(optionsArg.report(), runDirectory, bundle))
                .withUnreachableLimitNanos(bundle.deployment().unreachableLimitNanos());
        final String runId = runDirectory.getFileName().toString();
        this.status = new AtomicReference<>(new RunStatus(runId, bundle.directory().toString(), scenarioId,
                RunState.CREATED, clock.instant(), runDirectory.toString(), bundle.deployment().launch() != null,
                0L, bundle.deployment().market().orderEntryPort(), bundle.deployment().market().marketDataPort(),
                bundle.deployment().market().fixpPort(), 0, null));
    }

    /**
     * Every run of a bundle reports on its instruments (F-010 R-08), into
     * its own directory, beside the bundle's instrument table: the given
     * settings' intervals, or the defaults, and the scenario's trading day,
     * its {@code session_length}, if it sets one (T-0088).
     */
    private static ReportSettings reportSettings(final @Nullable ReportSettings given, final Path directory,
                                                 final Bundle bundle) {
        Map<String, Map<String, String>> targets = Map.of();
        final Path table = bundle.table();
        if (table != null) {
            try {
                targets = InstrumentFigures.read(table);
            } catch (final IOException e) {
                LOG.warn("Cannot read {} for the report's targets: {}", table, e.getMessage());
            }
        }
        final ReportSettings defaults = ReportSettings.in(directory, targets);
        final ReportSettings settings = given == null ? defaults : new ReportSettings(directory,
                given.intervalNanos(), given.returnIntervalNanos(), given.sessionNanos(), targets);
        final Long day = bundle.scenario().sessionNanos();
        return day == null ? settings : settings.withSessionNanos(day);
    }

    /**
     * What the run is doing now.
     *
     * @return the run's status as it is now
     */
    public RunStatus status() {
        return status.get();
    }

    /**
     * Every agent as it is now; empty until they are started. Safe from any thread, during or after the run.
     *
     * @return each agent's status, in the scenario's order
     */
    public List<AgentStatus> agents() {
        return agentStatuses.get().get();
    }

    /** How the run reports on its instruments: the settings it gives the scenario runner. */
    @Nullable ReportSettings report() {
        return options.report();
    }

    /**
     * The run's directory.
     *
     * @return the directory made for the run, named by its id
     */
    public Path runDirectory() {
        return runDirectory;
    }

    /**
     * Be told of every change of status from now on.
     *
     * @param listener given each new status, on the thread that made the change
     */
    public void addListener(final Consumer<RunStatus> listener) {
        listeners.add(Objects.requireNonNull(listener, "listener"));
    }

    /** Ask the run to end: it stops the agents and the market in order. Returns at once. */
    public void stop() {
        stop.request();
    }

    /**
     * Carry the run out and return when it has ended and everything it
     * started has stopped.
     *
     * @return how the run ended
     */
    public RunResult run() {
        final Deployment.MarketLaunch launch = bundle.deployment().launch();
        MarketProcess market = null;
        RunSummary summary = null;
        try {
            Deployment deployment = bundle.deployment();
            if (launch != null) {
                move(RunState.STARTING_MARKET);
                market = startMarket(launch, deployment);
                final MarketProcess started = market;
                final MarketConfiguration.Ports bound = started.ports();
                update(s -> s.withMarket(started.pid(), bound.orderEntry(), bound.marketData(), bound.fixp()));
                started.onUnexpectedExit(() -> marketExited(started));
                deployment = deployment.withMarket(new Deployment.MarketAddress(Deployment.LAUNCHED_MARKET_HOST,
                        bound.orderEntry(), bound.marketData(), bound.fixp(), deployment.market().compId()));
            }
            move(RunState.CONNECTING);
            // A market launched here runs its clock at the scenario's time rate (T-0081).
            summary = new ScenarioRunner(options.withMarketAtScenarioRate(market != null)).run(bundle.scenario(),
                    markets.apply(ArtioMarketLink.Address.of(deployment, bundle.scenario())
                            .withVenueClock(venueClock)), stop,
                    new ScenarioRunner.Observer() {
                        @Override
                        public void running(final int agents) {
                            update(s -> s.withAgents(agents));
                            move(RunState.RUNNING);
                        }

                        @Override
                        public void started(final Supplier<List<AgentStatus>> statuses) {
                            agentStatuses.set(statuses);
                        }

                        @Override
                        public void stopping() {
                            move(RunState.STOPPING);
                        }
                    });
            writeSummary(summary);
        } catch (final MarketProcessException e) {
            return end(market, summary, e);
        } catch (final MarketUnreachableException e) {
            // The market stopped answering (T-0071): shown with the end of its log, as a market that exits is.
            return end(market, summary,
                    new MarketProcessException(Objects.requireNonNullElse(e.getMessage(), e.toString()),
                            market == null ? List.of() : market.logTail()));
        } catch (final ScenarioRunException e) {
            return end(market, summary, e.getMessage());
        } catch (final RuntimeException e) {
            LOG.error("Run {} failed", status.get().runId(), e);
            return end(market, summary, e.toString());
        }
        return end(market, summary, (String) null);
    }

    private MarketProcess startMarket(final Deployment.MarketLaunch launch, final Deployment deployment) {
        final Path settings = launch.settings();
        final String marketYaml;
        try {
            marketYaml = Files.isRegularFile(settings) ? Files.readString(settings, StandardCharsets.UTF_8) : null;
        } catch (final IOException e) {
            throw new MarketProcessException("cannot read " + settings + ": " + e.getMessage(), List.of());
        }
        // The ports the deployment fixes, and 0 for the rest: the market chooses those, and its readiness
        // file says which it bound (market release 0.1.18).
        final MarketConfiguration.Ports ports = new MarketConfiguration.Ports(deployment.market().orderEntryPort(),
                deployment.market().marketDataPort(), 0, 0, deployment.market().fixpPort());
        final String configuration;
        // The moment the market's time counts from, if the bundle moves its clock: orders are stamped in its time.
        final Instant anchor = clock.instant();
        try {
            configuration = MarketConfiguration.write(bundle.scenario(), bundle.sessionNames(),
                    bundle.agentProtocols(), deployment.market().compId(), marketYaml, ports,
                    MarketProcess.readinessFile(runDirectory), MarketProcess.workDirectory(runDirectory), anchor);
            venueClock = MarketConfiguration.venueClock(marketYaml, anchor, bundle.scenario().timeRate());
        } catch (final IllegalArgumentException e) {
            throw new MarketProcessException(Objects.requireNonNullElse(e.getMessage(), e.toString()), List.of());
        }
        return MarketProcess.start(launch, configuration, runDirectory,
                BuiltProtocols.anyFixp(bundle.agentProtocols()), stop::isRequested);
    }

    /** The market died during the run: end the run, with the cause. */
    private void marketExited(final MarketProcess market) {
        final Integer exit = market.exitStatus();
        marketExit.compareAndSet(null, new MarketProcessException("the market exited during the run, with status "
                + exit, market.logTail()));
        LOG.error("Run {}: the market exited during the run, with status {}; stopping the run",
                status.get().runId(), exit);
        stop.request();
    }

    /**
     * Stop the market if the run started it, and record how the run
     * ended. A market that died during the run is the failure, whatever
     * else went wrong as a result.
     */
    private RunResult end(final @Nullable MarketProcess market, final @Nullable RunSummary summary,
                          final MarketProcessException failure) {
        return end(market, summary, failure.getMessage(), failure);
    }

    private RunResult end(final @Nullable MarketProcess market, final @Nullable RunSummary summary,
                          final @Nullable String failure) {
        return end(market, summary, failure, null);
    }

    private RunResult end(final @Nullable MarketProcess market, final @Nullable RunSummary summary,
                          final @Nullable String failure, final @Nullable MarketProcessException marketFailure) {
        if (!status.get().state().isFinal()) {
            move(RunState.STOPPING);
        }
        if (market != null) {
            market.close();
        }
        final MarketProcessException exited = marketExit.get();
        final MarketProcessException cause = exited != null ? exited : marketFailure;
        final String why = exited != null ? exited.getMessage() : failure;
        if (why == null) {
            move(RunState.FINISHED);
        } else {
            update(s -> s.failed(why, clock.instant()));
        }
        LOG.info("Run {} {}", status.get().runId(), why == null ? "finished" : "failed: " + why);
        return new RunResult(status.get(), summary, cause != null, cause == null ? List.of() : cause.logTail());
    }

    private void writeSummary(final RunSummary summary) {
        try {
            Files.writeString(runDirectory.resolve(SUMMARY), summary.describe(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            LOG.warn("Run {}: cannot write its summary: {}", status.get().runId(), e.getMessage());
        }
    }

    private void move(final RunState to) {
        update(s -> s.moved(to, clock.instant()));
    }

    private void update(final UnaryOperator<RunStatus> change) {
        final RunStatus now = status.updateAndGet(change);
        for (final Consumer<RunStatus> listener : listeners) {
            try {
                listener.accept(now);
            } catch (final RuntimeException e) {
                LOG.warn("A run listener threw", e);
            }
        }
    }

    /**
     * How a run ended.
     *
     * @param status        its final status
     * @param summary       the scenario's summary, or {@code null} if no
     *                      agent was started
     * @param marketFailed  whether the market is the cause of a failure:
     *                      it could not be started, was not ready in time,
     *                      or exited during the run
     * @param marketLogTail the end of the market's log when the market is
     *                      the cause of a failure, oldest line first;
     *                      otherwise empty
     */
    public record RunResult(RunStatus status, @Nullable RunSummary summary, boolean marketFailed,
                            List<String> marketLogTail) {

        /**
         * Keeps a copy of the log's end.
         *
         * @param status        its final status
         * @param summary       the scenario's summary, or {@code null} if no agent was started
         * @param marketFailed  whether the market is the cause of a failure
         * @param marketLogTail the end of the market's log when the market is the cause of a failure;
         *                      otherwise empty
         */
        public RunResult {
            Objects.requireNonNull(status, "status");
            marketLogTail = List.copyOf(marketLogTail);
        }
    }
}

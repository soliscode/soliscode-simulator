/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.app.AgentStatus;
import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.BuiltProtocols;
import com.soliscode.simulator.app.MarketLink;
import com.soliscode.simulator.app.ScenarioRunner;
import com.soliscode.simulator.app.StopSignal;
import com.soliscode.simulator.app.market.MarketConfiguration;
import com.soliscode.simulator.app.market.MarketProcess;
import com.soliscode.simulator.app.market.MarketSettings;
import com.soliscode.simulator.app.orchestrator.BundleRun;
import com.soliscode.simulator.app.orchestrator.RunStatus;
import com.soliscode.simulator.config.Bundle;
import com.soliscode.simulator.config.BundleException;
import com.soliscode.simulator.config.BundleLoader;
import com.soliscode.simulator.config.Scenario;

/**
 * The orchestrator service's work (F-010, T-0065): runs of the bundles in
 * one directory, at most one active at a time, each on a thread of its
 * own, kept for as long as the service lives. {@link OrchestratorController}
 * puts it behind HTTP for the admin interface; nothing here knows HTTP.
 *
 * <p>Bundles are chosen by name, the name of a directory directly under
 * the bundles directory, so no request names a path (decided with the
 * user on 2026-10-15). Every method may be called from any thread.
 */
public final class RunService implements AutoCloseable {

    /** How many lines of a market's log {@link #marketLog} returns at most. */
    public static final int MAX_LOG_LINES = 500;

    private static final Logger LOG = LoggerFactory.getLogger(RunService.class);
    private static final Pattern BUNDLE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]*");
    private static final long CLOSE_WAIT_SECONDS = 120L;

    private final Path bundlesDirectory;
    private final Path runsDirectory;
    private final ScenarioRunner.Options options;
    private final Function<ArtioMarketLink.Address, MarketLink> markets;
    private final Clock clock;
    private final ExecutorService runner;
    private final Map<String, BundleRun> runs = new LinkedHashMap<>();
    private @Nullable BundleRun active;

    /**
     * A service with no runs yet.
     *
     * @param bundlesDirectoryArg where bundles are found
     * @param runsDirectoryArg    where run directories are made
     * @param optionsArg          how scenarios are run
     * @param marketsArg          opens the link to a market at an address
     * @param clockArg            for run ids and status times
     */
    public RunService(final Path bundlesDirectoryArg, final Path runsDirectoryArg,
                      final ScenarioRunner.Options optionsArg,
                      final Function<ArtioMarketLink.Address, MarketLink> marketsArg, final Clock clockArg) {
        this.bundlesDirectory = Objects.requireNonNull(bundlesDirectoryArg, "bundlesDirectory");
        this.runsDirectory = Objects.requireNonNull(runsDirectoryArg, "runsDirectory");
        this.options = Objects.requireNonNull(optionsArg, "options");
        this.markets = Objects.requireNonNull(marketsArg, "markets");
        this.clock = Objects.requireNonNull(clockArg, "clock");
        this.runner = Executors.newCachedThreadPool(r -> {
            final Thread thread = new Thread(r, "simulator-run");
            thread.setDaemon(false);
            return thread;
        });
    }

    /**
     * Every bundle in the bundles directory, by name, each checked as {@code validate} checks it.
     *
     * @return each bundle, in its name's order; none if the directory does not exist
     */
    public List<BundleInfo> bundles() {
        if (!Files.isDirectory(bundlesDirectory)) {
            return List.of();
        }
        final List<BundleInfo> found = new ArrayList<>();
        try (Stream<Path> entries = Files.list(bundlesDirectory)) {
            for (final Path directory : entries.filter(BundleLoader::isBundle).sorted().toList()) {
                found.add(check(directory.getFileName().toString(), directory));
            }
        } catch (final IOException e) {
            LOG.warn("cannot list bundles in {}: {}", bundlesDirectory, e.getMessage());
        }
        return found;
    }

    /**
     * One bundle, checked.
     *
     * @param name the bundle's directory's name
     * @return the bundle, with its problems if it has any
     * @throws NotFoundException if there is no bundle of that name
     */
    public BundleInfo validate(final String name) {
        return check(name, bundleDirectory(name));
    }

    /**
     * Start a run of a bundle and return at once.
     *
     * @param name the bundle's directory's name
     * @return the run's status, in {@code CREATED} or later
     * @throws NotFoundException if there is no bundle of that name
     * @throws ConflictException if a run is already active, or the bundle
     *                           is not valid
     */
    public synchronized RunStatus start(final String name) {
        final Path directory = bundleDirectory(name);
        final BundleRun current = active;
        if (current != null && !current.status().state().isFinal()) {
            throw new ConflictException("RUN_ACTIVE", "run " + current.status().runId() + " is still "
                    + current.status().state() + "; stop it first, since only one run is active at a time");
        }
        final Bundle bundle = loadValid(name, directory);
        final BundleRun run = new BundleRun(bundle, runsDirectory, options, markets, new StopSignal(), clock);
        runs.put(run.status().runId(), run);
        active = run;
        runner.execute(() -> {
            try {
                run.run();
            } catch (final RuntimeException e) {
                LOG.error("Run {} threw", run.status().runId(), e);
            }
        });
        LOG.info("Run {} of bundle {} started", run.status().runId(), name);
        return run.status();
    }

    /**
     * Every run this service has started, oldest first.
     *
     * @return each run's status as it is now
     */
    public synchronized List<RunStatus> runs() {
        return runs.values().stream().map(BundleRun::status).toList();
    }

    /**
     * One run.
     *
     * @param runId the run's id
     * @return its status as it is now
     * @throws NotFoundException if there is no run of that id
     */
    public RunStatus run(final String runId) {
        return find(runId).status();
    }

    /**
     * Ask a run to stop, and return at once. Stopping a run that has
     * ended does nothing.
     *
     * @param runId the run's id
     * @return its status as it is now
     * @throws NotFoundException if there is no run of that id
     */
    public RunStatus stop(final String runId) {
        final BundleRun run = find(runId);
        run.stop();
        return run.status();
    }

    /**
     * Every agent of a run as it is now; empty before they start.
     *
     * @param runId the run's id
     * @return each agent's status, in the scenario's order
     * @throws NotFoundException if there is no run of that id
     */
    public List<AgentStatus> agents(final String runId) {
        return find(runId).agents();
    }

    /**
     * The last lines of a run's market log, oldest first; empty if the
     * run started no market or it has written nothing yet.
     *
     * @param runId the run's id
     * @param lines at most this many, and never more than {@value #MAX_LOG_LINES}
     * @return the log's last lines, oldest first
     * @throws NotFoundException if there is no run of that id
     */
    public List<String> marketLog(final String runId, final int lines) {
        final Path log = find(runId).runDirectory().resolve(MarketProcess.LOG);
        final int wanted = Math.max(0, Math.min(lines, MAX_LOG_LINES));
        if (wanted == 0 || !Files.isRegularFile(log)) {
            return List.of();
        }
        try (Stream<String> all = Files.lines(log, StandardCharsets.UTF_8)) {
            final List<String> every = all.toList();
            return every.subList(Math.max(0, every.size() - wanted), every.size());
        } catch (final IOException | java.io.UncheckedIOException e) {
            return List.of();
        }
    }

    /**
     * Stop every run and wait until each has ended and stopped what it
     * started: the service is going away, and its markets must not
     * outlive it.
     */
    @Override
    public void close() {
        final List<BundleRun> all;
        synchronized (this) {
            all = List.copyOf(runs.values());
        }
        all.forEach(BundleRun::stop);
        runner.shutdown();
        try {
            if (!runner.awaitTermination(CLOSE_WAIT_SECONDS, TimeUnit.SECONDS)) {
                LOG.warn("Runs had not ended {} s after the service was asked to stop", CLOSE_WAIT_SECONDS);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private synchronized BundleRun find(final String runId) {
        final BundleRun run = runs.get(runId);
        if (run == null) {
            throw new NotFoundException("NO_SUCH_RUN", "no run " + runId);
        }
        return run;
    }

    private Path bundleDirectory(final String name) {
        if (!BUNDLE_NAME.matcher(name).matches()) {
            throw new NotFoundException("NO_SUCH_BUNDLE", "no bundle " + name);
        }
        final Path directory = bundlesDirectory.resolve(name);
        if (!directory.normalize().startsWith(bundlesDirectory.normalize()) || !BundleLoader.isBundle(directory)) {
            throw new NotFoundException("NO_SUCH_BUNDLE", "no bundle " + name);
        }
        return directory;
    }

    private static BundleInfo check(final String name, final Path directory) {
        final List<String> problems = new ArrayList<>();
        final Bundle bundle = load(directory, problems);
        if (bundle == null) {
            return new BundleInfo(name, false, problems, null, 0, 0, false);
        }
        final Scenario scenario = bundle.scenario();
        int agents = 0;
        for (final Scenario.PopulationSpec population : scenario.populations()) {
            agents += population.count();
        }
        return new BundleInfo(name, true, List.of(), scenario.id(), scenario.instruments().size(), agents,
                bundle.deployment().launch() != null);
    }

    private static Bundle loadValid(final String name, final Path directory) {
        final List<String> problems = new ArrayList<>();
        final Bundle bundle = load(directory, problems);
        if (bundle == null) {
            throw new ConflictException("BUNDLE_INVALID", "bundle " + name + " is not valid: "
                    + String.join("; ", problems));
        }
        return bundle;
    }

    /** Load a bundle as {@code validate} does, collecting its problems; {@code null} if it has any. */
    private static @Nullable Bundle load(final Path directory, final List<String> problems) {
        final Bundle bundle;
        try {
            bundle = BundleLoader.load(directory, BuiltProtocols.CATALOG);
        } catch (final BundleException e) {
            e.problems().forEach(problem -> problems.add(problem.toString()));
            return null;
        }
        final Path settings = bundle.marketSettings();
        @Nullable String marketYaml = null;
        try {
            marketYaml = settings == null ? null : Files.readString(settings, StandardCharsets.UTF_8);
            for (final String refusal : MarketSettings.refusals(marketYaml, bundle.deployment().launch(),
                    BuiltProtocols.anyFixp(bundle.agentProtocols()))) {
                problems.add(Bundle.MARKET + ": " + refusal);
            }
        } catch (final IOException e) {
            problems.add(Bundle.MARKET + ": cannot be read: " + e.getMessage());
        }
        if (bundle.deployment().launch() != null) {
            problems.addAll(MarketConfiguration.scenarioRefusals(bundle.scenario(), bundle.agentProtocols(),
                    marketYaml));
        }
        return problems.isEmpty() ? bundle : null;
    }

    /**
     * A bundle as the interface lists it.
     *
     * @param name        its directory's name, by which it is chosen
     * @param valid       whether it can be run
     * @param problems    what is wrong with it, each as {@code validate} reports it
     * @param scenarioId  its scenario's id, or {@code null} if not valid
     * @param instruments its scenario's instruments
     * @param agents      its scenario's agents
     * @param launches    whether its deployment starts the market
     */
    public record BundleInfo(String name, boolean valid, List<String> problems, @Nullable String scenarioId,
                             int instruments, int agents, boolean launches) {

        /**
         * Keeps a copy of the problems.
         *
         * @param name        its directory's name, by which it is chosen
         * @param valid       whether it can be run
         * @param problems    what is wrong with it, each as {@code validate} reports it
         * @param scenarioId  its scenario's id, or {@code null} if not valid
         * @param instruments its scenario's instruments
         * @param agents      its scenario's agents
         * @param launches    whether its deployment starts the market
         */
        public BundleInfo {
            Objects.requireNonNull(name, "name");
            problems = List.copyOf(problems);
        }
    }

    /** A request names a bundle or run that does not exist. */
    public static final class NotFoundException extends ServiceException {

        private static final long serialVersionUID = 1L;

        NotFoundException(final String code, final String message) {
            super(code, message);
        }
    }

    /** A request cannot be carried out in the state things are in. */
    public static final class ConflictException extends ServiceException {

        private static final long serialVersionUID = 1L;

        ConflictException(final String code, final String message) {
            super(code, message);
        }
    }

    /** A refused request, with a stable code for the caller and a message for a person. */
    public abstract static class ServiceException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /** The stable code the caller reads, beside the message for a person. */
        private final String code;

        ServiceException(final String codeArg, final String message) {
            super(message);
            this.code = codeArg;
        }

        /**
         * The refusal's code, such as {@code NO_SUCH_RUN}.
         *
         * @return the code, stable for the caller to act on
         */
        public String code() {
            return code;
        }
    }
}

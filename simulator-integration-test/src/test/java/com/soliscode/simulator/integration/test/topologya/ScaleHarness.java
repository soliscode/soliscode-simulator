/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.LifecycleState;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionFailedEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteCounter;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agents.core.ScenarioAgents.Member;
import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.BuiltProtocols;
import com.soliscode.simulator.app.LocalScenario;
import com.soliscode.simulator.app.market.MarketConfiguration;
import com.soliscode.simulator.config.AgentKind;
import com.soliscode.simulator.config.Bundle;
import com.soliscode.simulator.config.BundleLoader;
import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.Scenario.InstrumentSpec;
import com.soliscode.simulator.config.ScenarioLoader;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.SessionEndpoint;
import com.soliscode.simulator.connector.FixpCounters;
import com.soliscode.simulator.connector.LibraryLockTimes;
import com.soliscode.simulator.connector.TradingStatusRequests;
import com.soliscode.simulator.connector.VenueClock;
import com.soliscode.simulator.controller.SimulationClock;
import com.soliscode.simulator.kernel.AgentKernel;
import com.soliscode.simulator.kernel.DefaultScheduler;
import com.soliscode.simulator.kernel.WallClockPacer;

/**
 * Runs one {@link ScaleRun} against the embedded market and measures
 * it (T-0054, F-010): how many messages went each way, how far agents
 * fell behind, how long sends waited, what the market refused, and
 * where the processor time went.
 *
 * <p>The market comes from {@link TopologyAFixture}, started with a
 * profile file generated for the run. The simulator's side is wired
 * here and not by the fixture, so that the number of agents and the
 * kernel's threads are the run's to choose: a scheduler, a kernel, an
 * Artio bootstrap, and the scenario assembled as {@code
 * ScenarioRunner} assembles it. Market and simulator share the JVM, as
 * in every integration test, so heap is reported for both together
 * and processor time is split by thread.
 */
final class ScaleHarness {

    /** How often a run logs its progress, and the interval market data must arrive in. */
    static final int PROGRESS_SECONDS = 20;

    private static final Logger LOG = LoggerFactory.getLogger(ScaleHarness.class);

    private static final String LOOPBACK = "127.0.0.1";
    private static final String MARKET_COMP_ID = "MARKET";
    private static final String KERNEL_THREAD_PREFIX = "scale-kernel-";
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final long SAMPLE_EVERY_NANOS = 250_000_000L;
    private static final long STOP_TIMEOUT_NANOS = 20_000_000_000L;
    private static final long LOGOUT_WAIT_NANOS = 8_000_000_000L;
    private static final int TOP_REASONS = 6;
    private static final Path TAPES = Path.of("target", "scale");
    private static final long PROGRESS_EVERY_NANOS = PROGRESS_SECONDS * 1_000_000_000L;

    /** How long, after the run, the answers still outstanding may take to arrive (T-0138). */
    private static final long FINAL_WAIT_NANOS = 10_000_000_000L;

    private final ScaleRun run;
    private final Options options;

    ScaleHarness(final ScaleRun runArg) {
        this(runArg, Options.DEFAULTS);
    }

    ScaleHarness(final ScaleRun runArg, final Options optionsArg) {
        this.run = runArg;
        this.options = Objects.requireNonNull(optionsArg, "options");
    }

    /** Start the market, connect and run the agents for the run's time, stop everything, and report. */
    ScaleResult execute(final Path workDirectory) throws IOException {
        final String bundleDirectory = run.bundle();
        final Bundle bundle = bundleDirectory == null ? null
                : BundleLoader.load(Path.of(bundleDirectory), BuiltProtocols.CATALOG);
        final Prepared prepared = prepare(bundle, workDirectory);
        final Scenario scenario = prepared.scenario();
        final List<String> names = prepared.names();
        final InstrumentTape tape = new InstrumentTape(
                scenario.instruments().stream().map(InstrumentSpec::id).toList(), scenario.sessionNanos());

        final ScaleResult result = new ScaleResult(prepared.measured());
        final long marketStart = System.nanoTime();
        final TopologyAFixture market = TopologyAFixture.startWithoutConnectors(
                ArtioConnectorBootstrap.BootstrapConfig.defaults(),
                "--spring.config.additional-location=" + workDirectory.toUri(),
                "--spring.profiles.active=scale");
        result.marketStartMillis = (System.nanoTime() - marketStart) / NANOS_PER_MILLI;

        final DefaultScheduler scheduler = new DefaultScheduler();
        final ForkJoinPool pool = new ForkJoinPool(run.kernelThreads(), namedWorkers(), null, false);
        final ArtioConnectorBootstrap bootstrap = bootstrap(clockOf(prepared, market), scenario,
                options.statusRequests());
        final List<CountingConnector> connectors = new ArrayList<>();
        final List<Agent> probes = new ArrayList<>();
        try {
            final AgentKernel kernel = new AgentKernel(scheduler, pool);
            final Acknowledgements acks = new Acknowledgements();
            final CountingSink sink = new CountingSink(kernel, tape, acks);
            final Thread driver = Thread.currentThread();
            final SessionEndpoint orderEntry = orderEntryEndpoint(market);
            final SessionEndpoint marketData = new SessionEndpoint(LOOPBACK, market.marketDataPort(), MARKET_COMP_ID);

            final long connectStart = System.nanoTime();
            final List<@Nullable String> parties = parties(bundle != null, names.size());
            final LocalScenario local = LocalScenario.assemble(scenario, clockOver(scheduler), sink,
                    (population, _) -> {
                        final AgentId id = new AgentId(names.get(connectors.size()));
                        final CountingConnector connector = new CountingConnector(bootstrap.createSplitConnector(
                                id, kernel.handleFor(id), sink, orderEntry, marketData),
                                population.kind() == AgentKind.MARKET_MAKER, driver, acks);
                        connectors.add(connector);
                        return connector;
                    }, parties);
            // The latency runs' traders, after the scenario's agents (T-0138).
            for (int p = 0; p < options.probes(); p++) {
                final AgentId id = new AgentId(names.get(connectors.size()));
                final CountingConnector connector = new CountingConnector(bootstrap.createSplitConnector(
                        id, kernel.handleFor(id), sink, orderEntry, marketData), false, driver, acks);
                connectors.add(connector);
                probes.add(probe(id, connector));
            }
            result.connectMillis = (System.nanoTime() - connectStart) / NANOS_PER_MILLI;
            LOG.info("Scale run: {} agents connected in {} ms; starting", connectors.size(), result.connectMillis);

            for (final Member member : local.members()) {
                kernel.register(member.agent());
            }
            for (final Agent probe : probes) {
                kernel.register(probe);
            }
            local.startObservations();

            final Sampler sampler = new Sampler(bootstrap, connectors, sink, tape,
                    bundle == null ? 0L : run.settleSeconds() * NANOS_PER_SECOND);
            final Map<String, Long> cpuBefore = cpuByGroup();
            final long gcBefore = gcMillis();
            final LibraryLockTimes.Snapshot locksBefore = bootstrap.libraryLockTimes();
            final long wallStart = System.nanoTime();
            // Round trips are kept for the calls made after the settling time, until the run's end (T-0138).
            acks.measureFrom(wallStart + options.latencySettleNanos());
            sampler.start();
            final WallClockPacer pacer = new WallClockPacer(scheduler, run.stepMillis() * NANOS_PER_MILLI);
            final long simulated = pacer.run(run.seconds() * NANOS_PER_SECOND, () -> false);
            acks.measureUntil(System.nanoTime());
            sampler.stop();
            final long wallNanos = System.nanoTime() - wallStart;
            result.pacing = pacer.pacing();
            result.locks = minus(bootstrap.libraryLockTimes(), locksBefore);
            acknowledged(result, acks);
            result.simulatedSeconds = simulated / (double) NANOS_PER_SECOND;
            result.wallSeconds = wallNanos / (double) NANOS_PER_SECOND;
            result.gcMillis = gcMillis() - gcBefore;
            result.heapUsedMegabytes = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() >> 20;
            result.cpuCoresByGroup = coresUsed(cpuBefore, cpuByGroup(), wallNanos);
            collect(result, kernel, bootstrap, local, connectors, sink, sampler);
            if (bundle != null) {
                writeInstruments(bundle, tape);
            }

            local.fundamentals().stop();
            stopAgents(kernel, local.members());
            for (final Agent probe : probes) {
                kernel.requestStop(probe.id(), "scale-run-end");
            }
            roundTrips(result, acks, bootstrap);
        } finally {
            for (final CountingConnector connector : connectors) {
                quietly("disconnect " + connector.agentId().value(), connector::disconnect);
            }
            quietly("await logouts", () -> {
                final boolean unused = bootstrap.awaitLogouts(LOGOUT_WAIT_NANOS);
            });
            quietly("close market", market::close);
            quietly("close bootstrap", bootstrap::close);
            pool.shutdownNow();
        }
        return result;
    }

    /**
     * The market's clock against this machine's: the bundle's, or for a generated run, which moves no clock,
     * the fixture's, by which a FIXP session's logon is judged (T-0138).
     */
    private static VenueClock clockOf(final Prepared prepared, final TopologyAFixture market) {
        return prepared.venueClock().equals(VenueClock.MACHINE) ? market.marketClock() : prepared.venueClock();
    }

    /** The order-entry endpoint the run's agents use: FIX 4.4, or FIXP at the market's binary port (T-0138). */
    private SessionEndpoint orderEntryEndpoint(final TopologyAFixture market) {
        return BuiltProtocols.of(options.orderEntry()).isFixp()
                ? SessionEndpoint.fixp(LOOPBACK, market.fixpPort(), BuiltProtocols.fixpSettings(options.orderEntry()))
                : new SessionEndpoint(LOOPBACK, market.orderEntryPort(), MARKET_COMP_ID);
    }

    /** One of the latency runs' traders, on the run's first instrument. */
    private Agent probe(final AgentId id, final CountingConnector connector) {
        return new LatencyProbeAgent(id, connector, ScaleRun.symbol(0), options.probePriceTicks(),
                options.probeRateHz());
    }

    /** How many calls were answered, and how long that took, over the whole run. */
    private static void acknowledged(final ScaleResult result, final Acknowledgements acks) {
        result.acknowledged = acks.count.sum();
        result.meanAckMicros = acks.count.sum() == 0L ? 0.0 : acks.nanos.sum() / 1_000.0 / acks.count.sum();
        result.slowestAckMillis = acks.slowest.get() / (double) NANOS_PER_MILLI;
        result.acksOver10Millis = acks.over10Millis.sum();
    }

    /**
     * The round trips measured, what is still unanswered or unpaired once nothing more is sent, after a final
     * wait, and what the FIXP sessions lost: a latency figure is never taken from a run that lost answers
     * (T-0138).
     */
    private static void roundTrips(final ScaleResult result, final Acknowledgements acks,
                                   final ArtioConnectorBootstrap bootstrap) {
        acks.awaitAnswers(FINAL_WAIT_NANOS);
        result.roundTrips = acks.roundTrips();
        result.unanswered = acks.unanswered();
        result.unpaired = acks.unpaired();
        final FixpCounters fixp = bootstrap.fixpCounters();
        result.fixpNotApplied = fixp.notApplied();
        result.fixpUnrecovered = fixp.unrecovered();
        result.decodeFailures = bootstrap.inboundDecodeFailures();
    }

    /**
     * The run's scenario, its agents' session names, and the market's
     * clock, from the bundle or, with none, generated from the run; the
     * market's profile file is written to the work directory.
     */
    private Prepared prepare(final @Nullable Bundle bundle, final Path workDirectory) throws IOException {
        final Path profile = workDirectory.resolve("application-scale.yml");
        final List<String> names = new ArrayList<>();
        // The moment the market's time counts from, if the bundle moves its clock (T-0080).
        final Instant anchor = Instant.now();
        if (bundle == null) {
            final Scenario scenario = ScenarioLoader.parse("scale-measurement", ScaleConfigFiles.scenario(run));
            for (int a = 0; a < run.agents() + options.probes(); a++) {
                names.add(ScaleRun.agentName(a));
            }
            Files.writeString(profile, marketProfile(scenario, names,
                    ScaleConfigFiles.marketSettings(run) + options.marketSettings(), workDirectory, anchor));
            return new Prepared(scenario, run, names, VenueClock.MACHINE);
        }
        if (options.probes() > 0) {
            throw new IllegalArgumentException("a bundle's run has no latency traders");
        }
        final Scenario scenario = bundle.scenario();
        final ScaleRun measured = run.describing(scenario);
        names.addAll(bundle.sessionNames());
        final Path settings = Objects.requireNonNull(bundle.marketSettings(),
                "a bundle run needs the bundle's market.yaml");
        final String settingsText = Files.readString(settings);
        Files.writeString(profile, marketProfile(scenario, names, settingsText, workDirectory, anchor));
        final VenueClock venueClock = MarketConfiguration.venueClock(settingsText, anchor, scenario.timeRate());
        LOG.info("Scale run of bundle {}: {} instruments, {} agents, for {} s", bundle.directory(),
                measured.instruments(), measured.agents(), run.seconds());
        return new Prepared(scenario, measured, names, venueClock);
    }

    /**
     * The Artio bootstrap: the defaults, with the poll fragments and library count the run's properties may set,
     * and where requests for trading status go.
     */
    private static ArtioConnectorBootstrap bootstrap(final VenueClock venueClock, final Scenario scenario,
                                                     final TradingStatusRequests statusRequests) {
        final ArtioConnectorBootstrap.BootstrapConfig defaults = ArtioConnectorBootstrap.BootstrapConfig.defaults();
        return new ArtioConnectorBootstrap(
                new ArtioConnectorBootstrap.BootstrapConfig(
                defaults.engineLogDir(), Integer.getInteger("scale.pollFragments", defaults.pollFragmentLimit()),
                defaults.idleParkNanos(), defaults.logonTimeoutNanos(), defaults.reconnectPolicy(),
                defaults.subscriptionConfirmPolicy(), defaults.orderEntryConfirmPolicy(),
                defaults.subscriptionRequestMode(), statusRequests,
                defaults.tradingStatusRequestType(), defaults.heartbeatIntervalSeconds(), defaults.logoutTimeoutNanos(),
                Integer.getInteger("scale.libraries", defaults.libraries()), venueClock,
                ArtioMarketLink.Address.prices(scenario), defaults.fixpIoThreads(), defaults.fixpSendBufferBytes(),
                defaults.fixpRetransmitBatch()));
    }

    /**
     * Each agent's party id, by position: a bundle's market has the firms
     * MarketConfiguration writes, whose ids are the party ids (T-0122);
     * a generated run's agents have none.
     */
    private static List<@Nullable String> parties(final boolean fromBundle, final int agents) {
        final List<@Nullable String> parties = new ArrayList<>();
        for (int i = 0; i < agents; i++) {
            parties.add(fromBundle ? Integer.toString(Deployment.launchedFirmId(i)) : null);
        }
        return parties;
    }

    /** Write the per-instrument figures, after the settling time, to a file under {@link #TAPES}. */
    private void writeInstruments(final Bundle bundle, final InstrumentTape tape) throws IOException {
        final Path file = TAPES.resolve("instruments-"
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".csv");
        LOG.info("Scale run, per instrument after {} s of settling, written to {}: {}", run.settleSeconds(),
                file.toAbsolutePath(), tape.write(file, bundle.table()));
    }

    /**
     * The market's configuration, as the orchestrator derives it for a
     * market it starts ({@link MarketConfiguration}), written as a Spring
     * profile file laid over the fixture's own. The fixture gives the
     * ports, the readiness file, and the working directory on the market's
     * command line, which outranks the file.
     */
    private String marketProfile(final Scenario scenario, final List<String> names, final String settings,
                                 final Path workDirectory, final Instant anchor) {
        // The harness's connectors speak the run's order-entry protocol and FIX 4.4 for market data, so the
        // market is told so: a FIXP run's market has binary order entry on (T-0138).
        return MarketConfiguration.write(scenario, names, Collections.nCopies(names.size(),
                        new Deployment.AgentProtocols(options.orderEntry(), Deployment.Protocol.FIX_4_4)),
                MARKET_COMP_ID, settings,
                new MarketConfiguration.Ports(0, 0, 0, 0), workDirectory.resolve("unused.ready"),
                workDirectory.resolve("unused-work"), anchor);
    }

    private void collect(final ScaleResult result, final AgentKernel kernel, final ArtioConnectorBootstrap bootstrap,
                         final LocalScenario local, final List<CountingConnector> connectors,
                         final CountingSink sink, final Sampler sampler) {
        long sent = 0L;
        long makersSent = 0L;
        long sendFailures = 0L;
        long sendNanos = 0L;
        long driverSends = 0L;
        long driverSendNanos = 0L;
        long slowest = 0L;
        int notReady = 0;
        for (int i = 0; i < connectors.size(); i++) {
            final CountingConnector connector = connectors.get(i);
            sent += connector.sent.sum();
            if (connector.maker) {
                makersSent += connector.sent.sum();
            }
            sendFailures += connector.failures.sum();
            sendNanos += connector.nanos.sum();
            driverSends += connector.driverSent.sum();
            driverSendNanos += connector.driverNanos.sum();
            slowest = Math.max(slowest, connector.slowestNanos.get());
            if (connector.state() != MarketConnectorState.READY) {
                notReady++;
            }
        }
        result.sent = sent;
        result.makersSent = makersSent;
        result.systemLoadAverage = ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
        result.sendFailures = sendFailures;
        result.meanSendMicros = sent == 0L ? 0.0 : sendNanos / 1_000.0 / sent;
        result.slowestSendMillis = slowest / (double) NANOS_PER_MILLI;
        result.schedulerSends = driverSends;
        result.schedulerSendSeconds = driverSendNanos / (double) NANOS_PER_SECOND;
        result.connectorsNotReady = notReady;

        int failed = 0;
        long worstBacklog = 0L;
        long dropped = 0L;
        long worstDropped = 0L;
        long handlerErrors = 0L;
        for (final Member member : local.members()) {
            final AgentId id = member.agent().id();
            if (member.agent().state() == LifecycleState.FAILED) {
                failed++;
            }
            worstBacklog = Math.max(worstBacklog, kernel.mustDeliverBacklogHighWater(id));
            final long overflow = kernel.overflowCount(id);
            dropped += overflow;
            worstDropped = Math.max(worstDropped, overflow);
            handlerErrors += kernel.errorCount(id);
        }
        result.agentsFailed = failed;
        result.worstMustDeliverBacklog = worstBacklog;
        result.bestEffortDropped = dropped;
        result.worstBestEffortDropped = worstDropped;
        result.handlerErrors = handlerErrors;

        result.marketDataEvents = sink.marketData.sum();
        result.executionReports = sink.executionReports.sum();
        result.fills = sink.fills.sum();
        result.orderRejects = sink.orderRejects.sum();
        result.cancelRejects = sink.cancelRejects.sum();
        result.subscriptionFailures = sink.subscriptionFailures.sum();
        result.sessionDrops = sink.sessionDrops.sum();
        result.decodeFailures = bootstrap.inboundDecodeFailures();
        result.rejectReasons = sink.topReasons(TOP_REASONS);
        result.peakSentPerSecond = sampler.peakSentPerSecond;
        result.peakReceivedPerSecond = sampler.peakReceivedPerSecond;
        result.meanLockQueue = sampler.samples == 0 ? 0.0 : sampler.lockQueueTotal / (double) sampler.samples;
        result.peakLockQueue = sampler.lockQueuePeak;
        result.marketDataStalls = sampler.marketDataStalls;
        result.fewestMarketDataInInterval = sampler.fewestMarketDataInInterval;
        result.unchangedInstruments = sampler.tape.unchangedInstruments();
    }

    private static LibraryLockTimes.Snapshot minus(final LibraryLockTimes.Snapshot after,
                                                   final LibraryLockTimes.Snapshot before) {
        return new LibraryLockTimes.Snapshot(after.polls() - before.polls(), after.busyPolls() - before.busyPolls(),
                after.pollFragments() - before.pollFragments(), after.pollWaitNanos() - before.pollWaitNanos(),
                after.busyPollHeldNanos() - before.busyPollHeldNanos(), after.longestPollHeldNanos(),
                after.sends() - before.sends(), after.sendWaitNanos() - before.sendWaitNanos(),
                after.sendHeldNanos() - before.sendHeldNanos(), after.longestSendWaitNanos());
    }

    private static void stopAgents(final AgentKernel kernel, final List<Member> members) {
        for (final Member member : members) {
            kernel.requestStop(member.agent().id(), "scale-run-end");
        }
        final long deadline = System.nanoTime() + STOP_TIMEOUT_NANOS;
        for (final Member member : members) {
            while (member.agent().state() != LifecycleState.STOPPED
                    && member.agent().state() != LifecycleState.FAILED) {
                if (System.nanoTime() - deadline > 0L) {
                    LOG.warn("Scale run: agent {} had not stopped in time", member.agent().id().value());
                    return;
                }
                LockSupport.parkNanos(NANOS_PER_MILLI);
            }
        }
    }

    private static SimulationClock clockOver(final DefaultScheduler scheduler) {
        return new SimulationClock() {
            @Override
            public long currentTime() {
                return scheduler.currentTime();
            }

            @Override
            public void scheduleAt(final long whenNanos, final Runnable task) {
                scheduler.scheduleAt(whenNanos, task);
            }
        };
    }

    private static ForkJoinPool.ForkJoinWorkerThreadFactory namedWorkers() {
        return pool -> {
            final ForkJoinWorkerThread worker = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(pool);
            worker.setName(KERNEL_THREAD_PREFIX + worker.getPoolIndex());
            return worker;
        };
    }

    /** Processor time so far, in nanoseconds, of every live thread, grouped by what the thread is for. */
    private static Map<String, Long> cpuByGroup() {
        final ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        final Map<String, Long> byGroup = new LinkedHashMap<>();
        for (final ThreadInfo info : threads.getThreadInfo(threads.getAllThreadIds())) {
            if (info == null) {
                continue;
            }
            final long cpu = threads.getThreadCpuTime(info.getThreadId());
            if (cpu > 0L) {
                byGroup.merge(groupOf(info.getThreadName()), cpu, Long::sum);
            }
        }
        return byGroup;
    }

    private static String groupOf(final String thread) {
        if (thread.startsWith(KERNEL_THREAD_PREFIX)) {
            return "sim-kernel";
        }
        if (thread.startsWith("simulator-artio-poll")) {
            return "sim-poll";
        }
        if (thread.startsWith("simulator-artio-timer")) {
            return "sim-timer";
        }
        if ("main".equals(thread)) {
            return "sim-scheduler";
        }
        return "market-and-jvm";
    }

    /**
     * Cores used by each group over the run. A thread that ended during
     * the run is not counted, and one that started during it is counted
     * from zero; the simulator's threads live for the whole run.
     */
    private static Map<String, Double> coresUsed(final Map<String, Long> before, final Map<String, Long> after,
                                                 final long wallNanos) {
        final Map<String, Double> cores = new LinkedHashMap<>();
        for (final Map.Entry<String, Long> entry : after.entrySet()) {
            final long used = entry.getValue() - before.getOrDefault(entry.getKey(), 0L);
            cores.put(entry.getKey(), Math.max(0L, used) / (double) wallNanos);
        }
        return cores;
    }

    private static long gcMillis() {
        long total = 0L;
        for (final GarbageCollectorMXBean collector : ManagementFactory.getGarbageCollectorMXBeans()) {
            total += Math.max(0L, collector.getCollectionTime());
        }
        return total;
    }

    private static void quietly(final String what, final Runnable action) {
        try {
            action.run();
        } catch (final RuntimeException e) {
            LOG.warn("Scale run: {} threw", what, e);
        }
    }

    /** What a run is of: its scenario, the run as measured, the agents' session names, and the market's clock. */
    private record Prepared(Scenario scenario, ScaleRun measured, List<String> names, VenueClock venueClock) { }

    // ---- measuring wrappers ------------------------------------------------

    /**
     * What a latency run asks of the harness beyond the {@link ScaleRun} (T-0138): the order-entry protocol of
     * every agent, where requests for trading status go, how long the run settles before round trips are kept,
     * how many {@link LatencyProbeAgent}s join the scenario's agents and how they trade, and lines added under
     * {@code market:} in the market's settings.
     *
     * @param orderEntry          every agent's order-entry protocol
     * @param statusRequests      where requests for trading status go
     * @param latencySettleNanos  from the run's start, how long before a call's round trip is kept
     * @param probes              latency traders added after the scenario's agents
     * @param probePriceTicks     their orders' price, low enough to rest
     * @param probeRateHz         their wakeups, and new orders, a second
     * @param marketSettings      YAML lines, indented under {@code market:}, added to the market's settings
     */
    record Options(Deployment.Protocol orderEntry, TradingStatusRequests statusRequests, long latencySettleNanos,
                   int probes, long probePriceTicks, double probeRateHz, String marketSettings) {

        /** A scale measurement's: FIX 4.4, the bootstrap's own status requests, and nothing added. */
        static final Options DEFAULTS = new Options(Deployment.Protocol.FIX_4_4,
                ArtioConnectorBootstrap.BootstrapConfig.defaults().tradingStatusRequests(), 0L, 0, 0L, 1.0, "");
    }

    /** The calls whose round trip is measured. */
    enum CallType {
        NEW, CANCEL, REPLACE
    }

    /**
     * When each order, cancel, and replace was sent, and how long the first
     * report on it took to come back: the market's time and the transport's,
     * with any wait for the poll thread to read it. The start is read before
     * the call; an answer that arrives before the call has returned its id is
     * kept and paired once it has (T-0138). Every round trip of a call made
     * in the measured window is kept, by type.
     */
    static final class Acknowledgements {
        private static final Pairing DONE = new Pairing(0L, CallType.NEW, false);

        private final Map<ClOrdId, Pairing> pairings = new ConcurrentHashMap<>();
        private final Map<CallType, Samples> samples = new EnumMap<>(CallType.class);
        private final LongAdder count = new LongAdder();
        private final LongAdder nanos = new LongAdder();
        private final LongAdder over10Millis = new LongAdder();
        private final AtomicLong slowest = new AtomicLong();
        private volatile long measureFrom = Long.MAX_VALUE;
        private volatile long measureUntil = Long.MAX_VALUE;

        Acknowledgements() {
            for (final CallType type : CallType.values()) {
                samples.put(type, new Samples());
            }
        }

        void measureFrom(final long nanoTime) {
            measureFrom = nanoTime;
        }

        void measureUntil(final long nanoTime) {
            measureUntil = nanoTime;
        }

        /** A call has returned its id; it started at {@code start}, read before the call. */
        void sent(final ClOrdId id, final CallType type, final long start) {
            pairings.compute(id, (_, held) -> {
                if (held == null) {
                    return new Pairing(start, type, false);
                }
                if (held.early()) {
                    record(type, start, held.at());
                    return DONE;
                }
                return held;
            });
        }

        /** A report or cancel reject for {@code id} has reached the agent's mailbox. */
        void answered(final ClOrdId id) {
            final long now = System.nanoTime();
            pairings.compute(id, (_, held) -> {
                if (held == null) {
                    return new Pairing(now, CallType.NEW, true);
                }
                if (held != DONE && !held.early()) {
                    record(held.type(), held.at(), now);
                    return DONE;
                }
                return held;
            });
        }

        /** Wait, at most {@code timeoutNanos}, for every call to have been answered and every answer paired. */
        void awaitAnswers(final long timeoutNanos) {
            final long deadline = System.nanoTime() + timeoutNanos;
            while ((unanswered() > 0L || unpaired() > 0L) && System.nanoTime() - deadline < 0L) {
                LockSupport.parkNanos(10L * NANOS_PER_MILLI);
            }
        }

        /** Calls whose answer has not come. */
        long unanswered() {
            return pairings.values().stream().filter(p -> p != DONE && !p.early()).count();
        }

        /** Answers to an id no call has returned. */
        long unpaired() {
            return pairings.values().stream().filter(p -> p != DONE && p.early()).count();
        }

        /** The round trips kept, by type, in nanoseconds, sorted. */
        Map<CallType, long[]> roundTrips() {
            final Map<CallType, long[]> trips = new EnumMap<>(CallType.class);
            for (final Map.Entry<CallType, Samples> entry : samples.entrySet()) {
                trips.put(entry.getKey(), entry.getValue().sorted());
            }
            return trips;
        }

        private void record(final CallType type, final long start, final long answeredAt) {
            final long took = answeredAt - start;
            count.increment();
            nanos.add(took);
            slowest.accumulateAndGet(took, Math::max);
            if (took > 10L * NANOS_PER_MILLI) {
                over10Millis.increment();
            }
            if (start - measureFrom >= 0L && start - measureUntil < 0L) {
                Objects.requireNonNull(samples.get(type)).add(took);
            }
        }

        /**
         * One id's state: a call sent and waiting ({@code at} its start), an answer before its call
         * returned ({@code early}, {@code at} its arrival), or {@link #DONE}.
         */
        private record Pairing(long at, CallType type, boolean early) { }

        /** A growable list of round trips, added to from any thread. */
        private static final class Samples {
            private long[] values = new long[1_024];
            private int size;

            synchronized void add(final long value) {
                if (size == values.length) {
                    values = Arrays.copyOf(values, size * 2);
                }
                values[size++] = value;
            }

            synchronized long[] sorted() {
                final long[] copy = Arrays.copyOf(values, size);
                Arrays.sort(copy);
                return copy;
            }
        }
    }

    /**
     * Counts what an agent sends and how long each send takes, lock wait
     * included, and separately the sends made on the scheduler's thread.
     */
    private static final class CountingConnector implements MarketConnector {
        private final MarketConnector delegate;
        private final LongAdder sent = new LongAdder();
        private final LongAdder failures = new LongAdder();
        private final LongAdder nanos = new LongAdder();
        private final LongAdder driverSent = new LongAdder();
        private final LongAdder driverNanos = new LongAdder();
        private final AtomicLong slowestNanos = new AtomicLong();
        private final boolean maker;
        private final Thread driver;
        private final Acknowledgements acks;

        CountingConnector(final MarketConnector delegateArg, final boolean makerArg, final Thread driverArg,
                          final Acknowledgements acksArg) {
            this.delegate = delegateArg;
            this.maker = makerArg;
            this.driver = driverArg;
            this.acks = acksArg;
        }

        @Override
        public void connect() {
            delegate.connect();
        }

        @Override
        public void disconnect() {
            delegate.disconnect();
        }

        @Override
        public ClOrdId submit(final Order order) {
            final long start = System.nanoTime();
            try {
                final ClOrdId id = delegate.submit(order);
                acks.sent(id, CallType.NEW, start);
                return id;
            } catch (final RuntimeException e) {
                failures.increment();
                throw e;
            } finally {
                record(start);
            }
        }

        @Override
        public ClOrdId cancel(final CancelRequest request) {
            final long start = System.nanoTime();
            try {
                final ClOrdId id = delegate.cancel(request);
                acks.sent(id, CallType.CANCEL, start);
                return id;
            } catch (final RuntimeException e) {
                failures.increment();
                throw e;
            } finally {
                record(start);
            }
        }

        @Override
        public ClOrdId replace(final ReplaceRequest request) {
            final long start = System.nanoTime();
            try {
                final ClOrdId id = delegate.replace(request);
                acks.sent(id, CallType.REPLACE, start);
                return id;
            } catch (final RuntimeException e) {
                failures.increment();
                throw e;
            } finally {
                record(start);
            }
        }

        @Override
        public void subscribe(final MarketDataSubscriptionRequest request) {
            delegate.subscribe(request);
        }

        @Override
        public QuoteReqId requestQuote(final RfqRequest request) {
            return delegate.requestQuote(request);
        }

        @Override
        public QuoteReqId requestQuoteList(final List<RfqRequest> lines) {
            return delegate.requestQuoteList(lines);
        }

        @Override
        public ClOrdId acceptQuote(final QuoteAcceptance acceptance) {
            return delegate.acceptQuote(acceptance);
        }

        @Override
        public void passQuote(final QuoteId quote, final String instrument) {
            delegate.passQuote(quote, instrument);
        }

        @Override
        public QuoteId sendQuote(final DealerQuote quote) {
            return delegate.sendQuote(quote);
        }

        @Override
        public void withdrawQuote(final QuoteReqId request, final QuoteId quote, final String instrument) {
            delegate.withdrawQuote(request, quote, instrument);
        }

        @Override
        public void declineRequest(final QuoteReqId request, final String instrument) {
            delegate.declineRequest(request, instrument);
        }

        @Override
        public QuoteStatusReqId requestQuoteStatus(final String instrument) {
            return delegate.requestQuoteStatus(instrument);
        }

        @Override
        public ClOrdId counterQuote(final QuoteCounter counter) {
            return delegate.counterQuote(counter);
        }

        @Override
        public ClOrdId acceptCounter(final QuoteId ownQuote, final String instrument, final long priceTicks) {
            return delegate.acceptCounter(ownQuote, instrument, priceTicks);
        }

        @Override
        public void declineCounter(final QuoteId ownQuote, final String instrument) {
            delegate.declineCounter(ownQuote, instrument);
        }

        @Override
        public MarketConnectorState state() {
            return delegate.state();
        }

        @Override
        public AgentId agentId() {
            return delegate.agentId();
        }

        private void record(final long start) {
            final long took = System.nanoTime() - start;
            sent.increment();
            nanos.add(took);
            if (Thread.currentThread() == driver) {
                driverSent.increment();
                driverNanos.add(took);
            }
            slowestNanos.accumulateAndGet(took, Math::max);
        }
    }

    /** Counts what arrives for the agents, by kind, on its way to the kernel. */
    private static final class CountingSink implements MailboxSink {
        private final MailboxSink kernel;
        private final LongAdder marketData = new LongAdder();
        private final LongAdder executionReports = new LongAdder();
        private final LongAdder fills = new LongAdder();
        private final LongAdder orderRejects = new LongAdder();
        private final LongAdder cancelRejects = new LongAdder();
        private final LongAdder subscriptionFailures = new LongAdder();
        private final LongAdder sessionDrops = new LongAdder();
        private final Map<String, LongAdder> reasons = new ConcurrentHashMap<>();
        private final InstrumentTape tape;
        private final Acknowledgements acks;

        CountingSink(final MailboxSink kernelArg, final InstrumentTape tapeArg, final Acknowledgements acksArg) {
            this.kernel = kernelArg;
            this.tape = tapeArg;
            this.acks = acksArg;
        }

        @Override
        public void enqueue(final AgentId target, final Event event) {
            if (event instanceof MarketDataEvent data) {
                marketData.increment();
                tape.quote(data);
            } else if (event instanceof ExecutionReportEvent report) {
                executionReports.increment();
                acks.answered(report.clOrdId());
                if (report.execType() == ExecType.TRADE) {
                    fills.increment();
                    tape.fill(report);
                } else if (report.execType() == ExecType.REJECTED) {
                    orderRejects.increment();
                    count("order: " + report.text());
                }
            } else if (event instanceof OrderCancelRejectEvent reject) {
                cancelRejects.increment();
                acks.answered(reject.clOrdId());
                count("cancel/replace: " + reject.text());
            } else if (event instanceof MarketDataSubscriptionFailedEvent) {
                subscriptionFailures.increment();
            } else if (event instanceof SessionStateEvent state
                    && !MarketConnectorState.READY.name().equals(state.newState())
                    && !MarketConnectorState.CONNECTING.name().equals(state.newState())) {
                sessionDrops.increment();
            }
            kernel.enqueue(target, event);
        }

        long received() {
            return marketData.sum() + executionReports.sum() + cancelRejects.sum();
        }

        /** Reasons with their order ids and other numbers taken out, so that like is counted with like. */
        private void count(final String reason) {
            reasons.computeIfAbsent(reason.replaceAll("[0-9]+", "N"), _ -> new LongAdder()).increment();
        }

        String topReasons(final int limit) {
            final StringBuilder text = new StringBuilder();
            reasons.entrySet().stream()
                    .sorted((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum()))
                    .limit(limit)
                    .forEach(entry -> text.append(String.format(Locale.ROOT, "%n      %8d  %s",
                            entry.getValue().sum(), entry.getKey())));
            return text.toString();
        }
    }

    /** Samples, on its own thread, the rates each way and how many threads wait for the library lock. */
    private static final class Sampler {
        private final ArtioConnectorBootstrap bootstrap;
        private final List<CountingConnector> connectors;
        private final CountingSink sink;
        private final InstrumentTape tape;
        private final long settleNanos;
        private final AtomicBoolean running = new AtomicBoolean();
        private final Thread thread = new Thread(this::loop, "scale-sampler");
        private volatile long peakSentPerSecond;
        private volatile long peakReceivedPerSecond;
        private volatile long lockQueueTotal;
        private volatile int lockQueuePeak;
        private volatile long samples;
        private volatile int marketDataStalls;
        private volatile long fewestMarketDataInInterval = -1L;

        Sampler(final ArtioConnectorBootstrap bootstrapArg, final List<CountingConnector> connectorsArg,
                final CountingSink sinkArg, final InstrumentTape tapeArg, final long settleNanosArg) {
            this.bootstrap = bootstrapArg;
            this.connectors = connectorsArg;
            this.sink = sinkArg;
            this.tape = tapeArg;
            this.settleNanos = settleNanosArg;
            thread.setDaemon(true);
        }

        void start() {
            running.set(true);
            thread.start();
        }

        void stop() {
            running.set(false);
            LockSupport.unpark(thread);
        }

        private void loop() {
            long lastSent = sentSoFar();
            long lastReceived = sink.received();
            long lastAt = System.nanoTime();
            long queueTotal = 0L;
            int queuePeak = 0;
            long taken = 0L;
            long sentPeak = 0L;
            long receivedPeak = 0L;
            long sinceRate = 0L;
            final long start = System.nanoTime();
            long tapeSamples = 0L;
            long lastProgress = start;
            long lastMarketData = 0L;
            int stalls = 0;
            long fewest = -1L;
            while (running.get()) {
                LockSupport.parkNanos(SAMPLE_EVERY_NANOS / 25);
                final int queue = bootstrap.libraryLockQueueLength();
                queueTotal += queue;
                queuePeak = Math.max(queuePeak, queue);
                taken++;
                final long now = System.nanoTime();
                sinceRate = now - lastAt;
                if (sinceRate >= NANOS_PER_SECOND) {
                    final boolean settled = now - start >= settleNanos;
                    tape.sample(settled, settled && tapeSamples++ % InstrumentTape.RETURN_SECONDS == 0L);
                    if (now - lastProgress >= PROGRESS_EVERY_NANOS) {
                        final long marketData = sink.marketData.sum();
                        final long inInterval = marketData - lastMarketData;
                        stalls += inInterval == 0L ? 1 : 0;
                        fewest = fewest < 0L ? inInterval : Math.min(fewest, inInterval);
                        LOG.info("Scale run: {} s in, {} sent, {} fills, {} market data events ({} in the last {} s),"
                                        + " {} instruments quoted since settling, {} of them unchanged",
                                (now - start) / NANOS_PER_SECOND, sentSoFar(), sink.fills.sum(), marketData,
                                inInterval, PROGRESS_SECONDS, tape.quotedInstruments(), tape.unchangedInstruments());
                        lastProgress = now;
                        lastMarketData = marketData;
                        marketDataStalls = stalls;
                        fewestMarketDataInInterval = fewest;
                    }
                    final long sent = sentSoFar();
                    final long received = sink.received();
                    sentPeak = Math.max(sentPeak, (sent - lastSent) * NANOS_PER_SECOND / sinceRate);
                    receivedPeak = Math.max(receivedPeak, (received - lastReceived) * NANOS_PER_SECOND / sinceRate);
                    lastSent = sent;
                    lastReceived = received;
                    lastAt = now;
                }
                peakSentPerSecond = sentPeak;
                peakReceivedPerSecond = receivedPeak;
                lockQueueTotal = queueTotal;
                lockQueuePeak = queuePeak;
                samples = taken;
            }
        }

        private long sentSoFar() {
            long total = 0L;
            for (final CountingConnector connector : connectors) {
                total += connector.sent.sum();
            }
            return total;
        }
    }
}

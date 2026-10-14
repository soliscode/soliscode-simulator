package com.soliscode.simulator.integration.test.topologya;

import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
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
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agents.core.ScenarioAgents.Member;
import com.soliscode.simulator.app.LocalScenario;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.ScenarioLoader;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.SessionEndpoint;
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

    private final ScaleRun run;

    ScaleHarness(final ScaleRun runArg) {
        this.run = runArg;
    }

    /** Start the market, connect and run the agents for the run's time, stop everything, and report. */
    ScaleResult execute(final Path workDirectory) throws IOException {
        final Path profile = workDirectory.resolve("application-scale.yml");
        Files.writeString(profile, ScaleConfigFiles.marketProfile(run));
        final Scenario scenario = ScenarioLoader.parse("scale-measurement", ScaleConfigFiles.scenario(run));

        final ScaleResult result = new ScaleResult(run);
        final long marketStart = System.nanoTime();
        final TopologyAFixture market = TopologyAFixture.startWithoutConnectors(
                ArtioConnectorBootstrap.BootstrapConfig.defaults(),
                "--spring.config.additional-location=" + workDirectory.toUri(),
                "--spring.profiles.active=scale");
        result.marketStartMillis = (System.nanoTime() - marketStart) / NANOS_PER_MILLI;

        final DefaultScheduler scheduler = new DefaultScheduler();
        final ForkJoinPool pool = new ForkJoinPool(run.kernelThreads(), namedWorkers(), null, false);
        final ArtioConnectorBootstrap bootstrap =
                new ArtioConnectorBootstrap(ArtioConnectorBootstrap.BootstrapConfig.defaults());
        final List<CountingConnector> connectors = new ArrayList<>();
        try {
            final AgentKernel kernel = new AgentKernel(scheduler, pool);
            final CountingSink sink = new CountingSink(kernel);
            final SessionEndpoint orderEntry = new SessionEndpoint(LOOPBACK, market.orderEntryPort(), MARKET_COMP_ID);
            final SessionEndpoint marketData = new SessionEndpoint(LOOPBACK, market.marketDataPort(), MARKET_COMP_ID);

            final long connectStart = System.nanoTime();
            final LocalScenario local = LocalScenario.assemble(scenario, clockOver(scheduler), sink,
                    (population, index) -> {
                        final AgentId id = new AgentId(ScaleRun.agentName(connectors.size()));
                        final CountingConnector connector = new CountingConnector(bootstrap.createSplitConnector(
                                id, kernel.handleFor(id), sink, orderEntry, marketData));
                        connectors.add(connector);
                        return connector;
                    });
            result.connectMillis = (System.nanoTime() - connectStart) / NANOS_PER_MILLI;
            LOG.info("Scale run: {} agents connected in {} ms; starting", connectors.size(), result.connectMillis);

            for (final Member member : local.members()) {
                kernel.register(member.agent());
            }
            local.startObservations();

            final Sampler sampler = new Sampler(bootstrap, connectors, sink);
            final Map<String, Long> cpuBefore = cpuByGroup();
            final long gcBefore = gcMillis();
            final long wallStart = System.nanoTime();
            sampler.start();
            final long simulated = new WallClockPacer(scheduler, run.stepMillis() * NANOS_PER_MILLI)
                    .run(run.seconds() * NANOS_PER_SECOND, () -> false);
            sampler.stop();
            final long wallNanos = System.nanoTime() - wallStart;

            result.simulatedSeconds = simulated / (double) NANOS_PER_SECOND;
            result.wallSeconds = wallNanos / (double) NANOS_PER_SECOND;
            result.gcMillis = gcMillis() - gcBefore;
            result.heapUsedMegabytes = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() >> 20;
            result.cpuCoresByGroup = coresUsed(cpuBefore, cpuByGroup(), wallNanos);
            collect(result, kernel, bootstrap, local, connectors, sink, sampler);

            local.fundamentals().stop();
            stopAgents(kernel, local.members());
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

    private void collect(final ScaleResult result, final AgentKernel kernel, final ArtioConnectorBootstrap bootstrap,
                         final LocalScenario local, final List<CountingConnector> connectors,
                         final CountingSink sink, final Sampler sampler) {
        long sent = 0L;
        long makersSent = 0L;
        long sendFailures = 0L;
        long sendNanos = 0L;
        long slowest = 0L;
        int notReady = 0;
        for (int i = 0; i < connectors.size(); i++) {
            final CountingConnector connector = connectors.get(i);
            sent += connector.sent.sum();
            // The makers are the scenario's first population, so the first connectors opened.
            if (i < run.makers()) {
                makersSent += connector.sent.sum();
            }
            sendFailures += connector.failures.sum();
            sendNanos += connector.nanos.sum();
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

    // ---- measuring wrappers ------------------------------------------------

    /** Counts what an agent sends and how long each send takes, lock wait included. */
    private static final class CountingConnector implements MarketConnector {
        private final MarketConnector delegate;
        private final LongAdder sent = new LongAdder();
        private final LongAdder failures = new LongAdder();
        private final LongAdder nanos = new LongAdder();
        private final AtomicLong slowestNanos = new AtomicLong();

        CountingConnector(final MarketConnector delegateArg) {
            this.delegate = delegateArg;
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
                return delegate.submit(order);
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
                return delegate.cancel(request);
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
                return delegate.replace(request);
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

        CountingSink(final MailboxSink kernelArg) {
            this.kernel = kernelArg;
        }

        @Override
        public void enqueue(final AgentId target, final Event event) {
            if (event instanceof MarketDataEvent) {
                marketData.increment();
            } else if (event instanceof ExecutionReportEvent report) {
                executionReports.increment();
                if (report.execType() == ExecType.TRADE) {
                    fills.increment();
                } else if (report.execType() == ExecType.REJECTED) {
                    orderRejects.increment();
                    count("order: " + report.text());
                }
            } else if (event instanceof OrderCancelRejectEvent reject) {
                cancelRejects.increment();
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
            reasons.computeIfAbsent(reason.replaceAll("[0-9]+", "N"), key -> new LongAdder()).increment();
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
        private final AtomicBoolean running = new AtomicBoolean();
        private final Thread thread = new Thread(this::loop, "scale-sampler");
        private volatile long peakSentPerSecond;
        private volatile long peakReceivedPerSecond;
        private volatile long lockQueueTotal;
        private volatile int lockQueuePeak;
        private volatile long samples;

        Sampler(final ArtioConnectorBootstrap bootstrapArg, final List<CountingConnector> connectorsArg,
                final CountingSink sinkArg) {
            this.bootstrap = bootstrapArg;
            this.connectors = connectorsArg;
            this.sink = sinkArg;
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
            while (running.get()) {
                LockSupport.parkNanos(SAMPLE_EVERY_NANOS / 25);
                final int queue = bootstrap.libraryLockQueueLength();
                queueTotal += queue;
                queuePeak = Math.max(queuePeak, queue);
                taken++;
                final long now = System.nanoTime();
                sinceRate = now - lastAt;
                if (sinceRate >= NANOS_PER_SECOND) {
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

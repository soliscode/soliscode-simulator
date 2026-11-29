/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.LifecycleState;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agents.core.OpenOrder;
import com.soliscode.simulator.agents.core.RfqDealerAgent;
import com.soliscode.simulator.agents.core.ScenarioAgents.ConnectorSource;
import com.soliscode.simulator.agents.core.ScenarioAgents.Member;
import com.soliscode.simulator.agents.core.TradingAgent;
import com.soliscode.simulator.config.AgentKind;
import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.config.Deployment.AgentProtocols;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.controller.SimulationClock;
import com.soliscode.simulator.kernel.AgentKernel;
import com.soliscode.simulator.kernel.DefaultScheduler;
import com.soliscode.simulator.kernel.WallClockPacer;
import com.soliscode.simulator.report.MarketTape;
import com.soliscode.simulator.report.ReportSettings;
import com.soliscode.simulator.report.ReportWriter;
import com.soliscode.simulator.report.RfqTape;

/**
 * Runs a loaded scenario in one process against a market that is
 * already up (F-008). A run is:
 *
 * <ol>
 *   <li>open a connector for every agent, in the scenario's order —
 *       if any fails, close what was opened and stop, with no agent
 *       started;</li>
 *   <li>register the agents with the kernel, which starts them, and
 *       start the value traders' observations and the drops of
 *       connections the scenario asks for (T-0131);</li>
 *   <li>advance simulated time in step with the wall clock until the
 *       scenario's duration is reached or a stop is requested;</li>
 *   <li>shut down in order: observations, then agents (which cancel
 *       their working orders as they stop), then sessions, then the
 *       link.</li>
 * </ol>
 */
public final class ScenarioRunner {

    private static final Logger LOG = LoggerFactory.getLogger(ScenarioRunner.class);
    private static final long STOP_POLL_NANOS = 5_000_000L;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    /** How often, in simulated time, the run looks for a market that has stopped answering. */
    private static final long REACH_CHECK_NANOS = 1_000_000_000L;

    private final Options options;
    private final WallClockPacer.WallClock wallClock;

    /**
     * A runner pacing against the system's wall clock.
     *
     * @param optionsArg how its runs are carried out
     */
    public ScenarioRunner(final Options optionsArg) {
        this(optionsArg, WallClockPacer.SYSTEM);
    }

    /**
     * As the one-argument constructor, pacing against a wall clock the caller supplies; for tests.
     *
     * @param optionsArg   how its runs are carried out
     * @param wallClockArg the wall clock simulated time is paced against
     */
    public ScenarioRunner(final Options optionsArg, final WallClockPacer.WallClock wallClockArg) {
        this.options = Objects.requireNonNull(optionsArg, "options");
        this.wallClock = Objects.requireNonNull(wallClockArg, "wallClock");
    }

    /**
     * Run the scenario to its end.
     *
     * @param scenario a loaded scenario
     * @param link     the market to run it against; closed before this
     *                 returns or throws
     * @param stop     ends the run early when requested; the only way an
     *                 ongoing scenario ends
     * @return what the run did
     * @throws ScenarioRunException if the scenario cannot be run; no
     *                              agent has been started
     */
    public RunSummary run(final Scenario scenario, final MarketLink link, final StopSignal stop) {
        return run(scenario, link, stop, new Observer() { });
    }

    /**
     * As {@link #run(Scenario, MarketLink, StopSignal)}, telling an
     * observer as the run moves from one stage to the next.
     *
     * @param scenario a loaded scenario
     * @param link     the market to run it against; closed before this
     *                 returns or throws
     * @param stop     ends the run early when requested; the only way an
     *                 ongoing scenario ends
     * @param observer told on the thread that runs the scenario
     * @return what the run did
     * @throws ScenarioRunException if the scenario cannot be run, before
     *                              any agent is started, or the run cannot
     *                              go on: the link is lost, or the market
     *                              stops answering
     */
    public RunSummary run(final Scenario scenario, final MarketLink link, final StopSignal stop,
                          final Observer observer) {
        Objects.requireNonNull(scenario, "scenario");
        Objects.requireNonNull(observer, "observer");
        Objects.requireNonNull(link, "link");
        Objects.requireNonNull(stop, "stop");
        final DefaultScheduler scheduler = new DefaultScheduler();
        final ForkJoinPool pool = new ForkJoinPool(options.kernelThreads());
        final List<MarketConnector> connectors = new ArrayList<>();
        final ReportSettings reporting = options.report();
        MarketTape tape = null;
        boolean started = false;
        final AtomicReference<@Nullable ScenarioRunException> lost = new AtomicReference<>();
        link.onLost(why -> lose(lost, new ScenarioRunException(why), scenario, stop));
        try {
            refuseUnrunnable(scenario, link);
            final AgentKernel kernel = new AgentKernel(scheduler, pool);
            final FillTally tally = new FillTally(kernel);
            tape = reporting == null ? null : tape(scenario, tally, scheduler, reporting);
            final FinalReports finals = new FinalReports(tape == null ? tally : tape);
            // A scenario with RFQ reports on it from what each agent's connector is asked as well (#116).
            final RfqTape quotes = tape != null && hasRfq(scenario) ? tape.rfq() : null;
            final Connecting connecting = new Connecting(options, scenario, link, kernel, finals, connectors, tape,
                    quotes, scheduler);
            final LocalScenario local = LocalScenario.assemble(scenario, clockOver(scheduler), finals, connecting,
                    connecting.parties());
            if (quotes != null) {
                // The value as the engine last computed it: reading it draws nothing, so the run is the seed's.
                quotes.valueFrom(local.fundamentals()::lastValue);
            }
            LOG.info("Scenario {}: {} agents connected; starting", scenario.id(), local.members().size());
            observer.running(local.members().size());
            observer.started(() -> agentStatuses(scenario, local, tally));
            final SessionDrops drops = startAgents(scenario, link, kernel, local, scheduler);
            started = true;
            watchReach(scheduler, new MarketReachWatch(() -> connectors, options.unreachableLimitNanos(),
                    wallClock), lost, scenario, stop);
            reportEvery(scenario, scheduler, tape, reporting);
            final Paced paced = pace(scenario, scheduler, stop);
            observer.stopping();

            local.fundamentals().stop();
            finals.arm();
            stopAgents(kernel, local.members());
            final ScenarioRunException why = lost.get();
            if (why != null) {
                throw why;
            }
            awaitFinalReports(finals, scenario, local.members(), kernel);
            // The summary is taken once the sessions are logged out (T-0077). A trade's two reports
            // come on two sessions, at moments of their own: taken sooner, it could count one side of
            // the last trade and not the other.
            disconnect(connectors);
            if (!link.awaitDisconnected()) {
                LOG.warn("Scenario {}: a session was still open after its logout timeout; the summary may not "
                        + "count every fill", scenario.id());
            }
            return summarise(scenario, local, tally, paced.pacing(), paced.stopped(), drops,
                    connecting.protocolsByAgent());
        } finally {
            disconnect(connectors);
            // Once the sessions are logged out, so that it counts every fill the summary does, and
            // before the link closes, which a dead FIX runtime can keep from returning.
            if (started) {
                writeFinalReport(scenario, scheduler, tape, reporting);
            }
            quietly("close market link", link::close);
            pool.shutdownNow();
        }
    }

    /**
     * Refuse, before any session is opened, a scenario this run cannot
     * carry out: an accelerated one against a market whose clock is its
     * own, or one that drops connections that would not come back.
     */
    private void refuseUnrunnable(final Scenario scenario, final MarketLink link) {
        if (scenario.timeMode() == Scenario.TimeMode.ACCELERATED && !options.marketAtScenarioRate()) {
            throw new ScenarioRunException("scenario " + scenario.id() + " asks for time_mode ACCELERATED, "
                    + "which needs a market whose clock runs at its time_rate: one that up launches, and sets "
                    + "the clock of; this market's is its own");
        }
        refuseDropsWithoutReconnect(scenario, link);
    }

    /**
     * Register the agents with the kernel, which starts them, start the
     * value traders' observations, and schedule the drops of connections
     * the scenario asks for.
     */
    private static SessionDrops startAgents(final Scenario scenario, final MarketLink link, final AgentKernel kernel,
                                            final LocalScenario local, final DefaultScheduler scheduler) {
        for (final Member member : local.members()) {
            kernel.register(member.agent());
        }
        local.startObservations();
        return SessionDrops.start(scenario, targets(local.members()), scheduler, link::drop);
    }

    /** Advance simulated time in step with the wall clock to the scenario's duration, or until asked to stop. */
    private Paced pace(final Scenario scenario, final DefaultScheduler scheduler, final StopSignal stop) {
        final long duration = scenario.durationNanos() == null ? Long.MAX_VALUE : scenario.durationNanos();
        // ACCELERATED: simulated time runs at the scenario's rate, as the market's clock does (T-0081).
        final WallClockPacer pacer = new WallClockPacer(scheduler, options.stepNanos(), wallClock,
                RunSummary.BEHIND_MARGIN_NANOS, behindWatcher(scenario.id()), scenario.timeRate());
        final long simulated = pacer.run(duration, stop::isRequested);
        final boolean stopped = simulated < duration;
        final WallClockPacer.Pacing pacing = pacer.pacing();
        LOG.info("Scenario {}: {} after {} ns of simulated time in {} ns, at most {} ns behind the wall clock; "
                        + "shutting down", scenario.id(), stopped ? "stopped" : "duration reached", simulated,
                pacing.wallNanos(), pacing.mostBehindNanos());
        return new Paced(pacing, stopped);
    }

    /** The last report, of a run that started its agents and reports. */
    private static void writeFinalReport(final Scenario scenario, final DefaultScheduler scheduler,
                                         final @Nullable MarketTape tape, final @Nullable ReportSettings reporting) {
        if (tape == null || reporting == null) {
            return;
        }
        if (hasRfq(scenario)) {
            // Every request that has ended is settled for the last report; the sessions are logged out.
            tape.rfq().settleAll();
        }
        new ReportWriter(reporting.directory(), reporting.targets())
                .write(tape.report(scheduler.currentTime(), true), true);
    }

    /** Log out the connectors not yet logged out; each is disconnected once, however the run ends. */
    private static void disconnect(final List<MarketConnector> connectors) {
        for (final MarketConnector connector : connectors) {
            quietly("disconnect " + connector.agentId().value(), connector::disconnect);
        }
        connectors.clear();
    }

    /**
     * Wait for the final report of every order whose report was due when
     * its agent stopped: those the agents cancelled, as they do when they
     * stop, and those the market had said were finished (T-0077). FIX
     * obliges a market to answer a cancel, but a market can answer a
     * {@code Logout} before sending reports already due, so logging out
     * first can lose them, and with them a run's last fills. The wait is
     * as long as an agent gives a final report before it counts the order
     * as stranded, or the stop timeout if that is shorter: a market can
     * say an order is finished and never send the report (the sibling
     * market did, through its release 0.1.23: M-19). Orders the agent
     * already counts as stranded are not waited for. An agent whose
     * handlers are not done for good is not read: its working orders are
     * its own until they are (T-0155). Its state is not enough: an agent
     * failed for its backlog is {@code FAILED} while it may still be in a
     * handler, with its stop to come.
     */
    private void awaitFinalReports(final FinalReports finals, final Scenario scenario, final List<Member> members,
                                   final AgentKernel kernel) {
        final List<ClOrdId> due = new ArrayList<>();
        for (final Member member : members) {
            final TradingAgent agent = member.agent();
            if (kernel.isDone(agent.id())) {
                due.addAll(dueOf(agent));
            }
        }
        final long patience = Math.min(options.stopTimeoutNanos(), TradingAgent.FINAL_REPORT_PATIENCE_NANOS);
        final long deadline = System.nanoTime() + patience;
        due.removeIf(finals::isAnswered);
        while (!due.isEmpty()) {
            if (System.nanoTime() - deadline > 0L) {
                LOG.warn("Scenario {}: the market had not sent the final report of {} order(s) or RFQ message(s), "
                        + "{} among them, "
                        + "{} ms after the agents stopped; logging out regardless", scenario.id(), due.size(),
                        due.get(0).value(), patience / 1_000_000L);
                return;
            }
            LockSupport.parkNanos(STOP_POLL_NANOS);
            due.removeIf(finals::isAnswered);
        }
    }

    /**
     * What a stopped agent is owed before its sessions are logged out:
     * the final report of each order that has one due and is not
     * stranded, and the answer to each RFQ message it is owed one for, an
     * acceptance sent or a quote withdrawn, whose answer may be a trade
     * (T-0087).
     */
    static List<ClOrdId> dueOf(final TradingAgent agent) {
        final List<ClOrdId> due = new ArrayList<>();
        for (int i = 0; i < agent.openOrderCount(); i++) {
            final OpenOrder order = agent.openOrder(i);
            if (order.isFinalReportDue() && !agent.isStranded(order)) {
                due.add(order.clOrdId());
            }
        }
        due.addAll(agent.rfqAnswersDue());
        return due;
    }

    /**
     * Ask every agent to stop and wait until each has: an agent cancels
     * its working orders in its stop handler, and those cancels must be
     * on the wire before its sessions are logged out. The wait is for the
     * kernel's word that the agent's handlers are done, not its state:
     * an agent failed for its backlog is {@code FAILED} while its stop,
     * and the cancels in it, are still to come (T-0155).
     */
    private void stopAgents(final AgentKernel kernel, final List<Member> members) {
        for (final Member member : members) {
            kernel.requestStop(member.agent().id(), "scenario-end");
        }
        final long deadline = System.nanoTime() + options.stopTimeoutNanos();
        for (final Member member : members) {
            while (!kernel.isDone(member.agent().id())) {
                if (System.nanoTime() - deadline > 0L) {
                    LOG.warn("Agent {} had not stopped after {} ns; logging its sessions out regardless",
                            member.agent().id().value(), options.stopTimeoutNanos());
                    return;
                }
                LockSupport.parkNanos(STOP_POLL_NANOS);
            }
        }
    }

    /** The first reason the run cannot go on ends it; later ones are dropped. */
    private static void lose(final AtomicReference<@Nullable ScenarioRunException> lost,
                             final ScenarioRunException why, final Scenario scenario, final StopSignal stop) {
        if (lost.compareAndSet(null, why)) {
            LOG.error("Scenario {}: {}; stopping the run", scenario.id(), why.getMessage());
            stop.request();
        }
    }

    /**
     * Every second of simulated time, on the pacing thread, look for a
     * market with which no agent has held its sessions for longer than the
     * limit, and end the run if there is one (T-0071).
     */
    private static void watchReach(final DefaultScheduler scheduler, final MarketReachWatch watch,
                                   final AtomicReference<@Nullable ScenarioRunException> lost,
                                   final Scenario scenario, final StopSignal stop) {
        scheduler.scheduleAt(scheduler.currentTime() + REACH_CHECK_NANOS, new Runnable() {
            @Override
            public void run() {
                final String why = watch.check();
                if (why != null) {
                    lose(lost, new MarketUnreachableException(why), scenario, stop);
                    return;
                }
                scheduler.scheduleAt(scheduler.currentTime() + REACH_CHECK_NANOS, this);
            }
        });
    }

    /**
     * Refuse, before any session is opened, a scenario that drops
     * connections when the link's connectors do not reconnect: such an
     * agent would never come back (T-0131, F-008 R-15).
     */
    private static void refuseDropsWithoutReconnect(final Scenario scenario, final MarketLink link) {
        if (link.reconnects()) {
            return;
        }
        for (final Scenario.PopulationSpec population : scenario.populations()) {
            if (population.sessionDropsPerHour() > 0.0) {
                throw new ScenarioRunException("scenario " + scenario.id() + " drops the connections of population "
                        + population.name() + " (session_drops_per_hour " + population.sessionDropsPerHour()
                        + "), but the connector does not reconnect (simulator.connector.reconnect.enabled is "
                        + "false): its agents would never come back");
            }
        }
    }

    /** Every agent, as the drops of connections know it. */
    private static List<SessionDrops.Target> targets(final List<Member> members) {
        final List<SessionDrops.Target> targets = new ArrayList<>();
        for (final Member member : members) {
            targets.add(new SessionDrops.Target(member.population(), member.index(), member.agent().id()));
        }
        return targets;
    }

    private static boolean hasRfq(final Scenario scenario) {
        return scenario.populations().stream().anyMatch(p -> isRfq(p.kind()));
    }

    private static boolean isRfq(final AgentKind kind) {
        return kind == AgentKind.RFQ_REQUESTER || kind == AgentKind.RFQ_DEALER;
    }

    /** An RFQ agent's role, by its population's kind; null for any other agent. */
    private static RfqTape.@Nullable Role rfqRole(final AgentKind kind) {
        return kind == AgentKind.RFQ_REQUESTER ? RfqTape.Role.CLIENT
                : kind == AgentKind.RFQ_DEALER ? RfqTape.Role.DEALER : null;
    }

    /** The market tape for a run that reports, in front of the fill tally. */
    private static MarketTape tape(final Scenario scenario, final MailboxSink next, final DefaultScheduler scheduler,
                                   final ReportSettings reporting) {
        final List<String> symbols = new ArrayList<>();
        final List<Double> ticks = new ArrayList<>();
        for (final Scenario.InstrumentSpec instrument : scenario.instruments()) {
            symbols.add(instrument.id());
            ticks.add(instrument.tickSize());
        }
        return new MarketTape(next, symbols, ticks, scheduler.currentTime(), reporting.returnIntervalNanos(),
                reporting.sessionNanos());
    }

    /** For a run that reports, write the report every interval of simulated time. */
    private static void reportEvery(final Scenario scenario, final DefaultScheduler scheduler,
                                    final @Nullable MarketTape tape, final @Nullable ReportSettings reporting) {
        if (tape != null && reporting != null) {
            reportEvery(scheduler, tape, new ReportWriter(reporting.directory(), reporting.targets()),
                    reporting.intervalNanos());
            LOG.info("Scenario {}: reporting on its instruments to {}", scenario.id(), reporting.directory());
        }
    }

    /**
     * Write the report every interval of simulated time, on the pacing
     * thread; each report ends an interval. A failure to write is logged by
     * the writer and the run goes on.
     */
    private static void reportEvery(final DefaultScheduler scheduler, final MarketTape tape,
                                    final ReportWriter writer, final long intervalNanos) {
        scheduler.scheduleAt(scheduler.currentTime() + intervalNanos, new Runnable() {
            @Override
            public void run() {
                writer.write(tape.report(scheduler.currentTime(), true), true);
                scheduler.scheduleAt(scheduler.currentTime() + intervalNanos, this);
            }
        });
    }

    /** Every agent as it is now; safe from any thread, since it reads only atomics. */
    private static List<AgentStatus> agentStatuses(final Scenario scenario, final LocalScenario local,
                                                   final FillTally tally) {
        final List<AgentStatus> statuses = new ArrayList<>();
        for (final Member member : local.members()) {
            final TradingAgent agent = member.agent();
            final LifecycleState state = agent.state();
            statuses.add(new AgentStatus(agent.id().value(), member.population(), member.index(),
                    scenario.population(member.population()).kind().scenarioName(), state.name(),
                    tally.fills(agent.id()), tally.tradedQuantity(agent.id()), state == LifecycleState.FAILED));
        }
        return statuses;
    }

    /**
     * Logs when the run falls further behind the wall clock than the margin,
     * and when it has caught up (T-0062), so that a slow run is not taken
     * for a normal one.
     */
    private static WallClockPacer.Watcher behindWatcher(final String scenarioId) {
        return new WallClockPacer.Watcher() {
            @Override
            public void fellBehind(final long simulatedNanos, final long behindNanos) {
                LOG.warn("Scenario {}: {} ms behind the wall clock after {} ms of simulated time. The agents, the "
                                + "connectors, or the machine cannot keep up, and the agents act later than the "
                                + "scenario says until the run catches up", scenarioId,
                        behindNanos / NANOS_PER_MILLI, simulatedNanos / NANOS_PER_MILLI);
            }

            @Override
            public void caughtUp(final long simulatedNanos, final long mostBehindNanos) {
                LOG.info("Scenario {}: back in step with the wall clock after {} ms of simulated time, having been "
                        + "as much as {} ms behind", scenarioId, simulatedNanos / NANOS_PER_MILLI,
                        mostBehindNanos / NANOS_PER_MILLI);
            }
        };
    }

    private static RunSummary summarise(final Scenario scenario, final LocalScenario local, final FillTally tally,
                                        final WallClockPacer.Pacing pacing, final boolean stopped,
                                        final SessionDrops drops,
                                        final Map<String, AgentProtocols> protocolsByAgent) {
        final List<RunSummary.AgentLine> lines = new ArrayList<>();
        for (final Member member : local.members()) {
            final TradingAgent agent = member.agent();
            final Map<String, Long> positions = new LinkedHashMap<>();
            for (int i = 0; i < agent.instrumentCount(); i++) {
                positions.put(agent.instrument(i), agent.position(i));
            }
            lines.add(new RunSummary.AgentLine(agent.id().value(), member.population(), member.index(),
                    scenario.population(member.population()).kind().scenarioName(), tally.fills(agent.id()),
                    tally.tradedQuantity(agent.id()), positions, agent.state() == LifecycleState.FAILED,
                    agent.phasesAssumed(), agent instanceof RfqDealerAgent d ? d.windowsMissed() : 0L,
                    protocolsByAgent.getOrDefault(agent.id().value(), AgentProtocols.FIX_4_4)));
        }
        return new RunSummary(scenario.id(), pacing.simulatedNanos(), pacing.wallNanos(), pacing.mostBehindNanos(),
                stopped, lines, drops.lines());
    }

    /** The controller's clock in a single process: the kernel's scheduler. */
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

    private static void quietly(final String what, final Runnable action) {
        try {
            action.run();
        } catch (final RuntimeException e) {
            LOG.warn("{} threw during shutdown", what, e);
        }
    }

    /**
     * How a run went at the pace of the wall clock.
     *
     * @param pacing  simulated time run, the wall-clock time it took, and how far it fell behind
     * @param stopped whether it was asked to stop before its duration
     */
    private record Paced(WallClockPacer.Pacing pacing, boolean stopped) { }

    /**
     * Opens each agent's connector as the scenario is assembled, in the
     * scenario's order: its sessions in the protocols the deployment
     * gives it, described to the report, and recorded for the RFQ report
     * if the agent trades by RFQ.
     */
    private static final class Connecting implements ConnectorSource {

        private final List<String> names;
        private final List<@Nullable String> parties;
        private final List<AgentProtocols> protocols;
        private final Map<String, AgentProtocols> protocolsByAgent = new HashMap<>();
        private final MarketLink link;
        private final AgentKernel kernel;
        private final MailboxSink sink;
        private final List<MarketConnector> connectors;
        private final @Nullable MarketTape described;
        private final @Nullable RfqTape quotes;
        private final DefaultScheduler scheduler;
        private int next;

        Connecting(final Options optionsArg, final Scenario scenarioArg, final MarketLink linkArg,
                   final AgentKernel kernelArg, final MailboxSink sinkArg, final List<MarketConnector> connectorsArg,
                   final @Nullable MarketTape describedArg, final @Nullable RfqTape quotesArg,
                   final DefaultScheduler schedulerArg) {
            this.names = optionsArg.sessionNames().apply(scenarioArg);
            this.parties = optionsArg.parties().apply(scenarioArg);
            this.protocols = optionsArg.protocols().apply(scenarioArg);
            this.link = linkArg;
            this.kernel = kernelArg;
            this.sink = sinkArg;
            this.connectors = connectorsArg;
            this.described = describedArg;
            this.quotes = quotesArg;
            this.scheduler = schedulerArg;
        }

        /** Every agent's party id, in the scenario's order; null for none. */
        List<@Nullable String> parties() {
            return parties;
        }

        /** What each agent opened so far speaks, by its id. */
        Map<String, AgentProtocols> protocolsByAgent() {
            return protocolsByAgent;
        }

        @Override
        public MarketConnector connectorFor(final Scenario.PopulationSpec population, final int index) {
            final @Nullable String party = parties.get(next);
            final AgentProtocols spoken = protocols.get(next);
            final AgentId id = new AgentId(names.get(next));
            next++;
            protocolsByAgent.put(id.value(), spoken);
            if (described != null) {
                // Who it is and what its sessions speak, for report-agents.csv (T-0136).
                described.describe(id, population.name(), index, population.kind().scenarioName(),
                        spoken.orderEntry().name(), spoken.marketData().name());
            }
            // The connector reports its state as it opens, before the agent is registered:
            // the kernel holds that for the agent until after its onStart (T-0067).
            kernel.expect(id);
            final MarketConnector connector = link.open(id, spoken, kernel.handleFor(id), sink);
            connectors.add(connector);
            final RfqTape.Role role = rfqRole(population.kind());
            if (quotes != null && role != null) {
                // By dealer and by client (T-0122): who each agent is, and its party id.
                quotes.describe(id, population.name(), party);
            }
            return quotes == null || role == null ? connector
                    : quotes.record(connector, role, scheduler::currentTime);
        }
    }

    /** Told as a run moves on. Each method does nothing unless overridden. */
    public interface Observer {

        /**
         * Every agent's sessions are logged on and the agents are started.
         *
         * @param agents how many agents the run has
         */
        default void running(final int agents) { }

        /**
         * Right after {@link #running}: how to read every agent as it is
         * at any moment from now on, from any thread, even after the run
         * has ended.
         *
         * @param agents reads every agent's status, in the scenario's order
         */
        default void started(final Supplier<List<AgentStatus>> agents) { }

        /** The run has reached its duration or been asked to stop, and is shutting down. */
        default void stopping() { }
    }

    /**
     * How a run is carried out, as opposed to what runs.
     *
     * @param sessionNames       gives each agent's id, and so its
     *                           session name: one name per agent, in the
     *                           scenario's order
     * @param stepNanos          simulated time per pacing step
     * @param stopTimeoutNanos   how long to wait for agents to stop
     *                           before logging their sessions out anyway
     * @param kernelThreads      threads that run agent handlers
     * @param report             how the run reports on its instruments
     *                           (F-010 R-08), or {@code null} for no report
     * @param unreachableLimitNanos how long, of wall-clock time, the run
     *                           goes on with no agent holding its sessions
     *                           with the market before it fails (T-0071)
     * @param marketAtScenarioRate whether the market's clock runs at the
     *                           scenario's time rate, as that of a market
     *                           {@code up} launches does; an {@code
     *                           ACCELERATED} scenario needs it (T-0081)
     * @param parties            gives each agent's party id, in the
     *                           scenario's order, null for none (T-0122,
     *                           F-009 R-10), e.g. {@code deployment::partyIds}
     * @param protocols          gives what each agent's sessions speak, in
     *                           the scenario's order (T-0136, F-009 R-11),
     *                           e.g. {@code deployment::protocols}
     */
    public record Options(Function<Scenario, List<String>> sessionNames, long stepNanos, long stopTimeoutNanos,
                          int kernelThreads, @Nullable ReportSettings report, long unreachableLimitNanos,
                          boolean marketAtScenarioRate, Function<Scenario, List<@Nullable String>> parties,
                          Function<Scenario, List<AgentProtocols>> protocols) {

        /** What the default sessions' names start with: {@code SIM_AGENT1}, {@code SIM_AGENT2} and so on. */
        public static final String DEFAULT_SESSION_PREFIX = "SIM_AGENT";
        /** Simulated time per pacing step by default: 50 ms. */
        public static final long DEFAULT_STEP_NANOS = 50_000_000L;
        private static final long DEFAULT_STOP_TIMEOUT_NANOS = 10_000_000_000L;
        private static final int DEFAULT_KERNEL_THREADS = 2;

        /**
         * Checks that the functions are given and the durations and thread count are positive.
         *
         * @param sessionNames          gives each agent's id, and so its session name
         * @param stepNanos             simulated time per pacing step
         * @param stopTimeoutNanos      how long to wait for agents to stop
         * @param kernelThreads         threads that run agent handlers
         * @param report                how the run reports on its instruments, or {@code null} for no report
         * @param unreachableLimitNanos how long the run goes on with no agent holding its sessions
         * @param marketAtScenarioRate  whether the market's clock runs at the scenario's time rate
         * @param parties               gives each agent's party id, null for none
         * @param protocols             gives what each agent's sessions speak
         * @throws IllegalArgumentException if a duration or the thread count is not positive
         */
        public Options {
            Objects.requireNonNull(sessionNames, "sessionNames");
            Objects.requireNonNull(parties, "parties");
            Objects.requireNonNull(protocols, "protocols");
            if (stepNanos <= 0L || stopTimeoutNanos <= 0L || kernelThreads < 1 || unreachableLimitNanos <= 0L) {
                throw new IllegalArgumentException(
                        "stepNanos, stopTimeoutNanos, kernelThreads and unreachableLimitNanos must be positive");
            }
        }

        /**
         * Options as before T-0122: no agent has a party id, and every agent's sessions speak FIX 4.4.
         *
         * @param sessionNamesArg          gives each agent's id, and so its session name
         * @param stepNanosArg             simulated time per pacing step
         * @param stopTimeoutNanosArg      how long to wait for agents to stop
         * @param kernelThreadsArg         threads that run agent handlers
         * @param reportArg                how the run reports on its instruments, or {@code null} for no report
         * @param unreachableLimitNanosArg how long the run goes on with no agent holding its sessions
         * @param marketAtScenarioRateArg  whether the market's clock runs at the scenario's time rate
         */
        public Options(final Function<Scenario, List<String>> sessionNamesArg, final long stepNanosArg,
                       final long stopTimeoutNanosArg, final int kernelThreadsArg,
                       final @Nullable ReportSettings reportArg, final long unreachableLimitNanosArg,
                       final boolean marketAtScenarioRateArg) {
            this(sessionNamesArg, stepNanosArg, stopTimeoutNanosArg, kernelThreadsArg, reportArg,
                    unreachableLimitNanosArg, marketAtScenarioRateArg, Options::noParties, Options::fix44);
        }

        /**
         * Sessions {@code SIM_AGENT1}, {@code SIM_AGENT2}, ..., 50 ms steps,
         * and the deployment's default unreachable limit.
         *
         * @return the default options, with no report
         */
        public static Options defaults() {
            return new Options(numbered(DEFAULT_SESSION_PREFIX, 1), DEFAULT_STEP_NANOS, DEFAULT_STOP_TIMEOUT_NANOS,
                    DEFAULT_KERNEL_THREADS, null, Deployment.DEFAULT_UNREACHABLE_LIMIT_NANOS, false);
        }

        /**
         * Agents named by a prefix and a running number from {@code firstNumber}.
         *
         * @param prefix      what every name starts with
         * @param firstNumber the first agent's number
         * @return these options with those names
         */
        public Options withSessions(final String prefix, final int firstNumber) {
            return withSessionNames(numbered(prefix, firstNumber));
        }

        /**
         * Agents named as the function says, e.g. {@code deployment::sessionNames}.
         *
         * @param names gives one name per agent, in the scenario's order
         * @return these options with those names
         */
        public Options withSessionNames(final Function<Scenario, List<String>> names) {
            return new Options(names, stepNanos, stopTimeoutNanos, kernelThreads, report, unreachableLimitNanos,
                    marketAtScenarioRate, parties, protocols);
        }

        /**
         * Pace in steps of this much simulated time.
         *
         * @param nanos simulated time per pacing step
         * @return these options with that step
         */
        public Options withStepNanos(final long nanos) {
            return new Options(sessionNames, nanos, stopTimeoutNanos, kernelThreads, report, unreachableLimitNanos,
                    marketAtScenarioRate, parties, protocols);
        }

        /**
         * Report on the instruments as the settings say.
         *
         * @param settings how to report, or {@code null} for no report
         * @return these options with that report
         */
        public Options withReport(final @Nullable ReportSettings settings) {
            return new Options(sessionNames, stepNanos, stopTimeoutNanos, kernelThreads, settings,
                    unreachableLimitNanos, marketAtScenarioRate, parties, protocols);
        }

        /**
         * Fail the run once no agent has held its sessions with the market for this long.
         *
         * @param nanos the limit, of wall-clock time
         * @return these options with that limit
         */
        public Options withUnreachableLimitNanos(final long nanos) {
            return new Options(sessionNames, stepNanos, stopTimeoutNanos, kernelThreads, report, nanos,
                    marketAtScenarioRate, parties, protocols);
        }

        /**
         * Say whether the market's clock runs at the scenario's time rate: true for a market up launches.
         *
         * @param atRate whether it does
         * @return these options saying so
         */
        public Options withMarketAtScenarioRate(final boolean atRate) {
            return new Options(sessionNames, stepNanos, stopTimeoutNanos, kernelThreads, report,
                    unreachableLimitNanos, atRate, parties, protocols);
        }

        /**
         * Agents' party ids as the function says (T-0122), e.g. {@code deployment::partyIds}.
         *
         * @param ids gives each agent's party id, in the scenario's order, null for none
         * @return these options with those party ids
         */
        public Options withParties(final Function<Scenario, List<@Nullable String>> ids) {
            return new Options(sessionNames, stepNanos, stopTimeoutNanos, kernelThreads, report,
                    unreachableLimitNanos, marketAtScenarioRate, ids, protocols);
        }

        /**
         * What agents' sessions speak, as the function says (T-0136), e.g. {@code deployment::protocols}.
         *
         * @param spoken gives what each agent's sessions speak, in the scenario's order
         * @return these options with those protocols
         */
        public Options withProtocols(final Function<Scenario, List<AgentProtocols>> spoken) {
            return new Options(sessionNames, stepNanos, stopTimeoutNanos, kernelThreads, report,
                    unreachableLimitNanos, marketAtScenarioRate, parties, spoken);
        }

        private static List<AgentProtocols> fix44(final Scenario scenario) {
            final List<AgentProtocols> each = new ArrayList<>();
            for (final Scenario.PopulationSpec population : scenario.populations()) {
                for (int index = 0; index < population.count(); index++) {
                    each.add(AgentProtocols.FIX_4_4);
                }
            }
            return each;
        }

        private static List<@Nullable String> noParties(final Scenario scenario) {
            final List<@Nullable String> ids = new ArrayList<>();
            for (final Scenario.PopulationSpec population : scenario.populations()) {
                for (int index = 0; index < population.count(); index++) {
                    ids.add(null);
                }
            }
            return ids;
        }

        private static Function<Scenario, List<String>> numbered(final String prefix, final int firstNumber) {
            Objects.requireNonNull(prefix, "prefix");
            return scenario -> {
                final List<String> names = new ArrayList<>();
                for (final Scenario.PopulationSpec population : scenario.populations()) {
                    for (int index = 0; index < population.count(); index++) {
                        names.add(prefix + (firstNumber + names.size()));
                    }
                }
                return names;
            };
        }
    }
}

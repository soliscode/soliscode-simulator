package com.soliscode.simulator.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.LifecycleState;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agents.core.ScenarioAgents.Member;
import com.soliscode.simulator.agents.core.TradingAgent;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.controller.SimulationClock;
import com.soliscode.simulator.kernel.AgentKernel;
import com.soliscode.simulator.kernel.DefaultScheduler;
import com.soliscode.simulator.kernel.WallClockPacer;

/**
 * Runs a loaded scenario in one process against a market that is
 * already up (F-008). A run is:
 *
 * <ol>
 *   <li>open a connector for every agent, in the scenario's order —
 *       if any fails, close what was opened and stop, with no agent
 *       started;</li>
 *   <li>register the agents with the kernel, which starts them, and
 *       start the value traders' observations;</li>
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

    private final Options options;
    private final WallClockPacer.WallClock wallClock;

    public ScenarioRunner(final Options optionsArg) {
        this(optionsArg, WallClockPacer.SYSTEM);
    }

    /** As the one-argument constructor, pacing against a wall clock the caller supplies; for tests. */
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
     * @param observer told on the thread that runs the scenario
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
        try {
            if (scenario.timeMode() == Scenario.TimeMode.ACCELERATED) {
                throw new ScenarioRunException("scenario " + scenario.id() + " asks for time_mode ACCELERATED, "
                        + "which is not supported yet; only WALL_CLOCK scenarios can be run");
            }
            final AgentKernel kernel = new AgentKernel(scheduler, pool);
            final FillTally tally = new FillTally(kernel);
            final List<String> names = options.sessionNames().apply(scenario);
            final int[] next = {0};
            final LocalScenario local = LocalScenario.assemble(scenario, clockOver(scheduler), tally,
                    (population, index) -> {
                        final AgentId id = new AgentId(names.get(next[0]++));
                        final MarketConnector connector = link.open(id, kernel.handleFor(id), tally);
                        connectors.add(connector);
                        return connector;
                    });
            LOG.info("Scenario {}: {} agents connected; starting", scenario.id(), local.members().size());
            observer.running(local.members().size());
            observer.started(() -> agentStatuses(scenario, local, tally));
            for (final Member member : local.members()) {
                kernel.register(member.agent());
            }
            local.startObservations();

            final long duration = scenario.durationNanos() == null ? Long.MAX_VALUE : scenario.durationNanos();
            final long simulated = new WallClockPacer(scheduler, options.stepNanos(), wallClock)
                    .run(duration, stop::isRequested);
            final boolean stopped = simulated < duration;
            LOG.info("Scenario {}: {} after {} ns of simulated time; shutting down",
                    scenario.id(), stopped ? "stopped" : "duration reached", simulated);
            observer.stopping();

            local.fundamentals().stop();
            stopAgents(kernel, local.members());
            return summarise(scenario, local, tally, simulated, stopped);
        } finally {
            for (final MarketConnector connector : connectors) {
                quietly("disconnect " + connector.agentId().value(), connector::disconnect);
            }
            quietly("close market link", link::close);
            pool.shutdownNow();
        }
    }

    /**
     * Ask every agent to stop and wait until each has: an agent cancels
     * its working orders in its stop handler, and those cancels must be
     * on the wire before its sessions are logged out.
     */
    private void stopAgents(final AgentKernel kernel, final List<Member> members) {
        for (final Member member : members) {
            kernel.requestStop(member.agent().id(), "scenario-end");
        }
        final long deadline = System.nanoTime() + options.stopTimeoutNanos();
        for (final Member member : members) {
            while (!hasStopped(member.agent())) {
                if (System.nanoTime() - deadline > 0L) {
                    LOG.warn("Agent {} had not stopped after {} ns; logging its sessions out regardless",
                            member.agent().id().value(), options.stopTimeoutNanos());
                    return;
                }
                LockSupport.parkNanos(STOP_POLL_NANOS);
            }
        }
    }

    private static boolean hasStopped(final TradingAgent agent) {
        final LifecycleState state = agent.state();
        return state == LifecycleState.STOPPED || state == LifecycleState.FAILED;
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

    private static RunSummary summarise(final Scenario scenario, final LocalScenario local, final FillTally tally,
                                        final long simulated, final boolean stopped) {
        final List<RunSummary.AgentLine> lines = new ArrayList<>();
        for (final Member member : local.members()) {
            final TradingAgent agent = member.agent();
            final Map<String, Long> positions = new LinkedHashMap<>();
            for (int i = 0; i < agent.instrumentCount(); i++) {
                positions.put(agent.instrument(i), agent.position(i));
            }
            lines.add(new RunSummary.AgentLine(agent.id().value(), member.population(), member.index(),
                    scenario.population(member.population()).kind().scenarioName(), tally.fills(agent.id()),
                    tally.tradedQuantity(agent.id()), positions, agent.state() == LifecycleState.FAILED));
        }
        return new RunSummary(scenario.id(), simulated, stopped, lines);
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

    /** Told as a run moves on. Each method does nothing unless overridden. */
    public interface Observer {

        /** Every agent's sessions are logged on and the agents are started. */
        default void running(final int agents) { }

        /**
         * Right after {@link #running}: how to read every agent as it is
         * at any moment from now on, from any thread, even after the run
         * has ended.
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
     */
    public record Options(Function<Scenario, List<String>> sessionNames, long stepNanos, long stopTimeoutNanos,
                          int kernelThreads) {

        public static final String DEFAULT_SESSION_PREFIX = "SIM_AGENT";
        public static final long DEFAULT_STEP_NANOS = 50_000_000L;
        private static final long DEFAULT_STOP_TIMEOUT_NANOS = 10_000_000_000L;
        private static final int DEFAULT_KERNEL_THREADS = 2;

        public Options {
            Objects.requireNonNull(sessionNames, "sessionNames");
            if (stepNanos <= 0L || stopTimeoutNanos <= 0L || kernelThreads < 1) {
                throw new IllegalArgumentException("stepNanos, stopTimeoutNanos and kernelThreads must be positive");
            }
        }

        /** Sessions {@code SIM_AGENT1}, {@code SIM_AGENT2}, ... and 50 ms steps. */
        public static Options defaults() {
            return new Options(numbered(DEFAULT_SESSION_PREFIX, 1), DEFAULT_STEP_NANOS, DEFAULT_STOP_TIMEOUT_NANOS,
                    DEFAULT_KERNEL_THREADS);
        }

        /** Agents named by a prefix and a running number from {@code firstNumber}. */
        public Options withSessions(final String prefix, final int firstNumber) {
            return withSessionNames(numbered(prefix, firstNumber));
        }

        /** Agents named as the function says, e.g. {@code deployment::sessionNames}. */
        public Options withSessionNames(final Function<Scenario, List<String>> names) {
            return new Options(names, stepNanos, stopTimeoutNanos, kernelThreads);
        }

        public Options withStepNanos(final long nanos) {
            return new Options(sessionNames, nanos, stopTimeoutNanos, kernelThreads);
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

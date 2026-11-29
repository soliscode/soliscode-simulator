/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.SeedSource;
import com.soliscode.simulator.kernel.Scheduler;

/**
 * The drops of agents' connections a scenario asks for (T-0131, F-008
 * R-15). Each agent of a population with {@code session_drops_per_hour}
 * above 0 has its connection dropped at the arrivals of a Poisson
 * process of that rate in simulated time: exponential gaps of mean
 * 3,600 s over the rate, drawn from a stream of its own, {@code
 * SeedSource.random("drops:" + population, index)}, so a run with the
 * same seed drops at the same times. Each arrival runs on the
 * scheduler, asks the link to drop the connection, and schedules the
 * next; an arrival while the connector is not {@code READY} is skipped.
 * Drops made and skipped are counted by population.
 */
final class SessionDrops {

    /** The stream name's prefix; the population's name follows it. */
    static final String STREAM_PREFIX = "drops:";

    private static final Logger LOG = LoggerFactory.getLogger(SessionDrops.class);
    private static final double NANOS_PER_HOUR = 3_600_000_000_000.0;
    private static final double NANOS_PER_MILLI = 1_000_000.0;

    private final Map<String, Counts> counts;

    private SessionDrops(final Map<String, Counts> countsArg) {
        this.counts = countsArg;
    }

    /**
     * Schedule the first drop of each agent of each population with a
     * rate above 0, from the scheduler's time now.
     *
     * @param scenario  the scenario, for each population's rate and its seed
     * @param agents    every agent of the run, in the scenario's order
     * @param scheduler the run's scheduler, in simulated time
     * @param drop      drops an agent's connection, and says whether it
     *                  did: false if its connector was not {@code READY}
     */
    static SessionDrops start(final Scenario scenario, final List<Target> agents, final Scheduler scheduler,
                              final Predicate<AgentId> drop) {
        Objects.requireNonNull(scenario, "scenario");
        Objects.requireNonNull(agents, "agents");
        Objects.requireNonNull(scheduler, "scheduler");
        Objects.requireNonNull(drop, "drop");
        final Map<String, Counts> counts = new LinkedHashMap<>();
        for (final Scenario.PopulationSpec population : scenario.populations()) {
            if (population.sessionDropsPerHour() > 0.0) {
                counts.put(population.name(), new Counts());
            }
        }
        final SeedSource seeds = scenario.seeds();
        for (final Target target : agents) {
            final Counts tally = counts.get(target.population());
            if (tally == null) {
                continue;
            }
            final double meanNanos = NANOS_PER_HOUR / scenario.population(target.population()).sessionDropsPerHour();
            new Arrivals(scenario.id(), target, seeds.random(STREAM_PREFIX + target.population(), target.index()),
                    meanNanos, scheduler, drop, tally).next();
        }
        return new SessionDrops(counts);
    }

    /** Drops made and skipped so far, by population, for each population with a rate, in the scenario's order. */
    List<RunSummary.DropLine> lines() {
        final List<RunSummary.DropLine> lines = new ArrayList<>();
        counts.forEach((population, tally) ->
                lines.add(new RunSummary.DropLine(population, tally.made.get(), tally.skipped.get())));
        return lines;
    }

    /**
     * One agent whose connection may be dropped.
     *
     * @param population its population's name
     * @param index      its index in that population
     * @param agent      its id
     */
    record Target(String population, int index, AgentId agent) {

        Target {
            Objects.requireNonNull(population, "population");
            Objects.requireNonNull(agent, "agent");
        }
    }

    private static final class Counts {
        private final AtomicLong made = new AtomicLong();
        private final AtomicLong skipped = new AtomicLong();
    }

    /** One agent's arrivals: each drops, or skips, and schedules the next. */
    private static final class Arrivals implements Runnable {

        private final String scenarioId;
        private final Target target;
        private final Random random;
        private final double meanNanos;
        private final Scheduler scheduler;
        private final Predicate<AgentId> drop;
        private final Counts tally;

        Arrivals(final String scenarioIdArg, final Target targetArg, final Random randomArg,
                 final double meanNanosArg, final Scheduler schedulerArg, final Predicate<AgentId> dropArg,
                 final Counts tallyArg) {
            this.scenarioId = scenarioIdArg;
            this.target = targetArg;
            this.random = randomArg;
            this.meanNanos = meanNanosArg;
            this.scheduler = schedulerArg;
            this.drop = dropArg;
            this.tally = tallyArg;
        }

        @Override
        public void run() {
            try {
                if (drop.test(target.agent())) {
                    tally.made.incrementAndGet();
                    LOG.info("Scenario {}: dropped the connection of {} ({}[{}]) at {} ms of simulated time, as "
                                    + "its population's session_drops_per_hour asks; it reconnects", scenarioId,
                            target.agent().value(), target.population(), target.index(),
                            String.format(Locale.ROOT, "%.3f", scheduler.currentTime() / NANOS_PER_MILLI));
                } else {
                    tally.skipped.incrementAndGet();
                    LOG.info("Scenario {}: skipped a drop of the connection of {} ({}[{}]): its connector was not "
                            + "READY", scenarioId, target.agent().value(), target.population(), target.index());
                }
            } finally {
                next();
            }
        }

        /** Schedule the next arrival, an exponential gap from now; none if it would come after the end of time. */
        void next() {
            // 1 - U is in (0, 1], so its logarithm is finite and the gap is at least 0.
            final double gap = -Math.log(1.0 - random.nextDouble()) * meanNanos;
            final long now = scheduler.currentTime();
            if (gap >= (double) (Long.MAX_VALUE - now)) {
                return;
            }
            scheduler.scheduleAt(now + Math.max(1L, (long) gap), this);
        }
    }
}

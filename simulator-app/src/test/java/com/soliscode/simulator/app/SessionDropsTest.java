/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.ScenarioLoader;
import com.soliscode.simulator.kernel.DefaultScheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Unit tests for {@link SessionDrops} (T-0131, F-008 R-15) on a
 * scheduler run by hand, in simulated time, with a link that only
 * records what it is asked to drop.
 */
final class SessionDropsTest {

    private static final long SECOND = 1_000_000_000L;
    private static final long HOUR = 3_600L * SECOND;

    private final DefaultScheduler scheduler = new DefaultScheduler();
    /** Each drop asked for: the agent and the simulated time. */
    private final List<Drop> asked = new ArrayList<>();

    @Test
    void theSameSeedShouldDropTheSameAgentsAtTheSameTimes() {
        final List<Drop> first = dropsOver(scenario("seed: 11", 2.0, 0.0), 10 * HOUR);
        final List<Drop> second = dropsOver(scenario("seed: 11", 2.0, 0.0), 10 * HOUR);
        final List<Drop> otherSeed = dropsOver(scenario("seed: 12", 2.0, 0.0), 10 * HOUR);

        assertThat(first).isNotEmpty().isEqualTo(second);
        assertThat(otherSeed).isNotEqualTo(first);
        assertThat(first).extracting(Drop::agent).as("each agent of the population, on a stream of its own")
                .contains("A0", "A1");
        assertThat(timesOf(first, "A0")).isNotEqualTo(timesOf(first, "A1"));
    }

    @Test
    void theGapsShouldBeExponentialWithAMeanOfAnHourOverTheRate() {
        // 7,200 drops an hour is a mean gap of 0.5 s; over 10,000 s, about 20,000 drops. The mean of n
        // exponential gaps has a standard error of mean / sqrt(n), 0.7% here: 3% is over four of them.
        // The seed fixes the draws, so the test gives the same answer every time.
        final List<Drop> drops = dropsOver(scenario("seed: 5", 7_200.0, 0.0), 10_000L * SECOND);
        final List<Long> times = timesOf(drops, "A0");
        final List<Double> gaps = new ArrayList<>();
        long last = 0L;
        for (final long time : times) {
            gaps.add((double) (time - last));
            last = time;
        }
        final double mean = gaps.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
        final double variance = gaps.stream().mapToDouble(g -> (g - mean) * (g - mean)).sum() / gaps.size();

        assertThat(gaps.size()).isBetween(19_000, 21_000);
        assertThat(mean / (0.5 * SECOND)).as("mean gap over 0.5 s").isCloseTo(1.0, within(0.03));
        assertThat(Math.sqrt(variance) / mean).as("an exponential's spread is its mean").isCloseTo(1.0, within(0.05));
    }

    @Test
    void aDropTheLinkCouldNotMakeShouldBeCountedAsSkippedAndTheNextStillComes() {
        final Scenario scenario = scenario("seed: 3", 3_600.0, 0.0);
        final SessionDrops drops = SessionDrops.start(scenario, targets(scenario), scheduler, record(agent -> false));

        scheduler.runUntil(100L * SECOND);

        assertThat(asked).hasSizeGreaterThan(100);
        assertThat(drops.lines()).containsExactly(new RunSummary.DropLine("dropped", 0L, asked.size()));
    }

    @Test
    void dropsShouldBeCountedByPopulationAndOnlyForThoseWithARate() {
        final Scenario scenario = scenario("seed: 3", 3_600.0, 1_800.0);
        // Every other drop finds the connector READY.
        final int[] calls = {0};
        final SessionDrops drops = SessionDrops.start(scenario, targets(scenario), scheduler,
                record(agent -> calls[0]++ % 2 == 0));

        scheduler.runUntil(100L * SECOND);

        final List<RunSummary.DropLine> lines = drops.lines();
        assertThat(lines).extracting(RunSummary.DropLine::population).containsExactly("dropped", "also");
        final long dropped = asked.stream().filter(d -> d.agent().startsWith("A")).count();
        final long also = asked.stream().filter(d -> d.agent().startsWith("B")).count();
        assertThat(asked).as("the population with no rate is never dropped")
                .noneMatch(d -> d.agent().startsWith("C"));
        assertThat(lines.get(0).made() + lines.get(0).skipped()).isEqualTo(dropped);
        assertThat(lines.get(1).made() + lines.get(1).skipped()).isEqualTo(also);
        assertThat(lines.stream().mapToLong(RunSummary.DropLine::made).sum()).isEqualTo((asked.size() + 1) / 2);
        assertThat(also).as("half the rate, about half the drops").isBetween(dropped / 4, dropped * 3 / 4);
    }

    @Test
    void aScenarioWithNoRateShouldScheduleNothing() {
        final Scenario scenario = scenario("seed: 3", 0.0, 0.0);
        final SessionDrops drops = SessionDrops.start(scenario, targets(scenario), scheduler, record(agent -> true));

        scheduler.runUntil(HOUR);

        assertThat(asked).isEmpty();
        assertThat(drops.lines()).isEmpty();
    }

    // ---- helpers -----------------------------------------------------------

    private List<Drop> dropsOver(final Scenario scenario, final long untilNanos) {
        final DefaultScheduler own = new DefaultScheduler();
        final List<Drop> seen = new ArrayList<>();
        SessionDrops.start(scenario, targets(scenario), own, agent -> {
            seen.add(new Drop(agent.value(), own.currentTime()));
            return true;
        });
        own.runUntil(untilNanos);
        return seen;
    }

    private Predicate<AgentId> record(final Predicate<AgentId> answer) {
        return agent -> {
            asked.add(new Drop(agent.value(), scheduler.currentTime()));
            return answer.test(agent);
        };
    }

    private static List<Long> timesOf(final List<Drop> drops, final String agent) {
        return drops.stream().filter(d -> d.agent().equals(agent)).map(Drop::atNanos).toList();
    }

    /** Agents A0, A1 of {@code dropped}, B0, B1 of {@code also}, and C0 of {@code never}. */
    private static List<SessionDrops.Target> targets(final Scenario scenario) {
        final List<SessionDrops.Target> targets = new ArrayList<>();
        for (final Scenario.PopulationSpec population : scenario.populations()) {
            final String prefix = switch (population.name()) {
                case "dropped" -> "A";
                case "also" -> "B";
                default -> "C";
            };
            for (int i = 0; i < population.count(); i++) {
                targets.add(new SessionDrops.Target(population.name(), i, new AgentId(prefix + i)));
            }
        }
        return targets;
    }

    private static Scenario scenario(final String seed, final double droppedRate, final double alsoRate) {
        return ScenarioLoader.parse("drops", """
                schema_version: 1
                scenario: { id: drops, %s }
                instruments:
                  - { id: AAPL, starting_price: 100 }
                populations:
                  dropped:
                    kind: NoiseAgent
                    count: 2
                    instruments: ALL
                    session_drops_per_hour: %s
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                  also:
                    kind: NoiseAgent
                    count: 2
                    instruments: ALL
                    session_drops_per_hour: %s
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                  never:
                    kind: NoiseAgent
                    count: 1
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                """.formatted(seed, droppedRate, alsoRate));
    }

    private record Drop(String agent, long atNanos) { }
}

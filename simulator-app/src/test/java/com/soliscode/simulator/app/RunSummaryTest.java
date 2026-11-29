/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for what {@link RunSummary} says of a run. */
final class RunSummaryTest {

    private static final long SECOND = 1_000_000_000L;

    @Test
    void theSummaryCountsTheInstrumentsTakenToTradeBecauseTheWaitForTheirPhaseRanOut() {
        final RunSummary summary = new RunSummary("phases", 10L * SECOND, 10L * SECOND, 0L, false, List.of(
                line("SIM_AGENT1", 3), line("SIM_AGENT2", 0), line("SIM_AGENT3", 2)));

        assertThat(summary.totalPhasesAssumed()).isEqualTo(5L);
        assertThat(summary.describe())
                .contains("Agents took 5 instrument(s) to trade continuously because the market had not said their "
                        + "phase within 2.000 s of simulated time")
                .containsPattern("SIM_AGENT1 .*phases-assumed=3")
                .doesNotContainPattern("SIM_AGENT2 .*phases-assumed")
                .containsPattern("SIM_AGENT3 .*phases-assumed=2");
    }

    @Test
    void aRunInWhichTheMarketSaidEveryPhaseInTimeSaysNothingOfIt() {
        final RunSummary summary = new RunSummary("quiet", SECOND, SECOND, 0L, false,
                List.of(line("SIM_AGENT1", 0)));

        assertThat(summary.totalPhasesAssumed()).isZero();
        assertThat(summary.describe()).doesNotContain("phase");
    }

    @Test
    void theSummaryGivesTheDropsMadeAndSkippedByPopulationBeforeTheAgentsLines() {
        final RunSummary summary = new RunSummary("drops", SECOND, SECOND, 0L, false,
                List.of(line("SIM_AGENT1", 0)), List.of(new RunSummary.DropLine("dealers", 3L, 1L),
                        new RunSummary.DropLine("clients", 0L, 0L)));

        final List<String> lines = summary.describe().lines().toList();
        assertThat(lines).hasSize(3);
        assertThat(lines.get(1))
                .isEqualTo("  Sessions dropped on purpose: dealers 3 (skipped 1), clients 0 (skipped 0)");
        assertThat(lines.get(2)).contains("SIM_AGENT1");
    }

    @Test
    void aDealersMissedWindowsAreGivenOnItsLineAndNoneSaysNothing() {
        final RunSummary summary = new RunSummary("timers", SECOND, SECOND, 0L, false, List.of(
                new RunSummary.AgentLine("SIM_AGENT1", "dealers", 0, "RfqDealerAgent", 4L, 400L, Map.of(), false, 0,
                        6L),
                line("SIM_AGENT2", 0)));

        assertThat(summary.describe()).containsPattern("SIM_AGENT1 .*windows-missed=6")
                .doesNotContainPattern("SIM_AGENT2 .*windows-missed");
    }

    @Test
    void aRunThatDroppedNothingOnPurposeSaysNothingOfIt() {
        assertThat(new RunSummary("quiet", SECOND, SECOND, 0L, false, List.of(line("SIM_AGENT1", 0))).describe())
                .doesNotContain("dropped");
    }

    private static RunSummary.AgentLine line(final String id, final int phasesAssumed) {
        return new RunSummary.AgentLine(id, "makers", 0, "MarketMakerAgent", 4L, 400L, Map.of("AAPL", 0L), false,
                phasesAssumed);
    }
}

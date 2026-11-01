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

    private static RunSummary.AgentLine line(final String id, final int phasesAssumed) {
        return new RunSummary.AgentLine(id, "makers", 0, "MarketMakerAgent", 4L, 400L, Map.of("AAPL", 0L), false,
                phasesAssumed);
    }
}

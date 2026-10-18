package com.soliscode.simulator.app;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What a run did, for printing when it ends.
 *
 * @param scenarioId      the scenario's id
 * @param simulatedNanos  simulated time run
 * @param wallNanos       wall-clock time the simulated time took
 * @param mostBehindNanos the furthest the run fell behind the wall clock
 *                        (T-0062): simulated time is paced to the wall
 *                        clock, and a run whose agents and connectors
 *                        cannot keep up falls behind it
 * @param stoppedOnSignal whether the run ended because it was asked to,
 *                        as opposed to reaching its duration
 * @param agents          one line per agent, in the scenario's order
 */
public record RunSummary(String scenarioId, long simulatedNanos, long wallNanos, long mostBehindNanos,
                         boolean stoppedOnSignal, List<AgentLine> agents) {

    /**
     * How far a run may fall behind the wall clock before it is reported
     * as having fallen behind: in the log as it happens, and in the
     * summary. Twenty of the default pacing steps.
     */
    public static final long BEHIND_MARGIN_NANOS = 1_000_000_000L;

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    public RunSummary {
        agents = List.copyOf(agents);
    }

    /** Fill reports across all agents; each trade produces one for each side. */
    public long totalFills() {
        long total = 0L;
        for (final AgentLine agent : agents) {
            total += agent.fills();
        }
        return total;
    }

    /** How many agents the kernel took out of service during the run. */
    public long failedAgents() {
        return agents.stream().filter(AgentLine::failed).count();
    }

    /** Whether the run fell further behind the wall clock than {@link #BEHIND_MARGIN_NANOS}. */
    public boolean fellBehind() {
        return mostBehindNanos > BEHIND_MARGIN_NANOS;
    }

    /**
     * The summary as text: one line for the run, one saying how far it
     * fell behind the wall clock if it fell further than the margin, and
     * one per agent; a failed agent's line says so.
     */
    public String describe() {
        final StringBuilder text = new StringBuilder();
        text.append(String.format(Locale.ROOT, "Scenario %s ran %.3f s of simulated time in %.3f s and %s.%n",
                scenarioId, simulatedNanos / NANOS_PER_SECOND, wallNanos / NANOS_PER_SECOND,
                stoppedOnSignal ? "was stopped" : "reached its duration"));
        if (fellBehind()) {
            text.append(String.format(Locale.ROOT, "  It fell behind the wall clock by as much as %.3f s: it could "
                    + "not keep up, and its agents acted later than the scenario says.%n",
                    mostBehindNanos / NANOS_PER_SECOND));
        }
        for (final AgentLine agent : agents) {
            text.append(String.format(Locale.ROOT, "  %-16s %s[%d] %-16s fills=%-6d traded=%-8d positions=%s%s%n",
                    agent.agentId(), agent.population(), agent.index(), agent.kind(), agent.fills(),
                    agent.tradedQuantity(), agent.positions(), agent.failed() ? "  FAILED" : ""));
        }
        return text.toString();
    }

    /**
     * One agent's part in the run.
     *
     * @param agentId    the agent's id, which is its session name
     * @param population the population it belongs to
     * @param index      its index in that population
     * @param kind       its kind, as the scenario names it
     * @param fills      fill reports the market delivered to it
     * @param tradedQuantity total quantity of those fills, bought and
     *                   sold alike
     * @param positions  its final position in each instrument it trades
     * @param failed     whether the kernel took it out of service
     *                   because its handlers kept throwing (F-002 R-08);
     *                   its figures are then as of when it failed
     */
    public record AgentLine(String agentId, String population, int index, String kind, long fills,
                            long tradedQuantity, Map<String, Long> positions, boolean failed) { }
}

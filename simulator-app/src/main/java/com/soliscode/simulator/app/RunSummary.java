/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import com.soliscode.simulator.agents.core.TradingAgent;
import com.soliscode.simulator.config.Deployment;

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
 * @param sessionDrops    the drops of connections the scenario asked for
 *                        (T-0131, F-008 R-15): one line for each
 *                        population with {@code session_drops_per_hour},
 *                        in the scenario's order; none for the others
 */
public record RunSummary(String scenarioId, long simulatedNanos, long wallNanos, long mostBehindNanos,
                         boolean stoppedOnSignal, List<AgentLine> agents, List<DropLine> sessionDrops) {

    /**
     * How far a run may fall behind the wall clock before it is reported
     * as having fallen behind: in the log as it happens, and in the
     * summary. Twenty of the default pacing steps.
     */
    public static final long BEHIND_MARGIN_NANOS = 1_000_000_000L;

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    /**
     * Keeps copies of the lists.
     *
     * @param scenarioId      the scenario's id
     * @param simulatedNanos  simulated time run
     * @param wallNanos       wall-clock time the simulated time took
     * @param mostBehindNanos the furthest the run fell behind the wall clock
     * @param stoppedOnSignal whether the run ended because it was asked to
     * @param agents          one line per agent, in the scenario's order
     * @param sessionDrops    one line for each population whose connections the scenario drops
     */
    public RunSummary {
        agents = List.copyOf(agents);
        sessionDrops = List.copyOf(sessionDrops);
    }

    /**
     * A summary of a run whose scenario asked for no connection to be dropped.
     *
     * @param scenarioIdArg      the scenario's id
     * @param simulatedNanosArg  simulated time run
     * @param wallNanosArg       wall-clock time the simulated time took
     * @param mostBehindNanosArg the furthest the run fell behind the wall clock
     * @param stoppedOnSignalArg whether the run ended because it was asked to
     * @param agentsArg          one line per agent, in the scenario's order
     */
    public RunSummary(final String scenarioIdArg, final long simulatedNanosArg, final long wallNanosArg,
                      final long mostBehindNanosArg, final boolean stoppedOnSignalArg,
                      final List<AgentLine> agentsArg) {
        this(scenarioIdArg, simulatedNanosArg, wallNanosArg, mostBehindNanosArg, stoppedOnSignalArg, agentsArg,
                List.of());
    }

    /**
     * Fill reports across all agents; each trade produces one for each side.
     *
     * @return the sum of every agent's fill reports
     */
    public long totalFills() {
        long total = 0L;
        for (final AgentLine agent : agents) {
            total += agent.fills();
        }
        return total;
    }

    /**
     * How many agents the kernel took out of service during the run.
     *
     * @return the number of failed agents
     */
    public long failedAgents() {
        return agents.stream().filter(AgentLine::failed).count();
    }

    /**
     * Instruments, across all agents and counted once per agent, that an
     * agent aware of phases took to trade continuously because the market
     * had not said their phase within {@link TradingAgent#PHASE_WAIT_NANOS}
     * of simulated time (T-0088).
     *
     * @return the sum of every agent's instruments whose phase it assumed
     */
    public long totalPhasesAssumed() {
        long total = 0L;
        for (final AgentLine agent : agents) {
            total += agent.phasesAssumed();
        }
        return total;
    }

    /**
     * Whether the run fell further behind the wall clock than {@link #BEHIND_MARGIN_NANOS}.
     *
     * @return true if it fell further behind than the margin
     */
    public boolean fellBehind() {
        return mostBehindNanos > BEHIND_MARGIN_NANOS;
    }

    /**
     * The summary as text: one line for the run, one saying how far it
     * fell behind the wall clock if it fell further than the margin, one
     * saying how many instruments were taken to trade without the market
     * saying their phase if any were, one giving the connections dropped
     * on purpose by population if the scenario asked for any (T-0131),
     * and one per agent; a failed agent's
     * line says so, and so does the line of an agent that took any
     * instrument's phase to be trading for want of the market's word.
     *
     * @return the summary, each line ending in a line separator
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
        final long assumed = totalPhasesAssumed();
        if (assumed > 0L) {
            text.append(String.format(Locale.ROOT, "  Agents took %d instrument(s) to trade continuously because "
                    + "the market had not said their phase within %.3f s of simulated time; they may have been "
                    + "closed or in a call (phases-assumed= below).%n",
                    assumed, TradingAgent.PHASE_WAIT_NANOS / NANOS_PER_SECOND));
        }
        if (!sessionDrops.isEmpty()) {
            final List<String> parts = new ArrayList<>();
            for (final DropLine line : sessionDrops) {
                parts.add(line.population() + " " + line.made() + " (skipped " + line.skipped() + ")");
            }
            text.append(String.format(Locale.ROOT, "  Sessions dropped on purpose: %s%n", String.join(", ", parts)));
        }
        for (final AgentLine agent : agents) {
            text.append(String.format(Locale.ROOT,
                    "  %-16s %s[%d] %-16s oe=%s md=%s  fills=%-6d traded=%-8d positions=%s%s%s%s%n",
                    agent.agentId(), agent.population(), agent.index(), agent.kind(),
                    agent.protocols().orderEntry().name(), agent.protocols().marketData().name(), agent.fills(),
                    agent.tradedQuantity(), agent.positions(),
                    agent.phasesAssumed() > 0 ? "  phases-assumed=" + agent.phasesAssumed() : "",
                    agent.windowsMissed() > 0L ? "  windows-missed=" + agent.windowsMissed() : "",
                    agent.failed() ? "  FAILED" : ""));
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
     * @param phasesAssumed instruments it took to trade continuously
     *                   because the market had not said their phase
     *                   within {@link TradingAgent#PHASE_WAIT_NANOS}
     *                   (T-0088); zero for an agent unaware of phases
     * @param windowsMissed a dealer's invitations it declined because its
     *                   answer would have come after the window the
     *                   invitation gave (T-0129, F-005 R-24); zero for
     *                   any other agent
     * @param protocols  what its order-entry and market-data sessions
     *                   spoke (T-0136, F-009 R-11)
     */
    public record AgentLine(String agentId, String population, int index, String kind, long fills,
                            long tradedQuantity, Map<String, Long> positions, boolean failed,
                            int phasesAssumed, long windowsMissed, Deployment.AgentProtocols protocols) {

        /**
         * Checks that the protocols are given.
         *
         * @param agentId        the agent's id, which is its session name
         * @param population     the population it belongs to
         * @param index          its index in that population
         * @param kind           its kind, as the scenario names it
         * @param fills          fill reports the market delivered to it
         * @param tradedQuantity total quantity of those fills, bought and sold alike
         * @param positions      its final position in each instrument it trades
         * @param failed         whether the kernel took it out of service
         * @param phasesAssumed  instruments it took to trade continuously for want of the market's word
         * @param windowsMissed  a dealer's invitations it declined because its answer would come too late
         * @param protocols      what its order-entry and market-data sessions spoke
         */
        public AgentLine {
            Objects.requireNonNull(protocols, "protocols");
        }

        /**
         * A line of an agent whose sessions spoke FIX 4.4 (T-0129's fields).
         *
         * @param agentIdArg        the agent's id, which is its session name
         * @param populationArg     the population it belongs to
         * @param indexArg          its index in that population
         * @param kindArg           its kind, as the scenario names it
         * @param fillsArg          fill reports the market delivered to it
         * @param tradedQuantityArg total quantity of those fills, bought and sold alike
         * @param positionsArg      its final position in each instrument it trades
         * @param failedArg         whether the kernel took it out of service
         * @param phasesAssumedArg  instruments it took to trade continuously for want of the market's word
         * @param windowsMissedArg  a dealer's invitations it declined because its answer would come too late
         */
        public AgentLine(final String agentIdArg, final String populationArg, final int indexArg,
                         final String kindArg, final long fillsArg, final long tradedQuantityArg,
                         final Map<String, Long> positionsArg, final boolean failedArg,
                         final int phasesAssumedArg, final long windowsMissedArg) {
            this(agentIdArg, populationArg, indexArg, kindArg, fillsArg, tradedQuantityArg, positionsArg, failedArg,
                    phasesAssumedArg, windowsMissedArg, Deployment.AgentProtocols.FIX_4_4);
        }

        /**
         * A line without missed windows (T-0088's fields), of an agent whose sessions spoke FIX 4.4.
         *
         * @param agentIdArg        the agent's id, which is its session name
         * @param populationArg     the population it belongs to
         * @param indexArg          its index in that population
         * @param kindArg           its kind, as the scenario names it
         * @param fillsArg          fill reports the market delivered to it
         * @param tradedQuantityArg total quantity of those fills, bought and sold alike
         * @param positionsArg      its final position in each instrument it trades
         * @param failedArg         whether the kernel took it out of service
         * @param phasesAssumedArg  instruments it took to trade continuously for want of the market's word
         */
        public AgentLine(final String agentIdArg, final String populationArg, final int indexArg,
                         final String kindArg, final long fillsArg, final long tradedQuantityArg,
                         final Map<String, Long> positionsArg, final boolean failedArg,
                         final int phasesAssumedArg) {
            this(agentIdArg, populationArg, indexArg, kindArg, fillsArg, tradedQuantityArg, positionsArg, failedArg,
                    phasesAssumedArg, 0L);
        }
    }

    /**
     * The drops of one population's connections (T-0131, F-008 R-15).
     *
     * @param population the population's name
     * @param made       connections dropped
     * @param skipped    drops not made because the agent's connector was
     *                   not {@code READY}, as while it reconnects
     */
    public record DropLine(String population, long made, long skipped) { }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.Locale;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.config.AgentKind;
import com.soliscode.simulator.config.KindParameters;
import com.soliscode.simulator.config.Scenario;

/**
 * What one scale measurement runs (T-0054): how many instruments, how
 * many agents of each kind, and the settings whose effect is being
 * measured. Every value has a default and is overridden by a system
 * property {@code scale.<name>}, so a run is described on the command
 * line and nothing here names a scenario.
 *
 * @param instruments          instruments listed by the market and the scenario
 * @param makers               market makers, each quoting every instrument
 * @param valueTraders         value traders
 * @param momentumTraders      momentum traders
 * @param noiseTraders         noise traders, each on one instrument
 * @param instrumentsPerTrader how many instruments each value and momentum trader takes
 * @param seconds              how long to trade, in simulated and so in wall-clock seconds
 * @param requoteMillis        the makers' requote interval
 * @param traderRateHz         how often each trader looks at the market
 * @param kernelThreads        pool threads running agents' handlers
 * @param stepMillis           the pacing step
 * @param depth                book depth each agent subscribes to
 * @param marketRestingOrders  the market's limit on resting orders per session
 * @param marketOrderPool      the market's order-state pool size
 * @param marketQueue          the capacity of the market's inbound and outbound queues
 * @param bundle               a scenario bundle to run in place of the generated scenario and
 *                             market settings, or {@code null}; see {@link #describing}
 * @param settleSeconds        how long after the start the per-instrument figures begin, for a
 *                             bundle's run
 */
record ScaleRun(int instruments, int makers, int valueTraders, int momentumTraders, int noiseTraders,
                int instrumentsPerTrader, int seconds, int requoteMillis, double traderRateHz,
                int kernelThreads, int stepMillis, int depth, int marketRestingOrders, int marketOrderPool,
                int marketQueue, @Nullable String bundle, int settleSeconds) {

    private static final String PREFIX = "scale.";
    private static final long NANOS_PER_MILLI = 1_000_000L;

    /** The run the system properties describe. */
    static ScaleRun fromSystemProperties() {
        return new ScaleRun(
                integer("instruments", 2),
                integer("makers", 1),
                integer("value", 1),
                integer("momentum", 1),
                integer("noise", 0),
                integer("perTrader", 10),
                integer("seconds", 30),
                integer("requoteMs", 100),
                Double.parseDouble(System.getProperty(PREFIX + "rateHz", "2")),
                integer("kernelThreads", 2),
                integer("stepMs", 50),
                integer("depth", 5),
                integer("marketRestingOrders", 512),
                integer("marketOrderPool", 1024),
                integer("marketQueue", 128),
                System.getProperty(PREFIX + "bundle"),
                integer("settleSeconds", 300));
    }

    /**
     * This run with its counts taken from a bundle's scenario, so that
     * what is reported describes what ran: instruments, agents of each
     * kind, how many instruments a trader takes, and the makers'
     * requote interval. The market's limits come from the bundle's
     * {@code market.yaml} and are reported as zero.
     */
    ScaleRun describing(final Scenario scenario) {
        final int[] byKind = new int[AgentKind.values().length];
        int perTrader = 0;
        int requote = 0;
        for (final Scenario.PopulationSpec population : scenario.populations()) {
            byKind[population.kind().ordinal()] += population.count();
            if (population.instrumentsPerAgent() > 0) {
                perTrader = population.instrumentsPerAgent();
            }
            if (population.parameters() instanceof KindParameters.MarketMaker maker) {
                requote = (int) (maker.requoteIntervalNanos() / NANOS_PER_MILLI);
            }
        }
        return new ScaleRun(scenario.instruments().size(), byKind[AgentKind.MARKET_MAKER.ordinal()],
                byKind[AgentKind.VALUE.ordinal()], byKind[AgentKind.MOMENTUM.ordinal()],
                byKind[AgentKind.NOISE.ordinal()], perTrader, seconds, requote, traderRateHz, kernelThreads,
                stepMillis, depth, 0, 0, 0, bundle, settleSeconds);
    }

    int agents() {
        return makers + valueTraders + momentumTraders + noiseTraders;
    }

    /** The symbol of instrument {@code index}, counting from zero. */
    static String symbol(final int index) {
        return String.format(Locale.ROOT, "S%03d", index + 1);
    }

    /** The session name of agent {@code index}, counting from zero: the deployment default. */
    static String agentName(final int index) {
        return "SIM_AGENT" + (index + 1);
    }

    private static int integer(final String name, final int otherwise) {
        return Integer.getInteger(PREFIX + name, otherwise);
    }
}

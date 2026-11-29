/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.controller;

import java.util.List;
import java.util.Objects;
import java.util.function.ToDoubleFunction;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.config.KindParameters;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.Scenario.FundamentalSpec;
import com.soliscode.simulator.config.Scenario.InstrumentSpec;
import com.soliscode.simulator.config.Scenario.JumpSpec;
import com.soliscode.simulator.config.Scenario.PopulationSpec;
import com.soliscode.simulator.config.Scenario.VolatilitySpec;
import com.soliscode.simulator.controller.FundamentalParameters.JumpSizes;
import com.soliscode.simulator.controller.FundamentalParameters.Jumps;
import com.soliscode.simulator.controller.FundamentalParameters.StochasticVolatility;

/**
 * Builds the fundamental value side of a scenario (F-007): the engine
 * with a process for each instrument that declares one, and the
 * observation subscriptions of the agents that are told the value.
 */
public final class ScenarioFundamentals {

    private static final String SEED_STREAM = "fundamental";
    private static final double SECONDS_PER_HOUR = 3_600.0;
    private static final double NANOS_PER_SECOND = 1e9;

    private ScenarioFundamentals() { }

    /**
     * An engine carrying every fundamental process the scenario
     * declares. With a scenario seed the processes follow the same
     * paths on every run.
     *
     * @param scenario the scenario whose instruments' processes are added
     * @param clock    the simulated clock the engine steps by
     * @param mailbox  where the engine delivers observations to agents
     * @return the engine, with a process for each instrument that declares one
     */
    public static FundamentalEngine engine(final Scenario scenario,
                                           final SimulationClock clock,
                                           final MailboxSink mailbox) {
        Objects.requireNonNull(scenario, "scenario");
        final FundamentalEngine engine =
                new FundamentalEngine(clock, mailbox, scenario.seeds().random(SEED_STREAM, 0));
        for (final InstrumentSpec instrument : scenario.instruments()) {
            final FundamentalSpec process = instrument.fundamental();
            if (process != null) {
                engine.addInstrument(instrument.id(), parameters(process), process.factors());
            }
        }
        return engine;
    }

    /**
     * The engine's form of one instrument's own process, with its jumps
     * and varying volatility if it has them. Its volatility is what the
     * common factors leave of the instrument's, so that the two together
     * have the instrument's volatility.
     */
    static FundamentalParameters parameters(final FundamentalSpec process) {
        final JumpSpec jumps = process.jumps();
        final VolatilitySpec varying = process.stochasticVolatility();
        // The instrument's own volatility: what the common factors leave of the whole (T-0081).
        final double own = Math.sqrt(Math.max(0.0,
                process.volatilityTicks() * process.volatilityTicks() - process.factorVariance()));
        return new FundamentalParameters(process.meanTicks(), process.reversionPerSecond(),
                own, process.initialValueTicks(), process.floorAtZero(),
                jumps == null ? null : new Jumps(jumps.ratePerHour() / SECONDS_PER_HOUR, jumps.sizeTicks(),
                        JumpSizes.valueOf(jumps.distribution().name())),
                varying == null ? null : new StochasticVolatility(varying.halfLifeNanos() / NANOS_PER_SECOND,
                        varying.volatilityOfVolatility()));
    }

    /**
     * Start one agent's private observations, as its population
     * declares them: every instrument the agent trades, at the noise its
     * population gives for each and the population's rate. Does nothing
     * for a population whose kind is not told the value.
     *
     * @param engine     the engine to subscribe the agent to
     * @param population the agent's population
     * @param index      the agent's index in its population, from zero
     * @param agent      the agent to be told the value
     * @return the number of subscriptions made
     */
    public static int subscribe(final FundamentalEngine engine,
                                final PopulationSpec population,
                                final int index,
                                final AgentId agent) {
        Objects.requireNonNull(engine, "engine");
        Objects.requireNonNull(agent, "agent");
        final List<String> instruments = population.instrumentsOf(index);
        final double rateHz;
        final ToDoubleFunction<String> noiseTicks;
        switch (population.parameters()) {
            case KindParameters.Value value -> {
                rateHz = value.observationRateHz();
                noiseTicks = symbol -> value.instrument(symbol).observationNoiseTicks();
            }
            case KindParameters.RfqRequester requester -> {
                // The RFQ kinds price by the value too (T-0087, F-005 R-16, R-17).
                rateHz = requester.observationRateHz();
                noiseTicks = symbol -> requester.instrument(symbol).observationNoiseTicks();
            }
            case KindParameters.RfqDealer dealer -> {
                rateHz = dealer.observationRateHz();
                noiseTicks = symbol -> dealer.instrument(symbol).observationNoiseTicks();
            }
            default -> {
                return 0;
            }
        }
        for (final String instrument : instruments) {
            engine.subscribe(agent, instrument, noiseTicks.applyAsDouble(instrument), rateHz);
        }
        return instruments.size();
    }
}

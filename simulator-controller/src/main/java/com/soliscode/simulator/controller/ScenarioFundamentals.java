package com.soliscode.simulator.controller;

import java.util.Objects;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.config.KindParameters;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.Scenario.FundamentalSpec;
import com.soliscode.simulator.config.Scenario.InstrumentSpec;
import com.soliscode.simulator.config.Scenario.PopulationSpec;

/**
 * Builds the fundamental value side of a scenario (F-007): the engine
 * with a process for each instrument that declares one, and the
 * observation subscriptions of the agents that are told the value.
 */
public final class ScenarioFundamentals {

    private static final String SEED_STREAM = "fundamental";

    private ScenarioFundamentals() { }

    /**
     * An engine carrying every fundamental process the scenario
     * declares. With a scenario seed the processes follow the same
     * paths on every run.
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
                engine.addInstrument(instrument.id(), new FundamentalParameters(
                        process.meanTicks(), process.reversionPerSecond(), process.volatilityTicks(),
                        process.initialValueTicks(), process.floorAtZero()));
            }
        }
        return engine;
    }

    /**
     * Start one agent's private observations, as its population
     * declares them: every instrument the population trades, at the
     * population's noise and rate. Does nothing for a population whose
     * kind is not told the value.
     *
     * @return the number of subscriptions made
     */
    public static int subscribe(final FundamentalEngine engine,
                                final PopulationSpec population,
                                final AgentId agent) {
        Objects.requireNonNull(engine, "engine");
        Objects.requireNonNull(agent, "agent");
        if (!(population.parameters() instanceof KindParameters.Value value)) {
            return 0;
        }
        for (final String instrument : population.instruments()) {
            engine.subscribe(agent, instrument, value.observationNoiseTicks().get(instrument),
                    value.observationRateHz());
        }
        return population.instruments().size();
    }
}

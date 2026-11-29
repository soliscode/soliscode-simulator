/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agents.core.ScenarioAgents;
import com.soliscode.simulator.agents.core.ScenarioAgents.ConnectorSource;
import com.soliscode.simulator.agents.core.ScenarioAgents.Member;
import com.soliscode.simulator.agents.core.TradingAgent;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.controller.FundamentalEngine;
import com.soliscode.simulator.controller.ScenarioFundamentals;
import com.soliscode.simulator.controller.SimulationClock;

/**
 * A scenario assembled to run in one process (F-007): its fundamental
 * engine and every agent of every population, built from the loaded
 * {@link Scenario} and nothing else.
 *
 * <p>Assembling starts nothing. The caller registers the agents with
 * its kernel, in whatever order suits it, and calls {@link
 * #startObservations} once the agents that are told fundamental value
 * are ready to hear it.
 */
public final class LocalScenario {

    private final Scenario scenario;
    private final FundamentalEngine fundamentals;
    private final List<Member> members;

    private LocalScenario(final Scenario scenarioArg,
                          final FundamentalEngine fundamentalsArg,
                          final List<Member> membersArg) {
        this.scenario = scenarioArg;
        this.fundamentals = fundamentalsArg;
        this.members = List.copyOf(membersArg);
    }

    /**
     * Build the engine and the agents.
     *
     * @param scenario   a loaded scenario
     * @param clock      the simulated clock the engine runs on
     * @param mailbox    where the engine delivers observations
     * @param connectors where each agent's connector comes from
     * @return the scenario assembled, nothing started
     */
    public static LocalScenario assemble(final Scenario scenario,
                                         final SimulationClock clock,
                                         final MailboxSink mailbox,
                                         final ConnectorSource connectors) {
        Objects.requireNonNull(scenario, "scenario");
        return new LocalScenario(scenario,
                ScenarioFundamentals.engine(scenario, clock, mailbox),
                ScenarioAgents.build(scenario, connectors));
    }

    /**
     * Build the engine and the agents, giving each requester with a panel
     * its dealers by their party ids (T-0122, F-005 R-20).
     *
     * @param scenario   a loaded scenario
     * @param clock      the simulated clock the engine runs on
     * @param mailbox    where the engine delivers observations
     * @param connectors where each agent's connector comes from
     * @param parties    every agent's party id, in the scenario's order; null for none
     * @return the scenario assembled, nothing started
     */
    public static LocalScenario assemble(final Scenario scenario,
                                         final SimulationClock clock,
                                         final MailboxSink mailbox,
                                         final ConnectorSource connectors,
                                         final List<@Nullable String> parties) {
        Objects.requireNonNull(scenario, "scenario");
        return new LocalScenario(scenario,
                ScenarioFundamentals.engine(scenario, clock, mailbox),
                ScenarioAgents.build(scenario, connectors, parties));
    }

    /**
     * The scenario it was assembled from.
     *
     * @return the loaded scenario
     */
    public Scenario scenario() {
        return scenario;
    }

    /**
     * The engine holding each instrument's fundamental value process.
     *
     * @return the scenario's fundamental engine
     */
    public FundamentalEngine fundamentals() {
        return fundamentals;
    }

    /**
     * Every agent, population by population in file order.
     *
     * @return each agent with its population and index
     */
    public List<Member> members() {
        return members;
    }

    /**
     * The agents of one population, in index order.
     *
     * @param population the population's name, which the scenario must have
     * @return its agents
     */
    public List<TradingAgent> agents(final String population) {
        scenario.population(population);
        final List<TradingAgent> agents = new ArrayList<>();
        for (final Member member : members) {
            if (member.population().equals(population)) {
                agents.add(member.agent());
            }
        }
        return agents;
    }

    /**
     * One agent, as the type its population's kind makes it.
     *
     * @param <T>        the agent's type
     * @param population the population's name
     * @param index      the agent's index in the population
     * @param type       the agent's class
     * @return the agent
     */
    public <T extends TradingAgent> T agent(final String population, final int index, final Class<T> type) {
        return type.cast(agents(population).get(index));
    }

    /**
     * Start the private observations of one population's agents.
     *
     * @param population the population's name
     * @return the number of subscriptions made; zero for a population
     *         whose kind is not told the value
     */
    public int startObservations(final String population) {
        int subscriptions = 0;
        final List<TradingAgent> agents = agents(population);
        for (int index = 0; index < agents.size(); index++) {
            subscriptions += ScenarioFundamentals.subscribe(fundamentals, scenario.population(population), index,
                    agents.get(index).id());
        }
        return subscriptions;
    }

    /**
     * Start the private observations of every agent that has them.
     *
     * @return the number of subscriptions made, across every population
     */
    public int startObservations() {
        int subscriptions = 0;
        for (final Scenario.PopulationSpec population : scenario.populations()) {
            subscriptions += startObservations(population.name());
        }
        return subscriptions;
    }
}

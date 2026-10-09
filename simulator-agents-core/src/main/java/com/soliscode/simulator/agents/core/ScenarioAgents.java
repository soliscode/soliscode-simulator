package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.config.KindParameters;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.Scenario.FundamentalSpec;
import com.soliscode.simulator.config.Scenario.PopulationSpec;
import com.soliscode.simulator.config.SeedSource;

/**
 * Builds the agents a scenario describes (F-007). Each population
 * becomes {@code count} agents of its kind, each on a connector the
 * caller supplies and on a random stream of its own.
 *
 * <p>An agent's id is its connector's: the connector is what the
 * market knows the agent by, and where its events are addressed.
 */
public final class ScenarioAgents {

    private ScenarioAgents() { }

    /**
     * Build every population's agents, in file order.
     *
     * @param scenario   a loaded scenario
     * @param connectors where each agent's connector comes from
     */
    public static List<Member> build(final Scenario scenario, final ConnectorSource connectors) {
        Objects.requireNonNull(scenario, "scenario");
        Objects.requireNonNull(connectors, "connectors");
        final SeedSource seeds = scenario.seeds();
        final List<Member> members = new ArrayList<>();
        for (final PopulationSpec population : scenario.populations()) {
            for (int index = 0; index < population.count(); index++) {
                final MarketConnector connector = Objects.requireNonNull(
                        connectors.connectorFor(population, index),
                        () -> "no connector for population " + population.name());
                final Random rng = seeds.random("population:" + population.name(), index);
                members.add(new Member(population.name(), index,
                        agent(scenario, population, index, connector, rng)));
            }
        }
        return members;
    }

    private static TradingAgent agent(final Scenario scenario, final PopulationSpec population, final int index,
                                      final MarketConnector connector, final Random rng) {
        final AgentId id = connector.agentId();
        final List<String> instruments = population.instruments();
        final int depth = population.marketDataDepth();
        return switch (population.parameters()) {
            case KindParameters.MarketMaker p -> {
                final Map<String, MarketMakerAgent.Parameters> each = new LinkedHashMap<>();
                for (final String instrument : instruments) {
                    each.put(instrument, new MarketMakerAgent.Parameters(
                            p.referencePriceTicks().get(instrument), p.halfSpreadTicks(), p.quoteSize(),
                            p.skewLotSize(), p.skewTicksPerLot(), p.maxSkewTicks(), p.inventoryLimit(),
                            p.requoteIntervalNanos(), depth));
                }
                yield new MarketMakerAgent(id, connector, instruments, each);
            }
            case KindParameters.Momentum p -> new MomentumAgent(id, connector, instruments, rng, p.wakeupRateHz(),
                    new MomentumAgent.Parameters(p.shortWindow(), p.longWindow(), p.orderSize(), p.maxPosition(),
                            depth));
            case KindParameters.Value p -> {
                final Map<String, ValueAgent.Parameters> each = new LinkedHashMap<>();
                for (final String instrument : instruments) {
                    final FundamentalSpec process = Objects.requireNonNull(
                            scenario.instrument(instrument).fundamental(), "fundamental");
                    each.put(instrument, new ValueAgent.Parameters(
                            process.meanTicks(), process.reversionPerSecond(), process.volatilityTicks(),
                            p.observationNoiseTicks().get(instrument), p.thresholdTicks(), p.orderSize(),
                            p.maxPosition(), depth));
                }
                yield new ValueAgent(id, connector, instruments, rng, p.wakeupRateHz(), each);
            }
            case KindParameters.Noise p -> {
                // A noise agent trades one instrument; a population's instruments are dealt out in turn.
                final String instrument = instruments.get(index % instruments.size());
                final MarketDataSubscriptionRequest subscription =
                        new MarketDataSubscriptionRequest(List.of(instrument), depth, true, false);
                yield p.marketOrders()
                        ? NoiseAgent.withMarketOrders(id, connector, rng, p.wakeupRateHz(), p.stopAfterWakeups(),
                                instrument, p.orderSize(), subscription)
                        : new NoiseAgent(id, connector, rng, p.wakeupRateHz(), p.stopAfterWakeups(), instrument,
                                p.orderSize(), p.limitPriceTicks().get(instrument), subscription);
            }
        };
    }

    /** Supplies the connector for each agent a scenario asks for. */
    @FunctionalInterface
    public interface ConnectorSource {

        /**
         * @param population the population the agent belongs to
         * @param index      the agent's index in it, from zero
         * @return a connector no other agent uses
         */
        MarketConnector connectorFor(PopulationSpec population, int index);
    }

    /**
     * One agent built from a scenario.
     *
     * @param population the population it belongs to
     * @param index      its index in that population
     * @param agent      the agent
     */
    public record Member(String population, int index, TradingAgent agent) { }
}

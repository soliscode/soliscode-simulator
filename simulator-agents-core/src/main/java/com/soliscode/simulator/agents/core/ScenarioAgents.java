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
import com.soliscode.simulator.agent.api.OrderType;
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
                final TradingAgent agent = agent(scenario, population, index, connector, rng);
                final Scenario.PhaseSpec phases = population.phases();
                if (phases.aware()) {
                    agent.setPhaseBehaviour(new PhaseBehaviour(true, phases.callOrderProbability(),
                            OrderType.valueOf(phases.callOrderType()), phases.extendedHoursActivity()));
                }
                members.add(new Member(population.name(), index, agent));
            }
        }
        return members;
    }

    private static TradingAgent agent(final Scenario scenario, final PopulationSpec population, final int index,
                                      final MarketConnector connector, final Random rng) {
        final AgentId id = connector.agentId();
        final List<String> instruments = population.instrumentsOf(index);
        final int depth = population.marketDataDepth();
        return switch (population.parameters()) {
            case KindParameters.MarketMaker p -> {
                final Map<String, MarketMakerAgent.Parameters> each = new LinkedHashMap<>();
                for (final String instrument : instruments) {
                    final KindParameters.MarketMaker.Quoting q = p.instrument(instrument);
                    each.put(instrument, new MarketMakerAgent.Parameters(
                            q.referencePriceTicks(), q.halfSpreadTicks(), q.quoteSize(), q.skewLotSize(),
                            q.skewTicksPerLot(), q.maxSkewTicks(), q.inventoryLimit(), p.requoteIntervalNanos(),
                            depth));
                }
                yield new MarketMakerAgent(id, connector, instruments, each);
            }
            case KindParameters.Momentum p -> {
                final Map<String, MomentumAgent.Parameters> each = new LinkedHashMap<>();
                for (final String instrument : instruments) {
                    final KindParameters.Sizing sizing = p.instrument(instrument);
                    each.put(instrument, new MomentumAgent.Parameters(p.shortWindow(), p.longWindow(),
                            sizing.orderSize(), sizing.maxPosition(), depth));
                }
                yield new MomentumAgent(id, connector, instruments, rng, p.wakeupRateHz(), each);
            }
            case KindParameters.Value p -> {
                final Map<String, ValueAgent.Parameters> each = new LinkedHashMap<>();
                for (final String instrument : instruments) {
                    final FundamentalSpec process = Objects.requireNonNull(
                            scenario.instrument(instrument).fundamental(), "fundamental");
                    final KindParameters.Value.Trading trading = p.instrument(instrument);
                    each.put(instrument, new ValueAgent.Parameters(
                            process.meanTicks(), process.reversionPerSecond(), process.volatilityTicks(),
                            trading.observationNoiseTicks(), trading.thresholdTicks(), trading.orderSize(),
                            trading.maxPosition(), depth));
                }
                yield new ValueAgent(id, connector, instruments, rng, p.wakeupRateHz(), each);
            }
            case KindParameters.RfqRequester p -> {
                final Map<String, RfqRequesterAgent.Parameters> each = new LinkedHashMap<>();
                for (final String instrument : instruments) {
                    final KindParameters.RfqRequester.Requesting r = p.instrument(instrument);
                    each.put(instrument, new RfqRequesterAgent.Parameters(
                            valueModel(scenario, instrument, r.observationNoiseTicks()), r.orderSize(),
                            r.maxPosition(), r.maxCostTicks(), r.listOrderSize()));
                }
                // Lists (T-0119): none unless the population sends them.
                final RfqRequesterAgent.Lists lists = p.listShare() > 0.0
                        ? new RfqRequesterAgent.Lists(p.listShare(), p.listLinesMin(), p.listLinesMax(),
                                p.listQuoteWaitNanos())
                        : RfqRequesterAgent.Lists.NONE;
                yield new RfqRequesterAgent(id, connector, instruments, rng, new RfqRequesterAgent.Timing(
                        p.requestRateHz(), p.quoteWaitNanos(), p.quoteGatherNanos(), p.requestTimeoutNanos(),
                        p.statusWaitNanos()), lists, each);
            }
            case KindParameters.RfqDealer p -> {
                final Map<String, RfqDealerAgent.Parameters> each = new LinkedHashMap<>();
                for (final String instrument : instruments) {
                    final KindParameters.RfqDealer.Dealing d = p.instrument(instrument);
                    each.put(instrument, new RfqDealerAgent.Parameters(
                            valueModel(scenario, instrument, d.observationNoiseTicks()), d.halfSpreadTicks(),
                            d.referenceSize(), d.inventoryLimit(), d.skewLotSize(), d.skewTicksPerLot(),
                            d.maxSkewTicks(), d.requoteThresholdTicks()));
                }
                yield new RfqDealerAgent(id, connector, instruments, rng, new RfqDealerAgent.Settings(
                        p.sizePremium(), p.passProbability(), p.responseTimeNanos(), p.learningRate(),
                        p.spreadMultiplierMin(), p.spreadMultiplierMax(), p.requestTimeoutNanos(),
                        p.statusWaitNanos(), p.listPassProbability(), p.listResponseTimeNanos()), each);
            }
            case KindParameters.Noise p -> {
                // A noise agent trades one instrument; a population's instruments are dealt out in turn.
                final String instrument = instruments.get(index % instruments.size());
                final KindParameters.Noise.Orders orders = p.instrument(instrument);
                final MarketDataSubscriptionRequest subscription =
                        new MarketDataSubscriptionRequest(List.of(instrument), depth, true, false);
                yield p.marketOrders()
                        ? NoiseAgent.withMarketOrders(id, connector, rng, p.wakeupRateHz(), p.stopAfterWakeups(),
                                instrument, orders.orderSize(), subscription)
                        : new NoiseAgent(id, connector, rng, p.wakeupRateHz(), p.stopAfterWakeups(), instrument,
                                orders.orderSize(), orders.limitPriceTicks(), subscription);
            }
        };
    }

    /** The instrument's process as an agent of a value-reading kind knows it, with its own noise. */
    private static ValueModel valueModel(final Scenario scenario, final String instrument, final double noiseTicks) {
        final FundamentalSpec process = Objects.requireNonNull(scenario.instrument(instrument).fundamental(),
                "fundamental");
        return new ValueModel(process.meanTicks(), process.reversionPerSecond(), process.volatilityTicks(),
                noiseTicks);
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

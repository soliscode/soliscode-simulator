/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.config.AgentKind;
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
     * @return one member for each agent, in file order
     */
    public static List<Member> build(final Scenario scenario, final ConnectorSource connectors) {
        final List<@Nullable String> none = new ArrayList<>();
        for (final PopulationSpec population : scenario.populations()) {
            for (int index = 0; index < population.count(); index++) {
                none.add(null);
            }
        }
        return build(scenario, connectors, none);
    }

    /**
     * Build every population's agents, in file order, giving each requester
     * with a panel its dealers by their party ids (T-0122, F-005 R-20).
     *
     * @param scenario   a loaded scenario
     * @param connectors where each agent's connector comes from
     * @param parties    every agent's party id, in the scenario's order (F-009 R-10); null for an agent with none
     * @return one member for each agent, in file order
     * @throws IllegalArgumentException if a requester has a panel and a dealer agent has no party id
     */
    public static List<Member> build(final Scenario scenario, final ConnectorSource connectors,
                                     final List<@Nullable String> parties) {
        Objects.requireNonNull(scenario, "scenario");
        Objects.requireNonNull(connectors, "connectors");
        Objects.requireNonNull(parties, "parties");
        final SeedSource seeds = scenario.seeds();
        final List<String> dealers = scenario.choosesDealers() ? dealerParties(scenario, parties) : List.of();
        final List<Member> members = new ArrayList<>();
        for (final PopulationSpec population : scenario.populations()) {
            for (int index = 0; index < population.count(); index++) {
                final MarketConnector connector = Objects.requireNonNull(
                        connectors.connectorFor(population, index),
                        () -> "no connector for population " + population.name());
                final Random rng = seeds.random("population:" + population.name(), index);
                final RfqRequesterAgent.Panel panel = panel(population, index, dealers, seeds);
                final TradingAgent agent = agent(scenario, population, index, connector, rng, panel);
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

    /** Every dealer agent's party id, in the scenario's order; each must have one. */
    private static List<String> dealerParties(final Scenario scenario, final List<@Nullable String> parties) {
        final List<String> dealers = new ArrayList<>();
        int ordinal = 0;
        for (final PopulationSpec population : scenario.populations()) {
            for (int index = 0; index < population.count(); index++) {
                if (ordinal >= parties.size()) {
                    throw new IllegalArgumentException("a party id for each of the scenario's agents is needed, "
                            + "and " + parties.size() + " were given");
                }
                final String id = parties.get(ordinal++);
                if (population.kind() == AgentKind.RFQ_DEALER) {
                    if (id == null) {
                        throw new IllegalArgumentException("dealer " + population.name() + "[" + index
                                + "] has no party id, which the scenario's requesters name it by");
                    }
                    dealers.add(id);
                }
            }
        }
        return dealers;
    }

    /**
     * A requester's panel (T-0122, F-005 R-20): {@code panel_size} of the
     * dealers, drawn without repeats from a random stream of its own, so
     * that its arrivals draw as without one; none for any other agent.
     */
    private static RfqRequesterAgent.Panel panel(final PopulationSpec population, final int index,
                                                 final List<String> dealers, final SeedSource seeds) {
        if (!(population.parameters() instanceof KindParameters.RfqRequester p) || !p.choosesDealers()) {
            return RfqRequesterAgent.Panel.NONE;
        }
        if (p.panelSize() > dealers.size()) {
            throw new IllegalArgumentException("population " + population.name() + " has a panel of "
                    + p.panelSize() + " from " + dealers.size() + " dealer(s)");
        }
        final Random draw = seeds.random("panel:" + population.name(), index);
        final String[] pool = dealers.toArray(String[]::new);
        final List<String> chosen = new ArrayList<>(p.panelSize());
        for (int k = 0; k < p.panelSize(); k++) {
            final int j = k + draw.nextInt(pool.length - k);
            final String picked = pool[j];
            pool[j] = pool[k];
            pool[k] = picked;
            chosen.add(picked);
        }
        return new RfqRequesterAgent.Panel(chosen, p.panelConcentration(), p.recordWeight());
    }

    private static TradingAgent agent(final Scenario scenario, final PopulationSpec population, final int index,
                                      final MarketConnector connector, final Random rng,
                                      final RfqRequesterAgent.Panel panel) {
        final AgentId id = connector.agentId();
        final List<String> instruments = population.instrumentsOf(index);
        final int depth = population.marketDataDepth();
        return switch (population.parameters()) {
            case KindParameters.MarketMaker p -> marketMaker(p, id, connector, instruments, depth);
            case KindParameters.Momentum p -> momentum(p, id, connector, instruments, rng, depth);
            case KindParameters.Value p -> value(scenario, p, id, connector, instruments, rng, depth);
            case KindParameters.RfqRequester p -> rfqRequester(scenario, p, id, connector, instruments, rng, panel);
            case KindParameters.RfqDealer p -> rfqDealer(scenario, p, id, connector, instruments, rng);
            case KindParameters.Noise p -> noise(p, id, connector, instruments, index, rng, depth);
        };
    }

    private static MarketMakerAgent marketMaker(final KindParameters.MarketMaker p, final AgentId id,
                                                final MarketConnector connector, final List<String> instruments,
                                                final int depth) {
        final Map<String, MarketMakerAgent.Parameters> each = new LinkedHashMap<>();
        for (final String instrument : instruments) {
            final KindParameters.MarketMaker.Quoting q = p.instrument(instrument);
            each.put(instrument, new MarketMakerAgent.Parameters(
                    q.referencePriceTicks(), q.halfSpreadTicks(), q.quoteSize(), q.skewLotSize(),
                    q.skewTicksPerLot(), q.maxSkewTicks(), q.inventoryLimit(), p.requoteIntervalNanos(),
                    depth));
        }
        return new MarketMakerAgent(id, connector, instruments, each);
    }

    private static MomentumAgent momentum(final KindParameters.Momentum p, final AgentId id,
                                          final MarketConnector connector, final List<String> instruments,
                                          final Random rng, final int depth) {
        final Map<String, MomentumAgent.Parameters> each = new LinkedHashMap<>();
        for (final String instrument : instruments) {
            final KindParameters.Sizing sizing = p.instrument(instrument);
            each.put(instrument, new MomentumAgent.Parameters(p.shortWindow(), p.longWindow(),
                    sizing.orderSize(), sizing.maxPosition(), depth));
        }
        return new MomentumAgent(id, connector, instruments, rng, p.wakeupRateHz(), each);
    }

    private static ValueAgent value(final Scenario scenario, final KindParameters.Value p, final AgentId id,
                                    final MarketConnector connector, final List<String> instruments,
                                    final Random rng, final int depth) {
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
        return new ValueAgent(id, connector, instruments, rng, p.wakeupRateHz(), each);
    }

    private static RfqRequesterAgent rfqRequester(final Scenario scenario, final KindParameters.RfqRequester p,
                                                  final AgentId id, final MarketConnector connector,
                                                  final List<String> instruments, final Random rng,
                                                  final RfqRequesterAgent.Panel panel) {
        final Map<String, RfqRequesterAgent.Parameters> each = new LinkedHashMap<>();
        for (final String instrument : instruments) {
            final KindParameters.RfqRequester.Requesting r = p.instrument(instrument);
            // Each instrument's window by the scenario's one formula (T-0129, F-007 R-18); 0 for none.
            each.put(instrument, new RfqRequesterAgent.Parameters(
                    valueModel(scenario, instrument, r.observationNoiseTicks()), r.orderSize(),
                    r.maxPosition(), r.maxCostTicks(), r.listOrderSize(), r.dealersMin(),
                    r.dealersMax(), r.bidOfferBps(), r.counterMarginTicks(),
                    p.windows().windowNanos(r.orderSize(), r.bidOfferBps())));
        }
        // Counters (T-0121): none unless the population counters.
        final KindParameters.RfqRequester.Counters c = p.counters();
        final RfqRequesterAgent.Counters counters = c.counters()
                ? new RfqRequesterAgent.Counters(c.share(), c.referenceSize(), c.referenceBidOfferBps(),
                        c.sizePower(), c.bidOfferPower(), c.fraction())
                : RfqRequesterAgent.Counters.NONE;
        // Two-way (T-0124): none unless the population asks it.
        final KindParameters.RfqRequester.TwoWay t = p.twoWay();
        final RfqRequesterAgent.TwoWay twoWay = t.asks()
                ? new RfqRequesterAgent.TwoWay(t.share(), t.referenceSize(), t.referenceBidOfferBps(),
                        t.sizePower(), t.bidOfferPower())
                : RfqRequesterAgent.TwoWay.NONE;
        // Lists (T-0119): none unless the population sends them.
        final RfqRequesterAgent.Lists lists = p.listShare() > 0.0
                ? new RfqRequesterAgent.Lists(p.listShare(), p.listLinesMin(), p.listLinesMax(),
                        p.listQuoteWaitNanos(), p.windows().listResponseWindowNanos())
                : RfqRequesterAgent.Lists.NONE;
        // With a window quote_wait is not read (T-0129): it is held under the timeout, which the windows are.
        final long wait = p.windows().responseWindowNanos() > 0L
                ? Math.min(p.quoteWaitNanos(), p.requestTimeoutNanos() - 1L) : p.quoteWaitNanos();
        return new RfqRequesterAgent(id, connector, instruments, rng, new RfqRequesterAgent.Timing(
                p.requestRateHz(), wait, p.quoteGatherNanos(), p.requestTimeoutNanos(),
                p.statusWaitNanos()), lists, panel, twoWay, counters, each);
    }

    private static RfqDealerAgent rfqDealer(final Scenario scenario, final KindParameters.RfqDealer p,
                                            final AgentId id, final MarketConnector connector,
                                            final List<String> instruments, final Random rng) {
        final Map<String, RfqDealerAgent.Parameters> each = new LinkedHashMap<>();
        for (final String instrument : instruments) {
            final KindParameters.RfqDealer.Dealing d = p.instrument(instrument);
            each.put(instrument, new RfqDealerAgent.Parameters(
                    valueModel(scenario, instrument, d.observationNoiseTicks()), d.halfSpreadTicks(),
                    d.referenceSize(), d.inventoryLimit(), d.skewLotSize(), d.skewTicksPerLot(),
                    d.maxSkewTicks(), d.requoteThresholdTicks(), d.counterMinEdgeTicks()));
        }
        return new RfqDealerAgent(id, connector, instruments, rng, new RfqDealerAgent.Settings(
                p.sizePremium(), p.passProbability(), p.responseTimeNanos(), p.learningRate(),
                p.spreadMultiplierMin(), p.spreadMultiplierMax(), p.requestTimeoutNanos(),
                p.statusWaitNanos(), p.listPassProbability(), p.listResponseTimeNanos(), p.quotesTwoWay(),
                p.quotesTwoWay() ? p.twoWayPremium() : 0.0, p.counterRequoteProbability(),
                p.coverWeight(), p.priceWeight(), p.quoteLifeNanos(), p.listQuoteLifeNanos()), each);
    }

    private static NoiseAgent noise(final KindParameters.Noise p, final AgentId id, final MarketConnector connector,
                                    final List<String> instruments, final int index, final Random rng,
                                    final int depth) {
        // A noise agent trades one instrument; a population's instruments are dealt out in turn.
        final String instrument = instruments.get(index % instruments.size());
        final KindParameters.Noise.Orders orders = p.instrument(instrument);
        final MarketDataSubscriptionRequest subscription =
                new MarketDataSubscriptionRequest(List.of(instrument), depth, true, false);
        return p.marketOrders()
                ? NoiseAgent.withMarketOrders(id, connector, rng, p.wakeupRateHz(), p.stopAfterWakeups(),
                        instrument, orders.orderSize(), subscription)
                : new NoiseAgent(id, connector, rng, p.wakeupRateHz(), p.stopAfterWakeups(), instrument,
                        orders.orderSize(), orders.limitPriceTicks(), subscription);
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
         * The connector for one agent.
         *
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

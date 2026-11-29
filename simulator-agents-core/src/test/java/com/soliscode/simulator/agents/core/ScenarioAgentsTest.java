/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.WakeupContext;
import com.soliscode.simulator.agents.core.ScenarioAgents.Member;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.ScenarioLoader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link ScenarioAgents} (F-007): the agents a scenario
 * describes are built on its settings, each instrument at its own
 * price, and a seed makes their random choices repeat.
 */
final class ScenarioAgentsTest {

    private static final String SCENARIO = """
            schema_version: 1
            scenario: { id: agents%s }
            instruments:
              - id: AAPL
                starting_price: 100
                fundamental: { r_bar: 130, kappa: 0.5, sigma_s: 2.0 }
              - id: MSFT
                tick_size: 0.05
                starting_price: 20.00
                fundamental: { r_bar: 18.50, kappa: 2.0, sigma_s: 3.0 }
            populations:
              makers:
                kind: MarketMakerAgent
                count: 1
                instruments: ALL
                parameters:
                  half_spread_ticks: 2
                  quote_size: 100
                  inventory_limit: 1000
                  requote_interval: 250ms
                  reference_prices: { MSFT: 20.50 }
                market_data: { depth: 3 }
              value_traders:
                kind: ValueAgent
                count: 2
                instruments: ALL
                parameters: { threshold_ticks: 2, order_size: 40, max_position: 2000, wakeup_rate_hz: 10 }
                private_signal: { sigma_n: 1.0, observation_rate_hz: 5 }
              momentum:
                kind: MomentumAgent
                count: 1
                instruments: [MSFT]
                parameters: { short_window: 3, long_window: 8, order_size: 30, max_position: 300, wakeup_rate_hz: 4 }
              market_noise:
                kind: NoiseAgent
                count: 3
                instruments: ALL
                parameters: { wakeup_rate_hz: 2, order_size: 7 }
              limit_noise:
                kind: NoiseAgent
                count: 1
                instruments: [MSFT]
                parameters: { wakeup_rate_hz: 2, order_size: 5, order_type: LIMIT }
            """;

    /** Three instruments at different prices, every parameter relative to price (F-010 R-04). */
    private static final String RELATIVE = """
            schema_version: 1
            scenario: { id: relative, seed: 11 }
            instruments:
              - { id: AAPL, tick_size: 0.01, lot_size: 10, starting_price: 200,
                  fundamental: { kappa: 0.5, sigma_s_bps: 1 } }
              - { id: MSFT, tick_size: 0.01, lot_size: 10, starting_price: 400,
                  fundamental: { kappa: 0.5, sigma_s_bps: 1 } }
              - { id: NVDA, tick_size: 0.01, lot_size: 10, starting_price: 100,
                  fundamental: { kappa: 0.5, sigma_s_bps: 1 } }
            populations:
              makers:
                kind: MarketMakerAgent
                count: 1
                instruments: ALL
                parameters: { half_spread_bps: 2, quote_notional: 20000, inventory_limit_notional: 2000000 }
              value:
                kind: ValueAgent
                count: 3
                instruments: ALL
                instruments_per_agent: 2
                parameters: { threshold_bps: 5, order_notional: 4000, max_position_notional: 400000,
                              wakeup_rate_hz: 10 }
                private_signal: { sigma_n_bps: 2, observation_rate_hz: 5 }
              momentum:
                kind: MomentumAgent
                count: 2
                instruments: ALL
                instruments_per_agent: 2
                parameters: { short_window: 2, long_window: 3, order_notional: 4000, max_position_notional: 40000,
                              wakeup_rate_hz: 4 }
              noise:
                kind: NoiseAgent
                count: 3
                instruments: ALL
                parameters: { wakeup_rate_hz: 2, order_notional: 2000, order_type: LIMIT }
            """;

    /** {@link #RELATIVE} written out by hand in ticks and shares. */
    private static final String WRITTEN_OUT = """
            schema_version: 1
            scenario: { id: relative, seed: 11 }
            instruments:
              - { id: AAPL, tick_size: 0.01, lot_size: 10, starting_price: 200,
                  fundamental: { kappa: 0.5, sigma_s: 0.02 } }
              - { id: MSFT, tick_size: 0.01, lot_size: 10, starting_price: 400,
                  fundamental: { kappa: 0.5, sigma_s: 0.04 } }
              - { id: NVDA, tick_size: 0.01, lot_size: 10, starting_price: 100,
                  fundamental: { kappa: 0.5, sigma_s: 0.01 } }
            populations:
              makers:
                kind: MarketMakerAgent
                count: 1
                instruments: ALL
                parameters:
                  half_spread_ticks: { per_instrument: { AAPL: 4, MSFT: 8, NVDA: 2 } }
                  quote_size: { per_instrument: { AAPL: 100, MSFT: 50, NVDA: 200 } }
                  inventory_limit: { per_instrument: { AAPL: 10000, MSFT: 5000, NVDA: 20000 } }
              value:
                kind: ValueAgent
                count: 3
                instruments: ALL
                instruments_per_agent: 2
                parameters:
                  threshold_ticks: { per_instrument: { AAPL: 10, MSFT: 20, NVDA: 5 } }
                  order_size: { per_instrument: { AAPL: 20, MSFT: 10, NVDA: 40 } }
                  max_position: { per_instrument: { AAPL: 2000, MSFT: 1000, NVDA: 4000 } }
                  wakeup_rate_hz: 10
                private_signal: { sigma_n: { per_instrument: { AAPL: 0.04, MSFT: 0.08, NVDA: 0.02 } },
                                  observation_rate_hz: 5 }
              momentum:
                kind: MomentumAgent
                count: 2
                instruments: ALL
                instruments_per_agent: 2
                parameters:
                  short_window: 2
                  long_window: 3
                  order_size: { per_instrument: { AAPL: 20, MSFT: 10, NVDA: 40 } }
                  max_position: { per_instrument: { AAPL: 200, MSFT: 100, NVDA: 400 } }
                  wakeup_rate_hz: 4
              noise:
                kind: NoiseAgent
                count: 3
                instruments: ALL
                parameters:
                  wakeup_rate_hz: 2
                  order_size: { per_instrument: { AAPL: 10, MSFT: 10, NVDA: 20 } }
                  order_type: LIMIT
            """;

    private final List<FakeConnector> connectors = new ArrayList<>();

    @Test
    void shouldBuildEveryPopulationOnItsOwnConnectors() {
        final List<Member> members = build(scenario(", seed: 7"));

        assertThat(members).extracting(Member::population).containsExactly(
                "makers", "value_traders", "value_traders", "momentum",
                "market_noise", "market_noise", "market_noise", "limit_noise");
        assertThat(members).extracting(Member::index).containsExactly(0, 0, 1, 0, 0, 1, 2, 0);
        assertThat(members.get(0).agent()).isInstanceOf(MarketMakerAgent.class);
        assertThat(members.get(1).agent()).isInstanceOf(ValueAgent.class);
        assertThat(members.get(3).agent()).isInstanceOf(MomentumAgent.class);
        assertThat(members.get(4).agent()).isInstanceOf(NoiseAgent.class);
        assertThat(members.get(2).agent().id().value()).as("the agent takes its connector's id")
                .isEqualTo("value_traders-1");
        assertThat(connectors).hasSize(8);
    }

    @Test
    void eachAgentShouldActOnThePhasesAsItsPopulationSaysAndOthersNotAtAll() {
        final Scenario scenario = ScenarioLoader.parse("test", String.format(SCENARIO, "")
                .replace("    kind: ValueAgent\n    count: 2\n",
                        "    kind: ValueAgent\n    count: 2\n"
                        + "    phases: { call_order_probability: 0.3, call_order_type: MARKET, "
                        + "extended_hours_activity: 0.1 }\n")
                .replace("    kind: MarketMakerAgent\n    count: 1\n",
                        "    kind: MarketMakerAgent\n    count: 1\n    phases: { aware: true }\n"));

        final List<Member> members = build(scenario);

        final PhaseBehaviour value = new PhaseBehaviour(true, 0.3, OrderType.MARKET, 0.1);
        assertThat(((TradingAgent) members.get(1).agent()).phaseBehaviour()).isEqualTo(value);
        assertThat(((TradingAgent) members.get(2).agent()).phaseBehaviour()).isEqualTo(value);
        assertThat(((TradingAgent) members.get(0).agent()).phaseBehaviour())
                .isEqualTo(new PhaseBehaviour(true, 0.0, OrderType.LIMIT, 1.0));
        assertThat(((TradingAgent) members.get(3).agent()).phaseBehaviour()).as("no phases block")
                .isEqualTo(PhaseBehaviour.UNAWARE);
    }

    @Test
    void makerShouldQuoteEachInstrumentAroundItsConfiguredPrice() {
        final MarketMakerAgent maker = (MarketMakerAgent) build(scenario("")).get(0).agent();
        final FakeKernel kernel = new FakeKernel();
        AgentDriver.wireKernel(maker, kernel);

        maker.onStart(new StartContext(kernel));

        assertThat(maker.fairValue(maker.indexOf("AAPL"))).as("AAPL's starting price").isEqualTo(100L);
        assertThat(maker.fairValue(maker.indexOf("MSFT"))).as("the population's override, 20.50 / 0.05")
                .isEqualTo(410L);
        final List<Order> orders = connectors.get(0).orders();
        assertThat(orders).extracting(Order::instrument).containsExactly("AAPL", "AAPL", "MSFT", "MSFT");
        assertThat(orders).extracting(Order::limitPriceTicks).containsExactly(98L, 102L, 408L, 412L);
        assertThat(orders).allSatisfy(o -> assertThat(o.quantity()).isEqualTo(100L));
        assertThat(connectors.get(0).subscriptions().get(0).depth()).isEqualTo(3);
        assertThat(kernel.wakeupDelays()).containsExactly(250_000_000L);
    }

    @Test
    void valueAgentShouldBelieveEachInstrumentsOwnProcess() {
        final ValueAgent agent = (ValueAgent) build(scenario("")).get(1).agent();

        assertThat(agent.estimate(agent.indexOf("AAPL"))).isEqualTo(130.0);
        assertThat(agent.estimate(agent.indexOf("MSFT"))).as("18.50 / 0.05").isEqualTo(370.0);
        // Stationary spread, volatility / sqrt(2 * reversion), in ticks: 2 / 1 and (3 / 0.05) / 2.
        assertThat(agent.uncertainty(agent.indexOf("AAPL"))).isEqualTo(2.0);
        assertThat(agent.uncertainty(agent.indexOf("MSFT"))).isEqualTo(30.0);
    }

    @Test
    void noiseAgentsShouldBeDealtOneInstrumentEach() {
        final List<Member> members = build(scenario(""));

        assertThat(members.subList(4, 7)).extracting(m -> m.agent().instrument(0))
                .containsExactly("AAPL", "MSFT", "AAPL");

        final NoiseAgent marketNoise = (NoiseAgent) members.get(5).agent();
        final Order market = firstOrder(marketNoise, connectors.get(5));
        assertThat(market.instrument()).isEqualTo("MSFT");
        assertThat(market.type()).isEqualTo(OrderType.MARKET);
        assertThat(market.quantity()).isEqualTo(7L);

        final Order limit = firstOrder((NoiseAgent) members.get(7).agent(), connectors.get(7));
        assertThat(limit.type()).isEqualTo(OrderType.LIMIT);
        assertThat(limit.limitPriceTicks()).as("MSFT's starting price").isEqualTo(400L);
        assertThat(limit.side()).isIn(Side.BUY, Side.SELL);
    }

    @Test
    void aSeedShouldMakeEveryAgentsRandomChoicesRepeat() {
        final List<List<Long>> first = arrivalDelays(scenario(", seed: 7"));
        final List<List<Long>> again = arrivalDelays(scenario(", seed: 7"));
        final List<List<Long>> otherSeed = arrivalDelays(scenario(", seed: 8"));

        assertThat(again).isEqualTo(first);
        assertThat(otherSeed).isNotEqualTo(first);
        assertThat(first.get(1)).as("two agents of one population do not share a stream")
                .isNotEqualTo(first.get(2));
    }

    @Test
    void withoutASeedRandomChoicesShouldDifferFromRunToRun() {
        assertThat(arrivalDelays(scenario(""))).isNotEqualTo(arrivalDelays(scenario("")));
    }

    @Test
    void everyKindShouldKeepItsTimerWhenAWakeupThrows() {
        final List<Member> members = build(scenario(", seed: 7"));

        for (int i = 0; i < members.size(); i++) {
            final TradingAgent agent = members.get(i).agent();
            final FakeKernel kernel = new FakeKernel();
            AgentDriver.wireKernel(agent, kernel);
            if (agent instanceof ValueAgent value) {
                // A value trader acts only on an instrument it has observed, with a market to act on.
                value.onPrivateSignal(new PrivateSignal(1L, PrivateSignal.FUNDAMENTAL_OBSERVATION, "AAPL", 500.0));
            }
            if (agent instanceof MomentumAgent) {
                // A momentum trader acts only once its long window is full.
                for (int sample = 0; sample < 8; sample++) {
                    agent.onMarketData(Events.bookFor("MSFT",
                            new long[] {400 + sample, 500}, new long[] {402 + sample, 500}));
                    agent.onWakeup(new WakeupContext(kernel, 1L, "arrival"));
                }
            }
            if (!(agent instanceof MarketMakerAgent)) {
                // A taker needs a market to trade against. A maker with none posts its opening quotes.
                agent.onMarketData(Events.bookFor("AAPL", new long[] {99, 500}, new long[] {101, 500}));
                agent.onMarketData(Events.bookFor("MSFT", new long[] {420, 500}, new long[] {422, 500}));
            }
            final int scheduledBefore = kernel.wakeupDelays().size();
            connectors.get(i).breakSubmits();

            final String kind = agent.getClass().getSimpleName() + " " + members.get(i).population();
            assertThatThrownBy(() -> agent.onWakeup(new WakeupContext(kernel, 1L, "arrival")))
                    .as("%s: the bug surfaces, for the kernel to count", kind)
                    .isInstanceOf(IllegalStateException.class);
            assertThat(kernel.wakeupDelays()).as("%s: and the next wakeup is scheduled all the same", kind)
                    .hasSize(scheduledBefore + 1);
        }
    }

    // ---- relative parameters and windows (F-010) ---------------------------

    @Test
    void eachAgentShouldTradeItsOwnWindowOnEachInstrumentsOwnSettings() {
        final List<Member> members = build(ScenarioLoader.parse("relative", RELATIVE));

        assertThat(members.subList(1, 4)).extracting(m -> List.of(m.agent().instrument(0), m.agent().instrument(1)))
                .containsExactly(List.of("AAPL", "MSFT"), List.of("MSFT", "NVDA"), List.of("NVDA", "AAPL"));
        assertThat(members.subList(4, 6)).extracting(m -> m.agent().instrumentCount()).containsExactly(2, 2);
        final MarketMakerAgent maker = (MarketMakerAgent) members.get(0).agent();
        final FakeKernel kernel = new FakeKernel();
        AgentDriver.wireKernel(maker, kernel);

        maker.onStart(new StartContext(kernel));

        final List<Order> quotes = connectors.get(0).orders();
        assertThat(quotes).extracting(Order::limitPriceTicks).as("two basis points either side of each price")
                .containsExactly(19_996L, 20_004L, 39_992L, 40_008L, 9_998L, 10_002L);
        assertThat(quotes).extracting(Order::quantity).as("$20,000 of each")
                .containsExactly(100L, 100L, 50L, 50L, 200L, 200L);
    }

    @Test
    void aRelativeScenarioShouldRunAsTheSameWrittenOutInFullFromTheSameSeed() {
        final Scenario relative = ScenarioLoader.parse("relative", RELATIVE);
        final Scenario full = ScenarioLoader.parse("written out", WRITTEN_OUT);
        assertThat(relative).isEqualTo(full);

        final List<Object> run = drive(relative);
        assertThat(run).isEqualTo(drive(full));
        int sending = 0;
        for (int i = 0; i < run.size(); i += 2) {
            sending += ((List<?>) run.get(i)).isEmpty() ? 0 : 1;
        }
        assertThat(sending).as("the maker and takers of every kind sent orders, so there was something to compare")
                .isGreaterThanOrEqualTo(6);
    }

    // ---- helpers -----------------------------------------------------------

    /**
     * Run every agent of a scenario through the same events: start, a
     * book on every instrument, an observation for a value trader, then
     * a run of arrivals. What each one sent and when it asked to wake.
     */
    private List<Object> drive(final Scenario scenario) {
        final List<Member> members = build(scenario);
        final List<Object> record = new ArrayList<>();
        for (int i = 0; i < members.size(); i++) {
            final TradingAgent agent = members.get(i).agent();
            final FakeKernel kernel = new FakeKernel();
            AgentDriver.wireKernel(agent, kernel);
            agent.onStart(new StartContext(kernel));
            for (int round = 0; round < 6; round++) {
                for (int k = 0; k < agent.instrumentCount(); k++) {
                    final String instrument = agent.instrument(k);
                    final long mid = scenario.instrument(instrument).startingPriceTicks() + round * 7L;
                    agent.onMarketData(Events.bookFor(instrument, new long[] {mid - 3, 500},
                            new long[] {mid + 3, 500}));
                    if (agent instanceof ValueAgent value) {
                        value.onPrivateSignal(new PrivateSignal(1L, PrivateSignal.FUNDAMENTAL_OBSERVATION, instrument,
                                mid + 40.0));
                    }
                }
                if (agent instanceof LiquidityTakerAgent) {
                    agent.onWakeup(new WakeupContext(kernel, 1L, "arrival"));
                }
            }
            record.add(connectors.get(i).orders().stream()
                    .map(o -> List.of(o.instrument(), o.side(), o.limitPriceTicks(), o.quantity())).toList());
            record.add(kernel.wakeupDelays());
        }
        return record;
    }


    /** T-0087, AC-21: the RFQ kinds built from a scenario, with each instrument's settings and process. */
    @Test
    void shouldBuildRequestersAndDealersWithEachInstrumentsSettingsAndProcess() {
        final Scenario scenario = ScenarioLoader.parse("rfq", """
                schema_version: 1
                scenario: { id: rfq }
                instruments:
                  - { id: UST10Y, tick_size: 0.00390625, starting_price: 100, fundamental: { kappa: 0, sigma_s: 0.01 } }
                populations:
                  clients:
                    kind: RfqRequesterAgent
                    count: 1
                    instruments: ALL
                    parameters: { request_rate_hz: 1, order_size: 1000, max_position: 5000, max_cost_ticks: 3 }
                    private_signal: { sigma_n: 0, observation_rate_hz: 1 }
                  dealers:
                    kind: RfqDealerAgent
                    count: 2
                    instruments: ALL
                    parameters: { half_spread_ticks: 2, reference_size: 1000, inventory_limit: 10000 }
                    private_signal: { sigma_n: 0, observation_rate_hz: 1 }
                """);

        final List<Member> members = build(scenario);

        assertThat(members).hasSize(3);
        final RfqRequesterAgent client = (RfqRequesterAgent) members.get(0).agent();
        final RfqDealerAgent dealer = (RfqDealerAgent) members.get(1).agent();
        assertThat(members.get(2).agent()).isInstanceOf(RfqDealerAgent.class);
        // Each starts from the instrument's process: its mean, the starting price, 25,600 ticks.
        assertThat(client.estimate(0)).isEqualTo(25_600.0);
        dealer.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, "UST10Y", 25_600.0));
        assertThat(dealer.priceFor(0, Side.BUY, 1000L)).isEqualTo(25_602L);
    }

    /** T-0129, F-007 AC-22: a window and a short timeout build a requester that sends the window and chooses at it. */
    @Test
    void aRequesterWithAWindowAndATimeoutShorterThanQuoteWaitsDefaultIsBuiltAndChoosesAtTheWindow() {
        final Scenario scenario = ScenarioLoader.parse("rfq", """
                schema_version: 1
                scenario: { id: rfq }
                instruments:
                  - { id: UST10Y, tick_size: 0.00390625, starting_price: 100, fundamental: { kappa: 0, sigma_s: 0.01 } }
                populations:
                  clients:
                    kind: RfqRequesterAgent
                    count: 1
                    instruments: ALL
                    parameters: { request_rate_hz: 1, order_size: 1000, max_position: 5000, max_cost_ticks: 3,
                                  response_window: 800ms, request_timeout: 2s, status_wait: 1s }
                    private_signal: { sigma_n: 0, observation_rate_hz: 1 }
                """);

        final RfqRequesterAgent client = (RfqRequesterAgent) build(scenario).get(0).agent();
        final FakeKernel kernel = new FakeKernel();
        AgentDriver.wireKernel(client, kernel);
        client.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, "UST10Y", 25_600.0));
        client.onWakeup(new WakeupContext(kernel, 0L, RfqRequesterAgent.ARRIVAL_TAG));

        final List<FakeConnector.RfqSent> requests = connectors.get(0).rfq("R");
        assertThat(requests).hasSize(1);
        assertThat(((RfqRequest) requests.get(0).payload()).windowNanos()).isEqualTo(800_000_000L);
        assertThat(kernel.wakeupDelays().get(kernel.wakeupTags().indexOf(RfqRequesterAgent.CHOOSE_TAG)))
                .isEqualTo(800_000_000L);
    }
    /** T-0123, F-007 AC-21: a dealer population's cover and price weights reach its agents, each as given. */
    @Test
    void shouldGiveTheDealersTheirCoverAndPriceWeights() {
        final Scenario scenario = ScenarioLoader.parse("rfq", """
                schema_version: 1
                scenario: { id: rfq }
                instruments:
                  - { id: UST10Y, tick_size: 0.00390625, starting_price: 100, fundamental: { kappa: 0, sigma_s: 0.01 } }
                populations:
                  dealers:
                    kind: RfqDealerAgent
                    count: 1
                    instruments: ALL
                    parameters: { half_spread_ticks: 2, reference_size: 1000, inventory_limit: 10000,
                                  learning_rate: 0.05, cover_weight: 0.25, price_weight: 0.75 }
                    private_signal: { sigma_n: 0, observation_rate_hz: 1 }
                """);

        final RfqDealerAgent.Settings settings = ((RfqDealerAgent) build(scenario).get(0).agent()).settings();
        assertThat(settings.learningRate()).isEqualTo(0.05);
        assertThat(settings.coverWeight()).isEqualTo(0.25);
        assertThat(settings.priceWeight()).isEqualTo(0.75);
    }

    /** T-0122, F-005 AC-29: a requester's panel, drawn from the dealers by a stream of its own. */
    @Test
    void shouldDrawEachRequestersPanelFromTheDealersTheSameFromTheSameSeed() {
        final String yaml = """
                schema_version: 1
                scenario: { id: rfq, seed: 9 }
                instruments:
                  - { id: UST10Y, tick_size: 0.00390625, starting_price: 100, fundamental: { kappa: 0, sigma_s: 0.01 } }
                populations:
                  clients:
                    kind: RfqRequesterAgent
                    count: 2
                    instruments: ALL
                    parameters: { request_rate_hz: 1, order_size: 1000, max_position: 5000, max_cost_ticks: 3%s }
                    private_signal: { sigma_n: 0, observation_rate_hz: 1 }
                  dealers:
                    kind: RfqDealerAgent
                    count: 5
                    instruments: ALL
                    parameters: { half_spread_ticks: 2, reference_size: 1000, inventory_limit: 10000 }
                    private_signal: { sigma_n: 0, observation_rate_hz: 1 }
                """;
        final Scenario choosing = ScenarioLoader.parse("rfq", yaml.formatted(
                ", panel_size: 3, dealers_per_request_min: 1, dealers_per_request_max: 2"));
        final Scenario asking = ScenarioLoader.parse("rfq", yaml.formatted(""));
        final List<String> parties = List.of("C1", "C2", "D1", "D2", "D3", "D4", "D5");

        final RfqRequesterAgent first = (RfqRequesterAgent) buildWith(choosing, parties).get(0).agent();
        final RfqRequesterAgent again = (RfqRequesterAgent) buildWith(choosing, parties).get(0).agent();

        assertThat(first.panel().partyIds()).hasSize(3).doesNotHaveDuplicates().allMatch(id -> id.startsWith("D"));
        assertThat(again.panel().partyIds()).isEqualTo(first.panel().partyIds());
        assertThat(first.panel().concentration()).isZero();
        assertThat(first.panel().recordWeight()).isEqualTo(1.0);
        assertThat(((RfqRequesterAgent) build(asking).get(0).agent()).panel().partyIds()).isEmpty();
        // The panel draws nothing from the arrivals' stream: the same delays as a requester without one.
        assertThat(requesterDelays((RfqRequesterAgent) buildWith(choosing, parties).get(0).agent()))
                .isEqualTo(requesterDelays((RfqRequesterAgent) build(asking).get(0).agent()));
        assertThatThrownBy(() -> build(choosing)).as("a dealer without a party id")
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** T-0131, AC-21: each RFQ kind listens to the answers after a reconnect for its population's status_wait. */
    @Test
    void shouldGiveTheRfqKindsTheirStatusWait() {
        final Scenario scenario = ScenarioLoader.parse("rfq", """
                schema_version: 1
                scenario: { id: rfq }
                instruments:
                  - { id: UST10Y, tick_size: 0.00390625, starting_price: 100, fundamental: { kappa: 0, sigma_s: 0.01 } }
                populations:
                  clients:
                    kind: RfqRequesterAgent
                    count: 1
                    instruments: ALL
                    parameters: { request_rate_hz: 1, order_size: 1000, max_position: 5000, max_cost_ticks: 3,
                                  status_wait: 2s }
                    private_signal: { sigma_n: 0, observation_rate_hz: 1 }
                  dealers:
                    kind: RfqDealerAgent
                    count: 1
                    instruments: ALL
                    parameters: { half_spread_ticks: 2, reference_size: 1000, inventory_limit: 10000,
                                  status_wait: 3s }
                    private_signal: { sigma_n: 0, observation_rate_hz: 1 }
                """);
        final List<Member> members = build(scenario);
        final FakeKernel clientKernel = new FakeKernel();
        final FakeKernel dealerKernel = new FakeKernel();
        final RfqRequesterAgent client = (RfqRequesterAgent) members.get(0).agent();
        final RfqDealerAgent dealer = (RfqDealerAgent) members.get(1).agent();
        AgentDriver.wireKernel(client, clientKernel);
        AgentDriver.wireKernel(dealer, dealerKernel);
        client.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, "UST10Y", 25_600.0));
        dealer.onPrivateSignal(new PrivateSignal(0L, PrivateSignal.FUNDAMENTAL_OBSERVATION, "UST10Y", 25_600.0));
        client.onWakeup(new WakeupContext(clientKernel, 0L, RfqRequesterAgent.ARRIVAL_TAG));
        dealer.onRfq(new QuoteRequestEvent(0L, new QuoteReqId("R1"), "UST10Y", Side.BUY, 1000L, true, null));

        for (final TradingAgent agent : List.of(client, dealer)) {
            agent.onSessionState(new SessionStateEvent(0L, MarketConnectorState.DEGRADED.name()));
            agent.onSessionState(new SessionStateEvent(0L, MarketConnectorState.READY.name(), true));
        }

        assertThat(clientKernel.wakeupTags().get(clientKernel.wakeupTags().size() - 1))
                .isEqualTo(RfqRecovery.STATUS_TAG);
        assertThat(clientKernel.wakeupDelays().get(clientKernel.wakeupDelays().size() - 1))
                .isEqualTo(2_000_000_000L);
        assertThat(dealerKernel.wakeupTags().get(dealerKernel.wakeupTags().size() - 1))
                .isEqualTo(RfqRecovery.STATUS_TAG);
        assertThat(dealerKernel.wakeupDelays().get(dealerKernel.wakeupDelays().size() - 1))
                .isEqualTo(3_000_000_000L);
    }

    private static Scenario scenario(final String seedClause) {
        return ScenarioLoader.parse("test", String.format(SCENARIO, seedClause));
    }

    private List<Member> build(final Scenario scenario) {
        connectors.clear();
        return ScenarioAgents.build(scenario, (population, index) -> {
            final FakeConnector connector = new FakeConnector(population.name() + "-" + index);
            connectors.add(connector);
            return connector;
        });
    }

    private List<Member> buildWith(final Scenario scenario, final List<String> parties) {
        connectors.clear();
        return ScenarioAgents.build(scenario, (population, index) -> {
            final FakeConnector connector = new FakeConnector(population.name() + "-" + index);
            connectors.add(connector);
            return connector;
        }, new ArrayList<>(parties));
    }

    /** A requester's first arrivals' delays, with no estimate, so that it asks nothing. */
    private static List<Long> requesterDelays(final RfqRequesterAgent agent) {
        final FakeKernel kernel = new FakeKernel();
        AgentDriver.wireKernel(agent, kernel);
        agent.onStart(new StartContext(kernel));
        for (int i = 0; i < 4; i++) {
            agent.onWakeup(new WakeupContext(kernel, 1L, RfqRequesterAgent.ARRIVAL_TAG));
        }
        return kernel.wakeupDelays();
    }

    /** For each agent, the delays of its first few arrivals; empty for the maker, which has a fixed timer. */
    private List<List<Long>> arrivalDelays(final Scenario scenario) {
        final List<List<Long>> delays = new ArrayList<>();
        for (final Member member : build(scenario)) {
            final FakeKernel kernel = new FakeKernel();
            AgentDriver.wireKernel(member.agent(), kernel);
            if (member.agent() instanceof LiquidityTakerAgent taker) {
                for (int i = 0; i < 5; i++) {
                    taker.onWakeup(new WakeupContext(kernel, 1L, "arrival"));
                }
            }
            delays.add(kernel.wakeupDelays());
        }
        return delays;
    }

    private static Order firstOrder(final NoiseAgent agent, final FakeConnector connector) {
        final FakeKernel kernel = new FakeKernel();
        AgentDriver.wireKernel(agent, kernel);
        agent.onWakeup(new WakeupContext(kernel, 1L, "arrival"));
        return connector.orders().get(0);
    }
}

package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.PrivateSignal;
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

    // ---- helpers -----------------------------------------------------------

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

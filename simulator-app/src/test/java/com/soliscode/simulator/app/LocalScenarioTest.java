/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agents.core.MarketMakerAgent;
import com.soliscode.simulator.agents.core.TradingAgent;
import com.soliscode.simulator.agents.core.ValueAgent;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.ScenarioLoader;
import com.soliscode.simulator.config.ScenarioWriter;
import com.soliscode.simulator.controller.SimulationClock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link LocalScenario} (F-007): one call turns a loaded
 * scenario into its fundamental engine and its agents, and the agents
 * that are told the value can be subscribed to it.
 */
final class LocalScenarioTest {

    private static final String SCENARIO = """
            schema_version: 1
            scenario: { id: local, seed: 5 }
            instruments:
              - id: AAPL
                starting_price: 100
                fundamental: { r_bar: 130, kappa: 0.5, sigma_s: 1.0 }
              - id: MSFT
                starting_price: 400
                fundamental: { r_bar: 370, kappa: 0.5, sigma_s: 1.0 }
            populations:
              makers:
                kind: MarketMakerAgent
                count: 1
                instruments: ALL
                parameters: { half_spread_ticks: 2, quote_size: 100, inventory_limit: 1000 }
              value_traders:
                kind: ValueAgent
                count: 2
                instruments: ALL
                parameters: { threshold_ticks: 2, order_size: 40, max_position: 2000, wakeup_rate_hz: 10 }
                private_signal: { sigma_n: 2.0, observation_rate_hz: 5 }
            """;

    private final List<Runnable> scheduled = new ArrayList<>();
    private final List<AgentId> signalled = new ArrayList<>();
    private final List<Event> signals = new ArrayList<>();

    @Test
    void shouldAssembleTheEngineAndEveryAgentFromTheScenarioAlone() {
        final LocalScenario local = assemble();

        assertThat(local.scenario().id()).isEqualTo("local");
        assertThat(local.fundamentals().value("AAPL")).isEqualTo(100.0);
        assertThat(local.fundamentals().value("MSFT")).isEqualTo(400.0);
        assertThat(local.members()).hasSize(3);
        assertThat(local.agents("makers")).hasSize(1);
        assertThat(local.agents("value_traders")).extracting(a -> a.id().value())
                .containsExactly("value_traders-0", "value_traders-1");
        final MarketMakerAgent maker = local.agent("makers", 0, MarketMakerAgent.class);
        assertThat(maker.fairValue(1)).as("MSFT's own starting price").isEqualTo(400L);
        final ValueAgent value = local.agent("value_traders", 1, ValueAgent.class);
        assertThat(value.estimate(1)).as("MSFT's own mean").isEqualTo(370.0);
        assertThatThrownBy(() -> local.agents("nobody")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldStartObservationsForTheAgentsThatAreToldTheValue() {
        final LocalScenario local = assemble();

        assertThat(local.startObservations("makers")).isZero();
        assertThat(local.startObservations()).as("two agents, two instruments each").isEqualTo(4);
        assertThat(scheduled).hasSize(4);
        scheduled.get(0).run();

        assertThat(signalled).containsExactly(new AgentId("value_traders-0"));
        assertThat(signals.get(0)).isInstanceOf(PrivateSignal.class);
        final TradingAgent first = local.agents("value_traders").get(0);
        assertThat(first.id()).isEqualTo(signalled.get(0));
    }

    @Test
    void eachValueTraderShouldObserveOnlyItsOwnWindowAndARelativeScenarioShouldObserveAsWrittenOut() {
        final String relative = """
                schema_version: 1
                scenario: { id: windows, seed: 3 }
                instruments:
                  - { id: AAA, tick_size: 0.01, starting_price: 200, fundamental: { kappa: 0.5, sigma_s_bps: 1 } }
                  - { id: BBB, tick_size: 0.01, starting_price: 50, fundamental: { kappa: 0.5, sigma_s_bps: 4 } }
                  - { id: CCC, tick_size: 0.01, starting_price: 10, fundamental: { kappa: 0.5, sigma_s_bps: 20 } }
                populations:
                  value_traders:
                    kind: ValueAgent
                    count: 3
                    instruments: ALL
                    instruments_per_agent: 2
                    parameters: { threshold_bps: 5, order_size: 10, max_position: 100, wakeup_rate_hz: 1 }
                    private_signal: { sigma_n_bps: 10, observation_rate_hz: 2 }
                """;
        final Scenario scenario = ScenarioLoader.parse("relative", relative);
        final Scenario writtenOut = ScenarioLoader.parse("written", ScenarioWriter.write(scenario));
        assertThat(writtenOut).isEqualTo(scenario);

        final List<Event> first = observe(scenario);
        final List<AgentId> firstTargets = List.copyOf(signalled);
        final List<Event> second = observe(writtenOut);

        assertThat(second).isEqualTo(first).hasSize(60);
        assertThat(signalled).isEqualTo(firstTargets);
        for (int i = 0; i < first.size(); i++) {
            final String instrument = ((PrivateSignal) first.get(i)).instrument();
            final int agent = Integer.parseInt(firstTargets.get(i).value().substring("value_traders-".length()));
            assertThat(scenario.population("value_traders").instrumentsOf(agent))
                    .as("agent %d observes only its own instruments", agent).contains(instrument);
        }
    }

    /** Assemble, start every observation, and run the first sixty, recording what was delivered. */
    private List<Event> observe(final Scenario scenario) {
        scheduled.clear();
        signalled.clear();
        signals.clear();
        final List<Runnable> queue = scheduled;
        final SimulationClock clock = new SimulationClock() {
            @Override
            public long currentTime() {
                return 0L;
            }

            @Override
            public void scheduleAt(final long whenNanos, final Runnable task) {
                queue.add(task);
            }
        };
        final LocalScenario local = LocalScenario.assemble(scenario, clock,
                (target, event) -> {
                    signalled.add(target);
                    signals.add(event);
                },
                (population, index) -> new StubConnector(population.name() + "-" + index));
        assertThat(local.startObservations()).as("three agents, two instruments each").isEqualTo(6);
        for (int i = 0; signals.size() < 60; i++) {
            queue.get(i).run();
        }
        return List.copyOf(signals);
    }

    private LocalScenario assemble() {
        final SimulationClock clock = new SimulationClock() {
            @Override
            public long currentTime() {
                return 0L;
            }

            @Override
            public void scheduleAt(final long whenNanos, final Runnable task) {
                scheduled.add(task);
            }
        };
        return LocalScenario.assemble(ScenarioLoader.parse("test", SCENARIO), clock,
                (target, event) -> {
                    signalled.add(target);
                    signals.add(event);
                },
                (population, index) -> new StubConnector(population.name() + "-" + index));
    }

    /** A connector that is never used to send: assembling starts nothing. */
    private record StubConnector(String name) implements MarketConnector {

        @Override
        public void connect() { }

        @Override
        public void disconnect() { }

        @Override
        public ClOrdId submit(final Order order) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ClOrdId cancel(final CancelRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ClOrdId replace(final ReplaceRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void subscribe(final MarketDataSubscriptionRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public QuoteReqId requestQuote(final RfqRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ClOrdId acceptQuote(final QuoteAcceptance acceptance) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void passQuote(final QuoteId quote, final String instrument) {
            throw new UnsupportedOperationException();
        }

        @Override
        public QuoteId sendQuote(final DealerQuote quote) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void withdrawQuote(final QuoteReqId request, final QuoteId quote, final String instrument) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void declineRequest(final QuoteReqId request, final String instrument) {
            throw new UnsupportedOperationException();
        }

        @Override
        public QuoteStatusReqId requestQuoteStatus(final String instrument) {
            throw new UnsupportedOperationException();
        }

        @Override
        public MarketConnectorState state() {
            return MarketConnectorState.READY;
        }

        @Override
        public AgentId agentId() {
            return new AgentId(name);
        }
    }
}

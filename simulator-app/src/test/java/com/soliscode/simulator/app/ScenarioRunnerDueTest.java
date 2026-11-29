/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agents.core.TradingAgent;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a run waits for before it logs a stopped agent's sessions out
 * ({@link ScenarioRunner#dueOf}, F-008 R-07): the answers to the RFQ
 * messages the agent is owed one for, beside its orders' final reports
 * (T-0087). The wait itself is {@code ScenarioRunnerTest}'s.
 */
final class ScenarioRunnerDueTest {

    @Test
    void theRfqAnswersAStoppedAgentIsOwedAreWaitedFor() {
        final List<ClOrdId> owed = List.of(new ClOrdId("ACCEPTANCE-1"), new ClOrdId("QUOTE-7"));
        final TradingAgent agent = new TradingAgent(new AgentId("A"), new Unused(), List.of("UST10Y")) {
            @Override
            public List<ClOrdId> rfqAnswersDue() {
                return owed;
            }
        };

        assertThat(ScenarioRunner.dueOf(agent)).containsExactlyElementsOf(owed);
    }

    @Test
    void anAgentOwedNothingIsNotWaitedFor() {
        final TradingAgent agent = new TradingAgent(new AgentId("A"), new Unused(), List.of("UST10Y")) { };

        assertThat(ScenarioRunner.dueOf(agent)).isEmpty();
    }

    /** A connector that is never used. */
    private static final class Unused implements MarketConnector {

        @Override
        public void connect() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void disconnect() {
            throw new UnsupportedOperationException();
        }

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
            return new AgentId("A");
        }
    }
}

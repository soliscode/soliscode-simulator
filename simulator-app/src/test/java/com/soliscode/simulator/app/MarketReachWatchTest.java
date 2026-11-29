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
import com.soliscode.simulator.kernel.WallClockPacer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Unit tests for {@link MarketReachWatch}, on a wall clock the test moves. */
final class MarketReachWatchTest {

    private static final long SECOND = 1_000_000_000L;

    private final Clock clock = new Clock();
    private final Connector first = new Connector();
    private final Connector second = new Connector();
    private final MarketReachWatch watch = new MarketReachWatch(() -> List.of(first, second), 10 * SECOND, clock);

    @Test
    void oneConnectorReadyShouldBeEnough() {
        first.state = MarketConnectorState.DEGRADED;
        clock.now = 60 * SECOND;

        assertThat(watch.check()).isNull();
    }

    @Test
    void noneReadyShouldBeAllowedUpToTheLimitAndNoLonger() {
        assertThat(watch.check()).as("both ready at 0 s").isNull();
        first.state = MarketConnectorState.DEGRADED;
        second.state = MarketConnectorState.CONNECTING;
        clock.now = 10 * SECOND;
        assertThat(watch.check()).as("exactly the limit").isNull();

        clock.now = 11 * SECOND;
        assertThat(watch.check()).isEqualTo("no agent has held its sessions with the market for more than 10 s "
                + "(deployment.market.unreachable_limit): the market is not answering");
    }

    @Test
    void aConnectorReadyAgainShouldStartTheCountAfresh() {
        first.state = MarketConnectorState.DEGRADED;
        second.state = MarketConnectorState.FAILED;
        clock.now = 8 * SECOND;
        assertThat(watch.check()).isNull();

        first.state = MarketConnectorState.READY;
        clock.now = 9 * SECOND;
        assertThat(watch.check()).isNull();

        first.state = MarketConnectorState.DEGRADED;
        clock.now = 19 * SECOND;
        assertThat(watch.check()).as("10 s since one was last seen ready").isNull();
        clock.now = 20 * SECOND;
        assertThat(watch.check()).isNotNull();
    }

    @Test
    void aLimitOfPartOfASecondShouldBeGivenInMilliseconds() {
        final MarketReachWatch quick = new MarketReachWatch(() -> List.of(first), 1_500_000_000L, clock);
        first.state = MarketConnectorState.DEGRADED;
        clock.now = 2 * SECOND;

        assertThat(quick.check()).startsWith("no agent has held its sessions with the market for more than 1500 ms ");
    }

    @Test
    void theLimitMustBePositive() {
        assertThatThrownBy(() -> new MarketReachWatch(List::of, 0L, clock))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static final class Clock implements WallClockPacer.WallClock {

        private long now;

        @Override
        public long nanoTime() {
            return now;
        }

        @Override
        public void parkNanos(final long nanos) {
            now += nanos;
        }
    }

    private static final class Connector implements MarketConnector {

        private MarketConnectorState state = MarketConnectorState.READY;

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
        public void subscribe(final MarketDataSubscriptionRequest request) { }

        @Override
        public MarketConnectorState state() {
            return state;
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
        public AgentId agentId() {
            return new AgentId("A");
        }
    }
}

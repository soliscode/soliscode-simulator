/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.BootstrapConfig;
import com.soliscode.simulator.connector.ArtioMarketConnector;
import com.soliscode.simulator.connector.ReconnectPolicy;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Order-entry sequence numbers against the market (T-0082, F-003 R-20).
 * A reconnect continues the session's numbers, so a report the market
 * made while the session was down reaches the agent, once. And a Logon
 * with {@code ResetSeqNumFlag=Y} from the market mid-run, as at its end
 * of day, is answered as FIX requires and the run goes on.
 */
final class SequenceNumbersSmokeTest {

    /// Long enough that the counterparty's order trades before the reconnect.
    private static final long BACKOFF_MS = 2_000L;
    private static final ReconnectPolicy POLICY = new ReconnectPolicy(
            TimeUnit.MILLISECONDS.toNanos(BACKOFF_MS), TimeUnit.MILLISECONDS.toNanos(BACKOFF_MS), 5);
    private static final long QUANTITY = 100L;
    /// Nothing else quotes in these tests, so a buy at this price rests until the test sells to it.
    private static final long PRICE_TICKS = 50L;
    private static final String OE_COMP_ID = TopologyAFixture.AGENT1_ID + ".OE";
    /// The cut, and a clock that starts 10 s before it: the market's end of day comes mid-run.
    private static final String[] CUT_SOON = {
        "--market.eod.trigger=ADMIN_CUT",
        "--market.eod.admin-cut-time=12:00",
        "--market.eod.admin-cut-check-interval-ms=250",
        "--market.clock.start=2026-01-05T11:59:50Z",
    };
    private static final long CUT_WITHIN_SECONDS = 60L;

    @Nullable private TopologyAFixture fixture;

    @AfterEach
    void stop() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    void aFillMadeWhileTheOrderEntrySessionWasDownShouldReachTheAgentOnceItReconnects() {
        final TopologyAFixture f = TopologyAFixture.start(BootstrapConfig.defaults().withReconnectPolicy(POLICY));
        fixture = f;
        final ArtioMarketConnector maker = f.connector1();
        final Recorder agent = new Recorder(new AgentId(TopologyAFixture.AGENT1_ID));
        final Recorder counterparty = new Recorder(new AgentId(TopologyAFixture.AGENT2_ID));
        f.register(agent);
        f.register(counterparty);

        final ClOrdId resting = maker.submit(order(Side.BUY, TimeInForce.DAY));
        Awaitility.await("the buy rests").atMost(15, TimeUnit.SECONDS).pollInterval(20, TimeUnit.MILLISECONDS)
                .until(() -> agent.reports(resting, ExecType.NEW) == 1);
        final int numberedBeforeDrop = f.marketLastSentSeqNum(OE_COMP_ID);

        assertThat(f.dropSessionFromMarket(OE_COMP_ID)).as("the market had the session to drop").isTrue();
        Awaitility.await("the connector sees the drop").atMost(5, TimeUnit.SECONDS)
                .pollInterval(10, TimeUnit.MILLISECONDS).until(() -> maker.state() == MarketConnectorState.DEGRADED);

        // While the agent is away, the counterparty sells to its buy.
        f.connector2().submit(order(Side.SELL, TimeInForce.IMMEDIATE_OR_CANCEL));
        Awaitility.await("the counterparty's sell trades").atMost(5, TimeUnit.SECONDS)
                .pollInterval(10, TimeUnit.MILLISECONDS).until(() -> counterparty.filled() == QUANTITY);
        assertThat(maker.state()).as("the trade was made while the agent's session was down")
                .isEqualTo(MarketConnectorState.DEGRADED);
        assertThat(agent.reports(resting, ExecType.TRADE)).as("not yet told").isZero();

        Awaitility.await("the connector reconnects").atMost(BACKOFF_MS + 15_000L, TimeUnit.MILLISECONDS)
                .pollInterval(10, TimeUnit.MILLISECONDS).until(() -> maker.state() == MarketConnectorState.READY);
        Awaitility.await("the fill made while it was away reaches the agent").atMost(10, TimeUnit.SECONDS)
                .pollInterval(20, TimeUnit.MILLISECONDS).until(() -> agent.filled() == QUANTITY);

        assertThat(agent.reports(resting, ExecType.TRADE)).as("the fill, once").isEqualTo(1);
        assertThat(agent.reports(resting, ExecType.NEW)).as("the acknowledgement, not again").isEqualTo(1);
        assertThat(f.marketLastSentSeqNum(OE_COMP_ID)).as("the market's numbers carried on across the logon")
                .isGreaterThan(numberedBeforeDrop);
        assertThat(f.inboundDecodeFailures()).isZero();
    }

    @Test
    void aResetLogonFromTheMarketAtItsEndOfDayShouldBeAnsweredAndTheRunGoOn() {
        final TopologyAFixture f = TopologyAFixture.start(CUT_SOON);
        fixture = f;
        final ArtioMarketConnector connector = f.connector1();
        final Recorder agent = new Recorder(new AgentId(TopologyAFixture.AGENT1_ID));
        f.register(agent);

        // Numbers well past 1 before the cut, so that a reset shows.
        final ClOrdId before = connector.submit(order(Side.BUY, TimeInForce.GOOD_TILL_CANCEL));
        Awaitility.await("an order before the cut is acknowledged").atMost(15, TimeUnit.SECONDS)
                .pollInterval(20, TimeUnit.MILLISECONDS).until(() -> agent.reports(before, ExecType.NEW) == 1);
        final int numberedBeforeCut = f.marketLastSentSeqNum(OE_COMP_ID);

        Awaitility.await("the market starts the session's numbers again at its end of day")
                .atMost(CUT_WITHIN_SECONDS, TimeUnit.SECONDS).pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> {
                    final int numbered = f.marketLastSentSeqNum(OE_COMP_ID);
                    return numbered >= 1 && numbered < numberedBeforeCut;
                });

        final ClOrdId after = connector.submit(order(Side.BUY, TimeInForce.GOOD_TILL_CANCEL));
        Awaitility.await("an order after the cut is acknowledged").atMost(15, TimeUnit.SECONDS)
                .pollInterval(20, TimeUnit.MILLISECONDS).until(() -> agent.reports(after, ExecType.NEW) == 1);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(agent.states()).as("the session was never lost").doesNotContain(
                MarketConnectorState.DEGRADED.name(), MarketConnectorState.FAILED.name());
        assertThat(f.inboundDecodeFailures()).isZero();
    }

    private static Order order(final Side side, final TimeInForce timeInForce) {
        return new Order(TopologyAFixture.INSTRUMENT, side, OrderType.LIMIT, timeInForce, QUANTITY, PRICE_TICKS,
                null);
    }

    /** Records each execution report and connector state it is given. */
    private static final class Recorder extends Agent {

        private final List<ExecutionReportEvent> reports = new CopyOnWriteArrayList<>();
        private final List<String> states = new CopyOnWriteArrayList<>();

        Recorder(final AgentId idArg) {
            super(idArg);
        }

        @Override
        public void onExecutionReport(final ExecutionReportEvent e) {
            reports.add(e);
        }

        @Override
        public void onSessionState(final SessionStateEvent e) {
            states.add(e.newState());
        }

        long reports(final ClOrdId order, final ExecType type) {
            return reports.stream().filter(r -> r.clOrdId().equals(order) && r.execType() == type).count();
        }

        long filled() {
            return reports.stream().filter(r -> r.execType() == ExecType.TRADE).mapToLong(ExecutionReportEvent::lastQty)
                    .sum();
        }

        List<String> states() {
            return List.copyOf(states);
        }
    }
}

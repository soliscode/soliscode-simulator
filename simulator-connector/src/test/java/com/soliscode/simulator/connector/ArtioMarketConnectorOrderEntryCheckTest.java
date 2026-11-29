/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The check of order entry after each logon (F-003 R-18, T-0076): the
 * connector is not {@code READY} until the market has answered an
 * order it sends for a symbol no market lists, sends another when one
 * goes unanswered, gives the session up when the checks run out, and
 * never delivers the answers to the agent.
 */
final class ArtioMarketConnectorOrderEntryCheckTest {

    private static final AgentId AGENT = new AgentId("AGENT01");
    private static final long TIMEOUT_NANOS = 500_000_000L;
    private static final int MAX_SENDS = 3;

    private StubSessionSender oe;
    private StubSessionSender md;
    private CapturingMailboxSink mailbox;
    private DeterministicScheduler timer;
    private ArtioMarketConnector connector;

    @BeforeEach
    void setUp() {
        oe = new StubSessionSender("AGENT01.OE");
        md = new StubSessionSender("AGENT01.MD");
        mailbox = new CapturingMailboxSink();
        timer = new DeterministicScheduler();
        connector = new ArtioMarketConnector(AGENT, new FakeKernelHandle(1_000L), mailbox, oe, md);
        connector.setOrderEntryConfirmation(timer, new OrderEntryConfirmPolicy(TIMEOUT_NANOS, MAX_SENDS));
    }

    @Test
    void shouldNotBeReadyUntilTheCheckIsAnswered() {
        logOnBoth();

        final FixOutboundMessage.NewOrder check = onlyCheck();
        assertThat(check.instrument()).isEqualTo(ArtioMarketConnector.CHECK_SYMBOL);
        assertThat(check.quantity()).isEqualTo(1L);
        assertThat(check.tif()).isEqualTo(TimeInForce.IMMEDIATE_OR_CANCEL);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.CONNECTING);

        connector.onExecutionReport(rejectOf(check.clOrdId()));

        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(mailbox.countOf(ExecutionReportEvent.class)).as("the check's answer is not the agent's").isZero();
    }

    @Test
    void shouldSendAnotherCheckWhenOneGoesUnanswered() {
        logOnBoth();
        final ClOrdId first = onlyCheck().clOrdId();

        timer.fireNext();

        final List<FixOutboundMessage.NewOrder> checks = checks();
        assertThat(checks).hasSize(2);
        assertThat(checks.get(1).clOrdId()).isNotEqualTo(first);
        assertThat(connector.orderEntryChecksSentAgain()).isEqualTo(1L);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.CONNECTING);

        // The first was only slow: its answer confirms, and the second's, late, reaches nobody.
        connector.onExecutionReport(rejectOf(first));
        connector.onExecutionReport(rejectOf(checks.get(1).clOrdId()));
        timer.fireAll();

        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(checks()).as("no check after the answer").hasSize(2);
        assertThat(mailbox.countOf(ExecutionReportEvent.class)).isZero();
    }

    @Test
    void shouldDropTheSessionWhenNoCheckIsAnswered() {
        logOnBoth();

        timer.fireAll();

        assertThat(checks()).hasSize(MAX_SENDS);
        assertThat(oe.disconnectRequests()).as("order entry given up for the reconnect cycle").isEqualTo(1);
        assertThat(md.disconnectRequests()).isZero();
        assertThat(connector.state()).isNotEqualTo(MarketConnectorState.READY);
    }

    @Test
    void shouldCheckAgainAfterAReconnectAndDeliverTheAgentsOwnReports() {
        logOnBoth();
        connector.onExecutionReport(rejectOf(onlyCheck().clOrdId()));
        final ClOrdId own = connector.submit(new Order("AAPL", Side.BUY, OrderType.LIMIT, TimeInForce.DAY,
                100L, 50L, null));

        oe.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);
        oe.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);

        assertThat(connector.state()).as("not READY on the logon alone").isEqualTo(MarketConnectorState.DEGRADED);
        final List<FixOutboundMessage.NewOrder> checks = checks();
        assertThat(checks).hasSize(2);
        connector.onExecutionReport(new ExecutionReportEvent(1L, own, null, "AAPL", Side.BUY, ExecType.NEW,
                100L, 0L, 0L, 0L, null));
        connector.onExecutionReport(rejectOf(checks.get(1).clOrdId()));

        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(mailbox.entries()).filteredOn(e -> e.event() instanceof ExecutionReportEvent)
                .extracting(e -> ((ExecutionReportEvent) e.event()).clOrdId()).containsExactly(own);
    }

    @Test
    void shouldForgetAnUnansweredCheckWhenTheSessionDrops() {
        logOnBoth();
        oe.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);

        timer.fireAll();

        assertThat(checks()).as("nothing sent on a session that is down").hasSize(1);
        assertThat(oe.disconnectRequests()).isZero();
    }

    @Test
    void shouldCheckTheOneSessionInSharedMode() {
        final StubSessionSender shared = new StubSessionSender("AGENT01");
        final ArtioMarketConnector sharedConnector =
                new ArtioMarketConnector(AGENT, new FakeKernelHandle(1_000L), mailbox, shared);
        sharedConnector.setOrderEntryConfirmation(timer, new OrderEntryConfirmPolicy(TIMEOUT_NANOS, MAX_SENDS));
        sharedConnector.connect();
        shared.setLoggedOn(true);
        sharedConnector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        sharedConnector.onSessionStateChange(SessionRole.MARKET_DATA, true);

        assertThat(sharedConnector.state()).isEqualTo(MarketConnectorState.CONNECTING);
        final List<FixOutboundMessage> sent = shared.sent();
        assertThat(sent).hasSize(1);
        sharedConnector.onExecutionReport(rejectOf(((FixOutboundMessage.NewOrder) sent.get(0)).clOrdId()));
        assertThat(sharedConnector.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void shouldBeReadyAtLogonWithoutTheCheck() {
        final ArtioMarketConnector unchecked = new ArtioMarketConnector(AGENT, new FakeKernelHandle(1_000L),
                mailbox, oe, md);
        unchecked.connect();
        oe.setLoggedOn(true);
        md.setLoggedOn(true);
        unchecked.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        unchecked.onSessionStateChange(SessionRole.MARKET_DATA, true);

        assertThat(unchecked.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(oe.sent()).isEmpty();
    }

    private void logOnBoth() {
        connector.connect();
        oe.setLoggedOn(true);
        md.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
    }

    private List<FixOutboundMessage.NewOrder> checks() {
        return oe.sent().stream()
                .filter(FixOutboundMessage.NewOrder.class::isInstance)
                .map(FixOutboundMessage.NewOrder.class::cast)
                .filter(order -> order.instrument().equals(ArtioMarketConnector.CHECK_SYMBOL))
                .toList();
    }

    private FixOutboundMessage.NewOrder onlyCheck() {
        final List<FixOutboundMessage.NewOrder> checks = checks();
        assertThat(checks).hasSize(1);
        return checks.get(0);
    }

    private static ExecutionReportEvent rejectOf(final ClOrdId id) {
        return new ExecutionReportEvent(1L, id, null, ArtioMarketConnector.CHECK_SYMBOL, Side.BUY,
                ExecType.REJECTED, 0L, 0L, 0L, 0L, "Unknown symbol");
    }
}

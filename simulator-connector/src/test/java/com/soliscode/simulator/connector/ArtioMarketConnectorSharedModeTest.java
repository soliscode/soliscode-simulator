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
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.SessionMode;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests {@link ArtioMarketConnector} in {@link SessionMode#SHARED} mode.
 * Verifies that a single {@link SessionSender} carries both order-entry
 * and market-data traffic; the state machine derives from the single
 * session's logon state; disconnect calls the shared sender exactly once.
 */
final class ArtioMarketConnectorSharedModeTest {

    private static final AgentId AGENT = new AgentId("AGENT01");

    private StubSessionSender shared;
    private CapturingMailboxSink mailbox;
    private FakeKernelHandle kernel;
    private ArtioMarketConnector connector;

    @BeforeEach
    void setUp() {
        shared = new StubSessionSender("AGENT01.COMBINED");
        mailbox = new CapturingMailboxSink();
        kernel = new FakeKernelHandle(1_000L);
        connector = new ArtioMarketConnector(AGENT, kernel, mailbox, shared);
    }

    @Test
    void shouldReportSharedMode() {
        assertThat(connector.mode()).isEqualTo(SessionMode.SHARED);
    }

    @Test
    void shouldTransitionToReadyWhenSingleSessionLogsOn() {
        connector.connect();
        assertThat(connector.state()).isEqualTo(MarketConnectorState.CONNECTING);

        shared.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);

        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void shouldRouteAllOutboundToTheSingleSession() {
        bringToReady();

        final Order o = new Order("AAPL", Side.BUY, OrderType.LIMIT, TimeInForce.DAY,
                100, 19000, null);
        final ClOrdId orderId = connector.submit(o);
        final ClOrdId cancelId = connector.cancel(
                new com.soliscode.simulator.agent.api.CancelRequest(orderId, "AAPL", Side.BUY, 100));
        connector.subscribe(new MarketDataSubscriptionRequest(
                List.of("AAPL"), 0, true, true));

        // Four messages, all on the same session: the subscription's status request too (T-0088).
        assertThat(shared.sent()).hasSize(4);
        assertThat(shared.sent().get(0)).isInstanceOf(FixOutboundMessage.NewOrder.class);
        assertThat(shared.sent().get(1)).isInstanceOf(FixOutboundMessage.OrderCancel.class);
        assertThat(shared.sent().get(2)).isInstanceOf(FixOutboundMessage.MarketDataRequest.class);
        assertThat(shared.sent().get(3)).isInstanceOf(FixOutboundMessage.SecurityStatusRequest.class);
        assertThat(cancelId).isNotEqualTo(orderId);
    }

    @Test
    void shouldDisconnectSharedSessionExactlyOnce() {
        bringToReady();

        connector.disconnect();

        // Even though the connector internally holds two refs (OE+MD)
        // pointing at the same session, the disconnect path must
        // de-duplicate.
        assertThat(shared.logoutRequests()).as("one Logout on the one session").isEqualTo(1);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.STOPPING);
    }

    @Test
    void shouldTransitionToStoppedWhenSharedSessionDrops() {
        bringToReady();
        connector.disconnect();
        // Session drops as a result of the disconnect request.
        shared.setLoggedOn(false);
        // The transport adapter notifies both roles in shared mode (one
        // per FIX session-state callback Artio fires); the connector
        // observes the down signal via either role and derives STOPPED.
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, false);

        assertThat(connector.state()).isEqualTo(MarketConnectorState.STOPPED);
    }

    @Test
    void shouldDegradeWhenSharedSessionDropsUnexpectedly() {
        bringToReady();
        shared.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);

        // Single session down → DEGRADED (no second session to remain READY against).
        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);
    }

    private void bringToReady() {
        connector.connect();
        shared.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }
}

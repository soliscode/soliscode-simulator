/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ConnectorNotReadyException;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link ArtioMarketConnector}. Validates F-003 AC-01..AC-10
 * for the connector's state machine, outbound encoding, and inbound
 * dispatch. Uses {@link StubSessionSender} / {@link CapturingMailboxSink}
 * / {@link FakeKernelHandle} to isolate the connector from Artio + kernel
 * runtimes.
 */
final class ArtioMarketConnectorTest {

    private static final AgentId AGENT = new AgentId("AGENT01");

    private StubSessionSender oe;
    private StubSessionSender md;
    private CapturingMailboxSink mailbox;
    private FakeKernelHandle kernel;
    private ArtioMarketConnector connector;

    @BeforeEach
    void setUp() {
        oe = new StubSessionSender("AGENT01.OE");
        md = new StubSessionSender("AGENT01.MD");
        mailbox = new CapturingMailboxSink();
        kernel = new FakeKernelHandle(1_000L);
        connector = new ArtioMarketConnector(AGENT, kernel, mailbox, oe, md);
    }

    @Test
    void shouldStartInNewState() {
        assertThat(connector.state()).isEqualTo(MarketConnectorState.NEW);
    }

    @Test
    void shouldTransitionToConnectingWhenConnectCalled() {
        connector.connect();
        assertThat(connector.state()).isEqualTo(MarketConnectorState.CONNECTING);
        assertThat(mailbox.countOf(SessionStateEvent.class)).isEqualTo(1);
    }

    @Test
    void shouldTransitionToReadyWhenBothSessionsLoggedOn() {
        connector.connect();

        // OE logs on first. State should still be CONNECTING because MD is down.
        oe.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.CONNECTING);

        // MD then logs on. State should advance to READY.
        md.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void shouldAllowSubmitWhenReady() {
        bringConnectorToReady();
        final Order order = new Order("AAPL", Side.BUY, OrderType.LIMIT, TimeInForce.DAY,
                100, 19000, null);

        final ClOrdId id = connector.submit(order);

        assertThat(id.value()).matches("[0-9]{18}");
        assertThat(oe.sent()).hasSize(1);
        assertThat(oe.sent().get(0)).isInstanceOf(FixOutboundMessage.NewOrder.class);
        final FixOutboundMessage.NewOrder no = (FixOutboundMessage.NewOrder) oe.sent().get(0);
        assertThat(no.instrument()).isEqualTo("AAPL");
        assertThat(no.side()).isEqualTo(Side.BUY);
        assertThat(no.quantity()).isEqualTo(100);
        assertThat(no.limitPriceTicks()).isEqualTo(19000);
    }

    @Test
    void shouldRejectSubmitWhenNotReady() {
        // state is NEW
        final Order order = new Order("AAPL", Side.BUY, OrderType.LIMIT, TimeInForce.DAY,
                100, 19000, null);

        assertThatThrownBy(() -> connector.submit(order))
                .isInstanceOf(ConnectorNotReadyException.class);
    }

    @Test
    void shouldRejectSubmitWhenDegraded() {
        bringConnectorToReady();

        // OE session drops
        oe.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);

        final Order order = new Order("AAPL", Side.BUY, OrderType.LIMIT, TimeInForce.DAY,
                100, 19000, null);
        assertThatThrownBy(() -> connector.submit(order))
                .isInstanceOf(ConnectorNotReadyException.class);
    }

    @Test
    void shouldRestoreReadyWhenSessionRelogins() {
        bringConnectorToReady();
        oe.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);

        oe.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);

        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void shouldGenerateUniqueClOrdIdsAcrossSubmits() {
        bringConnectorToReady();
        final Order o = new Order("MSFT", Side.SELL, OrderType.MARKET, TimeInForce.IMMEDIATE_OR_CANCEL,
                50, 0, null);

        final ClOrdId a = connector.submit(o);
        final ClOrdId b = connector.submit(o);
        final ClOrdId c = connector.submit(o);

        assertThat(List.of(a, b, c)).doesNotHaveDuplicates();
    }

    @Test
    void shouldRouteCancelOnOrderEntrySession() {
        bringConnectorToReady();
        final CancelRequest req = new CancelRequest(new ClOrdId("AGENT01-1"), "AAPL", Side.BUY, 100);

        final ClOrdId cancelId = connector.cancel(req);

        assertThat(cancelId).isNotNull();
        assertThat(oe.sent()).hasSize(1);
        assertThat(oe.sent().get(0)).isInstanceOf(FixOutboundMessage.OrderCancel.class);
        // md session received nothing
        assertThat(md.sent()).isEmpty();
    }

    @Test
    void shouldRouteSubscribeOnMarketDataSession() {
        bringConnectorToReady();
        final MarketDataSubscriptionRequest req = new MarketDataSubscriptionRequest(
                List.of("AAPL", "MSFT"), 10, true, true);

        connector.subscribe(req);

        // One FIX request per instrument, each under its own MDReqID.
        assertThat(md.sent()).hasSize(2);
        assertThat(md.sent()).allSatisfy(m -> assertThat(m).isInstanceOf(FixOutboundMessage.MarketDataRequest.class));
        final FixOutboundMessage.MarketDataRequest first =
                (FixOutboundMessage.MarketDataRequest) md.sent().get(0);
        final FixOutboundMessage.MarketDataRequest second =
                (FixOutboundMessage.MarketDataRequest) md.sent().get(1);
        assertThat(first.instruments()).containsExactly("AAPL");
        assertThat(second.instruments()).containsExactly("MSFT");
        assertThat(second.mdReqId()).isNotEqualTo(first.mdReqId());
        for (final FixOutboundMessage.MarketDataRequest mdr : List.of(first, second)) {
            assertThat(mdr.depth()).isEqualTo(10);
            assertThat(mdr.includeTrades()).isTrue();
            assertThat(mdr.incremental()).isTrue();
            assertThat(mdr.subscriptionType())
                    .isEqualTo(FixOutboundMessage.SubscriptionType.SUBSCRIBE);
        }
        // The order-entry session asks for each instrument's trading status, and nothing else (T-0088).
        assertThat(oe.sent()).extracting(m -> ((FixOutboundMessage.SecurityStatusRequest) m).instrument())
                .containsExactly("AAPL", "MSFT");
    }

    @Test
    void shouldRaiseBackpressureExceptionWhenSessionRefusesSend() {
        bringConnectorToReady();
        oe.setAccepts(false);
        final Order order = new Order("AAPL", Side.BUY, OrderType.LIMIT, TimeInForce.DAY,
                100, 19000, null);

        assertThatThrownBy(() -> connector.submit(order))
                .isInstanceOf(ConnectorNotReadyException.class)
                .hasMessageContaining("backpressure");
    }

    @Test
    void shouldSurfaceTransportFailureOnSubmitAsConnectorNotReady() {
        bringConnectorToReady();
        final IndexOutOfBoundsException transportFailure = new IndexOutOfBoundsException("corrupt claim");
        oe.setSendFailure(transportFailure);
        final Order order = new Order("AAPL", Side.BUY, OrderType.LIMIT, TimeInForce.DAY,
                100, 19000, null);

        // The agent must see the documented failure, not a transport-specific exception.
        assertThatThrownBy(() -> connector.submit(order))
                .isInstanceOf(ConnectorNotReadyException.class)
                .hasMessageContaining("transport failure on OE session")
                .hasCause(transportFailure);
        assertThat(oe.sent()).isEmpty();
    }

    @Test
    void shouldRefuseAnOrderItCannotPriceAsTheCallersErrorNotTheTransports() {
        bringConnectorToReady();
        oe.setSendFailure(new PriceGrid.UnpricedException("IBM"));
        final Order order = new Order("IBM", Side.BUY, OrderType.LIMIT, TimeInForce.DAY, 100, 19000, null);

        assertThatThrownBy(() -> connector.submit(order))
                .isInstanceOf(PriceGrid.UnpricedException.class)
                .hasMessageContaining("IBM");
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void shouldSurfaceTransportFailureOnCancelAndSubscribe() {
        bringConnectorToReady();
        oe.setSendFailure(new IllegalStateException("oe down"));
        md.setSendFailure(new IllegalStateException("md down"));

        assertThatThrownBy(() -> connector.cancel(
                new CancelRequest(new ClOrdId("AGENT01-1"), "AAPL", Side.BUY, 100)))
                .isInstanceOf(ConnectorNotReadyException.class)
                .hasMessageContaining("OE session");
        assertThatThrownBy(() -> connector.subscribe(
                new MarketDataSubscriptionRequest(List.of("AAPL"), 5, false, false)))
                .isInstanceOf(ConnectorNotReadyException.class)
                .hasMessageContaining("MD session");
    }

    @Test
    void shouldEnqueueExecutionReportToMailbox() {
        bringConnectorToReady();
        final ExecutionReportEvent fill = new ExecutionReportEvent(
                kernel.currentTime(), new ClOrdId("AGENT01-1"), null, "AAPL",
                Side.BUY, ExecType.FILL, 0, 100, 100, 19000, null);

        connector.onExecutionReport(fill);

        assertThat(mailbox.entries())
                .extracting(CapturingMailboxSink.Enqueued::event)
                .contains(fill);
    }

    @Test
    void shouldEnqueueMarketDataToMailbox() {
        bringConnectorToReady();
        final MarketDataEvent snap = new MarketDataEvent(
                kernel.currentTime(), "AAPL",
                List.of(new MarketDataEvent.DepthLevel(18999, 100)),
                List.of(new MarketDataEvent.DepthLevel(19001, 100)),
                0, 0);

        connector.onMarketData(snap);

        assertThat(mailbox.entries())
                .extracting(CapturingMailboxSink.Enqueued::event)
                .contains(snap);
    }

    @Test
    void shouldTransitionToStoppingThenStoppedOnDisconnect() {
        bringConnectorToReady();

        connector.disconnect();
        assertThat(connector.state()).isEqualTo(MarketConnectorState.STOPPING);
        assertThat(oe.logoutRequests()).as("a Logout on the order-entry session").isEqualTo(1);
        assertThat(md.logoutRequests()).as("a Logout on the market-data session").isEqualTo(1);
        assertThat(oe.disconnectRequests() + md.disconnectRequests())
                .as("no connection dropped while the market may still answer").isZero();

        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, false);

        assertThat(connector.state()).isEqualTo(MarketConnectorState.STOPPED);
    }

    @Test
    void shouldEnterFailedOnUnrecoverableSignal() {
        connector.connect();
        connector.onFailure("logon timeout");
        assertThat(connector.state()).isEqualTo(MarketConnectorState.FAILED);

        // Subsequent submit must throw
        final Order order = new Order("AAPL", Side.BUY, OrderType.LIMIT, TimeInForce.DAY,
                100, 19000, null);
        assertThatThrownBy(() -> connector.submit(order))
                .isInstanceOf(ConnectorNotReadyException.class);
    }

    @Test
    void shouldBeIdempotentOnRepeatedConnect() {
        connector.connect();
        connector.connect();
        connector.connect();
        // No spam of state events — exactly one transition to CONNECTING.
        assertThat(mailbox.countOf(SessionStateEvent.class)).isEqualTo(1);
    }

    @Test
    void shouldDropASessionThatIsNotLoggedOnInsteadOfLoggingItOut() {
        bringConnectorToReady();
        // The market-data session has gone; there is nobody to send a Logout to.
        md.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, false);

        connector.disconnect();

        assertThat(oe.logoutRequests()).isEqualTo(1);
        assertThat(md.logoutRequests()).as("no Logout on a session that is not logged on").isZero();
    }

    @Test
    void shouldDropASessionWhoseLogoutIsNotAnsweredWithinTheTimeout() {
        final DeterministicScheduler timer = new DeterministicScheduler();
        connector.setLogoutTimeout(timer, 5_000_000_000L);
        bringConnectorToReady();

        connector.disconnect();
        assertThat(timer.pendingCount()).as("the timeout is running").isEqualTo(1);
        // The market answers on order entry, and its connection closes. Market data hears nothing.
        oe.requestDisconnect();
        final int oeDropsBeforeTimeout = oe.disconnectRequests();
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);

        timer.fireAll();

        assertThat(md.disconnectRequests()).as("the unanswered session is dropped").isEqualTo(1);
        assertThat(oe.disconnectRequests()).as("the answered one is left alone").isEqualTo(oeDropsBeforeTimeout);
    }

    @Test
    void shouldDropNothingAtTheTimeoutWhenEveryLogoutWasAnswered() {
        final DeterministicScheduler timer = new DeterministicScheduler();
        connector.setLogoutTimeout(timer, 5_000_000_000L);
        bringConnectorToReady();
        connector.disconnect();
        // Both answered: the stub's way of saying a connection has closed.
        oe.setLoggedOn(false);
        md.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, false);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.STOPPED);

        timer.fireAll();

        assertThat(oe.disconnectRequests() + md.disconnectRequests()).isZero();
    }

    @Test
    void shouldLeaveAloneASessionThatIsConnectedAgainAfterTheConnectorStopped() {
        // T-0076: Artio gives the same Session to the next logon of the same name on a library, so
        // a stopped connector's sender can hold a later connector's live session when its timer fires.
        final DeterministicScheduler timer = new DeterministicScheduler();
        connector.setLogoutTimeout(timer, 5_000_000_000L);
        bringConnectorToReady();
        connector.disconnect();
        oe.setLoggedOn(false);
        md.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, false);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.STOPPED);
        oe.setLoggedOn(true);
        md.setLoggedOn(true);

        timer.fireAll();

        assertThat(oe.disconnectRequests() + md.disconnectRequests()).as("another connector's sessions").isZero();
    }

    @Test
    void shouldRefuseALogoutTimeoutThatIsNotPositive() {
        assertThatThrownBy(() -> connector.setLogoutTimeout(new DeterministicScheduler(), 0L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private void bringConnectorToReady() {
        connector.connect();
        oe.setLoggedOn(true);
        md.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }
}

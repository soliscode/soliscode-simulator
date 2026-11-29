/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ConnectorNotReadyException;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent.ResponseTo;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.connector.artiogen.decoder.ExecutionReportDecoder;
import com.soliscode.simulator.connector.artiogen.decoder.OrderCancelRejectDecoder;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests the cancel / cancel-replace flow through {@link
 * ArtioMarketConnector} and {@link ArtioInboundSessionHandler}: the
 * outbound {@code replace} operation, and the inbound mapping of the
 * market's answers — {@code ExecutionReport} (35=8) confirmations and
 * {@code OrderCancelReject} (35=9) — into agent events.
 *
 * <p>Inbound messages are raw FIX with {@code |} standing in for SOH,
 * shaped as the market emits them: a confirmation carries the request's
 * {@code ClOrdID} with the original order's id in {@code OrigClOrdID},
 * and a cancel reject reports the kind of request in {@code
 * CxlRejResponseTo}. The connector passes these through as received.
 */
final class ArtioCancelReplaceFlowTest {

    private static final AgentId AGENT = new AgentId("AGENT01");
    private static final long OE_SESSION_ID = 3L;
    private static final ClOrdId ORIGINAL = new ClOrdId("AGENT01-900");
    private static final String HEADER = "8=FIX.4.4|9=000|35=%s|49=MARKET|56=AGENT01.OE|34=9|52=20261007-12:00:00.000|";
    private static final String TRAILER = "10=000|";

    private StubSessionSender oe;
    private StubSessionSender md;
    private CapturingMailboxSink mailbox;
    private ArtioMarketConnector connector;
    private final AtomicInteger decodeFailures = new AtomicInteger();
    private ArtioInboundSessionHandler handler;
    private Session oeSession;

    @BeforeEach
    void setUp() {
        oe = new StubSessionSender("AGENT01.OE");
        md = new StubSessionSender("AGENT01.MD");
        mailbox = new CapturingMailboxSink();
        connector = new ArtioMarketConnector(AGENT, new FakeKernelHandle(1_000L), mailbox, oe, md);
        handler = new ArtioInboundSessionHandler(
                id -> id == OE_SESSION_ID ? connector : null,
                id -> { },
                decodeFailures::incrementAndGet,
                new InboundSequence(),
                () -> { },
                TestPrices.UNIT,
                PriceGrid.OffTickListener.IGNORE);
        oeSession = Mockito.mock(Session.class);
        Mockito.when(oeSession.id()).thenReturn(OE_SESSION_ID);
    }

    // ---- outbound replace --------------------------------------------------

    @Test
    void shouldRouteReplaceOnOrderEntrySession() {
        bringConnectorToReady();

        final ClOrdId replaceId = connector.replace(
                new ReplaceRequest(ORIGINAL, "AAPL", Side.BUY, OrderType.LIMIT, 250, 19050));

        assertThat(md.sent()).isEmpty();
        assertThat(oe.sent()).hasSize(1);
        assertThat(oe.sent().get(0)).isInstanceOf(FixOutboundMessage.OrderCancelReplaceRequest.class);
        final FixOutboundMessage.OrderCancelReplaceRequest sent =
                (FixOutboundMessage.OrderCancelReplaceRequest) oe.sent().get(0);
        assertThat(sent.clOrdId()).isEqualTo(replaceId);
        assertThat(sent.clOrdId()).isNotEqualTo(ORIGINAL);
        assertThat(sent.origClOrdId()).isEqualTo(ORIGINAL);
        assertThat(sent.instrument()).isEqualTo("AAPL");
        assertThat(sent.side()).isEqualTo(Side.BUY);
        assertThat(sent.type()).isEqualTo(OrderType.LIMIT);
        assertThat(sent.quantity()).isEqualTo(250L);
        assertThat(sent.limitPriceTicks()).isEqualTo(19050L);
    }

    @Test
    void shouldRejectReplaceWhenConnectorNotReady() {
        final ReplaceRequest request =
                new ReplaceRequest(ORIGINAL, "AAPL", Side.BUY, OrderType.LIMIT, 250, 19050);

        assertThatThrownBy(() -> connector.replace(request))
                .isInstanceOf(ConnectorNotReadyException.class);
        assertThat(oe.sent()).isEmpty();
    }

    @Test
    void shouldRaiseBackpressureExceptionWhenSessionRefusesReplace() {
        bringConnectorToReady();
        oe.setAccepts(false);
        final ReplaceRequest request =
                new ReplaceRequest(ORIGINAL, "AAPL", Side.BUY, OrderType.LIMIT, 250, 19050);

        assertThatThrownBy(() -> connector.replace(request))
                .isInstanceOf(ConnectorNotReadyException.class)
                .hasMessageContaining("backpressure");
    }

    @Test
    void shouldRejectNonPositiveReplaceQuantity() {
        assertThatThrownBy(() -> new ReplaceRequest(ORIGINAL, "AAPL", Side.BUY, OrderType.LIMIT, 0, 19050))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- inbound: cancel ---------------------------------------------------

    @Test
    void shouldMapCancelConfirmation() {
        bringConnectorToReady();
        final ClOrdId cancelId = connector.cancel(new CancelRequest(ORIGINAL, "AAPL", Side.BUY, 100));

        deliverExecutionReport("37=5001|17=E1|150=4|39=4|11=" + cancelId.value()
                + "|41=" + ORIGINAL.value() + "|55=AAPL|54=1|38=100|151=0|14=0|6=0|");

        final ExecutionReportEvent report = onlyExecutionReport();
        assertThat(report.execType()).isEqualTo(ExecType.CANCELED);
        assertThat(report.clOrdId()).isEqualTo(cancelId);
        assertThat(report.origClOrdId()).isEqualTo(ORIGINAL);
        assertThat(report.instrument()).isEqualTo("AAPL");
        assertThat(report.side()).isEqualTo(Side.BUY);
        assertThat(report.leavesQty()).isZero();
        assertThat(report.isMustDeliver()).isTrue();
    }

    @Test
    void shouldMapPendingCancelThenCanceled() {
        bringConnectorToReady();
        final ClOrdId cancelId = connector.cancel(new CancelRequest(ORIGINAL, "AAPL", Side.SELL, 100));

        deliverExecutionReport("37=5001|17=E1|150=6|39=6|11=" + cancelId.value()
                + "|41=" + ORIGINAL.value() + "|55=AAPL|54=2|151=100|14=0|6=0|");
        deliverExecutionReport("37=5001|17=E2|150=4|39=4|11=" + cancelId.value()
                + "|41=" + ORIGINAL.value() + "|55=AAPL|54=2|151=0|14=0|6=0|");

        final List<ExecutionReportEvent> reports = executionReports();
        assertThat(reports).hasSize(2);
        assertThat(reports.get(0).execType()).isEqualTo(ExecType.PENDING_CANCEL);
        assertThat(reports.get(0).origClOrdId()).isEqualTo(ORIGINAL);
        assertThat(reports.get(1).execType()).isEqualTo(ExecType.CANCELED);
        assertThat(reports.get(1).origClOrdId()).isEqualTo(ORIGINAL);
    }

    // ---- inbound: replace --------------------------------------------------

    @Test
    void shouldMapReplaceConfirmationWithWireOrigClOrdId() {
        bringConnectorToReady();
        final ClOrdId replaceId = connector.replace(
                new ReplaceRequest(ORIGINAL, "AAPL", Side.BUY, OrderType.LIMIT, 250, 19050));

        deliverExecutionReport("37=5001|17=E1|150=5|39=5|11=" + replaceId.value()
                + "|41=" + ORIGINAL.value() + "|55=AAPL|54=1|38=250|151=250|14=0|6=0|");

        final ExecutionReportEvent report = onlyExecutionReport();
        assertThat(report.execType()).isEqualTo(ExecType.REPLACED);
        assertThat(report.clOrdId()).isEqualTo(replaceId);
        assertThat(report.origClOrdId()).isEqualTo(ORIGINAL);
        assertThat(report.leavesQty()).isEqualTo(250L);
    }

    @Test
    void shouldMapPendingReplaceThenReplaced() {
        bringConnectorToReady();
        final ClOrdId replaceId = connector.replace(
                new ReplaceRequest(ORIGINAL, "AAPL", Side.BUY, OrderType.LIMIT, 250, 19050));

        deliverExecutionReport("37=5001|17=E1|150=E|39=E|11=" + replaceId.value()
                + "|41=" + ORIGINAL.value() + "|55=AAPL|54=1|151=100|14=0|6=0|");
        deliverExecutionReport("37=5001|17=E2|150=5|39=5|11=" + replaceId.value()
                + "|41=" + ORIGINAL.value() + "|55=AAPL|54=1|151=250|14=0|6=0|");

        final List<ExecutionReportEvent> reports = executionReports();
        assertThat(reports).extracting(ExecutionReportEvent::execType)
                .containsExactly(ExecType.PENDING_REPLACE, ExecType.REPLACED);
        assertThat(reports).extracting(ExecutionReportEvent::origClOrdId)
                .containsExactly(ORIGINAL, ORIGINAL);
    }

    @Test
    void shouldNotCarryOrigClOrdIdOntoLaterReportsForReplacedOrder() {
        bringConnectorToReady();
        final ClOrdId replaceId = connector.replace(
                new ReplaceRequest(ORIGINAL, "AAPL", Side.BUY, OrderType.LIMIT, 250, 19050));

        deliverExecutionReport("37=5001|17=E1|150=5|39=5|11=" + replaceId.value()
                + "|41=" + ORIGINAL.value() + "|55=AAPL|54=1|151=250|14=0|6=0|");
        // A later fill of the replaced order: same ClOrdID, no tag 41. The previous
        // message's tag 41 must not leak in.
        deliverExecutionReport("37=5001|17=E2|150=F|39=1|11=" + replaceId.value()
                + "|55=AAPL|54=1|151=150|14=100|6=19050|32=100|31=19050|");

        final List<ExecutionReportEvent> reports = executionReports();
        assertThat(reports).hasSize(2);
        assertThat(reports.get(1).execType()).isEqualTo(ExecType.TRADE);
        assertThat(reports.get(1).origClOrdId()).isNull();
        assertThat(reports.get(1).lastQty()).isEqualTo(100L);
    }

    @Test
    void shouldNotCarryOptionalFieldsBetweenExecutionReports() {
        bringConnectorToReady();

        deliverExecutionReport("37=5001|17=E1|150=F|39=2|11=AGENT01-1|41=AGENT01-0"
                + "|55=AAPL|54=1|151=0|14=100|6=100|32=100|31=100|58=filled|");
        deliverExecutionReport("37=5002|17=E2|150=0|39=0|11=AGENT01-2|55=AAPL|54=1|151=100|14=0|6=0|");

        final ExecutionReportEvent second = executionReports().get(1);
        assertThat(second.execType()).isEqualTo(ExecType.NEW);
        assertThat(second.origClOrdId()).isNull();
        assertThat(second.lastQty()).isZero();
        assertThat(second.lastPriceTicks()).isZero();
        assertThat(second.text()).isNull();
    }

    // ---- inbound: undecodable reports --------------------------------------

    @Test
    void shouldDropCountAndLogRawMessageWhenExecutionReportCannotBeDecoded() {
        bringConnectorToReady();
        final PrintStream originalErr = System.err;
        final ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            // Tag 54 = 0 is not a FIX 4.4 Side.
            deliverExecutionReport("37=5001|17=E1|150=4|39=4|11=AGENT01-7|55=AAPL|54=0|151=0|14=0|6=0|");
        } finally {
            System.setErr(originalErr);
        }

        assertThat(executionReports()).as("undecodable report dropped").isEmpty();
        assertThat(decodeFailures.get()).isEqualTo(1);
        // The whole message is in the log line, SOH shown as '|'.
        assertThat(captured.toString(StandardCharsets.UTF_8))
                .contains("Failed to decode/dispatch ExecutionReport")
                .contains("raw=[8=FIX.4.4|9=000|35=8|")
                .contains("|11=AGENT01-7|55=AAPL|54=0|151=0|14=0|6=0|10=000|]");

        // The handler keeps working.
        deliverExecutionReport("37=5002|17=E2|150=0|39=0|11=AGENT01-8|55=AAPL|54=1|151=100|14=0|6=0|");
        assertThat(onlyExecutionReport().clOrdId()).isEqualTo(new ClOrdId("AGENT01-8"));
        assertThat(decodeFailures.get()).isEqualTo(1);
    }

    @Test
    void shouldCountCancelRejectThatCannotBeDecoded() {
        bringConnectorToReady();

        // CxlRejResponseTo = 9 is not a FIX 4.4 value.
        deliverCancelReject("37=NONE|11=AGENT01-7|41=AGENT01-6|39=8|434=9|");

        assertThat(mailbox.countOf(OrderCancelRejectEvent.class)).isZero();
        assertThat(decodeFailures.get()).isEqualTo(1);
    }

    @Test
    void shouldNotCountReportsThatDecode() {
        bringConnectorToReady();

        deliverExecutionReport("37=5001|17=E1|150=0|39=0|11=AGENT01-7|55=AAPL|54=1|151=100|14=0|6=0|");
        deliverCancelReject("37=NONE|11=AGENT01-9|41=AGENT01-7|39=8|434=1|");

        assertThat(decodeFailures.get()).isZero();
    }

    // ---- inbound: cancel reject --------------------------------------------

    @Test
    void shouldSurfaceCancelRejectToAgent() {
        bringConnectorToReady();
        final ClOrdId cancelId = connector.cancel(new CancelRequest(ORIGINAL, "AAPL", Side.BUY, 100));

        final Action action = deliverCancelReject("37=NONE|11=" + cancelId.value() + "|41=" + ORIGINAL.value()
                + "|39=8|434=1|102=99|58=Order already terminal|");

        assertThat(action).isEqualTo(Action.CONTINUE);
        final OrderCancelRejectEvent reject = onlyCancelReject();
        assertThat(mailbox.entries().get(mailbox.entries().size() - 1).target()).isEqualTo(AGENT);
        assertThat(reject.deliveredAt()).isEqualTo(1_000L);
        assertThat(reject.clOrdId()).isEqualTo(cancelId);
        assertThat(reject.origClOrdId()).isEqualTo(ORIGINAL);
        assertThat(reject.responseTo()).isEqualTo(ResponseTo.CANCEL);
        assertThat(reject.rejectReason()).isEqualTo(99);
        assertThat(reject.text()).isEqualTo("Order already terminal");
        assertThat(reject.isMustDeliver()).isTrue();
    }

    @Test
    void shouldSurfaceReplaceRejectAsResponseToReplace() {
        bringConnectorToReady();
        final ClOrdId replaceId = connector.replace(
                new ReplaceRequest(ORIGINAL, "AAPL", Side.BUY, OrderType.LIMIT, 250, 19050));

        deliverCancelReject("37=5001|11=" + replaceId.value() + "|41=" + ORIGINAL.value()
                + "|39=0|434=2|102=3|58=Order is pending replace|");

        final OrderCancelRejectEvent reject = onlyCancelReject();
        assertThat(reject.clOrdId()).isEqualTo(replaceId);
        assertThat(reject.origClOrdId()).isEqualTo(ORIGINAL);
        assertThat(reject.responseTo()).isEqualTo(ResponseTo.REPLACE);
        assertThat(reject.rejectReason()).isEqualTo(3);
    }

    @Test
    void shouldSurfaceCancelRejectWithoutReason() {
        bringConnectorToReady();

        deliverCancelReject("37=NONE|11=OTHER-9|41=OTHER-8|39=8|434=2|58=Unknown OrigClOrdID: OTHER-8|");

        final OrderCancelRejectEvent reject = onlyCancelReject();
        assertThat(reject.clOrdId()).isEqualTo(new ClOrdId("OTHER-9"));
        assertThat(reject.origClOrdId()).isEqualTo(new ClOrdId("OTHER-8"));
        assertThat(reject.responseTo()).isEqualTo(ResponseTo.REPLACE);
        assertThat(reject.rejectReason()).isEqualTo(OrderCancelRejectEvent.NO_REASON);
    }

    @Test
    void shouldDropCancelRejectForUnknownSession() {
        final Session unknown = Mockito.mock(Session.class);
        Mockito.when(unknown.id()).thenReturn(42L);

        final Action action = deliver(unknown, "9", OrderCancelRejectDecoder.MESSAGE_TYPE,
                "37=NONE|11=A|41=B|39=8|434=1|");

        assertThat(action).isEqualTo(Action.CONTINUE);
        assertThat(mailbox.entries()).isEmpty();
    }

    // ---- helpers -----------------------------------------------------------

    private void bringConnectorToReady() {
        connector.connect();
        oe.setLoggedOn(true);
        md.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }

    private void deliverExecutionReport(final String body) {
        deliver(oeSession, "8", ExecutionReportDecoder.MESSAGE_TYPE, body);
    }

    private Action deliverCancelReject(final String body) {
        return deliver(oeSession, "9", OrderCancelRejectDecoder.MESSAGE_TYPE, body);
    }

    private Action deliver(final Session session, final String msgType,
                           final long packedMsgType, final String body) {
        final byte[] bytes = (String.format(HEADER, msgType) + body + TRAILER)
                .replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII);
        return handler.onMessage(new UnsafeBuffer(bytes), 0, bytes.length,
                1, session, 0, packedMsgType, 0L, 0L, new OnMessageInfo().isValid(true));
    }

    private List<ExecutionReportEvent> executionReports() {
        return eventsOf(ExecutionReportEvent.class);
    }

    private ExecutionReportEvent onlyExecutionReport() {
        final List<ExecutionReportEvent> reports = executionReports();
        assertThat(reports).hasSize(1);
        return reports.get(0);
    }

    private OrderCancelRejectEvent onlyCancelReject() {
        final List<OrderCancelRejectEvent> rejects = eventsOf(OrderCancelRejectEvent.class);
        assertThat(rejects).hasSize(1);
        return rejects.get(0);
    }

    private <E extends Event> List<E> eventsOf(final Class<E> type) {
        return mailbox.entries().stream()
                .map(CapturingMailboxSink.Enqueued::event)
                .filter(type::isInstance)
                .map(type::cast)
                .toList();
    }
}

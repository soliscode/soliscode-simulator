package com.soliscode.simulator.connector;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ConnectorNotReadyException;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.SessionMode;
import com.soliscode.simulator.agent.api.SessionStateEvent;

/**
 * Artio-backed {@link MarketConnector}. One instance per agent; holds
 * two {@link SessionSender} references in {@code split} mode (the
 * default in v1) — one for order entry, one for market data.
 *
 * <p>Per ADR-003 + F-003. This class implements the state machine,
 * outbound message construction, and inbound dispatch. The actual
 * Artio session plumbing (Aeron MediaDriver, FixLibrary, Session
 * initiation) is delegated to {@link SessionSender} implementations
 * supplied at construction.
 *
 * <p>Thread model: outbound {@link #submit} / {@link #cancel} / {@link
 * #replace} / {@link #subscribe} are called from the agent's drain
 * thread. Inbound {@link #onExecutionReport} / {@link
 * #onOrderCancelReject} / {@link #onMarketData} / {@link
 * #onSessionStateChange} are called from the underlying transport's
 * I/O thread. The two paths share only the atomic state reference; no
 * other mutable state is touched concurrently.
 */
public final class ArtioMarketConnector implements MarketConnector {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioMarketConnector.class);

    private final AgentId agentId;
    private final KernelHandle kernel;
    private final MailboxSink mailbox;
    private final SessionSender orderEntrySession;
    private final SessionSender marketDataSession;
    private final SessionMode sessionMode;
    private final AtomicLong clOrdSequence = new AtomicLong();
    private final AtomicLong mdReqSequence = new AtomicLong();
    private final AtomicReference<MarketConnectorState> state =
            new AtomicReference<>(MarketConnectorState.NEW);

    @Nullable private Reconnector reconnector;

    /**
     * Construct a {@link SessionMode#SPLIT}-mode connector with distinct
     * order-entry and market-data sessions.
     */
    public ArtioMarketConnector(final AgentId agentIdArg,
                                final KernelHandle kernelArg,
                                final MailboxSink mailboxArg,
                                final SessionSender orderEntryArg,
                                final SessionSender marketDataArg) {
        this.agentId = Objects.requireNonNull(agentIdArg, "agentId");
        this.kernel = Objects.requireNonNull(kernelArg, "kernel");
        this.mailbox = Objects.requireNonNull(mailboxArg, "mailbox");
        this.orderEntrySession = Objects.requireNonNull(orderEntryArg, "orderEntry");
        this.marketDataSession = Objects.requireNonNull(marketDataArg, "marketData");
        this.sessionMode = SessionMode.SPLIT;
    }

    /**
     * Construct a {@link SessionMode#SHARED}-mode connector with a
     * single session carrying both order-entry and market-data traffic.
     * Only valid against a market configured with a combined acceptor
     * port.
     */
    public ArtioMarketConnector(final AgentId agentIdArg,
                                final KernelHandle kernelArg,
                                final MailboxSink mailboxArg,
                                final SessionSender sharedSessionArg) {
        this.agentId = Objects.requireNonNull(agentIdArg, "agentId");
        this.kernel = Objects.requireNonNull(kernelArg, "kernel");
        this.mailbox = Objects.requireNonNull(mailboxArg, "mailbox");
        final SessionSender shared = Objects.requireNonNull(sharedSessionArg, "sharedSession");
        this.orderEntrySession = shared;
        this.marketDataSession = shared;
        this.sessionMode = SessionMode.SHARED;
    }

    /** The session topology this connector was constructed for. */
    public SessionMode mode() {
        return sessionMode;
    }

    /**
     * Package-private accessor for the kernel handle used to timestamp
     * inbound events. Used by {@link ArtioInboundSessionHandler} when
     * synthesizing the {@code deliveredAt} field of {@link
     * com.soliscode.simulator.agent.api.ExecutionReportEvent} and {@link
     * com.soliscode.simulator.agent.api.MarketDataEvent}.
     */
    KernelHandle kernelHandle() {
        return kernel;
    }

    /**
     * Attach a {@link Reconnector}. Calling this is opt-in; without a
     * reconnector the connector does not retry dropped sessions. Per
     * F-003 R-10. Must be called before {@link #connect()}.
     */
    public void setReconnector(final Reconnector reconnectorArg) {
        this.reconnector = Objects.requireNonNull(reconnectorArg, "reconnector");
    }

    // ---- MarketConnector ---------------------------------------------------

    @Override
    public AgentId agentId() {
        return agentId;
    }

    @Override
    public MarketConnectorState state() {
        return currentState();
    }

    /** Non-null view of the state reference. The atomic always holds a value. */
    private MarketConnectorState currentState() {
        return Objects.requireNonNull(state.get());
    }

    @Override
    public void connect() {
        // Idempotent — return if we're already past NEW.
        final MarketConnectorState current = currentState();
        if (current == MarketConnectorState.CONNECTING
                || current == MarketConnectorState.READY
                || current == MarketConnectorState.DEGRADED
                || current == MarketConnectorState.STOPPING
                || current == MarketConnectorState.STOPPED
                || current == MarketConnectorState.FAILED) {
            return;
        }
        // The Artio FixLibrary.initiate() bootstrap and the asynchronous
        // wait for logon are handled by whoever owns the SessionSender
        // implementations — this class only observes the resulting
        // session-state transitions via onSessionStateChange().
        // Here we just record the intent.
        transitionTo(MarketConnectorState.CONNECTING);
    }

    @Override
    public void disconnect() {
        final MarketConnectorState current = currentState();
        if (current == MarketConnectorState.STOPPING || current == MarketConnectorState.STOPPED) {
            return;
        }
        transitionTo(MarketConnectorState.STOPPING);
        orderEntrySession.requestDisconnect();
        // In SHARED mode the two references point to the same session;
        // avoid a redundant disconnect call.
        if (marketDataSession != orderEntrySession) {
            marketDataSession.requestDisconnect();
        }
    }

    @Override
    public ClOrdId submit(final Order order) {
        ensureReady(null);
        final ClOrdId clOrdId = nextClOrdId();
        final FixOutboundMessage.NewOrder msg = new FixOutboundMessage.NewOrder(
                clOrdId,
                order.instrument(),
                order.side(),
                order.type(),
                order.tif(),
                order.quantity(),
                order.limitPriceTicks(),
                order.account());
        sendOrderEntry(msg);
        return clOrdId;
    }

    @Override
    public ClOrdId cancel(final CancelRequest request) {
        ensureReady(null);
        final ClOrdId clOrdId = nextClOrdId();
        final FixOutboundMessage.OrderCancel msg = new FixOutboundMessage.OrderCancel(
                clOrdId,
                request.origClOrdId(),
                request.instrument(),
                request.side(),
                request.quantity());
        sendOrderEntry(msg);
        return clOrdId;
    }

    @Override
    public ClOrdId replace(final ReplaceRequest request) {
        ensureReady(null);
        final ClOrdId clOrdId = nextClOrdId();
        final FixOutboundMessage.OrderCancelReplaceRequest msg =
                new FixOutboundMessage.OrderCancelReplaceRequest(
                        clOrdId,
                        request.origClOrdId(),
                        request.instrument(),
                        request.side(),
                        request.type(),
                        request.quantity(),
                        request.limitPriceTicks());
        sendOrderEntry(msg);
        return clOrdId;
    }

    @Override
    public void subscribe(final MarketDataSubscriptionRequest request) {
        ensureReady(null);
        final String mdReqId = nextMdReqId();
        final FixOutboundMessage.MarketDataRequest msg = new FixOutboundMessage.MarketDataRequest(
                mdReqId,
                request.instruments(),
                request.depth(),
                request.includeTrades(),
                request.incremental(),
                FixOutboundMessage.SubscriptionType.SUBSCRIBE);
        send(marketDataSession, msg, "MD");
    }

    // ---- Inbound dispatch (called from transport I/O thread) ---------------

    /**
     * Deliver an inbound execution report to the agent's mailbox. Called
     * by the underlying transport adapter when a FIX {@code
     * ExecutionReport} (35=8) arrives on the order-entry session.
     */
    public void onExecutionReport(final ExecutionReportEvent event) {
        Objects.requireNonNull(event, "event");
        mailbox.enqueue(agentId, event);
    }

    /**
     * Deliver a cancel / cancel-replace rejection to the agent's
     * mailbox. Called by the underlying transport adapter when a FIX
     * {@code OrderCancelReject} (35=9) arrives on the order-entry
     * session.
     *
     * @param clOrdId      {@code ClOrdID} of the rejected request
     * @param origClOrdId  {@code OrigClOrdID} from the wire, if present
     * @param responseTo   {@code CxlRejResponseTo} from the wire
     * @param rejectReason {@code CxlRejReason} from the wire, or {@link
     *                     OrderCancelRejectEvent#NO_REASON}
     * @param text         {@code Text} from the wire, if present
     */
    public void onOrderCancelReject(final ClOrdId clOrdId,
                                    final @Nullable ClOrdId origClOrdId,
                                    final OrderCancelRejectEvent.ResponseTo responseTo,
                                    final int rejectReason,
                                    final @Nullable String text) {
        Objects.requireNonNull(clOrdId, "clOrdId");
        Objects.requireNonNull(responseTo, "responseTo");
        mailbox.enqueue(agentId, new OrderCancelRejectEvent(
                kernel.currentTime(), clOrdId, origClOrdId, responseTo, rejectReason, text));
    }

    /**
     * Deliver an inbound market-data update to the agent's mailbox.
     * Called by the underlying transport adapter when a FIX {@code
     * MarketDataSnapshotFullRefresh} (35=W) or {@code
     * MarketDataIncrementalRefresh} (35=X) arrives on the market-data
     * session.
     */
    public void onMarketData(final MarketDataEvent event) {
        Objects.requireNonNull(event, "event");
        mailbox.enqueue(agentId, event);
    }

    /**
     * Notification that the state of one constituent session has
     * changed. Updates the aggregate {@link MarketConnectorState} and
     * emits a {@link SessionStateEvent}.
     */
    public void onSessionStateChange(final SessionRole role, final boolean nowLoggedOn) {
        Objects.requireNonNull(role, "role");
        recomputeAggregateState();
    }

    // ---- Internals ---------------------------------------------------------

    private void sendOrderEntry(final FixOutboundMessage msg) {
        send(orderEntrySession, msg, "OE");
    }

    /**
     * Send, or throw. A message the transport did not take is never
     * silently lost: back-pressure and transport failures both surface
     * as {@link ConnectorNotReadyException}, the failure the {@link
     * MarketConnector} contract tells agents to expect.
     */
    private void send(final SessionSender session, final FixOutboundMessage msg, final String sessionName) {
        final boolean accepted;
        try {
            accepted = session.send(msg);
        } catch (final RuntimeException e) {
            LOG.error("Connector for agent {}: {} not sent, transport failure on {} session",
                    agentId, msg.getClass().getSimpleName(), sessionName, e);
            throw new ConnectorNotReadyException(
                    currentState(), "transport failure on " + sessionName + " session: " + e, e);
        }
        if (!accepted) {
            throw new ConnectorNotReadyException(
                    currentState(), "outbound backpressure on " + sessionName + " session");
        }
    }

    private ClOrdId nextClOrdId() {
        return new ClOrdId(agentId.value() + "-" + clOrdSequence.incrementAndGet());
    }

    private String nextMdReqId() {
        return agentId.value() + "-MD-" + mdReqSequence.incrementAndGet();
    }

    private void ensureReady(final @Nullable String detail) {
        final MarketConnectorState s = currentState();
        if (s != MarketConnectorState.READY) {
            throw new ConnectorNotReadyException(s, detail);
        }
    }

    private void recomputeAggregateState() {
        final MarketConnectorState current = currentState();
        // Terminal states are sticky.
        if (current == MarketConnectorState.STOPPED || current == MarketConnectorState.FAILED) {
            return;
        }

        final boolean oeUp = orderEntrySession.isLoggedOn();
        final boolean mdUp = marketDataSession.isLoggedOn();

        // STOPPING → STOPPED once both sessions have left LoggedOn.
        if (current == MarketConnectorState.STOPPING) {
            if (!oeUp && !mdUp) {
                transitionTo(MarketConnectorState.STOPPED);
            }
            return;
        }

        if (oeUp && mdUp) {
            transitionTo(MarketConnectorState.READY);
        } else {
            // Any session not LoggedOn (and we're not stopping):
            // CONNECTING if we haven't yet seen a successful logon, else
            // DEGRADED.
            if (current == MarketConnectorState.NEW || current == MarketConnectorState.CONNECTING) {
                transitionTo(MarketConnectorState.CONNECTING);
            } else {
                transitionTo(MarketConnectorState.DEGRADED);
            }
        }
    }

    /**
     * Force the connector into a terminal {@link MarketConnectorState#FAILED}
     * state. Intended for the underlying transport adapter to call when
     * logon times out, the counterparty rejects, or reconnect attempts
     * are exhausted.
     */
    public void onFailure(final @Nullable String reason) {
        final MarketConnectorState prev = state.getAndSet(MarketConnectorState.FAILED);
        if (prev != MarketConnectorState.FAILED) {
            LOG.warn("Connector for agent {} → FAILED ({})", agentId, reason);
            mailbox.enqueue(agentId,
                    new SessionStateEvent(kernel.currentTime(), MarketConnectorState.FAILED.name()));
        }
    }

    private void transitionTo(final MarketConnectorState target) {
        final MarketConnectorState previous = state.getAndSet(target);
        if (previous != target) {
            LOG.debug("Connector for agent {}: {} → {}", agentId, previous, target);
            mailbox.enqueue(agentId,
                    new SessionStateEvent(kernel.currentTime(), target.name()));
            notifyReconnector(previous, target);
        }
    }

    private void notifyReconnector(final MarketConnectorState previous,
                                   final MarketConnectorState target) {
        final Reconnector r = reconnector;
        if (r == null) {
            return;
        }
        // Unexpected drop while we were operational: kick off reconnect.
        if (previous == MarketConnectorState.READY && target == MarketConnectorState.DEGRADED) {
            r.sessionDropped();
        }
        // Came back up: cancel any pending attempts.
        if (target == MarketConnectorState.READY
                && (previous == MarketConnectorState.DEGRADED
                || previous == MarketConnectorState.CONNECTING)) {
            r.sessionRecovered();
        }
    }
}

package com.soliscode.simulator.connector;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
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
import com.soliscode.simulator.agent.api.MarketDataSubscriptionFailedEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.SessionMode;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;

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
 * I/O thread. The two paths share the atomic state reference and the
 * record of active market-data subscriptions; no other mutable state
 * is touched concurrently.
 *
 * <p>Market-data subscriptions (F-003 R-10, R-14). A subscription that
 * has been sent is not yet one that is in effect: a request the market
 * loses or ignores sends no reject. (Before the market's release 1.0.4
 * it lost one that arrived straight after logon.) So every
 * subscription is pending until market data has arrived for each of
 * its instruments. A pending subscription is sent again when its
 * confirmation timeout passes, and reported to the agent as failed if
 * the market rejects it or the allowed requests run out.
 *
 * <p>Subscriptions live on the market-data session, so they are lost
 * when it drops. The connector remembers every one it has sent and
 * sends them again when that session is re-established; these restored
 * subscriptions are pending like any other, and the connector does not
 * report {@code READY} again until they are confirmed.
 *
 * <p>Order entry (F-003 R-18, T-0076). The market can lose, without a
 * reject, a message that reaches its order-entry engine in the instant
 * after the Logon reply, before its library holds the session (M-16).
 * So after each logon of the session carrying order entry, at the start
 * and after a reconnect, the connector sends a check the market always
 * answers and has nothing to act on: a one-share order for a symbol no
 * market lists, which it rejects. Its ClOrdIDs come from the same
 * source as the agent's (R-19) and are remembered, so that their answers
 * are known. The connector is not {@code READY}
 * until a check has been answered; one unanswered within the policy's
 * timeout is sent again, and when the allowed checks run out the
 * session is dropped for the reconnect cycle to try again. The answers
 * are not delivered to the agent. A {@code TestRequest} would not do:
 * the market answers it even in that instant.
 */
public final class ArtioMarketConnector implements MarketConnector {

    /** The symbol of the order-entry check: one no market lists, so that the check is rejected. */
    static final String CHECK_SYMBOL = "SIM-ORDER-ENTRY-CHECK";
    private static final Logger LOG = LoggerFactory.getLogger(ArtioMarketConnector.class);
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final long CHECK_QUANTITY = 1L;
    private static final long CHECK_PRICE_TICKS = 1L;
    /** Checks whose answers are still recognised: many more than one logon sends by default. */
    private static final int CHECK_IDS_KEPT = 256;

    private final AgentId agentId;
    private final KernelHandle kernel;
    private final MailboxSink mailbox;
    private final SessionSender orderEntrySession;
    private final SessionSender marketDataSession;
    private final SessionMode sessionMode;
    /** Every ClOrdID this connector sends, the agent's and the checks' (R-19). */
    private final ClOrdIdSource clOrdIds = new ClOrdIdSource();
    private final AtomicLong mdReqSequence = new AtomicLong();
    /** The ClOrdIDs of the latest checks sent, so that late answers to them are known for what they are. */
    private final Set<ClOrdId> checkIds = Collections.synchronizedSet(Collections.newSetFromMap(
            new LinkedHashMap<ClOrdId, Boolean>() {
                @Override
                protected boolean removeEldestEntry(final Map.Entry<ClOrdId, Boolean> eldest) {
                    return size() > CHECK_IDS_KEPT;
                }
            }));
    private final AtomicReference<MarketConnectorState> state =
            new AtomicReference<>(MarketConnectorState.NEW);

    /** Every subscription in effect or being established; re-sent if the market-data session is re-established. */
    private final List<MarketDataSubscriptionRequest> activeSubscriptions = new CopyOnWriteArrayList<>();
    /** Subscriptions that have been sent but not yet confirmed by market data. */
    private final List<PendingSubscription> pendingSubscriptions = new CopyOnWriteArrayList<>();
    /** Set when the session carrying market data drops; cleared once subscriptions have been re-sent. */
    private volatile boolean marketDataSessionDropped;
    private final AtomicLong subscriptionResends = new AtomicLong();

    /** Runs confirmation checks; without one, pending subscriptions are never re-sent on a timer. */
    @Nullable private ReconnectScheduler confirmationScheduler;
    private SubscriptionConfirmPolicy confirmPolicy = SubscriptionConfirmPolicy.defaults();
    private volatile SubscriptionRequestMode requestMode = SubscriptionRequestMode.PER_INSTRUMENT;

    @Nullable private Reconnector reconnector;

    /** Runs order-entry check timeouts; without one, order entry is not checked after a logon. */
    @Nullable private ReconnectScheduler orderEntryScheduler;
    private OrderEntryConfirmPolicy orderEntryPolicy = OrderEntryConfirmPolicy.defaults();
    /** The check of the present order-entry logon, until it is answered; {@code null} when none is awaited. */
    private final AtomicReference<@Nullable OrderEntryCheck> orderEntryCheck = new AtomicReference<>();
    private final AtomicLong orderEntryChecksSentAgain = new AtomicLong();

    /** Runs the logout timeout; without one, a session whose Logout is never answered stays open. */
    @Nullable private ReconnectScheduler logoutScheduler;
    private long logoutTimeoutNanos;
    /** Whether each session's connection has been reported closed since {@link #disconnect}. */
    private volatile boolean orderEntryClosed;
    private volatile boolean marketDataClosed;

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

    /**
     * Enable timed confirmation of market-data subscriptions (F-003
     * R-14): a subscription with no market data after the policy's
     * timeout is sent again, and reported as failed after the policy's
     * number of requests. Must be called before the first {@link
     * #subscribe}.
     *
     * @param schedulerArg runs the checks, on the same clock as
     *                     reconnect backoff
     * @param policyArg    timeout and request limit
     */
    public void setSubscriptionConfirmation(final ReconnectScheduler schedulerArg,
                                            final SubscriptionConfirmPolicy policyArg) {
        this.confirmationScheduler = Objects.requireNonNull(schedulerArg, "scheduler");
        this.confirmPolicy = Objects.requireNonNull(policyArg, "policy");
    }

    /**
     * Check order entry after each logon (F-003 R-18): the connector is
     * not {@code READY} until the market has answered a check sent on
     * the order-entry session. Must be called before the session's
     * logon is reported through {@link #onSessionStateChange}.
     *
     * @param schedulerArg runs the timeouts, on the same clock as
     *                     reconnect backoff
     * @param policyArg    timeout and number of checks
     */
    public void setOrderEntryConfirmation(final ReconnectScheduler schedulerArg,
                                          final OrderEntryConfirmPolicy policyArg) {
        this.orderEntryScheduler = Objects.requireNonNull(schedulerArg, "scheduler");
        this.orderEntryPolicy = Objects.requireNonNull(policyArg, "policy");
    }

    /**
     * Number of times an order-entry check has been sent again because
     * the market had not answered the one before.
     */
    public long orderEntryChecksSentAgain() {
        return orderEntryChecksSentAgain.get();
    }

    /**
     * Bound how long {@link #disconnect} waits for the market to answer
     * a {@code Logout} (F-003 R-09): a session still connected after
     * the timeout is dropped. Must be called before {@link
     * #disconnect}.
     *
     * @param schedulerArg runs the timeout, on the same clock as
     *                     reconnect backoff
     * @param timeoutNanos how long to wait; positive
     */
    public void setLogoutTimeout(final ReconnectScheduler schedulerArg, final long timeoutNanos) {
        if (timeoutNanos <= 0L) {
            throw new IllegalArgumentException("logout timeout must be positive, was: " + timeoutNanos);
        }
        this.logoutScheduler = Objects.requireNonNull(schedulerArg, "scheduler");
        this.logoutTimeoutNanos = timeoutNanos;
    }

    /**
     * Choose how a subscription to several instruments is put on the
     * wire (F-003 R-07). Applies to requests sent from now on,
     * including re-sends and restores of earlier subscriptions.
     */
    public void setSubscriptionRequestMode(final SubscriptionRequestMode mode) {
        this.requestMode = Objects.requireNonNull(mode, "mode");
    }

    /**
     * Number of times a subscription request has been sent again
     * because no market data confirmed the previous one.
     */
    public long subscriptionResends() {
        return subscriptionResends.get();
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
        orderEntryClosed = false;
        marketDataClosed = false;
        // A Logout on each session; the connection closes when the market
        // answers. A session that is not logged on has nobody to tell and
        // is simply closed.
        leave(orderEntrySession);
        // In SHARED mode the two references point to the same session.
        if (marketDataSession != orderEntrySession) {
            leave(marketDataSession);
        }
        final ReconnectScheduler scheduler = logoutScheduler;
        if (scheduler != null) {
            scheduler.scheduleIn(logoutTimeoutNanos, this::dropSessionsStillConnected);
        }
    }

    private static void leave(final SessionSender session) {
        if (session.isLoggedOn()) {
            session.logout();
        } else {
            session.requestDisconnect();
        }
    }

    /**
     * The logout timeout: the market did not answer in time, so stop
     * waiting for it. A session whose connection has been reported
     * closed since {@link #disconnect} is left alone: Artio gives the
     * same {@code Session} to the next logon of the same name on the
     * library, so by now this connector's sender may hold another
     * connector's live session (T-0076).
     */
    private void dropSessionsStillConnected() {
        if (!orderEntryClosed) {
            dropIfStillConnected(orderEntrySession);
        }
        if (marketDataSession != orderEntrySession && !marketDataClosed) {
            dropIfStillConnected(marketDataSession);
        }
    }

    private void dropIfStillConnected(final SessionSender session) {
        if (session.isConnected()) {
            LOG.warn("Connector for agent {}: the market did not answer the Logout on {} within {} ms; "
                    + "closing the connection", agentId, session.compId(), logoutTimeoutNanos / NANOS_PER_MILLI);
            session.requestDisconnect();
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
        // Tracked before the send, so market data arriving at once confirms it.
        final PendingSubscription pending = new PendingSubscription(request, false);
        pendingSubscriptions.add(pending);
        try {
            sendPending(pending);
        } catch (final ConnectorNotReadyException e) {
            // Never sent: the caller is told, and nothing is replayed later.
            pendingSubscriptions.remove(pending);
            throw e;
        }
        activeSubscriptions.add(request);
    }

    /** A subscribe request for some of a subscription's instruments, under a fresh {@code MDReqID}. */
    private FixOutboundMessage.MarketDataRequest subscribeMessage(final MarketDataSubscriptionRequest request,
                                                                  final List<String> instruments) {
        return new FixOutboundMessage.MarketDataRequest(
                nextMdReqId(),
                instruments,
                request.depth(),
                request.includeTrades(),
                request.incremental(),
                FixOutboundMessage.SubscriptionType.SUBSCRIBE);
    }

    // ---- Inbound dispatch (called from transport I/O thread) ---------------

    /**
     * Deliver an inbound execution report to the agent's mailbox. Called
     * by the underlying transport adapter when a FIX {@code
     * ExecutionReport} (35=8) arrives on the order-entry session.
     */
    public void onExecutionReport(final ExecutionReportEvent event) {
        Objects.requireNonNull(event, "event");
        if (checkIds.contains(event.clOrdId())) {
            // The answer to an order-entry check, or a late answer to an earlier one: never the agent's.
            onCheckAnswered(event.clOrdId());
            return;
        }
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
        if (!pendingSubscriptions.isEmpty()) {
            confirmSubscriptions(event.instrument());
        }
        mailbox.enqueue(agentId, event);
    }

    /**
     * Market data for an instrument confirms every pending subscription
     * waiting on it. When the last restored subscription is confirmed
     * the connector is whole again; {@code READY} is announced before
     * the caller enqueues the event that confirmed it.
     */
    private void confirmSubscriptions(final String instrument) {
        boolean anyConfirmed = false;
        boolean restoredConfirmed = false;
        for (final PendingSubscription pending : pendingSubscriptions) {
            if (pending.unconfirmed.remove(instrument) && pending.unconfirmed.isEmpty()) {
                pending.confirmed = true;
                anyConfirmed = true;
                restoredConfirmed |= pending.restored;
            }
        }
        if (!anyConfirmed) {
            return;
        }
        pendingSubscriptions.removeIf(PendingSubscription::isConfirmed);
        if (restoredConfirmed && !awaitingRestoredSubscription()) {
            LOG.info("Connector for agent {}: market data flowing again on every restored subscription", agentId);
            recomputeAggregateState();
        }
    }

    /**
     * Deliver the market's refusal of a subscription. Called by the
     * underlying transport adapter when a FIX {@code
     * MarketDataRequestReject} (35=Y) arrives.
     *
     * @param mdReqId {@code MDReqID} of the rejected request
     * @param text    the market's explanation, if it gave one
     */
    public void onMarketDataRequestReject(final String mdReqId, final @Nullable String text) {
        Objects.requireNonNull(mdReqId, "mdReqId");
        for (final PendingSubscription pending : pendingSubscriptions) {
            if (pending.mdReqIds.contains(mdReqId)) {
                failSubscription(pending, MarketDataSubscriptionFailedEvent.Reason.REJECTED, text);
                return;
            }
        }
    }

    /**
     * Notification that the state of one constituent session has
     * changed. Updates the aggregate {@link MarketConnectorState} and
     * emits a {@link SessionStateEvent}.
     */
    public void onSessionStateChange(final SessionRole role, final boolean nowLoggedOn) {
        Objects.requireNonNull(role, "role");
        if (!nowLoggedOn) {
            if (sessionMode == SessionMode.SHARED) {
                orderEntryClosed = true;
                marketDataClosed = true;
            } else if (role == SessionRole.ORDER_ENTRY) {
                orderEntryClosed = true;
            } else {
                marketDataClosed = true;
            }
            if (carriesOrderEntry(role)) {
                // An unanswered check went down with the session; the next logon sends its own.
                orderEntryCheck.set(null);
            }
            if (carriesMarketData(role)) {
                // Whatever was pending went down with the session; the
                // restore after re-logon starts every subscription afresh.
                marketDataSessionDropped = true;
                pendingSubscriptions.clear();
            }
        } else {
            if (role == SessionRole.ORDER_ENTRY) {
                startOrderEntryCheck();
            }
            if (marketDataSessionDropped && marketDataSession.isLoggedOn()) {
                marketDataSessionDropped = false;
                restoreSubscriptions();
            }
        }
        final MarketConnectorState before = currentState();
        recomputeAggregateState();
        notifyReconnectorOfSessions(before, nowLoggedOn);
    }

    /** In shared mode the single session carries order entry whatever role it reports. */
    private boolean carriesOrderEntry(final SessionRole role) {
        return role == SessionRole.ORDER_ENTRY || sessionMode == SessionMode.SHARED;
    }

    /** In shared mode the single session carries market data whatever role it reports. */
    private boolean carriesMarketData(final SessionRole role) {
        return role == SessionRole.MARKET_DATA || sessionMode == SessionMode.SHARED;
    }

    /**
     * The reconnect cycle is about sessions, not subscriptions: it ends
     * once every session is logged on again, even though the connector
     * stays {@code DEGRADED} until restored subscriptions are confirmed,
     * and it starts again if a session drops during that wait.
     */
    private void notifyReconnectorOfSessions(final MarketConnectorState before, final boolean nowLoggedOn) {
        final Reconnector r = reconnector;
        if (r == null) {
            return;
        }
        if (nowLoggedOn) {
            if (orderEntrySession.isLoggedOn() && marketDataSession.isLoggedOn()) {
                r.sessionRecovered();
            }
        } else if (before == MarketConnectorState.DEGRADED) {
            // READY → DEGRADED is reported by the state transition itself.
            r.sessionDropped();
        }
    }

    /** Send every remembered subscription on the re-established market-data session. */
    private void restoreSubscriptions() {
        for (final MarketDataSubscriptionRequest request : activeSubscriptions) {
            final PendingSubscription pending = new PendingSubscription(request, true);
            pendingSubscriptions.add(pending);
            try {
                sendPending(pending);
            } catch (final ConnectorNotReadyException e) {
                dropMarketDataSessionAfterFailedResend(request);
                return;
            }
        }
        if (!activeSubscriptions.isEmpty()) {
            LOG.info("Connector for agent {}: re-sent {} market-data subscription(s) after reconnect",
                    agentId, activeSubscriptions.size());
        }
    }

    /**
     * Send a pending subscription and schedule the check that it was
     * confirmed. Only the instruments still waiting for market data are
     * asked for, in a FIX request each or in one request for all, as
     * the {@link SubscriptionRequestMode} says, under new {@code
     * MDReqID}s. An instrument already confirmed is not asked for again.
     *
     * @throws ConnectorNotReadyException if the session did not take a
     *         request; with a request per instrument, those earlier in
     *         the list have then been sent
     */
    private void sendPending(final PendingSubscription pending) {
        final int sendNumber = pending.sends.incrementAndGet();
        pending.mdReqIds.clear();
        final List<String> silent = new ArrayList<>();
        for (final String instrument : pending.request.instruments()) {
            if (pending.unconfirmed.contains(instrument)) {
                silent.add(instrument);
            }
        }
        if (requestMode == SubscriptionRequestMode.COMBINED) {
            if (!silent.isEmpty()) {
                sendRequest(pending, silent);
            }
        } else {
            for (final String instrument : silent) {
                sendRequest(pending, List.of(instrument));
            }
        }
        final ReconnectScheduler scheduler = confirmationScheduler;
        if (scheduler != null) {
            scheduler.scheduleIn(confirmPolicy.timeoutNanos(), () -> checkConfirmed(pending, sendNumber));
        }
    }

    private void sendRequest(final PendingSubscription pending, final List<String> instruments) {
        final FixOutboundMessage.MarketDataRequest msg = subscribeMessage(pending.request, instruments);
        pending.mdReqIds.add(msg.mdReqId());
        send(marketDataSession, msg, "MD");
    }

    /**
     * Runs when a request's confirmation timeout passes. If market data
     * has not confirmed the subscription, send the request again, or
     * report the subscription as failed once the allowed requests are
     * used up.
     */
    private void checkConfirmed(final PendingSubscription pending, final int sendNumber) {
        if (!pendingSubscriptions.contains(pending) || pending.sends.get() != sendNumber) {
            return;
        }
        if (!marketDataSession.isLoggedOn()) {
            // The session is down; its re-establishment starts over.
            return;
        }
        if (sendNumber >= confirmPolicy.maxSends()) {
            failSubscription(pending, MarketDataSubscriptionFailedEvent.Reason.NO_MARKET_DATA,
                    "no market data for " + pending.unconfirmed + " after " + sendNumber + " request(s)");
            return;
        }
        LOG.warn("Connector for agent {}: no market data yet for {}; sending the subscription again ({} of {})",
                agentId, pending.unconfirmed, sendNumber + 1, confirmPolicy.maxSends());
        subscriptionResends.incrementAndGet();
        try {
            sendPending(pending);
        } catch (final ConnectorNotReadyException e) {
            dropMarketDataSessionAfterFailedResend(pending.request);
        }
    }

    /**
     * A subscription could not be sent again at all. Disconnect the
     * market-data session: the reconnect cycle re-establishes it and
     * restores every subscription, and the connector is not {@code
     * READY} in the meantime.
     */
    private void dropMarketDataSessionAfterFailedResend(final MarketDataSubscriptionRequest request) {
        LOG.error("Connector for agent {}: could not re-send the subscription to {}; "
                + "dropping the market-data session so reconnect retries", agentId, request.instruments());
        marketDataSessionDropped = true;
        pendingSubscriptions.clear();
        marketDataSession.requestDisconnect();
    }

    /** Give up on a subscription and tell the agent. */
    private void failSubscription(final PendingSubscription pending,
                                  final MarketDataSubscriptionFailedEvent.Reason reason,
                                  final @Nullable String text) {
        if (!pendingSubscriptions.remove(pending)) {
            return;
        }
        activeSubscriptions.remove(pending.request);
        LOG.error("Connector for agent {}: subscription to {} failed ({}): {}",
                agentId, pending.request.instruments(), reason, text);
        mailbox.enqueue(agentId, new MarketDataSubscriptionFailedEvent(
                kernel.currentTime(), pending.request, reason, text));
        // A restored subscription that has now failed no longer holds the connector back.
        recomputeAggregateState();
    }

    private boolean awaitingRestoredSubscription() {
        for (final PendingSubscription pending : pendingSubscriptions) {
            if (pending.restored) {
                return true;
            }
        }
        return false;
    }

    /** A subscription that has been sent and is waiting for market data on its instruments. */
    private static final class PendingSubscription {

        private final MarketDataSubscriptionRequest request;
        /** True if this re-establishes a subscription after a reconnect; such entries hold back {@code READY}. */
        private final boolean restored;
        private final Set<String> unconfirmed = ConcurrentHashMap.newKeySet();
        private final AtomicInteger sends = new AtomicInteger();
        /** {@code MDReqID}s of the latest send, one per instrument asked for; a reject of any fails the whole. */
        private final Set<String> mdReqIds = ConcurrentHashMap.newKeySet();
        private volatile boolean confirmed;

        PendingSubscription(final MarketDataSubscriptionRequest requestArg, final boolean restoredArg) {
            this.request = requestArg;
            this.restored = restoredArg;
            this.unconfirmed.addAll(requestArg.instruments());
        }

        boolean isConfirmed() {
            return confirmed;
        }
    }

    // ---- Order-entry check (F-003 R-18) ------------------------------------

    /** Begin checking a session that has just logged on: hold back {@code READY} and send the first check. */
    private void startOrderEntryCheck() {
        if (orderEntryScheduler == null) {
            return;
        }
        final MarketConnectorState current = currentState();
        if (current == MarketConnectorState.STOPPING || current == MarketConnectorState.STOPPED
                || current == MarketConnectorState.FAILED) {
            return;
        }
        final OrderEntryCheck check = new OrderEntryCheck();
        orderEntryCheck.set(check);
        sendCheck(check);
    }

    /** Send a check under a new ClOrdID, and schedule the look at whether it was answered. */
    private void sendCheck(final OrderEntryCheck check) {
        final int sendNumber = check.sends.incrementAndGet();
        final ClOrdId id = clOrdIds.next();
        checkIds.add(id);
        try {
            send(orderEntrySession, new FixOutboundMessage.NewOrder(id, CHECK_SYMBOL, Side.BUY, OrderType.LIMIT,
                    TimeInForce.IMMEDIATE_OR_CANCEL, CHECK_QUANTITY, CHECK_PRICE_TICKS, null), "OE");
        } catch (final ConnectorNotReadyException e) {
            // Not taken; the timeout sends another, as for one the market lost.
            LOG.debug("Connector for agent {}: order-entry check {} not sent: {}", agentId, id, e.getMessage());
        }
        final ReconnectScheduler scheduler = orderEntryScheduler;
        if (scheduler != null) {
            scheduler.scheduleIn(orderEntryPolicy.timeoutNanos(), () -> checkAnswered(check, sendNumber));
        }
    }

    /**
     * Runs when a check's timeout passes. If none of the session's checks
     * has been answered, send another, or drop the session once the
     * allowed checks are used up.
     */
    private void checkAnswered(final OrderEntryCheck check, final int sendNumber) {
        if (orderEntryCheck.get() != check || check.sends.get() != sendNumber || !orderEntrySession.isLoggedOn()) {
            return;
        }
        if (sendNumber >= orderEntryPolicy.maxSends()) {
            LOG.error("Connector for agent {}: the market answered none of {} order-entry checks on {}; "
                    + "dropping the session so reconnect retries", agentId, sendNumber, orderEntrySession.compId());
            orderEntrySession.requestDisconnect();
            return;
        }
        LOG.info("Connector for agent {}: no answer yet to the order-entry check on {}; sending another ({} of {})",
                agentId, orderEntrySession.compId(), sendNumber + 1, orderEntryPolicy.maxSends());
        orderEntryChecksSentAgain.incrementAndGet();
        sendCheck(check);
    }

    /** An answer to a check: order entry is open, whichever of the session's checks it answers. */
    private void onCheckAnswered(final ClOrdId id) {
        final OrderEntryCheck check = orderEntryCheck.get();
        if (check != null && orderEntryCheck.compareAndSet(check, null)) {
            LOG.debug("Connector for agent {}: order entry confirmed by the answer to {} after {} check(s)",
                    agentId, id, check.sends.get());
            recomputeAggregateState();
        }
    }

    /** The checks of one order-entry logon, until one is answered. */
    private static final class OrderEntryCheck {
        private final AtomicInteger sends = new AtomicInteger();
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
        } catch (final PriceGrid.UnpricedException e) {
            // An order for an instrument the connector has no tick for: the caller's error, not the transport's.
            throw e;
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
        return clOrdIds.next();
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

        if (oeUp && mdUp && !awaitingRestoredSubscription() && orderEntryCheck.get() == null) {
            transitionTo(MarketConnectorState.READY);
        } else {
            // A session not LoggedOn, restored subscriptions with no market
            // data yet, or order entry not yet confirmed (and we're not
            // stopping): CONNECTING if we haven't yet seen a successful
            // logon, else DEGRADED.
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

    /**
     * Give up a connector that was never handed to its agent: it becomes
     * {@link MarketConnectorState#FAILED}, telling nobody, so that its
     * sessions closing does not start the reconnect cycle, and no check
     * of order entry is sent again. Its sessions are logged out by the
     * caller.
     */
    void abandon() {
        state.set(MarketConnectorState.FAILED);
        orderEntryCheck.set(null);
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

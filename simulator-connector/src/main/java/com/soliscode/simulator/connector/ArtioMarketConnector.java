/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ConnectorNotReadyException;
import com.soliscode.simulator.agent.api.DealerQuote;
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
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteCounter;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.SessionMode;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.agent.api.TradingStatusEvent;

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
 * record of active market-data subscriptions, and the trading-status
 * state, which is guarded by its own lock (T-0088); a change of state
 * and the event telling the agent of it are made under another, a leaf
 * lock (T-0131); no other mutable state is touched concurrently.
 *
 * <p>The state is decided on three threads: the library's poll thread
 * (a session down, market data, a reject, the check's answer), the timer
 * (a session up in a reconnect, a failed subscription) and the thread
 * making the connector (its first logon), and once by {@link #disconnect}
 * on its caller's thread. A session counts up only once reported up, since
 * Artio has it logged on before its report has run. A decision reads them
 * outside {@link #stateLock}, since reading one takes its library's lock,
 * which the poll thread holds when it takes {@code stateLock}; it commits
 * under the lock only if no later decision, session report or explicit
 * change has started since (T-0132, F-003 R-04). Nothing is sent under
 * the lock: the status requests a {@code READY} owes go after it.
 *
 * <p>Market-data subscriptions (F-003 R-10, R-14). A subscription that
 * has been sent is not yet one that is in effect: a request the market
 * loses or ignores sends no reject. (Before the market's release 1.0.4
 * it lost one that arrived straight after logon.) So every
 * subscription is pending until market data has arrived for each of
 * its instruments. A pending subscription is sent again when a wait,
 * doubled at each request, passes with none of its instruments confirmed,
 * and reported to the agent as failed if the market rejects it, the
 * allowed requests run out, or the policy's deadline passes.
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
public final class ArtioMarketConnector implements MarketConnector, OrderEntryEvents {

    /** The symbol of the order-entry check: one no market lists, so that the check is rejected. */
    static final String CHECK_SYMBOL = "SIM-ORDER-ENTRY-CHECK";
    private static final Logger LOG = LoggerFactory.getLogger(ArtioMarketConnector.class);
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final long CHECK_QUANTITY = 1L;
    private static final long CHECK_PRICE_TICKS = 1L;
    /** Checks whose answers are still recognised: many more than one logon sends by default. */
    private static final int CHECK_IDS_KEPT = 256;
    /** Status requests awaiting their first answer that are remembered: more than a large table's instruments. */
    private static final int STATUS_REQUESTS_KEPT = 16_384;

    private final AgentId agentId;
    private final KernelHandle kernel;
    private final MailboxSink mailbox;
    private final SessionSender orderEntrySession;
    private final SessionSender marketDataSession;
    private final SessionMode sessionMode;
    /** Every ClOrdID this connector sends, the agent's and the checks' (R-19). */
    private final ClOrdIdSource clOrdIds = new ClOrdIdSource();
    private final AtomicLong mdReqSequence = new AtomicLong();
    private final AtomicLong statusReqSequence = new AtomicLong();
    /**
     * Set when a session carrying order entry goes down after the first
     * {@code READY}, cleared by the next {@code READY}, which reports it as
     * {@code orderEntryReconnected} (T-0131, F-003 R-25).
     */
    private final AtomicBoolean orderEntryDownSinceReady = new AtomicBoolean();
    /**
     * Whether each session has been reported up and not since down (T-0132).
     * Artio counts a session logged on before it is reported: during a
     * reconnect's wait for the resend, and before the report starts the check
     * of order entry or restores the subscriptions. A decision counts a
     * session up only if it is both reported and logged on, so no {@code
     * READY} comes between a logon and its report. Cleared first on a drop,
     * set last on a logon; in shared mode the one session sets both.
     */
    private volatile boolean orderEntryReported;
    private volatile boolean marketDataReported;
    /** Whether the connector has been {@code READY} at least once. */
    private volatile boolean everReady;
    /** Which session carries the status requests, or none (R-22). */
    private volatile TradingStatusRequests statusRequests = TradingStatusRequests.ORDER_ENTRY;
    /** Whether the status requests subscribe to changes or ask only where each instrument stands (R-22). */
    private volatile TradingStatusRequestType statusRequestType = TradingStatusRequestType.SUBSCRIBE;
    /**
     * Set when the session carrying the status requests logs on again: the
     * market's subscriptions went down with it, so every instrument told its
     * status is subscribed to anew once the connector is READY again.
     */
    private final AtomicBoolean statusSubscriptionsOwed = new AtomicBoolean();
    /**
     * Set when the other session logs on again: it may have missed changes the
     * market sends unasked, so where each instrument stands is asked for once
     * READY again. Its subscription, on the session that stayed up, is in place.
     */
    private final AtomicBoolean statusSnapshotsOwed = new AtomicBoolean();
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
    /**
     * Makes a change of state, the {@code orderEntryReconnected} it takes,
     * the enqueue of its {@link SessionStateEvent}, and what the reconnector
     * is told one step (T-0131, T-0132): the poll thread, the timer and the
     * creating thread can change the state at once, and without it the agent
     * could be told the changes out of order, or a {@code READY} could carry
     * another's flag. A leaf lock: while it is held nothing is sent and no
     * other lock of the connector or a library is taken, only the mailbox's
     * own, whose sinks never call a connector, and the timer's queue, through
     * the {@link Reconnector}, whose {@link ReconnectScheduler#scheduleIn}
     * only queues. So it may be taken under a library's lock (the poll thread
     * reporting a session's change) and never the other way round, and adds
     * no cycle. Reads of the state stay lock-free, through the atomic.
     */
    private final Object stateLock = new Object();
    /**
     * Orders the decisions of {@link #recomputeAggregateState} (T-0132): each
     * takes the next number before it reads anything and commits only while
     * it is still the latest. A session's report raises it first, and an
     * explicit change after setting the state, so a decision taken from what
     * either has since changed is dropped.
     */
    private final AtomicLong decisionVersion = new AtomicLong();

    /** Every subscription in effect or being established; re-sent if the market-data session is re-established. */
    private final List<MarketDataSubscriptionRequest> activeSubscriptions = new CopyOnWriteArrayList<>();
    /**
     * Guards the six trading-status fields below (T-0088): the poll thread, the
     * agent and the timer reach them. Taken after a library's lock, never before
     * one: nothing is sent while it is held.
     */
    private final Object tradingStatusLock = new Object();
    /**
     * The status requests whose first answer has not come, by {@code
     * SecurityStatusReqID}: a status naming one answers it; a later one
     * naming it is a change sent on the subscription. The oldest are let go,
     * for a market that answers none.
     */
    private final Map<String, String> unansweredStatusRequests = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<String, String> eldest) {
            return size() > STATUS_REQUESTS_KEPT;
        }
    };
    /** The instruments of the subscriptions active, being sent, or failed, whose trading status the agent is told. */
    private final Set<String> subscribedInstruments = new HashSet<>();
    /** The latest status saying a phase, by instrument, subscribed or not, told the agent when it subscribes. */
    private final Map<String, TradingStatusEvent> latestTradingStatus = new HashMap<>();
    /** The last trading status told the agent, by instrument, as {@code 326/625}. */
    private final Map<String, String> lastTradingStatus = new HashMap<>();
    /** Instruments told an unasked status since the connector last asked for theirs: a later answer is stale. */
    private final Set<String> toldSinceAsked = new HashSet<>();
    /** The session each instrument's trading status is taken from: the first to send one since the sessions changed. */
    private final Map<String, Long> tradingStatusSource = new HashMap<>();
    /** Subscriptions that failed after being sent: their instruments' trading status is still told (T-0088). */
    private final List<MarketDataSubscriptionRequest> failedSubscriptions = new CopyOnWriteArrayList<>();
    /** Subscriptions that have been sent but not yet confirmed by market data. */
    private final List<PendingSubscription> pendingSubscriptions = new CopyOnWriteArrayList<>();
    /**
     * Nonzero while a restore of the subscriptions is owed: set when the session carrying market data drops, or
     * is asked to after a refused re-send, and cleared once the subscriptions have been re-sent. Each setting is a
     * token of its own, so that a disconnect found not taken withdraws only its own (T-0133).
     */
    private final AtomicLong restoreOwed = new AtomicLong();
    private final AtomicLong restoreTokens = new AtomicLong();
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
     *
     * @param agentIdArg    the agent the connector serves
     * @param kernelArg     the agent's kernel handle, for the time
     * @param mailboxArg    where the connector delivers the agent's events
     * @param orderEntryArg the order-entry session
     * @param marketDataArg the market-data session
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
     *
     * @param agentIdArg       the agent the connector serves
     * @param kernelArg        the agent's kernel handle, for the time
     * @param mailboxArg       where the connector delivers the agent's events
     * @param sharedSessionArg the one session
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

    /**
     * The session topology this connector was constructed for.
     *
     * @return split or shared
     */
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
     * The time an inbound event is stamped with: the agent's simulated time (F-003 R-33).
     *
     * @return the kernel's current time
     */
    @Override
    public long currentTime() {
        return kernel.currentTime();
    }

    /**
     * Attach a {@link Reconnector}. Calling this is opt-in; without a
     * reconnector the connector does not retry dropped sessions. Per
     * F-003 R-10. Must be called before {@link #connect()}.
     *
     * @param reconnectorArg the reconnector to run when a session drops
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
     *
     * @return the count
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
     *
     * @param mode one request for all the instruments, or one for each
     */
    public void setSubscriptionRequestMode(final SubscriptionRequestMode mode) {
        this.requestMode = Objects.requireNonNull(mode, "mode");
    }

    /**
     * Choose the session that carries the connector's {@code
     * SecurityStatusRequest}s, or none (F-003 R-22). Must be called
     * before the first {@link #subscribe}.
     *
     * @param requests the session to send them on, or none
     */
    public void setTradingStatusRequests(final TradingStatusRequests requests) {
        this.statusRequests = Objects.requireNonNull(requests, "requests");
    }

    /**
     * Choose whether the connector's {@code SecurityStatusRequest}s
     * subscribe to each instrument's changes ({@code 263=1}) or ask only
     * where it stands ({@code 263=0}), for a venue that refuses a
     * subscription (F-003 R-22). Must be called before the first {@link
     * #subscribe}.
     *
     * @param type subscribe or snapshot
     */
    public void setTradingStatusRequestType(final TradingStatusRequestType type) {
        this.statusRequestType = Objects.requireNonNull(type, "type");
    }

    /**
     * Number of times a subscription request has been sent again
     * because no market data confirmed the previous one.
     *
     * @return the count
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

    /**
     * Drop the connection as a network fault would (T-0131, F-003 R-25):
     * disconnect each session at the transport, with no {@code Logout}, so
     * that the market sees a disconnect, and the connector goes {@code
     * DEGRADED} and reconnects under its policy as after any drop. Not on
     * {@link MarketConnector}: an agent never drops its own connection; the
     * run calls it for the drops a scenario asks for (F-008 R-15).
     *
     * @return whether it dropped: false unless the connector is {@code READY}
     */
    public boolean dropConnection() {
        if (currentState() != MarketConnectorState.READY) {
            return false;
        }
        LOG.info("Connector for agent {}: dropping its connection on purpose", agentId);
        orderEntrySession.requestDisconnect();
        if (sessionMode == SessionMode.SPLIT) {
            marketDataSession.requestDisconnect();
        }
        return true;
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
        // In SHARED mode one session carries both roles.
        if (sessionMode == SessionMode.SPLIT) {
            leave(marketDataSession);
        }
        final ReconnectScheduler scheduler = logoutScheduler;
        if (scheduler != null) {
            scheduler.scheduleIn(logoutTimeoutNanos, this::dropSessionsStillConnected);
        }
        // A session not connected reports no close, so nothing else would take the connector to STOPPED.
        if (!orderEntrySession.isConnected() && !marketDataSession.isConnected()) {
            recomputeAggregateState();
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
        if (sessionMode == SessionMode.SPLIT && !marketDataClosed) {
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
        // And its instruments' trading status: what the market has said of them already, and what it says at once.
        synchronized (tradingStatusLock) {
            subscribedInstruments.addAll(request.instruments());
            for (final String instrument : request.instruments()) {
                final TradingStatusEvent latest = latestTradingStatus.get(instrument);
                if (latest != null) {
                    tellTradingStatus(latest);
                }
            }
        }
        try {
            sendPending(pending);
        } catch (final ConnectorNotReadyException e) {
            // Never sent: the caller is told, and nothing is replayed later.
            pendingSubscriptions.remove(pending);
            recomputeSubscribedInstruments();
            throw e;
        }
        activeSubscriptions.add(request);
        requestTradingStatus(request.instruments(), FixOutboundMessage.SubscriptionType.SUBSCRIBE);
    }

    /**
     * Ask the market for each instrument's trading status (T-0088): a
     * market may send none for an instrument in the phase it started in,
     * so an agent would not learn that it is closed, or trading, until it
     * changes. One {@code SecurityStatusRequest} (35=e) for each, on the
     * session {@link #setTradingStatusRequests} names, or none: a
     * subscription ({@code 263=1}), for where it stands and every change
     * after, or, for an instrument already subscribed to on a session that
     * stayed up, a snapshot ({@code 263=0}); every request is a snapshot
     * when {@link #setTradingStatusRequestType} says so, and changes are
     * then what the market sends unasked. Every subscribed instrument is
     * asked for, whether or not the agent acts on phases: the connector
     * knows nothing of its agent, and keeps the latest status of each for
     * telling at subscribe. No {@code 263=2} is ever sent: nothing
     * unsubscribes while connected, and a market's subscriptions end with
     * the session they were made on. A market that does not answer leaves
     * the agent with what it sends unasked; a request the session cannot
     * take is logged, and the rest of these are not sent.
     */
    private void requestTradingStatus(final List<String> instruments,
                                      final FixOutboundMessage.SubscriptionType type) {
        final TradingStatusRequests requests = statusRequests;
        if (requests == TradingStatusRequests.NONE) {
            return;
        }
        final SessionSender session = requests == TradingStatusRequests.MARKET_DATA
                ? marketDataSession : orderEntrySession;
        final String sessionName = requests == TradingStatusRequests.MARKET_DATA ? "MD" : "OE";
        final FixOutboundMessage.SubscriptionType sent = statusRequestType == TradingStatusRequestType.SNAPSHOT
                ? FixOutboundMessage.SubscriptionType.SNAPSHOT : type;
        for (final String instrument : instruments) {
            final String id = agentId.value() + "-ST-" + statusReqSequence.incrementAndGet();
            synchronized (tradingStatusLock) {
                toldSinceAsked.remove(instrument);
                unansweredStatusRequests.put(id, instrument);
            }
            try {
                send(session, new FixOutboundMessage.SecurityStatusRequest(id, instrument, sent), sessionName);
            } catch (final ConnectorNotReadyException e) {
                synchronized (tradingStatusLock) {
                    unansweredStatusRequests.remove(id);
                }
                LOG.warn("Connector for agent {}: could not ask for the trading status of {} and later ones: {}",
                        agentId, instrument, e.getMessage());
                return;
            }
        }
    }

    /** The instruments of every subscription active, being sent, or failed, after one has gone. */
    private void recomputeSubscribedInstruments() {
        synchronized (tradingStatusLock) {
            subscribedInstruments.clear();
            activeSubscriptions.forEach(request -> subscribedInstruments.addAll(request.instruments()));
            pendingSubscriptions.forEach(pending -> subscribedInstruments.addAll(pending.request.instruments()));
            failedSubscriptions.forEach(request -> subscribedInstruments.addAll(request.instruments()));
        }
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

    @Override
    public QuoteReqId requestQuote(final RfqRequest request) {
        Objects.requireNonNull(request, "request");
        ensureReady(null);
        // Every RFQ id from the ClOrdID source, so none repeats another id the session sends (R-23).
        final QuoteReqId id = new QuoteReqId(nextClOrdId().value());
        // The request whole, with the dealers it names (T-0122, R-27).
        sendOrderEntry(new FixOutboundMessage.QuoteRequest(id, List.of(request)));
        return id;
    }

    /** One {@code QuoteRequest} with an entry per line, in order (T-0119, F-003 R-26). */
    @Override
    public QuoteReqId requestQuoteList(final List<RfqRequest> lines) {
        Objects.requireNonNull(lines, "lines");
        if (lines.size() < 2) {
            throw new IllegalArgumentException("a list has two lines or more, was: " + lines.size());
        }
        final Set<String> seen = new HashSet<>();
        for (final RfqRequest line : lines) {
            Objects.requireNonNull(line, "line");
            if (!seen.add(line.instrument())) {
                throw new IllegalArgumentException("instrument " + line.instrument() + " is on two lines");
            }
        }
        ensureReady(null);
        final QuoteReqId id = new QuoteReqId(nextClOrdId().value());
        sendOrderEntry(new FixOutboundMessage.QuoteRequest(id, lines));
        return id;
    }

    @Override
    public ClOrdId acceptQuote(final QuoteAcceptance acceptance) {
        Objects.requireNonNull(acceptance, "acceptance");
        ensureReady(null);
        final ClOrdId quoteRespId = nextClOrdId();
        sendOrderEntry(new FixOutboundMessage.QuoteResponse(quoteRespId.value(), acceptance.quote(),
                FixOutboundMessage.QuoteResponse.HIT_LIFT, acceptance.instrument(), acceptance.side(),
                acceptance.quantity()));
        return quoteRespId;
    }

    @Override
    public void passQuote(final QuoteId quote, final String instrument) {
        Objects.requireNonNull(quote, "quote");
        Objects.requireNonNull(instrument, "instrument");
        ensureReady(null);
        sendOrderEntry(new FixOutboundMessage.QuoteResponse(nextClOrdId().value(), quote,
                FixOutboundMessage.QuoteResponse.PASS, instrument, null, 0L));
    }

    @Override
    public QuoteId sendQuote(final DealerQuote quote) {
        Objects.requireNonNull(quote, "quote");
        ensureReady(null);
        final QuoteId id = new QuoteId(nextClOrdId().value());
        // Both sides of a two-way quote, or the requester's side alone (T-0124, F-003 R-28).
        sendOrderEntry(new FixOutboundMessage.Quote(quote.request(), id, quote.instrument(), quote.bidPriceTicks(),
                quote.offerPriceTicks(), quote.quantity(), quote.counter(), quote.lifeNanos()));
        return id;
    }

    /** A counter on a quote shown (T-0121, F-003 R-29): 694=2 with the side, size and price. */
    @Override
    public ClOrdId counterQuote(final QuoteCounter counter) {
        Objects.requireNonNull(counter, "counter");
        ensureReady(null);
        final ClOrdId quoteRespId = nextClOrdId();
        sendOrderEntry(new FixOutboundMessage.QuoteResponse(quoteRespId.value(), counter.quote(),
                FixOutboundMessage.QuoteResponse.COUNTER, counter.instrument(), counter.side(), counter.quantity(),
                counter.priceTicks()));
        return quoteRespId;
    }

    /** A dealer's accept of a counter on its own quote (T-0121): 694=1 at the counter's price, no side or size. */
    @Override
    public ClOrdId acceptCounter(final QuoteId ownQuote, final String instrument, final long priceTicks) {
        Objects.requireNonNull(ownQuote, "ownQuote");
        Objects.requireNonNull(instrument, "instrument");
        if (priceTicks <= 0) {
            throw new IllegalArgumentException("priceTicks must be positive, was: " + priceTicks);
        }
        ensureReady(null);
        final ClOrdId quoteRespId = nextClOrdId();
        sendOrderEntry(new FixOutboundMessage.QuoteResponse(quoteRespId.value(), ownQuote,
                FixOutboundMessage.QuoteResponse.HIT_LIFT, instrument, null, 0L, priceTicks));
        return quoteRespId;
    }

    /** A dealer's decline of a counter on its own quote (T-0121): 694=6, the quote standing. */
    @Override
    public void declineCounter(final QuoteId ownQuote, final String instrument) {
        Objects.requireNonNull(ownQuote, "ownQuote");
        Objects.requireNonNull(instrument, "instrument");
        ensureReady(null);
        sendOrderEntry(new FixOutboundMessage.QuoteResponse(nextClOrdId().value(), ownQuote,
                FixOutboundMessage.QuoteResponse.PASS, instrument, null, 0L));
    }

    @Override
    public void withdrawQuote(final QuoteReqId request, final QuoteId quote, final String instrument) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(quote, "quote");
        Objects.requireNonNull(instrument, "instrument");
        ensureReady(null);
        sendOrderEntry(new FixOutboundMessage.QuoteCancel(request, quote, instrument));
    }

    @Override
    public void declineRequest(final QuoteReqId request, final String instrument) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(instrument, "instrument");
        ensureReady(null);
        sendOrderEntry(new FixOutboundMessage.QuoteRequestReject(request, instrument));
    }

    @Override
    public QuoteStatusReqId requestQuoteStatus(final String instrument) {
        Objects.requireNonNull(instrument, "instrument");
        ensureReady(null);
        final QuoteStatusReqId id = new QuoteStatusReqId(nextClOrdId().value());
        sendOrderEntry(new FixOutboundMessage.QuoteStatusRequest(id, instrument));
        return id;
    }

    // ---- Inbound dispatch (called from transport I/O thread) ---------------

    /**
     * Deliver an RFQ message to the agent's mailbox (T-0087, R-23). The
     * connector keeps no RFQ state, so it passes on every one.
     *
     * @param event the message, decoded
     */
    public void onRfq(final RfqEvent event) {
        Objects.requireNonNull(event, "event");
        mailbox.enqueue(agentId, event);
    }

    /**
     * Deliver a {@code BusinessMessageReject} (35=j) to the agent's mailbox (T-0087).
     *
     * @param event the reject, decoded
     */
    @Override
    public void onBusinessReject(final BusinessRejectEvent event) {
        Objects.requireNonNull(event, "event");
        mailbox.enqueue(agentId, event);
    }


    /**
     * Deliver an inbound execution report to the agent's mailbox. Called
     * by the underlying transport adapter when a FIX {@code
     * ExecutionReport} (35=8) arrives on the order-entry session.
     *
     * @param event the report, decoded
     */
    @Override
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
    @Override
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
     *
     * @param event the update, decoded
     */
    public void onMarketData(final MarketDataEvent event) {
        Objects.requireNonNull(event, "event");
        if (!pendingSubscriptions.isEmpty()) {
            confirmSubscriptions(event.instrument());
        }
        mailbox.enqueue(agentId, event);
    }

    /**
     * Deliver an instrument's trading status to the agent's mailbox
     * (T-0088). Called by the transport adapter when a FIX {@code
     * SecurityStatus} (35=f) arrives on either session. Only an
     * instrument the agent has subscribed to is told, since a market may
     * send every instrument's status to every session; the latest of
     * every instrument is kept, and told when the agent subscribes to it,
     * since a market may send it before then. One sent in the moments of
     * the first logon, before the sessions reach this connector, is not
     * seen (the bootstrap routes them only once both have logged on); the
     * request made at subscribe asks for it again.
     *
     * <p>A market may send each status on both of an agent's sessions,
     * and one session may lag the other, so that a status from it comes
     * after a newer one from the other. An instrument's statuses are
     * therefore taken from one session only, the first to send one since
     * the sessions last changed ({@link #onSessionStateChange}); and a
     * status the agent was last told, the same {@code
     * SecurityTradingStatus} and {@code TradingSessionSubID}, is not told
     * again.
     *
     * <p>An answer to the connector's own {@code SecurityStatusRequest}
     * says where the instrument stands, but does not choose the session
     * statuses are taken from: a market may answer on the session it was
     * asked on and send its changes on the other. Only an unasked status
     * that says a phase chooses the session, or makes a later answer
     * stale: news (an imbalance, {@link TradingStatusEvent.Phase#INFORMATION})
     * or a status of no known meaning says nothing of where the
     * instrument stands, and is told without either.
     *
     * @param event the status, decoded
     * @param sessionId the Artio session it arrived on
     * @param answer    whether it answers a request (see {@link
     *                  #onSecurityStatus})
     */
    public void onTradingStatus(final TradingStatusEvent event, final long sessionId, final boolean answer) {
        Objects.requireNonNull(event, "event");
        final TradingStatusEvent.Phase phase = event.phase();
        final boolean saysPhase =
                phase != TradingStatusEvent.Phase.INFORMATION && phase != TradingStatusEvent.Phase.UNKNOWN;
        // Under the lock: the agent subscribes, and the timer fails subscriptions, on threads of their own.
        synchronized (tradingStatusLock) {
            if (!answer) {
                final Long source = saysPhase
                        ? tradingStatusSource.putIfAbsent(event.instrument(), sessionId)
                        : tradingStatusSource.get(event.instrument());
                if (source != null && source != sessionId) {
                    return;
                }
                if (saysPhase) {
                    toldSinceAsked.add(event.instrument());
                }
            } else if (toldSinceAsked.contains(event.instrument())) {
                // The market has said something since it was asked: the answer may be older than that.
                return;
            }
            // The latest that says a phase, for telling at subscribe: news after a call must not hide the call.
            if (saysPhase) {
                latestTradingStatus.put(event.instrument(), event);
            }
            if (subscribedInstruments.contains(event.instrument())) {
                tellTradingStatus(event);
            }
        }
    }

    /**
     * A {@code SecurityStatus} as it came (T-0088): whether it answers a
     * request is read from it here. It answers one when it names, in
     * {@code SecurityStatusReqID} (324), a request of the connector's not
     * yet answered; a later status naming the same request is a change
     * the market sends on that subscription ({@code 263=1}), taken as an
     * unasked one. Without 324, it answers one when its {@code
     * UnsolicitedIndicator} (325) is {@code N}.
     *
     * @param requestId  its {@code SecurityStatusReqID}, if it has one
     * @param solicited  whether its {@code UnsolicitedIndicator} is {@code N}
     */
    void onSecurityStatus(final TradingStatusEvent event, final long sessionId, final @Nullable String requestId,
                          final boolean solicited) {
        synchronized (tradingStatusLock) {
            final boolean answer = requestId == null ? solicited : unansweredStatusRequests.remove(requestId) != null;
            onTradingStatus(event, sessionId, answer);
        }
    }

    /** Tell the agent the status, unless it is the one it was last told; under the trading-status lock. */
    private void tellTradingStatus(final TradingStatusEvent event) {
        final String status = event.securityTradingStatus() + "/" + event.tradingSessionSubId();
        if (!status.equals(lastTradingStatus.put(event.instrument(), status))) {
            mailbox.enqueue(agentId, event);
        }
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
     *
     * @param role        the session's role
     * @param nowLoggedOn whether it is now logged on
     */
    @Override
    public void onSessionStateChange(final SessionRole role, final boolean nowLoggedOn) {
        Objects.requireNonNull(role, "role");
        // First, before any input changes: a decision taken from the sessions before this report is dropped
        // (T-0132), so that it cannot commit a READY that takes the drop recorded below.
        decisionVersion.incrementAndGet();
        if (!nowLoggedOn) {
            // Down at once for every decision from here on; set again only at the end of its next logon's report.
            if (carriesOrderEntry(role)) {
                orderEntryReported = false;
            }
            if (carriesMarketData(role)) {
                marketDataReported = false;
            }
        }
        // A session came or went: each instrument's statuses are taken from whichever sends one next.
        synchronized (tradingStatusLock) {
            tradingStatusSource.clear();
        }
        if (!nowLoggedOn) {
            onSessionDropped(role);
        } else {
            onSessionLoggedOn(role);
        }
        recomputeAggregateState();
    }

    /** The part of a session's state report that a drop makes: closed, its check and subscriptions gone. */
    private void onSessionDropped(final SessionRole role) {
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
            synchronized (stateLock) {
                // With the READY that takes it, so a drop is never reported by a READY before it.
                if (everReady) {
                    orderEntryDownSinceReady.set(true);
                }
            }
        }
        if (carriesMarketData(role)) {
            // Whatever was pending went down with the session; the
            // restore after re-logon starts every subscription afresh.
            restoreOwed.set(restoreTokens.incrementAndGet());
            pendingSubscriptions.clear();
        }
    }

    /** The part of a session's state report that a logon makes: its check, its owed requests and restores. */
    private void onSessionLoggedOn(final SessionRole role) {
        if (role == SessionRole.ORDER_ENTRY) {
            startOrderEntryCheck();
        }
        // Statuses the session missed while it was down may not be sent again: ask (T-0088), once the
        // connector is READY again, past the window after a logon in which a market may lose orders.
        if (carriesStatusRequests(role)) {
            statusSubscriptionsOwed.set(true);
        } else {
            statusSnapshotsOwed.set(true);
        }
        if (restoreOwed.get() != 0L && marketDataSession.isLoggedOn() && restoreOwed.getAndSet(0L) != 0L) {
            restoreSubscriptions();
        }
        // Last, once the check is started and the subscriptions restored: only now may a decision count it up.
        if (carriesOrderEntry(role)) {
            orderEntryReported = true;
        }
        if (carriesMarketData(role)) {
            marketDataReported = true;
        }
    }

    /** In shared mode the single session carries order entry whatever role it reports. */
    private boolean carriesOrderEntry(final SessionRole role) {
        return role == SessionRole.ORDER_ENTRY || sessionMode == SessionMode.SHARED;
    }

    /** In shared mode the single session carries market data whatever role it reports. */
    private boolean carriesMarketData(final SessionRole role) {
        return role == SessionRole.MARKET_DATA || sessionMode == SessionMode.SHARED;
    }

    /** Whether the session in this role carries the status requests; with none sent, neither does. */
    private boolean carriesStatusRequests(final SessionRole role) {
        return switch (statusRequests) {
            case ORDER_ENTRY -> carriesOrderEntry(role);
            case MARKET_DATA -> carriesMarketData(role);
            case NONE -> false;
        };
    }

    /**
     * Send every remembered subscription on the re-established market-data session. Every one is pending before
     * the first is sent, so that a drop's report clears them all together. If one is refused, the session is asked
     * to disconnect, and those after it are not sent now: each is given a check instead, which sends it once the
     * wait passes, so that none is lost if the disconnect is never taken (T-0133).
     */
    private void restoreSubscriptions() {
        final List<PendingSubscription> restores = new ArrayList<>(activeSubscriptions.size());
        for (final MarketDataSubscriptionRequest request : activeSubscriptions) {
            restores.add(new PendingSubscription(request, true));
        }
        pendingSubscriptions.addAll(restores);
        for (int i = 0; i < restores.size(); i++) {
            try {
                sendPending(restores.get(i));
            } catch (final ConnectorNotReadyException e) {
                dropMarketDataSessionAfterFailedResend(restores.get(i));
                for (final PendingSubscription unsent : restores.subList(i + 1, restores.size())) {
                    // Does nothing if the drop's report has cleared it, or clears it when it comes.
                    armConfirmation(unsent, Math.min(confirmPolicy.waitAfterSend(1), confirmPolicy.deadlineNanos()));
                }
                if (i + 1 < restores.size()) {
                    LOG.warn("Connector for agent {}: {} market-data subscription(s) after the refused one left to "
                            + "their checks", agentId, restores.size() - i - 1);
                }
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
        // Counted before the requests go, so that market data arriving at once is progress in this wait.
        pending.unconfirmedAtArm = pending.unconfirmed.size();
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
        // Never past the deadline: after waits with progress, less may be left than the doubled wait.
        armConfirmation(pending, Math.min(confirmPolicy.waitAfterSend(sendNumber),
                confirmPolicy.deadlineNanos() - pending.waitedNanos.get()));
    }

    /** Schedule the next look at whether market data has confirmed the subscription, after {@code waitNanos}. */
    private void armConfirmation(final PendingSubscription pending, final long waitNanos) {
        final ReconnectScheduler scheduler = confirmationScheduler;
        if (scheduler != null) {
            final int arm = pending.arms.incrementAndGet();
            scheduler.scheduleIn(waitNanos, () -> checkConfirmed(pending, arm, waitNanos));
        }
    }

    private void sendRequest(final PendingSubscription pending, final List<String> instruments) {
        final FixOutboundMessage.MarketDataRequest msg = subscribeMessage(pending.request, instruments);
        pending.mdReqIds.add(msg.mdReqId());
        send(marketDataSession, msg, "MD");
    }

    /**
     * Runs when a wait for market data passes (F-003 R-14). A market slow
     * to serve many subscriptions at once is not failing: if any of the
     * subscription's instruments was confirmed during the wait, nothing is
     * sent and no request is counted, and the same wait begins again for
     * the rest. Only a whole wait with none confirmed sends the request
     * again, the next wait twice as long, or reports the subscription as
     * failed once the allowed requests are used up. However it goes, the
     * remainder fails once the policy's deadline has passed since the
     * first request, so that a market confirming one instrument a minute
     * cannot hold a subscription forever.
     */
    private void checkConfirmed(final PendingSubscription pending, final int arm, final long waitNanos) {
        if (!pendingSubscriptions.contains(pending) || pending.arms.get() != arm) {
            return;
        }
        if (!marketDataSession.isLoggedOn()) {
            // The session is down; its re-establishment starts over.
            return;
        }
        final int sendNumber = pending.sends.get();
        if (sendNumber == 0) {
            // Left unsent by a restore that was refused (T-0133): its first request, counted from here.
            sendOrDropSession(pending);
            return;
        }
        waitAgainOrResend(pending, sendNumber, waitNanos);
    }

    /**
     * The rest of a confirmation check, for a subscription already sent {@code sendNumber} times and unconfirmed
     * after a wait of {@code waitNanos}: fail it past the deadline, wait again on progress, fail it with its
     * requests used up, or send it again.
     */
    private void waitAgainOrResend(final PendingSubscription pending, final int sendNumber, final long waitNanos) {
        // Saturating: with very many requests allowed, the waits and the deadline reach Long.MAX_VALUE.
        final long waited = pending.waitedNanos.accumulateAndGet(waitNanos,
                (sum, wait) -> sum > Long.MAX_VALUE - wait ? Long.MAX_VALUE : sum + wait);
        final long deadline = confirmPolicy.deadlineNanos();
        final int unconfirmed = pending.unconfirmed.size();
        if (waited >= deadline) {
            failSubscription(pending, MarketDataSubscriptionFailedEvent.Reason.NO_MARKET_DATA,
                    "no market data for " + pending.unconfirmed + " after " + sendNumber + " request(s)");
            return;
        }
        if (unconfirmed < pending.unconfirmedAtArm) {
            // Progress, not failure: wait the same again for the rest, up to the deadline.
            pending.unconfirmedAtArm = unconfirmed;
            armConfirmation(pending, Math.min(waitNanos, deadline - waited));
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
        sendOrDropSession(pending);
    }

    /** Send the pending subscription's request; if it cannot be sent, drop the market-data session for it. */
    private void sendOrDropSession(final PendingSubscription pending) {
        try {
            sendPending(pending);
        } catch (final ConnectorNotReadyException _) {
            dropMarketDataSessionAfterFailedResend(pending);
        }
    }

    /**
     * A subscription could not be sent again at all. Disconnect the
     * market-data session: the reconnect cycle re-establishes it and
     * restores every subscription, and the connector is not {@code
     * READY} in the meantime. If the session is still logged on after
     * the request, the disconnect was not taken: the restore it owed is
     * withdrawn, and the pending subscriptions are left to their checks
     * (T-0133).
     */
    private void dropMarketDataSessionAfterFailedResend(final PendingSubscription pending) {
        LOG.error("Connector for agent {}: could not re-send the subscription to {}; "
                + "dropping the market-data session so reconnect retries", agentId, pending.request.instruments());
        final long token = restoreTokens.incrementAndGet();
        final long owedBefore = restoreOwed.getAndSet(token);
        final boolean wasConnected = marketDataSession.isConnected();
        marketDataSession.requestDisconnect();
        if (marketDataSession.isLoggedOn()) {
            // Not taken, so no drop will be reported and no logon will restore: withdraw the restore this asked
            // for, so that a later logon of order entry does not send every subscription again. Only its own:
            // what a drop owed before it is put back, and a drop since has replaced it. The checks carry the
            // subscriptions still pending (T-0133).
            if (restoreOwed.compareAndSet(token, owedBefore)) {
                LOG.warn("Connector for agent {}: the market-data session did not take the disconnect; "
                        + "its pending subscriptions are left to their checks", agentId);
            }
        }
        // Left pending until the drop's report clears them, so that no decision reads the session still up with
        // nothing pending and reports READY first (T-0132). A session already closed reports nothing: clear now.
        if (!wasConnected) {
            pendingSubscriptions.clear();
            return;
        }
        // Its send threw before arming a check: armed now, so that if the disconnect is never taken and the
        // session stays up, the subscription is sent again or fails rather than holding the connector DEGRADED.
        armConfirmation(pending, Math.min(confirmPolicy.waitAfterSend(Math.max(1, pending.sends.get())),
                confirmPolicy.deadlineNanos() - pending.waitedNanos.get()));
    }

    /** Give up on a subscription and tell the agent. */
    private void failSubscription(final PendingSubscription pending,
                                  final MarketDataSubscriptionFailedEvent.Reason reason,
                                  final @Nullable String text) {
        if (!pendingSubscriptions.remove(pending)) {
            return;
        }
        activeSubscriptions.remove(pending.request);
        // The agent still trades the instruments, without market data: it is still told their status (T-0088).
        failedSubscriptions.add(pending.request);
        recomputeSubscribedInstruments();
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
        /** Waits scheduled; a check that is not the latest's does nothing. */
        private final AtomicInteger arms = new AtomicInteger();
        /** How long the checks have waited in all since the first request: bounded by the policy's deadline. */
        private final AtomicLong waitedNanos = new AtomicLong();
        /** Instruments still silent when the present wait began: fewer at its end is progress. */
        private volatile int unconfirmedAtArm;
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
            send(orderEntrySession, new FixOutboundMessage.NewOrder(id, orderEntrySession.checkSymbol(), Side.BUY,
                    OrderType.LIMIT, TimeInForce.IMMEDIATE_OR_CANCEL, CHECK_QUANTITY, CHECK_PRICE_TICKS, null), "OE");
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

    /**
     * Decide the state from the sessions, the restored subscriptions and
     * the check of order entry, and commit it (T-0132, F-003 R-04). The
     * inputs are read outside {@link #stateLock}, as reading a session takes
     * its library's lock; the decision commits under it only while its
     * number is still the latest, and maps the inputs to a target from the
     * state as it is then, so it never acts on a state another commit has
     * replaced. A decision overtaken is dropped: the later one, which read at
     * least as late, decides instead.
     */
    private void recomputeAggregateState() {
        // Terminal states are sticky; checked again under the lock.
        if (isTerminal(currentState())) {
            return;
        }
        final long decision = decisionVersion.incrementAndGet();
        // Up only once reported, and still logged on: Artio counts a session up before its report has run.
        final boolean oeUp = orderEntryReported && orderEntrySession.isLoggedOn();
        final boolean mdUp = marketDataReported && marketDataSession.isLoggedOn();
        final boolean whole = oeUp && mdUp && !awaitingRestoredSubscription() && orderEntryCheck.get() == null;
        synchronized (stateLock) {
            if (decisionVersion.get() != decision) {
                return;
            }
            final @Nullable MarketConnectorState target = targetState(currentState(), oeUp, mdUp, whole);
            if (target == null) {
                return;
            }
            changeState(target, target == MarketConnectorState.DEGRADED && !(oeUp && mdUp));
            if (target != MarketConnectorState.READY) {
                return;
            }
        }
        sendOwedStatusRequests();
    }

    /**
     * The state a decision moves to from {@code current}, given whether each session is up and whether the
     * connector is whole; null when it stays: a terminal state, or STOPPING with a session still logged on.
     */
    private static @Nullable MarketConnectorState targetState(final MarketConnectorState current,
            final boolean oeUp, final boolean mdUp, final boolean whole) {
        if (isTerminal(current)) {
            return null;
        } else if (current == MarketConnectorState.STOPPING) {
            // STOPPING → STOPPED once both sessions have left LoggedOn.
            if (oeUp || mdUp) {
                return null;
            }
            return MarketConnectorState.STOPPED;
        } else if (whole) {
            return MarketConnectorState.READY;
        } else if (current == MarketConnectorState.NEW || current == MarketConnectorState.CONNECTING) {
            // A session not LoggedOn, restored subscriptions with no market data yet, or order entry not
            // yet confirmed: CONNECTING if we haven't yet seen a successful logon, else DEGRADED.
            return MarketConnectorState.CONNECTING;
        } else {
            return MarketConnectorState.DEGRADED;
        }
    }

    /**
     * Send the status requests owed, once READY is committed and outside {@link #stateLock}. Each flag taken and
     * cleared in one step, so that a logon in between is not lost.
     */
    private void sendOwedStatusRequests() {
        final boolean subscriptionsOwed = statusSubscriptionsOwed.getAndSet(false);
        final boolean snapshotsOwed = statusSnapshotsOwed.getAndSet(false);
        if (subscriptionsOwed || snapshotsOwed) {
            // Subscribed anew if the session carrying them came back, which covers a snapshot owed too.
            final FixOutboundMessage.SubscriptionType type = subscriptionsOwed
                    ? FixOutboundMessage.SubscriptionType.SUBSCRIBE : FixOutboundMessage.SubscriptionType.SNAPSHOT;
            // Every instrument the agent is told the status of, failed subscriptions' included, once each.
            final List<String> instruments;
            synchronized (tradingStatusLock) {
                instruments = List.copyOf(subscribedInstruments);
            }
            requestTradingStatus(instruments, type);
        }
    }

    private static boolean isTerminal(final MarketConnectorState s) {
        return s == MarketConnectorState.STOPPED || s == MarketConnectorState.FAILED;
    }

    /**
     * Force the connector into a terminal {@link MarketConnectorState#FAILED}
     * state. Intended for the underlying transport adapter to call when
     * logon times out, the counterparty rejects, or reconnect attempts
     * are exhausted.
     *
     * @param reason what failed, for the log; may be null
     */
    public void onFailure(final @Nullable String reason) {
        synchronized (stateLock) {
            final MarketConnectorState prev = state.getAndSet(MarketConnectorState.FAILED);
            decisionVersion.incrementAndGet();
            if (prev != MarketConnectorState.FAILED) {
                LOG.warn("Connector for agent {} → FAILED ({})", agentId, reason);
                mailbox.enqueue(agentId,
                        new SessionStateEvent(kernel.currentTime(), MarketConnectorState.FAILED.name()));
            }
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
        synchronized (stateLock) {
            state.set(MarketConnectorState.FAILED);
            decisionVersion.incrementAndGet();
        }
        orderEntryCheck.set(null);
    }

    /**
     * An explicit change ({@code connect()}, {@code disconnect()}): change
     * the state, tell the agent and end any reconnect cycle, then raise
     * {@link #decisionVersion}, all under {@link #stateLock}. The state is
     * set first, so that a decision taking its number after the change reads
     * the new state, and one that took it before is dropped (T-0132).
     */
    private void transitionTo(final MarketConnectorState target) {
        synchronized (stateLock) {
            changeState(target, false);
            decisionVersion.incrementAndGet();
        }
    }

    /**
     * Under {@link #stateLock}: change the state, if it is a change, and tell
     * the agent; then tell the reconnector, whose calls only change its
     * atomics and queue its next attempt (T-0132). A cycle runs while the
     * connector is {@code DEGRADED} with a session down, and ends at any other
     * state: a connector still {@code CONNECTING} starts none, nor does one
     * only waiting for restored subscriptions or the check of order entry.
     *
     * @param sessionDown whether the decision read a session down, which with
     *                    {@code DEGRADED} needs a reconnect
     */
    private void changeState(final MarketConnectorState target, final boolean sessionDown) {
        final MarketConnectorState previous = state.getAndSet(target);
        if (previous != target) {
            LOG.debug("Connector for agent {}: {} → {}", agentId, previous, target);
            final boolean orderEntryReconnected = target == MarketConnectorState.READY
                    && orderEntryDownSinceReady.getAndSet(false);
            if (target == MarketConnectorState.READY) {
                everReady = true;
            }
            mailbox.enqueue(agentId,
                    new SessionStateEvent(kernel.currentTime(), target.name(), orderEntryReconnected));
        }
        final Reconnector r = reconnector;
        if (r == null) {
            return;
        }
        if (target == MarketConnectorState.DEGRADED && sessionDown) {
            r.sessionDropped();
        } else {
            r.sessionRecovered();
        }
    }
}

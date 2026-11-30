/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.io.File;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import org.agrona.ErrorHandler;
import org.agrona.IoUtil;
import org.agrona.concurrent.AtomicBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.SessionMode;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.exceptions.ConductorServiceTimeoutException;
import io.aeron.exceptions.DriverTimeoutException;
import uk.co.real_logic.artio.ErrorHandlerFactory;
import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.dictionary.FixDictionary;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.SessionConfiguration;
import uk.co.real_logic.artio.session.Session;

/**
 * Per-JVM Artio runtime bootstrap. One instance per agent process
 * lifecycle.
 *
 * <p>Owns the embedded {@link MediaDriver}, the {@link FixEngine}, and
 * the {@link FixLibrary FixLibraries}, each with its own polling thread,
 * shared by every per-agent connector. The lifecycle is start-on-first-use, stop-on-
 * explicit-close: the first call to {@link #createSplitConnector} (or
 * {@link #createSharedConnector}) starts the runtime; {@link #close}
 * tears it down.
 *
 * <p>{@link #createSplitConnector} drives {@code FixLibrary.initiate(...)}
 * to completion with a configurable logon timeout, returning a fully
 * wired {@link ArtioMarketConnector} in the {@code READY} state on
 * success or throwing {@link ArtioInitiationException} on logon
 * failure / timeout. Inbound application messages are routed back to
 * the correct connector via {@link ArtioInboundSessionHandler}, which
 * the bootstrap installs as the library's {@code SessionAcquireHandler}.
 *
 * <p>Threading: a {@link FixLibrary} and its {@link Session}s are not
 * thread-safe, and all of a library's sessions share one outbound
 * publication with the session traffic Artio itself sends from inside
 * {@code poll}. Three kinds of thread need a library here: its poll
 * thread, the thread creating connectors, and the agents' threads
 * sending orders. Every use of a library or one of its sessions
 * therefore holds that library's lock: its poll loop takes the lock
 * around each {@code poll}, and each {@link ArtioSessionSender} on one of
 * its sessions is handed the same lock. See T-0025.
 *
 * <p>Libraries (T-0062): there are {@link BootstrapConfig#libraries} of
 * them in the one engine, each with its own lock and poll thread, so
 * that inbound messages are decoded on several threads and a send waits
 * only for its own library. Each connector is given the next library in
 * turn, and all its sessions, reconnected ones included, belong to it,
 * so its messages are read in order by one thread. Every library reads
 * the engine's whole inbound stream and skips what is another's.
 *
 * <p>Reconnect (F-003 R-10): unless disabled in {@link BootstrapConfig},
 * every connector gets a {@link Reconnector}. When a session drops
 * while its connector is {@code READY}, the reconnector schedules
 * attempts on the bootstrap's reconnect thread, on wall-clock time,
 * with the configured backoff. An attempt re-initiates each of the
 * connector's sessions that is down, points its {@link
 * ArtioSessionSender} at the new session, restores inbound routing,
 * and reports the session up, which returns the connector to {@code
 * READY}. Exhausting the attempts fails the connector.
 *
 * <p>Shutdown: {@link #close} raises a flag and wakes the poll thread,
 * which leaves its loop between two polls. Only once that thread has
 * terminated is the library closed, so no poll can run on a closed
 * library. The thread is never interrupted: an interrupt landing
 * inside {@code poll} would surface as a poll failure. See T-0024.
 *
 * <p>Files (T-0048): everything the runtime writes goes under one
 * working directory, {@code simulator-artio-*} in the temporary folder,
 * created at start: the Aeron directory, the engine's log files, and
 * the engine's and the library's monitoring files. Left to their
 * defaults the last two land in directories of their own beside it,
 * which nothing removes. The working directory is removed by {@link
 * #close} and when a start fails. An engine log directory supplied
 * through {@link BootstrapConfig} is the caller's: Artio empties it at
 * start, and it is left in place afterwards.
 */
public final class ArtioConnectorBootstrap implements AutoCloseable {

    /** The heartbeat interval proposed at logon unless configured: the FIX 4.4 convention. */
    public static final int DEFAULT_HEARTBEAT_INTERVAL_SECONDS = 30;
    /** How long a {@code Logout} waits for its answer unless configured. */
    public static final long DEFAULT_LOGOUT_TIMEOUT_NANOS = 5_000_000_000L;

    /** How many FixLibraries a bootstrap runs unless configured (T-0062). */
    public static final int DEFAULT_LIBRARIES = 4;
    /** The most FixLibraries a bootstrap may run. */
    public static final int MAX_LIBRARIES = 64;
    /** FIXP I/O threads unless configured otherwise (F-003 R-33). */
    public static final int DEFAULT_FIXP_IO_THREADS = 2;
    /** Each FIXP connection's pending-write buffer unless configured otherwise: 256 KiB. */
    public static final int DEFAULT_FIXP_SEND_BUFFER_BYTES = 256 * 1_024;
    /** The most messages a FIXP {@code RetransmitRequest} asks for unless configured otherwise. */
    public static final int DEFAULT_FIXP_RETRANSMIT_BATCH = 1_000;

    /** How long closing the FIX engine may take before it is abandoned (T-0066). */
    static final long CLOSE_BOUND_SECONDS = 15L;

    private static final Logger LOG = LoggerFactory.getLogger(ArtioConnectorBootstrap.class);

    private static final long POLL_JOIN_TIMEOUT_MS = 2_000L;
    private static final long POLL_PARK_NANOS = 1_000_000L;
    private static final long LOGOUT_WAIT_MARGIN_NANOS = 500_000_000L;
    private static final int MAX_HEARTBEAT_INTERVAL_SECONDS = 3_600;
    private static final long NANOS_PER_MILLI = 1_000_000L;

    private final BootstrapConfig config;
    private final AtomicBoolean started = new AtomicBoolean();
    /** Why the runtime stopped working under the agents, or {@code null} while it works (T-0066). */
    private final AtomicReference<@Nullable String> lost = new AtomicReference<>();
    private final List<Consumer<String>> lostListeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean shutdownRequested = new AtomicBoolean();
    private final LongAdder inboundDecodeFailures = new LongAdder();
    private final LongAdder inboundDuplicates = new LongAdder();
    private final LongAdder inboundOffTickPrices = new LongAdder();
    private final FixpCounters fixpCounters = new FixpCounters(inboundDuplicates::increment,
            inboundDecodeFailures::increment, this::onOffTick);
    /** The FIXP order-entry sessions of connectors made, and their connectors (F-003 R-33). */
    private final Map<FixpSessionSender, ArtioMarketConnector> fixpConnectors = new ConcurrentHashMap<>();
    /** The instruments and fields a price off the tick has been logged for, each once. */
    private final Set<String> offTickLogged = ConcurrentHashMap.newKeySet();
    /** What each session name has taken in from the market, kept across its reconnects (T-0082). */
    private final Map<String, InboundSequence> inboundSequences = new ConcurrentHashMap<>();
    /**
     * The protocol each session name speaks (F-003 R-32), recorded before it is
     * initiated and kept across its reconnects, for the inbound handler made
     * for each session the library acquires.
     */
    private final Map<String, WireProtocol> protocolByCompId = new ConcurrentHashMap<>();
    /** The sender of each session name, which a reconnect rebinds to its new session: for diagnostics. */
    private final Map<String, ArtioSessionSender> senderByCompId = new ConcurrentHashMap<>();
    private final LibraryLockTimes lockTimes = new LibraryLockTimes();
    /** Which library the next connector is given. */
    private final AtomicInteger nextLibrary = new AtomicInteger();
    /** The library each connector made belongs to, by agent. */
    private final Map<AgentId, Library> libraryByAgent = new ConcurrentHashMap<>();
    private final Map<Long, ArtioMarketConnector> connectorBySessionId =
            new ConcurrentHashMap<>();
    /** Guards start against close; held for the whole of either. */
    private final Object lifecycleMonitor = new Object();

    /** The directory holding everything the runtime writes; kept after it is removed, for tests. */
    @Nullable private volatile Path workDirectory;
    @Nullable private volatile FixpRuntime fixp;
    @Nullable private MediaDriver mediaDriver;
    @Nullable private FixEngine fixEngine;
    /** The libraries of the running runtime; empty before it starts and after it is released. */
    private volatile List<Library> libraries = List.of();
    /** Runs reconnect attempts and subscription-confirmation checks, on wall-clock time. */
    @Nullable private ScheduledExecutorService timerExecutor;

    /**
     * A bootstrap that starts its runtime when the first connector is made.
     *
     * @param configArg bootstrap configuration; never null
     */
    public ArtioConnectorBootstrap(final BootstrapConfig configArg) {
        this.config = Objects.requireNonNull(configArg, "config");
    }

    /**
     * Create a {@link SessionMode#SPLIT}-mode connector for an agent.
     * Synchronously initiates two FIX sessions (OE + MD) at the supplied
     * host:port pairs and waits for both logons up to the configured
     * timeout, then for the market to answer the connector's check of
     * order entry (F-003 R-18), up to the same timeout again.
     *
     * @param agentId    the agent the connector serves
     * @param kernel     the agent's kernel handle
     * @param mailbox    where the connector delivers the agent's events
     * @param orderEntry where to open the order-entry session
     * @param marketData where to open the market-data session
     * @return a connector in {@link
     *         com.soliscode.simulator.agent.api.MarketConnectorState#READY}
     *         on return
     * @throws ArtioInitiationException if either logon does not complete
     *         within the configured timeout, or the market answers no
     *         check of order entry within it. A session that had logged
     *         on is logged out before this is thrown, as it is if making
     *         the connector fails after both logons (T-0050)
     */
    public ArtioMarketConnector createSplitConnector(final AgentId agentId,
                                                     final KernelHandle kernel,
                                                     final MailboxSink mailbox,
                                                     final SessionEndpoint orderEntry,
                                                     final SessionEndpoint marketData) {
        requireMarketData(marketData);
        if (orderEntry.protocol().isFixp()) {
            return createFixpConnector(agentId, kernel, mailbox, orderEntry, marketData);
        }
        ensureStarted();
        final Library library = nextLibrary(agentId);
        final String oeCompId = agentId.value() + SessionRole.OE_SUFFIX;
        final String mdCompId = agentId.value() + SessionRole.MD_SUFFIX;
        final List<ArtioSessionSender> loggedOn = new ArrayList<>(2);
        try {
            final ArtioSessionSender oeSender = logOn(library, oeCompId, orderEntry, loggedOn);
            final ArtioSessionSender mdSender = logOn(library, mdCompId, marketData, loggedOn);
            final ArtioMarketConnector connector = new ArtioMarketConnector(
                    agentId, kernel, mailbox, oeSender, mdSender);
            attachReconnector(connector, List.of(
                    new ArtioSessionLink(SessionRole.ORDER_ENTRY, library, oeSender, oeCompId, orderEntry),
                    new ArtioSessionLink(SessionRole.MARKET_DATA, library, mdSender, mdCompId, marketData)));
            route(connector, loggedOn);
            // Sessions are already LoggedOn — drive the connector towards READY
            // explicitly since the I/O-thread state callbacks fired before
            // the connector existed. It is READY once order entry is confirmed.
            connector.connect();
            connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
            connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
            awaitOrderEntryConfirmed(connector);
            return connector;
        } catch (final RuntimeException e) {
            logOutAbandoned(agentId, loggedOn);
            throw e;
        }
    }

    /**
     * Create a {@link SessionMode#SHARED}-mode connector for an agent.
     * Synchronously initiates one FIX session carrying both order entry
     * and market data. Only valid against a market configured with a
     * combined acceptor port. A session that logged on is logged out
     * again if making the connector then fails.
     *
     * @param agentId the agent the connector serves
     * @param kernel  the agent's kernel handle
     * @param mailbox where the connector delivers the agent's events
     * @param shared  where to open the one session
     * @return a connector in {@link com.soliscode.simulator.agent.api.MarketConnectorState#READY} on return
     */
    public ArtioMarketConnector createSharedConnector(final AgentId agentId,
                                                      final KernelHandle kernel,
                                                      final MailboxSink mailbox,
                                                      final SessionEndpoint shared) {
        if (shared.protocol().isFixp()) {
            throw new IllegalArgumentException("a shared session speaks one protocol for both roles, and "
                    + shared.protocol().wireName() + " serves order entry alone");
        }
        ensureStarted();
        final Library library = nextLibrary(agentId);
        final List<ArtioSessionSender> loggedOn = new ArrayList<>(1);
        try {
            final ArtioSessionSender sender = logOn(library, agentId.value(), shared, loggedOn);
            final ArtioMarketConnector connector = new ArtioMarketConnector(agentId, kernel, mailbox, sender);
            attachReconnector(connector, List.of(
                    new ArtioSessionLink(SessionRole.ORDER_ENTRY, library, sender, agentId.value(), shared)));
            route(connector, loggedOn);
            connector.connect();
            connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
            connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
            awaitOrderEntryConfirmed(connector);
            return connector;
        } catch (final RuntimeException e) {
            logOutAbandoned(agentId, loggedOn);
            throw e;
        }
    }

    /**
     * Wait for a new connector's check of order entry to be answered
     * (F-003 R-18), up to the logon timeout. If it is not, the connector
     * is abandoned, so that it does not reconnect, and this throws; the
     * caller logs its sessions out.
     */
    private void awaitOrderEntryConfirmed(final ArtioMarketConnector connector) {
        final long deadlineNs = System.nanoTime() + config.logonTimeoutNanos;
        while (connector.state() != MarketConnectorState.READY) {
            if (System.nanoTime() - deadlineNs > 0L || shutdownRequested.get()) {
                connector.abandon();
                throw new ArtioInitiationException("the sessions of " + connector.agentId().value()
                        + " logged on, but the market answered no check of order entry within "
                        + Duration.ofNanos(config.logonTimeoutNanos), null);
            }
            LockSupport.parkNanos(POLL_PARK_NANOS);
        }
    }

    /** Refuses a market-data endpoint on a protocol that serves no market data. */
    private static void requireMarketData(final SessionEndpoint marketData) {
        if (!marketData.protocol().serves(SessionRole.MARKET_DATA)) {
            throw new IllegalArgumentException(marketData.protocol().wireName() + " serves no market data");
        }
    }

    /**
     * A split connector whose order entry is a FIXP session (F-003 R-33,
     * design "Mapping onto the connector"): refused with status requests on
     * order entry, which FIXP's first application schema cannot carry; then
     * the FIXP session is established, the market-data session logs on
     * through Artio as before, and the connector is made and checked. A
     * failure after the FIXP session is up ends it with {@code Terminate}.
     */
    private ArtioMarketConnector createFixpConnector(final AgentId agentId, final KernelHandle kernel,
                                                     final MailboxSink mailbox, final SessionEndpoint orderEntry,
                                                     final SessionEndpoint marketData) {
        if (config.tradingStatusRequests == TradingStatusRequests.ORDER_ENTRY) {
            throw new IllegalArgumentException("requests for trading status cannot go on the order-entry session of "
                    + agentId.value() + ", which speaks " + orderEntry.protocol().wireName()
                    + "; send them on market data, or send none");
        }
        ensureStarted();
        final Library library = nextLibrary(agentId);
        final String oeName = agentId.value() + SessionRole.OE_SUFFIX;
        final String mdCompId = agentId.value() + SessionRole.MD_SUFFIX;
        final FixpSessionSender oeSender = new FixpSessionSender(fixpRuntime().open(oeName, orderEntry));
        final List<ArtioSessionSender> loggedOn = new ArrayList<>(1);
        try {
            final ArtioSessionSender mdSender = logOn(library, mdCompId, marketData, loggedOn);
            final ArtioMarketConnector connector = new ArtioMarketConnector(
                    agentId, kernel, mailbox, oeSender, mdSender);
            oeSender.session().attach(connector);
            fixpConnectors.put(oeSender, connector);
            attachReconnector(connector, List.of(
                    new FixpSessionLink(oeSender),
                    new ArtioSessionLink(SessionRole.MARKET_DATA, library, mdSender, mdCompId, marketData)));
            route(connector, loggedOn);
            connector.connect();
            connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
            connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
            awaitOrderEntryConfirmed(connector);
            return connector;
        } catch (final RuntimeException e) {
            fixpConnectors.remove(oeSender);
            logOutAbandoned(agentId, loggedOn);
            terminateAbandoned(agentId, oeSender);
            throw e;
        }
    }

    /** The FIXP runtime, started on the first FIXP endpoint. */
    private FixpRuntime fixpRuntime() {
        synchronized (lifecycleMonitor) {
            FixpRuntime runtime = fixp;
            if (runtime == null) {
                runtime = new FixpRuntime(config, fixpCounters);
                fixp = runtime;
            }
            return runtime;
        }
    }

    /**
     * A FIXP session whose connector could not be made: ended with {@code
     * Terminate} (Finished), and closed when the market answers or the
     * logout timeout passes.
     */
    private void terminateAbandoned(final AgentId agentId, final FixpSessionSender sender) {
        LOG.info("Connector for agent {} not created: ending FIXP session {}", agentId, sender.compId());
        sender.logout();
        final long start = System.nanoTime();
        while (sender.isConnected() && !shutdownRequested.get()) {
            if (System.nanoTime() - start >= config.logoutTimeoutNanos) {
                LOG.warn("Connector for agent {}: the market did not answer the Terminate on {} within {} ms; "
                        + "closing the connection", agentId, sender.compId(),
                        config.logoutTimeoutNanos / NANOS_PER_MILLI);
                sender.requestDisconnect();
                return;
            }
            LockSupport.parkNanos(POLL_PARK_NANOS);
        }
    }

    /**
     * What the FIXP session layer has counted, over all this bootstrap's FIXP sessions (F-003 R-33).
     *
     * @return the counters
     */
    public FixpCounters fixpCounters() {
        return fixpCounters;
    }

    /** The library the agent's next connector belongs to: each in turn. */
    private Library nextLibrary(final AgentId agentId) {
        final List<Library> all = libraries;
        if (all.isEmpty()) {
            throw new IllegalStateException("fixLibrary not started");
        }
        final Library library = all.get(Math.floorMod(nextLibrary.getAndIncrement(), all.size()));
        libraryByAgent.put(agentId, library);
        return library;
    }

    /**
     * The {@code BeginString} (8) the session of that name speaks now,
     * after any reconnect: {@code FIXT.1.1} for a FIX 5.0 SP2 session (F-003
     * R-32); empty if no session of the name has logged on since the
     * runtime started. For tests and diagnostics.
     *
     * @param compId the session's {@code SenderCompID}
     * @return the session's {@code BeginString}, or empty
     */
    public Optional<String> beginStringOf(final String compId) {
        final ArtioSessionSender sender = senderByCompId.get(compId);
        return sender == null ? Optional.empty() : Optional.of(sender.beginString());
    }

    /**
     * Which library the sessions of the agent's connector belong to,
     * counting from zero, or empty if no connector has been made for it
     * since the runtime started. For tests and diagnostics.
     *
     * @param agentId the agent
     * @return the library's index, or empty
     */
    public OptionalInt libraryOf(final AgentId agentId) {
        final Library library = libraryByAgent.get(agentId);
        return library == null ? OptionalInt.empty() : OptionalInt.of(library.index);
    }

    /** Log one session on, and add its sender to those that must be logged out if the connector is not made. */
    private ArtioSessionSender logOn(final Library library, final String compId, final SessionEndpoint endpoint,
                                     final List<ArtioSessionSender> loggedOn) {
        final ArtioSessionSender sender = new ArtioSessionSender(initiate(library, compId, endpoint, null), compId,
                library.lock, lockTimes, config.venueClock(), config.prices(), endpoint.protocol());
        senderByCompId.put(compId, sender);
        loggedOn.add(sender);
        return sender;
    }

    /** Route the sessions' inbound messages to the connector; until then they reach no agent. */
    private void route(final ArtioMarketConnector connector, final List<ArtioSessionSender> senders) {
        for (final ArtioSessionSender sender : senders) {
            connectorBySessionId.put(sender.sessionId(), connector);
        }
    }

    /**
     * A connector could not be made after some of its sessions logged on
     * (T-0050): nothing would own them, and each would hold its session
     * name at the market until the bootstrap closed. Each is logged out
     * as a connector's is (F-003 R-09): a {@code Logout}, then, if the
     * market has not answered within the logout timeout, the connection
     * is closed. Returns once every one has disconnected, or the margin
     * after the timeout has passed.
     */
    private void logOutAbandoned(final AgentId agentId, final List<ArtioSessionSender> senders) {
        if (senders.isEmpty()) {
            return;
        }
        for (final ArtioSessionSender sender : senders) {
            connectorBySessionId.remove(sender.sessionId());
            LOG.info("Connector for agent {} not created: logging out session {}", agentId, sender.compId());
            sender.logout();
        }
        final long start = System.nanoTime();
        boolean dropped = false;
        while (isAnyConnected(senders) && !shutdownRequested.get()) {
            final long waited = System.nanoTime() - start;
            if (!dropped && waited >= config.logoutTimeoutNanos) {
                dropped = true;
                for (final ArtioSessionSender sender : senders) {
                    if (sender.isConnected()) {
                        LOG.warn("Connector for agent {}: the market did not answer the Logout on {} within {} ms; "
                                + "closing the connection", agentId, sender.compId(),
                                config.logoutTimeoutNanos / NANOS_PER_MILLI);
                        sender.requestDisconnect();
                    }
                }
            } else if (waited >= config.logoutTimeoutNanos + LOGOUT_WAIT_MARGIN_NANOS) {
                LOG.warn("Connector for agent {}: a session is still connected after its logout timeout", agentId);
                return;
            }
            LockSupport.parkNanos(POLL_PARK_NANOS);
        }
    }

    private static boolean isAnyConnected(final List<ArtioSessionSender> senders) {
        for (final ArtioSessionSender sender : senders) {
            if (sender.isConnected()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Number of inbound messages, across all sessions, that were dropped
     * because they could not be decoded. A healthy run keeps this at
     * zero; each drop is also logged.
     *
     * @return the count
     */
    public long inboundDecodeFailures() {
        return inboundDecodeFailures.sum();
    }

    /**
     * Number of inbound messages, across all sessions, that the market
     * resent ({@code PossDupFlag=Y}) after a session had already taken
     * them in, and that were therefore not delivered again (T-0082).
     *
     * @return the count
     */
    public long inboundDuplicates() {
        return inboundDuplicates.sum();
    }

    /**
     * Number of prices read, across all sessions, that were not a whole
     * number of their instrument's ticks and were taken at the nearest
     * tick (T-0086). A market on the scenario's ticks sends none; the
     * first for each instrument and field is logged.
     *
     * @return the count
     */
    public long inboundOffTickPrices() {
        return inboundOffTickPrices.sum();
    }

    private void onOffTick(final String symbol, final String field, final BigDecimal price, final long ticks) {
        inboundOffTickPrices.increment();
        if (offTickLogged.add(symbol + ' ' + field)) {
            LOG.warn("{} {} of {} is not a whole number of the instrument's ticks; taken as {} ticks. "
                    + "Later ones for this instrument and field are counted, not logged", symbol, field,
                    price.toPlainString(), ticks);
        }
    }

    /**
     * How many threads are waiting for a library lock at this moment,
     * over all the libraries: agents' threads waiting to send, and poll
     * threads waiting to poll. An estimate, for measurement.
     *
     * @return the number of threads waiting
     */
    public int libraryLockQueueLength() {
        int waiting = 0;
        for (final Library library : libraries) {
            waiting += library.lock.getQueueLength();
        }
        return waiting;
    }

    /**
     * How long polls and sends have waited for the library locks and held them, over all libraries (T-0062).
     *
     * @return the totals so far
     */
    public LibraryLockTimes.Snapshot libraryLockTimes() {
        return lockTimes.snapshot();
    }

    /**
     * Stop the poll threads, then close the FixLibraries, FixEngine, and
     * MediaDriver, and remove the working directory. Idempotent, and
     * safe to call on a bootstrap that was never started or whose
     * start failed part-way.
     *
     * <p>If a poll thread does not stop within the join timeout, this
     * method does not close its library — closing it under a thread
     * that may still poll is the race this ordering exists to prevent.
     * The poll thread closes it instead, as its last act once it does
     * leave the loop. The engine and driver are closed regardless so
     * their resources are released.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        LOG.info("Shutting down ArtioConnectorBootstrap");
        // Sessions that were asked to log out get their answer before the poll
        // thread that would read it is stopped. Each is dropped by its own
        // timeout if the market stays silent; the margin lets that land.
        if (isPollThreadAlive()) {
            final boolean _ = awaitLogouts();
        }
        // Taken so a close cannot interleave with a start in progress.
        synchronized (lifecycleMonitor) {
            final boolean _ = releaseRuntime();
        }
    }

    /**
     * Wait until every session of a connector that has been asked to
     * {@link ArtioMarketConnector#disconnect disconnect} has closed:
     * the market answered its {@code Logout}, or its logout timeout
     * dropped it. Sessions of connectors that were not asked to
     * disconnect are not waited for.
     *
     * @param timeoutNanos how long to wait at most
     * @return {@code true} if none is still open
     */
    public boolean awaitLogouts(final long timeoutNanos) {
        final long deadline = System.nanoTime() + timeoutNanos;
        while (isAnyLeavingSessionOpen() && System.nanoTime() - deadline < 0L) {
            LockSupport.parkNanos(POLL_PARK_NANOS);
        }
        return !isAnyLeavingSessionOpen();
    }

    /**
     * {@link #awaitLogouts(long)} for as long as a session asked to log
     * out can stay open: the logout timeout, after which it is dropped,
     * and a margin for the drop to land.
     *
     * @return {@code true} if none is still open
     */
    public boolean awaitLogouts() {
        return awaitLogouts(config.logoutTimeoutNanos + LOGOUT_WAIT_MARGIN_NANOS);
    }

    /** A session is in the route map until it disconnects, so an entry of a stopping connector is one still open. */
    private boolean isAnyLeavingSessionOpen() {
        for (final ArtioMarketConnector connector : connectorBySessionId.values()) {
            if (isLeaving(connector)) {
                return true;
            }
        }
        for (final Map.Entry<FixpSessionSender, ArtioMarketConnector> e : fixpConnectors.entrySet()) {
            if (e.getKey().isConnected() && isLeaving(e.getValue())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isLeaving(final ArtioMarketConnector connector) {
        final MarketConnectorState state = connector.state();
        return state == MarketConnectorState.STOPPING || state == MarketConnectorState.STOPPED;
    }

    /**
     * Stop and close whatever of the runtime exists, and remove the
     * working directory. Called with {@code lifecycleMonitor} held.
     *
     * @return {@code true} if every poll thread has stopped, so nothing
     *         of the runtime is still in use
     */
    private boolean releaseRuntime() {
        shutdownRequested.set(true);
        // No reconnect attempt may start, or keep waiting on a logon,
        // once the poll threads that would complete it are going away.
        final ScheduledExecutorService executor = timerExecutor;
        if (executor != null) {
            executor.shutdownNow();
        }
        final FixpRuntime runtime = fixp;
        if (runtime != null) {
            runtime.close();
            fixp = null;
        }
        fixpConnectors.clear();
        final List<Library> all = libraries;
        // Every poll thread is woken first, so that they leave their loops together.
        for (final Library library : all) {
            library.wake();
        }
        boolean pollThreadsStopped = true;
        for (final Library library : all) {
            if (library.stopPollThread()) {
                library.close();
            } else {
                pollThreadsStopped = false;
            }
        }
        connectorBySessionId.clear();
        libraryByAgent.clear();
        senderByCompId.clear();
        closeWithin("FixEngine", fixEngine);
        closeWithin("MediaDriver", mediaDriver);
        removeWorkDirectory();
        return pollThreadsStopped;
    }

    /**
     * Remove the working directory and everything in it. A poll thread
     * that outlived the shutdown may still have its library's
     * monitoring file mapped; removing the file under it is harmless.
     */
    private void removeWorkDirectory() {
        final Path work = workDirectory;
        if (work == null) {
            return;
        }
        try {
            IoUtil.delete(work.toFile(), false);
        } catch (final RuntimeException e) {
            LOG.warn("Could not remove the Artio working directory {}", work, e);
        }
    }

    /**
     * Close a part of the runtime on a thread of its own and wait at most
     * {@value #CLOSE_BOUND_SECONDS} s for it. Artio's engine waits for its
     * own agents to acknowledge a close, and an agent that died with the
     * media driver never does (T-0066): such a close is abandoned, its
     * daemon thread left waiting, and the rest of the runtime is still
     * closed.
     */
    private static void closeWithin(final String what, final @Nullable AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        final Thread closer = new Thread(() -> closeQuietly(what, resource), "simulator-artio-close");
        closer.setDaemon(true);
        closer.start();
        try {
            closer.join(TimeUnit.SECONDS.toMillis(CLOSE_BOUND_SECONDS));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (closer.isAlive()) {
            LOG.error("{} did not close within {} s; abandoning it. Its media driver was probably lost, as when "
                    + "the machine sleeps, and it waits for a part that has stopped", what, CLOSE_BOUND_SECONDS);
        }
    }

    /**
     * Artio's own error handling (its distinct-error log), and a look at
     * each error for one that means the runtime is lost. Artio gives its
     * Aeron clients this handler too, which is where a driver timeout goes.
     */
    private ErrorHandler errorHandler(final AtomicBuffer errorBuffer) {
        final ErrorHandler saving = ErrorHandlerFactory.saveDistinctErrors().make(errorBuffer);
        return error -> {
            saving.onError(error);
            aeronError(error);
        };
    }

    /** An error from the runtime; one that means the media driver is gone loses the runtime. */
    private void aeronError(final Throwable error) {
        if (error instanceof DriverTimeoutException || error instanceof ConductorServiceTimeoutException) {
            final String why = "the FIX runtime lost its Aeron media driver (" + error.getMessage()
                    + "); this happens when the machine sleeps for longer than the driver timeout";
            if (lost.compareAndSet(null, why)) {
                LOG.error("{}", why, error);
                for (final Consumer<String> listener : lostListeners) {
                    try {
                        listener.accept(why);
                    } catch (final RuntimeException e) {
                        LOG.warn("A runtime-lost listener threw", e);
                    }
                }
            }
            return;
        }
    }

    /**
     * Be told, once, if the runtime stops working under the agents: its
     * media driver is gone, and no session can send or receive again. A
     * listener added after it happened is told at once.
     *
     * @param listener given why the runtime was lost
     */
    public void onRuntimeLost(final Consumer<String> listener) {
        Objects.requireNonNull(listener, "listener");
        lostListeners.add(listener);
        final String why = lost.get();
        if (why != null && lostListeners.remove(listener)) {
            listener.accept(why);
        }
    }

    /**
     * Why the runtime was lost, or {@code null} if it was not.
     *
     * @return the reason, or null
     */
    public @Nullable String runtimeLost() {
        return lost.get();
    }

    private static void closeQuietly(final String what, final @Nullable AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (final Exception e) {
            LOG.warn("{} close threw", what, e);
        }
    }

    /**
     * Close the media driver under a running engine and library, as a
     * machine that sleeps past Aeron's driver timeout does to them (T-0066).
     * For tests only.
     */
    void loseMediaDriverForTest() {
        synchronized (lifecycleMonitor) {
            closeQuietly("MediaDriver", mediaDriver);
        }
    }

    /** Whether any poll thread has been started and has not yet terminated. */
    boolean isPollThreadAlive() {
        for (final Library library : libraries) {
            final Thread t = library.pollThread;
            if (t != null && t.isAlive()) {
                return true;
            }
        }
        return false;
    }

    /** The exception that ended a poll loop, or {@code null} if none has. */
    @Nullable Throwable pollFailure() {
        for (final Library library : libraries) {
            final Throwable failure = library.pollFailure;
            if (failure != null) {
                return failure;
            }
        }
        return null;
    }

    /**
     * The working directory of the latest start, whether or not it
     * still exists, or {@code null} if the bootstrap was never started.
     */
    @Nullable Path workDirectory() {
        return workDirectory;
    }

    /** The lock serialising all use of the first FixLibrary and its sessions; exposed for tests. */
    ReentrantLock libraryLock() {
        return libraries.get(0).lock;
    }

    /** How many libraries the running runtime has; for tests. */
    int libraryCount() {
        return libraries.size();
    }

    // ---- Internals --------------------------------------------------------

    /**
     * Start the Artio runtime if it is not already running. Called on
     * first use by the connector factories.
     *
     * @throws IllegalStateException if the bootstrap has been closed,
     *         or the runtime fails to start
     */
    void ensureStarted() {
        synchronized (lifecycleMonitor) {
            if (closed.get()) {
                throw new IllegalStateException("ArtioConnectorBootstrap is closed");
            }
            startIfNeeded();
        }
    }

    private void startIfNeeded() {
        if (started.compareAndSet(false, true)) {
            try {
                final Path work = Files.createTempDirectory("simulator-artio-");
                workDirectory = work;
                final Path aeronDir = work.resolve("aeron");
                final MediaDriver.Context driverCtx = new MediaDriver.Context()
                        .aeronDirectoryName(aeronDir.toString())
                        .threadingMode(ThreadingMode.SHARED)
                        .dirDeleteOnStart(true)
                        .dirDeleteOnShutdown(true);
                mediaDriver = MediaDriver.launchEmbedded(driverCtx);

                final EngineConfiguration engineCfg = new EngineConfiguration();
                engineCfg.libraryAeronChannel("aeron:ipc")
                        .aeronContext().aeronDirectoryName(mediaDriver.aeronDirectoryName());
                engineCfg.logFileDir(
                                config.engineLogDir != null
                                        ? config.engineLogDir.toString()
                                        : work.resolve("engine-logs").toString())
                        // Its default is a directory in the temporary folder shared by every
                        // engine on the machine, and never removed.
                        .monitoringFile(work.resolve("engine-monitoring").toString());
                engineCfg
                        // In-memory store mode — disable inbound/outbound
                        // message persistence so Artio does not initialise
                        // an AeronArchive client (which requires extra
                        // configuration the simulator doesn't carry).
                        // Same pattern as the market's
                        // ArtioInfrastructureConfiguration.
                        .logInboundMessages(false)
                        .logOutboundMessages(false)
                        .deleteLogFileDirOnStart(true)
                        // Bundled FIX 4.4 dictionary lookup — avoids
                        // "No FIX Dictionary specified" at engine boot.
                        .lookupDefaultAcceptorfixDictionary(true)
                        .printStartupWarnings(false);
                // Aeron calls this when the media driver stops answering, as after the machine sleeps
                // past the driver timeout: the engine and library cannot work again (T-0066).
                engineCfg.errorHandlerFactory(this::errorHandler);
                fixEngine = FixEngine.launch(engineCfg);

                timerExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                    final Thread thread = new Thread(r, "simulator-artio-timer");
                    thread.setDaemon(true);
                    return thread;
                });

                final List<Library> running = new ArrayList<>(config.libraries);
                for (int i = 0; i < config.libraries; i++) {
                    final Library library = new Library(i, connect(i, work, mediaDriver.aeronDirectoryName()));
                    running.add(library);
                    // Published as each starts, so that a failed start releases those already running.
                    libraries = List.copyOf(running);
                    library.startPolling();
                }

                // Wait for each FixLibrary to attach to the FixEngine — until
                // isConnected() turns true, library.initiate(...) throws
                // FixGatewayException("Not connected to the Gateway"). The
                // polling threads drive the connection; we wait until ready
                // or timeout.
                final long deadlineNs = System.nanoTime() + config.logonTimeoutNanos;
                for (final Library library : running) {
                    while (!library.isConnected() && System.nanoTime() < deadlineNs) {
                        LockSupport.parkNanos(POLL_PARK_NANOS);
                    }
                    if (!library.isConnected()) {
                        throw new IllegalStateException("FixLibrary " + library.index
                                + " did not connect to FixEngine within " + Duration.ofNanos(config.logonTimeoutNanos));
                    }
                }
            } catch (final Throwable t) {
                releaseFailedStart();
                throw new IllegalStateException("Failed to start Artio runtime", t);
            }
        }
    }

    /** Connect library {@code index} to the engine; its poll thread completes the connection. */
    private FixLibrary connect(final int index, final Path work, final String aeronDirectory) {
        final LibraryConfiguration libCfg = new LibraryConfiguration()
                .libraryAeronChannels(Collections.singletonList("aeron:ipc"))
                .sessionAcquireHandler((session, info) ->
                        new ArtioInboundSessionHandler(
                                connectorBySessionId::get,
                                id -> connectorBySessionId.remove(id),
                                inboundDecodeFailures::increment,
                                inboundSequences.computeIfAbsent(
                                        session.compositeKey().localCompId(), name -> new InboundSequence()),
                                inboundDuplicates::increment,
                                config.prices(),
                                this::onOffTick,
                                config.venueClock(),
                                protocolByCompId.getOrDefault(
                                        session.compositeKey().localCompId(), WireProtocol.FIX_4_4)));
        // DefaultApplVerID on a FIXT.1.1 session's Logon (F-003 R-32).
        libCfg.sessionCustomisationStrategy(new FixtLogons());
        // Numbered, not left to Artio, which draws an id at random for each library.
        libCfg.libraryId(index + 1);
        libCfg.libraryName("simulator-" + index);
        libCfg.aeronContext().aeronDirectoryName(aeronDirectory);
        libCfg.errorHandlerFactory(this::errorHandler);
        // The HeartBtInt (108) each session proposes in its Logon.
        libCfg.defaultHeartbeatIntervalInS(config.heartbeatIntervalSeconds);
        // Its default is a new fix-library-* directory in the temporary folder for
        // each library, never removed.
        libCfg.monitoringFile(work.resolve("library-monitoring-" + index).toString());
        return FixLibrary.connect(libCfg);
    }

    /**
     * Give back what a start that failed part-way had created, so a
     * failed start leaves no thread, no open runtime, and no files.
     * The bootstrap may then be started again, unless the poll thread
     * could not be stopped, in which case it is left closed.
     */
    private void releaseFailedStart() {
        final boolean pollThreadStopped = releaseRuntime();
        if (!pollThreadStopped) {
            closed.set(true);
            return;
        }
        mediaDriver = null;
        fixEngine = null;
        libraries = List.of();
        timerExecutor = null;
        shutdownRequested.set(false);
        started.set(false);
    }

    // ---- Reconnect ---------------------------------------------------------

    private void attachReconnector(final ArtioMarketConnector connector, final List<SessionLink> links) {
        connector.setSubscriptionConfirmation(this::scheduleOnTimer, config.subscriptionConfirmPolicy);
        connector.setOrderEntryConfirmation(this::scheduleOnTimer, config.orderEntryConfirmPolicy);
        connector.setSubscriptionRequestMode(config.subscriptionRequestMode);
        connector.setTradingStatusRequests(config.tradingStatusRequests);
        connector.setTradingStatusRequestType(config.tradingStatusRequestType);
        connector.setLogoutTimeout(this::scheduleOnTimer, config.logoutTimeoutNanos);
        final ReconnectPolicy policy = config.reconnectPolicy;
        if (policy == null) {
            return;
        }
        final AtomicReference<@Nullable Reconnector> made = new AtomicReference<>();
        final Reconnector reconnector = new Reconnector(
                this::scheduleOnTimer,
                policy,
                () -> deferIfFinishing(made.get(), reconnect(connector, links), connector, links),
                () -> connector.onFailure("reconnect attempts exhausted"));
        made.set(reconnector);
        connector.setReconnector(reconnector);
    }

    /**
     * An attempt that left a FIXP session finishing ends its cycle without counting it (T-0138): the
     * session reports down when the finish ends, which starts the next cycle, and that one negotiates.
     */
    private void deferIfFinishing(final @Nullable Reconnector reconnector, final boolean finishing,
                                  final ArtioMarketConnector connector, final List<SessionLink> links) {
        if (!finishing || reconnector == null) {
            return;
        }
        reconnector.pause();
        // A finish that closed during this attempt reported down to a cycle still active, which ignored it.
        // Looked at again once the attempt has returned (the timer thread runs one task at a time): a session
        // closed by then starts the next cycle here; one that closes later reports to the paused reconnector.
        // A connector stopped meanwhile is left alone.
        scheduleOnTimer(0L, () -> {
            if (connector.state() == MarketConnectorState.DEGRADED && !isAnyFixpConnected(links)) {
                reconnector.sessionDropped();
            }
        });
    }

    private static boolean isAnyFixpConnected(final List<SessionLink> links) {
        for (final SessionLink link : links) {
            if (link instanceof FixpSessionLink fixpLink && fixpLink.sender().isConnected()) {
                return true;
            }
        }
        return false;
    }

    /** {@link ReconnectScheduler} over the timer thread, on wall-clock time. */
    private void scheduleOnTimer(final long delayNanos, final Runnable task) {
        final ScheduledExecutorService executor = timerExecutor;
        if (executor == null || shutdownRequested.get()) {
            return;
        }
        try {
            // The task is a reconnect attempt or a subscription check; both
            // catch and report their own failures and are never cancelled
            // individually, so the future carries nothing this class needs.
            final ScheduledFuture<?> _ = executor.schedule(task, delayNanos, TimeUnit.NANOSECONDS);
        } catch (final RejectedExecutionException e) {
            LOG.debug("Timer task not scheduled: bootstrap is shutting down");
        }
    }

    /**
     * One reconnect attempt: re-establish every session of the connector
     * that is down. Throws if a logon fails, which the {@link Reconnector}
     * treats as a failed attempt and retries after the next backoff.
     *
     * @return true if a FIXP session is left finishing, open, carrying no orders
     */
    private boolean reconnect(final ArtioMarketConnector connector, final List<SessionLink> links) {
        boolean finishing = false;
        for (final SessionLink each : links) {
            if (shutdownRequested.get()) {
                return finishing;
            }
            if (each.isLoggedOn()) {
                continue;
            }
            if (each instanceof FixpSessionLink fixpLink) {
                if (fixpLink.sender().isConnected()) {
                    // Still open, as in the market's finish: it reports down when it closes, and comes up then.
                    finishing = true;
                    continue;
                }
                LOG.info("Re-establishing FIXP session {} for agent {}", fixpLink.compId(), connector.agentId());
                if (fixpLink.sender().session().connectAndWait()) {
                    connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
                } else {
                    LOG.info("FIXP session {} for agent {} established again to finish; it carries no orders, and "
                            + "comes up again after the finish", fixpLink.compId(), connector.agentId());
                    finishing = true;
                }
                continue;
            }
            final ArtioSessionLink link = (ArtioSessionLink) each;
            LOG.info("Reconnecting session {} for agent {}", link.compId(), connector.agentId());
            // An order-entry session continues its numbers, so the market resends what it sent
            // while the session was down; market data is restored by resubscribing.
            final boolean continuing = link.role() == SessionRole.ORDER_ENTRY;
            // What the market resends arrives as the logon completes, so it is routed before: Artio
            // gives a session name the same id each time it logs on to the same engine.
            connectorBySessionId.put(link.sender().sessionId(), connector);
            final Session session = initiate(link.library(), link.compId(), link.endpoint(),
                    continuing ? link.sender() : null);
            link.sender().rebind(session);
            connectorBySessionId.put(session.id(), connector);
            if (continuing) {
                awaitResend(link);
            }
            connector.onSessionStateChange(link.role(), true);
        }
        return finishing;
    }

    /**
     * Wait, at most the logon timeout, for the market to finish resending
     * what the session missed before the connector counts it up and sends
     * on it. A new message the market sends in answer, if it arrives
     * before the resend has caught up with it, is one Artio counts as
     * received but never delivers: it marks it invalid as out of turn,
     * and the resend, made from what had been sent when it was asked
     * for, does not include it (T-0082). After the timeout the session is
     * used anyway: if no answer comes, the connector's order-entry check
     * finds the session deaf and drops it, and the next reconnect asks
     * again.
     */
    private void awaitResend(final ArtioSessionLink link) {
        final long deadline = System.nanoTime() + config.logonTimeoutNanos;
        while (link.sender().isAwaitingResend() && System.nanoTime() < deadline && !shutdownRequested.get()) {
            LockSupport.parkNanos(POLL_PARK_NANOS);
        }
        if (link.sender().isAwaitingResend()) {
            LOG.warn("Session {}: the market had not finished resending what the session missed within {}",
                    link.compId(), Duration.ofNanos(config.logonTimeoutNanos));
        }
    }

    /** One of a connector's sessions, with what is needed to bring it up again. */
    private sealed interface SessionLink permits ArtioSessionLink, FixpSessionLink {

        /** Whether the session is up, so that an attempt leaves it alone. */
        boolean isLoggedOn();
    }

    /** An Artio session, with what is needed to initiate it again, on the same library. */
    private record ArtioSessionLink(
            SessionRole role, Library library, ArtioSessionSender sender, String compId,
            SessionEndpoint endpoint) implements SessionLink {

        @Override
        public boolean isLoggedOn() {
            return sender.isLoggedOn();
        }
    }

    /** A FIXP order-entry session, re-established on its own I/O thread with the id it holds (F-003 R-33). */
    private record FixpSessionLink(FixpSessionSender sender) implements SessionLink {

        @Override
        public boolean isLoggedOn() {
            return sender.isLoggedOn();
        }

        String compId() {
            return sender.compId();
        }
    }

    /**
     * Log one session on. Without a session to continue, its numbers start
     * again at 1 with {@code ResetSeqNumFlag=Y}, and nothing the market sent
     * the name before is wanted. Continuing a dropped session, it logs on
     * with the number after the last it sent, and expects the one after
     * the last it took in, so the market sends again, in answer to the
     * {@code ResendRequest} Artio makes for the gap, whatever it sent while
     * the session was down (T-0082). The market may ask for ours again
     * too: with no record of messages sent, Artio answers with a
     * {@code SequenceReset-GapFill}.
     */
    private Session initiate(final Library library, final String senderCompId, final SessionEndpoint endpoint,
                             final @Nullable ArtioSessionSender continuing) {
        final SessionConfiguration.Builder builder = SessionConfiguration.builder()
                .address(endpoint.host(), endpoint.port())
                .senderCompId(senderCompId)
                .targetCompId(endpoint.targetCompId());
        final Class<? extends FixDictionary> dictionary = endpoint.protocol().dictionary();
        if (dictionary != null) {
            builder.fixDictionary(dictionary);
        }
        protocolByCompId.put(senderCompId, endpoint.protocol());
        if (continuing == null) {
            inboundSequences.put(senderCompId, new InboundSequence());
            builder.resetSeqNum(true);
        } else {
            final InboundSequence taken =
                    inboundSequences.computeIfAbsent(senderCompId, name -> new InboundSequence());
            builder.initialSentSequenceNumber(continuing.lastSentMsgSeqNum() + 1)
                    .initialReceivedSequenceNumber(taken.lastTaken() + 1);
        }
        final SessionConfiguration cfg = builder.build();
        final Reply<Session> reply = library.initiate(cfg);

        final long deadlineNs = System.nanoTime() + config.logonTimeoutNanos;
        while (library.isExecuting(reply) && System.nanoTime() < deadlineNs && !shutdownRequested.get()) {
            LockSupport.parkNanos(POLL_PARK_NANOS);
        }

        switch (reply.state()) {
            case COMPLETED:
                final Session result = reply.resultIfPresent();
                if (result == null) {
                    throw new ArtioInitiationException(
                            "Reply state=COMPLETED but resultIfPresent()=null for " + senderCompId,
                            null);
                }
                return result;
            case ERRORED:
                throw new ArtioInitiationException(
                        "Logon ERRORED for " + senderCompId + ": " + reply.error(),
                        reply.error());
            case TIMED_OUT:
                throw new ArtioInitiationException(
                        "Logon TIMED_OUT for " + senderCompId, null);
            case EXECUTING:
            default:
                throw new ArtioInitiationException(
                        "Logon did not complete within "
                                + Duration.ofNanos(config.logonTimeoutNanos)
                                + " for " + senderCompId,
                        null);
        }
    }

    /**
     * One {@link FixLibrary}, the lock that serialises all use of it and
     * its sessions, and the thread that polls it. The lock is fair, so a
     * sender waits for at most the poll in progress instead of racing a
     * poll loop that releases and immediately re-takes it, and reentrant,
     * because {@code poll} runs inbound handlers that may themselves send.
     */
    private final class Library {
        private final int index;
        private final FixLibrary fixLibrary;
        private final ReentrantLock lock = new ReentrantLock(true);
        private final AtomicBoolean closed = new AtomicBoolean();
        /** Set when {@link #close} gave up waiting; the poll thread then closes the library as it exits. */
        private volatile boolean closeDelegated;
        @Nullable private volatile Thread pollThread;
        /** The exception that ended the poll loop, if one did. */
        @Nullable private volatile Throwable pollFailure;

        Library(final int indexArg, final FixLibrary fixLibraryArg) {
            this.index = indexArg;
            this.fixLibrary = fixLibraryArg;
        }

        void startPolling() {
            final Thread t = new Thread(this::pollLoop, "simulator-artio-poll-" + index);
            t.setDaemon(true);
            pollThread = t;
            t.start();
        }

        private void pollLoop() {
            try {
                while (!shutdownRequested.get()) {
                    if (poll() == 0) {
                        LockSupport.parkNanos(config.idleParkNanos);
                    }
                }
            } catch (final Throwable t) {
                // Never reached by an orderly shutdown, which ends the loop
                // through shutdownRequested; this is a real failure.
                pollFailure = t;
                LOG.error("Artio polling thread {} exiting due to exception", index, t);
            } finally {
                if (closeDelegated) {
                    close();
                }
            }
        }

        private int poll() {
            final long asked = System.nanoTime();
            long got = asked;
            int fragments = 0;
            lock.lock();
            try {
                got = System.nanoTime();
                // Re-checked under the lock: a thread that was waiting for it
                // while shutdown began must not poll once it gets in.
                if (shutdownRequested.get()) {
                    return 0;
                }
                fragments = fixLibrary.poll(config.pollFragmentLimit);
                return fragments;
            } finally {
                lock.unlock();
                lockTimes.poll(got - asked, System.nanoTime() - got, fragments);
            }
        }

        boolean isConnected() {
            lock.lock();
            try {
                return fixLibrary.isConnected();
            } finally {
                lock.unlock();
            }
        }

        Reply<Session> initiate(final SessionConfiguration cfg) {
            lock.lock();
            try {
                return fixLibrary.initiate(cfg);
            } finally {
                lock.unlock();
            }
        }

        /** The reply is completed by the poll thread; read it under the same lock. */
        boolean isExecuting(final Reply<Session> reply) {
            lock.lock();
            try {
                return reply.isExecuting();
            } finally {
                lock.unlock();
            }
        }

        /** Cut the poll thread's idle park short; the loop then sees {@code shutdownRequested}. */
        void wake() {
            final Thread t = pollThread;
            if (t != null) {
                LockSupport.unpark(t);
            }
        }

        /**
         * Wait for the poll thread to leave its loop.
         *
         * @return {@code true} if there is no poll thread or it has
         *         terminated; {@code false} if it is still running
         */
        boolean stopPollThread() {
            final Thread t = pollThread;
            if (t == null) {
                return true;
            }
            wake();
            try {
                t.join(POLL_JOIN_TIMEOUT_MS);
            } catch (final InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            if (!t.isAlive()) {
                return true;
            }
            LOG.warn("Artio poll thread {} did not terminate within {} ms of the shutdown request; "
                    + "it will close its FixLibrary when it exits. Closing the engine and media driver now",
                    index, POLL_JOIN_TIMEOUT_MS);
            closeDelegated = true;
            // If it exited between the check and the handoff, it never saw the flag.
            return !t.isAlive();
        }

        /** Close the library at most once, whichever thread gets here first. */
        void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            lock.lock();
            try {
                closeWithin("FixLibrary " + index, fixLibrary);
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Describes a remote endpoint: host, port, expected counter-party
     * {@code SenderCompID} (used as {@code TargetCompID} from the
     * initiator's perspective), the protocol, and for a {@code fixp-1.1}
     * session its settings (F-003 R-33).
     *
     * @param host         the market's host
     * @param port         the acceptor's port: for {@code fixp-1.1}, the market's binary order-entry port
     * @param targetCompId the market's {@code SenderCompID}, sent as {@code TargetCompID}; FIXP sends none
     * @param protocol     the protocol the session speaks
     * @param fixp         the FIXP session's settings: required for {@link WireProtocol#FIXP_1_1}, refused
     *                     for any other protocol
     */
    public record SessionEndpoint(String host, int port, String targetCompId, WireProtocol protocol,
                                  @Nullable FixpSettings fixp) {

        /**
         * Checks the protocol is present, and FIXP settings are given exactly for a FIXP session.
         *
         * @param host         the market's host
         * @param port         the acceptor's port
         * @param targetCompId the market's {@code SenderCompID}, sent as {@code TargetCompID}
         * @param protocol     the protocol the session speaks
         * @param fixp         the FIXP session's settings, or null for a FIX session
         * @throws IllegalArgumentException if FIXP settings are missing for a FIXP session or given for another
         */
        public SessionEndpoint {
            Objects.requireNonNull(protocol, "protocol");
            if (protocol.isFixp() != (fixp != null)) {
                throw new IllegalArgumentException(protocol.isFixp()
                        ? "a " + protocol.wireName() + " endpoint needs its FIXP settings"
                        : "a " + protocol.wireName() + " endpoint takes no FIXP settings");
            }
        }

        /**
         * An endpoint whose session speaks a FIX protocol.
         *
         * @param hostArg         the market's host
         * @param portArg         the acceptor's port
         * @param targetCompIdArg the market's {@code SenderCompID}, sent as {@code TargetCompID}
         * @param protocolArg     the protocol, one of FIX's
         */
        public SessionEndpoint(final String hostArg, final int portArg, final String targetCompIdArg,
                               final WireProtocol protocolArg) {
            this(hostArg, portArg, targetCompIdArg, protocolArg, null);
        }

        /**
         * An endpoint whose session speaks FIX 4.4.
         *
         * @param hostArg         the market's host
         * @param portArg         the acceptor's port
         * @param targetCompIdArg the market's {@code SenderCompID}, sent as {@code TargetCompID}
         */
        public SessionEndpoint(final String hostArg, final int portArg, final String targetCompIdArg) {
            this(hostArg, portArg, targetCompIdArg, WireProtocol.FIX_4_4, null);
        }

        /**
         * An endpoint whose session speaks FIXP 1.1, at the market's binary order-entry port.
         *
         * @param hostArg     the market's host
         * @param portArg     the market's binary order-entry port
         * @param settingsArg the session's FIXP settings
         * @return the endpoint
         */
        public static SessionEndpoint fixp(final String hostArg, final int portArg, final FixpSettings settingsArg) {
            return new SessionEndpoint(hostArg, portArg, "", WireProtocol.FIXP_1_1, settingsArg);
        }
    }

    /**
     * Bootstrap-time configuration. v1 carries the engine log directory,
     * the FixLibrary poll fragment limit, the polling-thread idle-park
     * duration, the logon timeout, and the reconnect policy.
     *
     * @param engineLogDir    where the engine keeps its log files, or {@code null} for a directory in the
     *                        bootstrap's working directory, removed on close
     * @param pollFragmentLimit the most fragments a library reads in one poll; positive
     * @param idleParkNanos   how long a poll thread parks after a poll that read nothing; not negative
     * @param logonTimeoutNanos how long to wait for a logon to complete; positive
     * @param reconnectPolicy backoff policy for re-establishing dropped
     *                        sessions, or {@code null} to disable
     *                        automatic reconnect (F-003 R-10)
     * @param subscriptionConfirmPolicy how long to wait for market data
     *                        to confirm a subscription and how many
     *                        times to request it (F-003 R-14)
     * @param orderEntryConfirmPolicy how long to wait for the market to
     *                        answer the check of order entry after each
     *                        logon and how many checks to send (F-003 R-18)
     * @param subscriptionRequestMode whether a subscription to several
     *                        instruments is one request each or one for
     *                        all (F-003 R-07)
     * @param tradingStatusRequests the session that carries the
     *                        connector's {@code SecurityStatusRequest}s,
     *                        or none (F-003 R-22)
     * @param tradingStatusRequestType whether those requests subscribe to
     *                        each instrument's changes or ask only where
     *                        it stands (F-003 R-22)
     * @param heartbeatIntervalSeconds the {@code HeartBtInt} (108) each
     *                        session proposes in its Logon, 1 to 3600
     *                        (F-003 R-06)
     * @param logoutTimeoutNanos how long a session that sent a
     *                        {@code Logout} waits for the market's
     *                        before its connection is dropped (F-003 R-09)
     * @param libraries       how many FixLibraries to run, each with its
     *                        own lock and poll thread; connectors are
     *                        spread over them in turn (T-0062)
     * @param venueClock      the market's clock against this machine's:
     *                        {@link VenueClock#MACHINE} for a market on
     *                        the machine's time; orders are stamped in the
     *                        market's time (T-0080), which may run at a
     *                        rate (T-0081)
     * @param prices          each instrument's tick, by which prices are
     *                        sent and read as decimals (T-0086); an
     *                        instrument it does not list cannot be priced
     * @param fixpIoThreads   how many FIXP I/O threads to run (F-003 R-33)
     * @param fixpSendBufferBytes the bytes each FIXP connection's pending-write buffer holds
     * @param fixpRetransmitBatch the most messages one FIXP {@code RetransmitRequest} asks for
     */
    public record BootstrapConfig(
            @Nullable Path engineLogDir,
            int pollFragmentLimit,
            long idleParkNanos,
            long logonTimeoutNanos,
            @Nullable ReconnectPolicy reconnectPolicy,
            SubscriptionConfirmPolicy subscriptionConfirmPolicy,
            OrderEntryConfirmPolicy orderEntryConfirmPolicy,
            SubscriptionRequestMode subscriptionRequestMode,
            TradingStatusRequests tradingStatusRequests,
            TradingStatusRequestType tradingStatusRequestType,
            int heartbeatIntervalSeconds,
            long logoutTimeoutNanos,
            int libraries,
            VenueClock venueClock,
            PriceGrid prices,
            int fixpIoThreads,
            int fixpSendBufferBytes,
            int fixpRetransmitBatch) {

        /**
         * Checks every setting is present and in range.
         *
         * @param engineLogDir    where the engine keeps its log files, or {@code null} for a directory in the
         *                        bootstrap's working directory, removed on close
         * @param pollFragmentLimit the most fragments a library reads in one poll; positive
         * @param idleParkNanos   how long a poll thread parks after a poll that read nothing; not negative
         * @param logonTimeoutNanos how long to wait for a logon to complete; positive
         * @param reconnectPolicy backoff policy for re-establishing dropped
         *                        sessions, or {@code null} to disable
         *                        automatic reconnect (F-003 R-10)
         * @param subscriptionConfirmPolicy how long to wait for market data
         *                        to confirm a subscription and how many
         *                        times to request it (F-003 R-14)
         * @param orderEntryConfirmPolicy how long to wait for the market to
         *                        answer the check of order entry after each
         *                        logon and how many checks to send (F-003 R-18)
         * @param subscriptionRequestMode whether a subscription to several
         *                        instruments is one request each or one for
         *                        all (F-003 R-07)
         * @param tradingStatusRequests the session that carries the
         *                        connector's {@code SecurityStatusRequest}s,
         *                        or none (F-003 R-22)
         * @param tradingStatusRequestType whether those requests subscribe to
         *                        each instrument's changes or ask only where
         *                        it stands (F-003 R-22)
         * @param heartbeatIntervalSeconds the {@code HeartBtInt} (108) each
         *                        session proposes in its Logon, 1 to 3600
         *                        (F-003 R-06)
         * @param logoutTimeoutNanos how long a session that sent a
         *                        {@code Logout} waits for the market's
         *                        before its connection is dropped (F-003 R-09)
         * @param libraries       how many FixLibraries to run, each with its
         *                        own lock and poll thread; connectors are
         *                        spread over them in turn (T-0062)
         * @param venueClock      the market's clock against this machine's:
         *                        {@link VenueClock#MACHINE} for a market on
         *                        the machine's time; orders are stamped in the
         *                        market's time (T-0080), which may run at a
         *                        rate (T-0081)
         * @param prices          each instrument's tick, by which prices are
         *                        sent and read as decimals (T-0086); an
         *                        instrument it does not list cannot be priced
         * @param fixpIoThreads   how many FIXP I/O threads to run, 1 to {@value FixpRuntime#MAX_IO_THREADS},
         *                        for the order-entry sessions on {@code fixp-1.1} (F-003 R-33)
         * @param fixpSendBufferBytes the bytes each FIXP connection's pending-write buffer holds, at least
         *                        {@value FixpConnection#MIN_SEND_BUFFER_BYTES}: what the socket has not
         *                        taken; a send that finds no room is back-pressure
         * @param fixpRetransmitBatch the most messages one FIXP {@code RetransmitRequest} asks for, positive
         * @throws IllegalArgumentException if a setting is out of range, or the log directory is a file
         */
        public BootstrapConfig {
            requireLogDirectory(engineLogDir);
            requirePolling(pollFragmentLimit, idleParkNanos);
            Objects.requireNonNull(subscriptionConfirmPolicy, "subscriptionConfirmPolicy");
            Objects.requireNonNull(orderEntryConfirmPolicy, "orderEntryConfirmPolicy");
            Objects.requireNonNull(subscriptionRequestMode, "subscriptionRequestMode");
            Objects.requireNonNull(tradingStatusRequests, "tradingStatusRequests");
            Objects.requireNonNull(tradingStatusRequestType, "tradingStatusRequestType");
            requireSessionTimings(logonTimeoutNanos, heartbeatIntervalSeconds, logoutTimeoutNanos);
            if (libraries < 1 || libraries > MAX_LIBRARIES) {
                throw new IllegalArgumentException(
                        "libraries must be between 1 and " + MAX_LIBRARIES + ", was: " + libraries);
            }
            Objects.requireNonNull(venueClock, "venueClock");
            Objects.requireNonNull(prices, "prices");
            requireFixp(fixpIoThreads, fixpSendBufferBytes, fixpRetransmitBatch);
        }

        /**
         * Default configuration: no log dir override, fragmentLimit=10,
         * idle-park=1 ms, logon timeout=10 s, reconnect enabled with
         * {@link ReconnectPolicy#defaults()}, one subscription request
         * per instrument, status requests on the order-entry session
         * that subscribe to changes,
         * a heartbeat interval of 30 s, a logout timeout
         * of 5 s, {@value ArtioConnectorBootstrap#DEFAULT_LIBRARIES} libraries,
         * and for FIXP 2 I/O threads, a 256 KiB send buffer and batches of 1,000.
         * Honors F-003 R-05, R-06, R-07, R-09, R-10 + F-004 R-06.
         *
         * @return the default configuration
         */
        public static BootstrapConfig defaults() {
            return new BootstrapConfig(null, 10, 1_000_000L, 10_000_000_000L,
                    ReconnectPolicy.defaults(), SubscriptionConfirmPolicy.defaults(),
                    OrderEntryConfirmPolicy.defaults(), SubscriptionRequestMode.PER_INSTRUMENT,
                    TradingStatusRequests.ORDER_ENTRY, TradingStatusRequestType.SUBSCRIBE,
                    DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    DEFAULT_LOGOUT_TIMEOUT_NANOS, DEFAULT_LIBRARIES, VenueClock.MACHINE, PriceGrid.NONE,
                    DEFAULT_FIXP_IO_THREADS, DEFAULT_FIXP_SEND_BUFFER_BYTES, DEFAULT_FIXP_RETRANSMIT_BATCH);
        }

        /**
         * This configuration with a different heartbeat interval, proposed as {@code HeartBtInt} at logon.
         *
         * @param seconds the interval, 1 to 3600
         * @return a copy with that setting
         */
        public BootstrapConfig withHeartbeatIntervalSeconds(final int seconds) {
            return new BootstrapConfig(engineLogDir, pollFragmentLimit, idleParkNanos, logonTimeoutNanos,
                    reconnectPolicy, subscriptionConfirmPolicy, orderEntryConfirmPolicy, subscriptionRequestMode,
                    tradingStatusRequests, tradingStatusRequestType,
                    seconds, logoutTimeoutNanos, libraries, venueClock, prices,
                    fixpIoThreads, fixpSendBufferBytes, fixpRetransmitBatch);
        }

        /**
         * This configuration with a different wait for the market's answer to a {@code Logout}.
         *
         * @param nanos the wait; positive
         * @return a copy with that setting
         */
        public BootstrapConfig withLogoutTimeoutNanos(final long nanos) {
            return new BootstrapConfig(engineLogDir, pollFragmentLimit, idleParkNanos, logonTimeoutNanos,
                    reconnectPolicy, subscriptionConfirmPolicy, orderEntryConfirmPolicy, subscriptionRequestMode,
                    tradingStatusRequests, tradingStatusRequestType,
                    heartbeatIntervalSeconds, nanos, libraries, venueClock, prices,
                    fixpIoThreads, fixpSendBufferBytes, fixpRetransmitBatch);
        }

        /**
         * This configuration with a different wait for a logon to complete.
         *
         * @param nanos the wait; positive
         * @return a copy with that setting
         */
        public BootstrapConfig withLogonTimeoutNanos(final long nanos) {
            return new BootstrapConfig(engineLogDir, pollFragmentLimit, idleParkNanos, nanos,
                    reconnectPolicy, subscriptionConfirmPolicy, orderEntryConfirmPolicy, subscriptionRequestMode,
                    tradingStatusRequests, tradingStatusRequestType,
                    heartbeatIntervalSeconds, logoutTimeoutNanos, libraries, venueClock, prices,
                    fixpIoThreads, fixpSendBufferBytes, fixpRetransmitBatch);
        }

        /**
         * This configuration with the engine's log files in a directory of the caller's.
         *
         * @param directory the directory
         * @return a copy with that setting
         */
        public BootstrapConfig withEngineLogDir(final Path directory) {
            return new BootstrapConfig(directory, pollFragmentLimit, idleParkNanos, logonTimeoutNanos,
                    reconnectPolicy, subscriptionConfirmPolicy, orderEntryConfirmPolicy, subscriptionRequestMode,
                    tradingStatusRequests, tradingStatusRequestType,
                    heartbeatIntervalSeconds, logoutTimeoutNanos, libraries, venueClock, prices,
                    fixpIoThreads, fixpSendBufferBytes, fixpRetransmitBatch);
        }

        /**
         * This configuration with a different reconnect policy; {@code null} disables reconnect.
         *
         * @param policy the policy, or null
         * @return a copy with that setting
         */
        public BootstrapConfig withReconnectPolicy(final @Nullable ReconnectPolicy policy) {
            return new BootstrapConfig(engineLogDir, pollFragmentLimit, idleParkNanos, logonTimeoutNanos,
                    policy, subscriptionConfirmPolicy, orderEntryConfirmPolicy, subscriptionRequestMode,
                    tradingStatusRequests, tradingStatusRequestType,
                    heartbeatIntervalSeconds, logoutTimeoutNanos, libraries, venueClock, prices,
                    fixpIoThreads, fixpSendBufferBytes, fixpRetransmitBatch);
        }

        /**
         * This configuration with a different subscription-confirmation policy.
         *
         * @param policy the policy
         * @return a copy with that setting
         */
        public BootstrapConfig withSubscriptionConfirmPolicy(final SubscriptionConfirmPolicy policy) {
            return new BootstrapConfig(engineLogDir, pollFragmentLimit, idleParkNanos, logonTimeoutNanos,
                    reconnectPolicy, policy, orderEntryConfirmPolicy, subscriptionRequestMode,
                    tradingStatusRequests, tradingStatusRequestType,
                    heartbeatIntervalSeconds, logoutTimeoutNanos, libraries, venueClock, prices,
                    fixpIoThreads, fixpSendBufferBytes, fixpRetransmitBatch);
        }

        /**
         * This configuration with a different check of order entry after each logon.
         *
         * @param policy the policy
         * @return a copy with that setting
         */
        public BootstrapConfig withOrderEntryConfirmPolicy(final OrderEntryConfirmPolicy policy) {
            return new BootstrapConfig(engineLogDir, pollFragmentLimit, idleParkNanos, logonTimeoutNanos,
                    reconnectPolicy, subscriptionConfirmPolicy, policy, subscriptionRequestMode,
                    tradingStatusRequests, tradingStatusRequestType,
                    heartbeatIntervalSeconds, logoutTimeoutNanos, libraries, venueClock, prices,
                    fixpIoThreads, fixpSendBufferBytes, fixpRetransmitBatch);
        }

        /**
         * This configuration with a different subscription request mode.
         *
         * @param mode the mode
         * @return a copy with that setting
         */
        public BootstrapConfig withSubscriptionRequestMode(final SubscriptionRequestMode mode) {
            return new BootstrapConfig(engineLogDir, pollFragmentLimit, idleParkNanos, logonTimeoutNanos,
                    reconnectPolicy, subscriptionConfirmPolicy, orderEntryConfirmPolicy, mode,
                    tradingStatusRequests, tradingStatusRequestType,
                    heartbeatIntervalSeconds, logoutTimeoutNanos, libraries, venueClock, prices,
                    fixpIoThreads, fixpSendBufferBytes, fixpRetransmitBatch);
        }

        /**
         * This configuration with the session that carries the status requests, or none (F-003 R-22).
         *
         * @param requests the session, or none
         * @return a copy with that setting
         */
        public BootstrapConfig withTradingStatusRequests(final TradingStatusRequests requests) {
            return new BootstrapConfig(engineLogDir, pollFragmentLimit, idleParkNanos, logonTimeoutNanos,
                    reconnectPolicy, subscriptionConfirmPolicy, orderEntryConfirmPolicy, subscriptionRequestMode,
                    requests, tradingStatusRequestType, heartbeatIntervalSeconds, logoutTimeoutNanos, libraries,
                    venueClock, prices,
                    fixpIoThreads, fixpSendBufferBytes, fixpRetransmitBatch);
        }

        /**
         * This configuration with status requests that subscribe to changes or ask only for snapshots.
         *
         * @param type subscribe or snapshot
         * @return a copy with that setting
         */
        public BootstrapConfig withTradingStatusRequestType(final TradingStatusRequestType type) {
            return new BootstrapConfig(engineLogDir, pollFragmentLimit, idleParkNanos, logonTimeoutNanos,
                    reconnectPolicy, subscriptionConfirmPolicy, orderEntryConfirmPolicy, subscriptionRequestMode,
                    tradingStatusRequests, type, heartbeatIntervalSeconds, logoutTimeoutNanos, libraries, venueClock,
                    prices,
                    fixpIoThreads, fixpSendBufferBytes, fixpRetransmitBatch);
        }

        /**
         * This configuration with a different number of FixLibraries, each with its own lock and poll thread.
         *
         * @param count how many, 1 to {@value ArtioConnectorBootstrap#MAX_LIBRARIES}
         * @return a copy with that setting
         */
        public BootstrapConfig withLibraries(final int count) {
            return new BootstrapConfig(engineLogDir, pollFragmentLimit, idleParkNanos, logonTimeoutNanos,
                    reconnectPolicy, subscriptionConfirmPolicy, orderEntryConfirmPolicy, subscriptionRequestMode,
                    tradingStatusRequests, tradingStatusRequestType,
                    heartbeatIntervalSeconds, logoutTimeoutNanos, count, venueClock, prices,
                    fixpIoThreads, fixpSendBufferBytes, fixpRetransmitBatch);
        }

        /**
         * This configuration for a market whose clock is {@code offset}
         * ahead of this machine's (behind, if negative): each order's
         * {@code TransactTime} (60) is stamped in the market's time.
         *
         * @param offset how far ahead of this machine the market's clock is
         * @return a copy with that setting
         */
        public BootstrapConfig withVenueClockOffset(final Duration offset) {
            return withVenueClock(VenueClock.offset(offset));
        }

        /**
         * This configuration for a market whose clock reads as {@code clock} says (T-0081).
         *
         * @param clock the market's clock
         * @return a copy with that setting
         */
        public BootstrapConfig withVenueClock(final VenueClock clock) {
            return new BootstrapConfig(engineLogDir, pollFragmentLimit, idleParkNanos, logonTimeoutNanos,
                    reconnectPolicy, subscriptionConfirmPolicy, orderEntryConfirmPolicy, subscriptionRequestMode,
                    tradingStatusRequests, tradingStatusRequestType,
                    heartbeatIntervalSeconds, logoutTimeoutNanos, libraries, clock, prices,
                    fixpIoThreads, fixpSendBufferBytes, fixpRetransmitBatch);
        }

        /**
         * This configuration pricing orders and reading prices on {@code grid}'s ticks.
         *
         * @param grid each instrument's tick
         * @return a copy with that setting
         */
        public BootstrapConfig withPrices(final PriceGrid grid) {
            return new BootstrapConfig(engineLogDir, pollFragmentLimit, idleParkNanos, logonTimeoutNanos,
                    reconnectPolicy, subscriptionConfirmPolicy, orderEntryConfirmPolicy, subscriptionRequestMode,
                    tradingStatusRequests, tradingStatusRequestType,
                    heartbeatIntervalSeconds, logoutTimeoutNanos, libraries, venueClock, grid,
                    fixpIoThreads, fixpSendBufferBytes, fixpRetransmitBatch);
        }

        /**
         * This configuration with a different number of FIXP I/O threads.
         *
         * @param count how many, 1 to {@value FixpRuntime#MAX_IO_THREADS}
         * @return a copy with that setting
         */
        public BootstrapConfig withFixpIoThreads(final int count) {
            return new BootstrapConfig(engineLogDir, pollFragmentLimit, idleParkNanos, logonTimeoutNanos,
                    reconnectPolicy, subscriptionConfirmPolicy, orderEntryConfirmPolicy, subscriptionRequestMode,
                    tradingStatusRequests, tradingStatusRequestType,
                    heartbeatIntervalSeconds, logoutTimeoutNanos, libraries, venueClock, prices,
                    count, fixpSendBufferBytes, fixpRetransmitBatch);
        }

        /**
         * This configuration with a different FIXP pending-write buffer.
         *
         * @param bytes its size, at least {@value FixpConnection#MIN_SEND_BUFFER_BYTES}
         * @return a copy with that setting
         */
        public BootstrapConfig withFixpSendBufferBytes(final int bytes) {
            return new BootstrapConfig(engineLogDir, pollFragmentLimit, idleParkNanos, logonTimeoutNanos,
                    reconnectPolicy, subscriptionConfirmPolicy, orderEntryConfirmPolicy, subscriptionRequestMode,
                    tradingStatusRequests, tradingStatusRequestType,
                    heartbeatIntervalSeconds, logoutTimeoutNanos, libraries, venueClock, prices,
                    fixpIoThreads, bytes, fixpRetransmitBatch);
        }

        /**
         * This configuration with a different batch for each FIXP {@code RetransmitRequest}.
         *
         * @param count the most messages one request asks for, positive
         * @return a copy with that setting
         */
        public BootstrapConfig withFixpRetransmitBatch(final int count) {
            return new BootstrapConfig(engineLogDir, pollFragmentLimit, idleParkNanos, logonTimeoutNanos,
                    reconnectPolicy, subscriptionConfirmPolicy, orderEntryConfirmPolicy, subscriptionRequestMode,
                    tradingStatusRequests, tradingStatusRequestType,
                    heartbeatIntervalSeconds, logoutTimeoutNanos, libraries, venueClock, prices,
                    fixpIoThreads, fixpSendBufferBytes, count);
        }

        /** Refuses FIXP settings out of range. */
        private static void requireFixp(final int ioThreads, final int sendBufferBytes, final int retransmitBatch) {
            if (ioThreads < 1 || ioThreads > FixpRuntime.MAX_IO_THREADS) {
                throw new IllegalArgumentException("fixpIoThreads must be between 1 and "
                        + FixpRuntime.MAX_IO_THREADS + ", was: " + ioThreads);
            }
            if (sendBufferBytes < FixpConnection.MIN_SEND_BUFFER_BYTES) {
                throw new IllegalArgumentException("fixpSendBufferBytes must be at least "
                        + FixpConnection.MIN_SEND_BUFFER_BYTES + ", was: " + sendBufferBytes);
            }
            if (retransmitBatch < 1) {
                throw new IllegalArgumentException("fixpRetransmitBatch must be positive, was: " + retransmitBatch);
            }
        }

        /** Refuses a log directory that exists as a file; an absent one is fine. */
        private static void requireLogDirectory(final @Nullable Path dir) {
            if (dir != null) {
                final File f = dir.toFile();
                if (f.exists() && !f.isDirectory()) {
                    throw new IllegalArgumentException(
                            "engineLogDir exists and is not a directory: " + dir);
                }
            }
        }

        /** Refuses a fragment limit that is not positive or an idle park that is negative. */
        private static void requirePolling(final int fragmentLimit, final long parkNanos) {
            if (fragmentLimit <= 0) {
                throw new IllegalArgumentException(
                        "pollFragmentLimit must be positive, was: " + fragmentLimit);
            }
            if (parkNanos < 0L) {
                throw new IllegalArgumentException(
                        "idleParkNanos must be non-negative, was: " + parkNanos);
            }
        }

        /** Refuses a logon timeout, heartbeat interval or logout timeout out of range, in that order. */
        private static void requireSessionTimings(final long logonNanos, final int heartbeatSeconds,
                final long logoutNanos) {
            if (logonNanos <= 0L) {
                throw new IllegalArgumentException(
                        "logonTimeoutNanos must be positive, was: " + logonNanos);
            }
            if (heartbeatSeconds < 1 || heartbeatSeconds > MAX_HEARTBEAT_INTERVAL_SECONDS) {
                throw new IllegalArgumentException("heartbeatIntervalSeconds must be between 1 and "
                        + MAX_HEARTBEAT_INTERVAL_SECONDS + ", was: " + heartbeatSeconds);
            }
            if (logoutNanos <= 0L) {
                throw new IllegalArgumentException(
                        "logoutTimeoutNanos must be positive, was: " + logoutNanos);
            }
        }
    }
}

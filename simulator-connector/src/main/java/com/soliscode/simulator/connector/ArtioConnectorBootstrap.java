package com.soliscode.simulator.connector;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.SessionMode;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import uk.co.real_logic.artio.Reply;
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
 * <p>Owns the embedded {@link MediaDriver}, {@link FixEngine}, {@link
 * FixLibrary}, and the FixLibrary polling thread shared by every
 * per-agent connector. The lifecycle is start-on-first-use, stop-on-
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
 * {@code poll}. Three kinds of thread need the library here: the poll
 * thread, the thread creating connectors, and the agents' drain
 * threads sending orders. Every use of the library or a session
 * therefore holds {@code libraryLock}: the poll loop takes it around
 * each {@code poll}, and each {@link ArtioSessionSender} is handed the
 * same lock. See T-0025.
 */
public final class ArtioConnectorBootstrap implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioConnectorBootstrap.class);

    private static final long POLL_JOIN_TIMEOUT_MS = 2_000L;
    private static final long POLL_PARK_NANOS = 1_000_000L;

    private final BootstrapConfig config;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean shutdownRequested = new AtomicBoolean();
    private final Map<Long, ArtioMarketConnector> connectorBySessionId =
            new ConcurrentHashMap<>();
    /**
     * Serialises all use of the FixLibrary and its sessions. Fair, so a
     * sender waits for at most the poll in progress instead of racing a
     * poll loop that releases and immediately re-takes the lock.
     * Reentrant, because {@code poll} runs inbound handlers that may
     * themselves send.
     */
    private final ReentrantLock libraryLock = new ReentrantLock(true);

    @Nullable private MediaDriver mediaDriver;
    @Nullable private FixEngine fixEngine;
    @Nullable private volatile FixLibrary fixLibrary;
    @Nullable private volatile Thread pollThread;

    /** @param configArg bootstrap configuration; never null */
    public ArtioConnectorBootstrap(final BootstrapConfig configArg) {
        this.config = Objects.requireNonNull(configArg, "config");
    }

    /**
     * Create a {@link SessionMode#SPLIT}-mode connector for an agent.
     * Synchronously initiates two FIX sessions (OE + MD) at the supplied
     * host:port pairs and waits for both logons up to the configured
     * timeout.
     *
     * @return a connector in {@link
     *         com.soliscode.simulator.agent.api.MarketConnectorState#READY}
     *         on return
     * @throws ArtioInitiationException if either logon does not complete
     *         within the configured timeout
     */
    public ArtioMarketConnector createSplitConnector(final AgentId agentId,
                                                     final KernelHandle kernel,
                                                     final MailboxSink mailbox,
                                                     final SessionEndpoint orderEntry,
                                                     final SessionEndpoint marketData) {
        ensureStarted();
        final String oeCompId = agentId.value() + SessionRole.OE_SUFFIX;
        final String mdCompId = agentId.value() + SessionRole.MD_SUFFIX;
        final Session oeSession = initiate(oeCompId, orderEntry);
        final Session mdSession = initiate(mdCompId, marketData);
        final ArtioMarketConnector connector = new ArtioMarketConnector(
                agentId, kernel, mailbox,
                new ArtioSessionSender(oeSession, oeCompId, libraryLock),
                new ArtioSessionSender(mdSession, mdCompId, libraryLock));
        connectorBySessionId.put(oeSession.id(), connector);
        connectorBySessionId.put(mdSession.id(), connector);
        // Sessions are already LoggedOn — drive the connector to READY
        // explicitly since the I/O-thread state callbacks fired before
        // the connector existed.
        connector.connect();
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
        return connector;
    }

    /**
     * Create a {@link SessionMode#SHARED}-mode connector for an agent.
     * Synchronously initiates one FIX session carrying both order entry
     * and market data. Only valid against a market configured with a
     * combined acceptor port.
     */
    public ArtioMarketConnector createSharedConnector(final AgentId agentId,
                                                      final KernelHandle kernel,
                                                      final MailboxSink mailbox,
                                                      final SessionEndpoint shared) {
        ensureStarted();
        final Session session = initiate(agentId.value(), shared);
        final ArtioMarketConnector connector = new ArtioMarketConnector(
                agentId, kernel, mailbox,
                new ArtioSessionSender(session, agentId.value(), libraryLock));
        connectorBySessionId.put(session.id(), connector);
        connector.connect();
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
        return connector;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        LOG.info("Shutting down ArtioConnectorBootstrap");
        shutdownRequested.set(true);
        final Thread t = pollThread;
        if (t != null) {
            // Interrupt so LockSupport.parkNanos returns immediately;
            // the loop then observes shutdownRequested and exits.
            t.interrupt();
            try {
                t.join(POLL_JOIN_TIMEOUT_MS);
            } catch (final InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        connectorBySessionId.clear();
        libraryLock.lock();
        try {
            if (fixLibrary != null) {
                fixLibrary.close();
            }
        } catch (final Throwable th) {
            LOG.warn("FixLibrary close threw", th);
        } finally {
            libraryLock.unlock();
        }
        try {
            if (fixEngine != null) {
                fixEngine.close();
            }
        } catch (final Throwable th) {
            LOG.warn("FixEngine close threw", th);
        }
        try {
            if (mediaDriver != null) {
                mediaDriver.close();
            }
        } catch (final Throwable th) {
            LOG.warn("MediaDriver close threw", th);
        }
    }

    // ---- Internals --------------------------------------------------------

    private void ensureStarted() {
        if (started.compareAndSet(false, true)) {
            try {
                final Path aeronDir = Files.createTempDirectory("simulator-aeron-");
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
                                        : Files.createTempDirectory("simulator-artio-").toString())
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
                fixEngine = FixEngine.launch(engineCfg);

                final LibraryConfiguration libCfg = new LibraryConfiguration()
                        .libraryAeronChannels(Collections.singletonList("aeron:ipc"))
                        .sessionAcquireHandler((session, info) ->
                                new ArtioInboundSessionHandler(
                                        connectorBySessionId::get,
                                        id -> connectorBySessionId.remove(id)));
                libCfg.aeronContext().aeronDirectoryName(mediaDriver.aeronDirectoryName());
                fixLibrary = FixLibrary.connect(libCfg);

                final Thread t = new Thread(this::pollLoop, "simulator-artio-poll");
                t.setDaemon(true);
                pollThread = t;
                t.start();

                // Wait for the FixLibrary to attach to the FixEngine —
                // until isConnected() turns true, library.initiate(...)
                // throws FixGatewayException("Not connected to the
                // Gateway"). The polling thread drives the connection
                // progress; we just spin until ready or timeout.
                final FixLibrary lib = Objects.requireNonNull(fixLibrary);
                final long deadlineNs = System.nanoTime() + config.logonTimeoutNanos;
                while (!isConnected(lib) && System.nanoTime() < deadlineNs) {
                    LockSupport.parkNanos(POLL_PARK_NANOS);
                }
                if (!isConnected(lib)) {
                    throw new IllegalStateException(
                            "FixLibrary did not connect to FixEngine within "
                                    + Duration.ofNanos(config.logonTimeoutNanos));
                }
            } catch (final Throwable t) {
                started.set(false);
                throw new IllegalStateException("Failed to start Artio runtime", t);
            }
        }
    }

    private void pollLoop() {
        try {
            while (!shutdownRequested.get()) {
                final FixLibrary lib = fixLibrary;
                final int fragments = lib == null ? 0 : poll(lib);
                if (fragments == 0) {
                    LockSupport.parkNanos(config.idleParkNanos);
                }
            }
        } catch (final Throwable t) {
            LOG.error("Artio polling thread exiting due to exception", t);
        }
    }

    private int poll(final FixLibrary lib) {
        libraryLock.lock();
        try {
            return lib.poll(config.pollFragmentLimit);
        } finally {
            libraryLock.unlock();
        }
    }

    private boolean isConnected(final FixLibrary lib) {
        libraryLock.lock();
        try {
            return lib.isConnected();
        } finally {
            libraryLock.unlock();
        }
    }

    private Reply<Session> initiate(final FixLibrary lib, final SessionConfiguration cfg) {
        libraryLock.lock();
        try {
            return lib.initiate(cfg);
        } finally {
            libraryLock.unlock();
        }
    }

    /** The reply is completed by the poll thread; read it under the same lock. */
    private boolean isExecuting(final Reply<Session> reply) {
        libraryLock.lock();
        try {
            return reply.isExecuting();
        } finally {
            libraryLock.unlock();
        }
    }

    private Session initiate(final String senderCompId, final SessionEndpoint endpoint) {
        final FixLibrary lib = fixLibrary;
        if (lib == null) {
            throw new IllegalStateException("fixLibrary not started");
        }
        final SessionConfiguration cfg = SessionConfiguration.builder()
                .address(endpoint.host(), endpoint.port())
                .senderCompId(senderCompId)
                .targetCompId(endpoint.targetCompId())
                .build();
        final Reply<Session> reply = initiate(lib, cfg);

        final long deadlineNs = System.nanoTime() + config.logonTimeoutNanos;
        while (isExecuting(reply) && System.nanoTime() < deadlineNs) {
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
     * Describes a remote FIX endpoint: host, port, expected counter-party
     * {@code SenderCompID} (used as {@code TargetCompID} from the
     * initiator's perspective).
     */
    public record SessionEndpoint(String host, int port, String targetCompId) { }

    /**
     * Bootstrap-time configuration. v1 carries the engine log directory,
     * the FixLibrary poll fragment limit, the polling-thread idle-park
     * duration, and the logon timeout.
     */
    public record BootstrapConfig(
            @Nullable Path engineLogDir,
            int pollFragmentLimit,
            long idleParkNanos,
            long logonTimeoutNanos) {

        public BootstrapConfig {
            if (engineLogDir != null) {
                final File f = engineLogDir.toFile();
                if (f.exists() && !f.isDirectory()) {
                    throw new IllegalArgumentException(
                            "engineLogDir exists and is not a directory: " + engineLogDir);
                }
            }
            if (pollFragmentLimit <= 0) {
                throw new IllegalArgumentException(
                        "pollFragmentLimit must be positive, was: " + pollFragmentLimit);
            }
            if (idleParkNanos < 0L) {
                throw new IllegalArgumentException(
                        "idleParkNanos must be non-negative, was: " + idleParkNanos);
            }
            if (logonTimeoutNanos <= 0L) {
                throw new IllegalArgumentException(
                        "logonTimeoutNanos must be positive, was: " + logonTimeoutNanos);
            }
        }

        /**
         * Default configuration: no log dir override, fragmentLimit=10,
         * idle-park=1 ms, logon timeout=10 s. Honors F-003 R-05 +
         * F-004 R-06.
         */
        public static BootstrapConfig defaults() {
            return new BootstrapConfig(null, 10, 1_000_000L, 10_000_000_000L);
        }
    }
}

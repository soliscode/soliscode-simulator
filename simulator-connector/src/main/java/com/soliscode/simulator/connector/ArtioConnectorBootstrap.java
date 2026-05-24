package com.soliscode.simulator.connector;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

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
 * <p>Owns the embedded {@link MediaDriver}, {@link FixEngine}, and
 * {@link FixLibrary} that every per-agent connector shares. The
 * lifecycle is start-on-first-use, stop-on-explicit-close: the first
 * call to {@link #createSplitConnector} (or {@link #createSharedConnector})
 * starts the runtime; {@link #close} tears it down.
 *
 * <p>This class is the structural integration point between the
 * F-003 connector logic and Artio's runtime. Full FIX round-trip
 * verification — wiring this bootstrap against an in-process Artio
 * acceptor — is part of the Topology A embedded-market smoke (a
 * separate session that also embeds the market-app via Spring).
 *
 * <p>Until that session lands, this class is structurally complete
 * but not integration-tested. The unit-test layer is the per-component
 * tests in {@link ArtioMarketConnectorTest}, {@link
 * ArtioSessionSenderEncodingTest}, etc.
 */
public final class ArtioConnectorBootstrap implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioConnectorBootstrap.class);

    private final BootstrapConfig config;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    @Nullable private MediaDriver mediaDriver;
    @Nullable private FixEngine fixEngine;
    @Nullable private FixLibrary fixLibrary;

    public ArtioConnectorBootstrap(final BootstrapConfig configArg) {
        this.config = Objects.requireNonNull(configArg, "config");
    }

    /**
     * Create a {@link SessionMode#SPLIT}-mode connector for an agent,
     * initiating two FIX sessions (OE + MD) at the supplied host:port
     * pairs. Lazily starts the runtime on first call.
     */
    public ArtioMarketConnector createSplitConnector(final AgentId agentId,
                                                     final KernelHandle kernel,
                                                     final MailboxSink mailbox,
                                                     final SessionEndpoint orderEntry,
                                                     final SessionEndpoint marketData) {
        ensureStarted();
        final Session oeSession = initiate(agentId.value() + ".OE", orderEntry);
        final Session mdSession = initiate(agentId.value() + ".MD", marketData);
        return new ArtioMarketConnector(
                agentId,
                kernel,
                mailbox,
                new ArtioSessionSender(oeSession, agentId.value() + ".OE"),
                new ArtioSessionSender(mdSession, agentId.value() + ".MD"));
    }

    /**
     * Create a {@link SessionMode#SHARED}-mode connector for an agent,
     * initiating a single FIX session carrying both order entry and
     * market data. Only valid against a market configured with a
     * combined acceptor port.
     */
    public ArtioMarketConnector createSharedConnector(final AgentId agentId,
                                                      final KernelHandle kernel,
                                                      final MailboxSink mailbox,
                                                      final SessionEndpoint shared) {
        ensureStarted();
        final Session session = initiate(agentId.value(), shared);
        return new ArtioMarketConnector(
                agentId,
                kernel,
                mailbox,
                new ArtioSessionSender(session, agentId.value()));
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        LOG.info("Shutting down ArtioConnectorBootstrap");
        try {
            if (fixLibrary != null) {
                fixLibrary.close();
            }
        } catch (final Throwable t) {
            LOG.warn("FixLibrary close threw", t);
        }
        try {
            if (fixEngine != null) {
                fixEngine.close();
            }
        } catch (final Throwable t) {
            LOG.warn("FixEngine close threw", t);
        }
        try {
            if (mediaDriver != null) {
                mediaDriver.close();
            }
        } catch (final Throwable t) {
            LOG.warn("MediaDriver close threw", t);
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
                                : Files.createTempDirectory("simulator-artio-").toString());
                fixEngine = FixEngine.launch(engineCfg);

                final LibraryConfiguration libCfg = new LibraryConfiguration()
                        .libraryAeronChannels(Collections.singletonList("aeron:ipc"));
                libCfg.aeronContext().aeronDirectoryName(mediaDriver.aeronDirectoryName());
                fixLibrary = FixLibrary.connect(libCfg);
            } catch (final Throwable t) {
                started.set(false);
                throw new IllegalStateException("Failed to start Artio runtime", t);
            }
        }
    }

    private Session initiate(final String senderCompId, final SessionEndpoint endpoint) {
        if (fixLibrary == null) {
            throw new IllegalStateException("fixLibrary not started");
        }
        final SessionConfiguration cfg = SessionConfiguration.builder()
                .address(endpoint.host(), endpoint.port())
                .senderCompId(senderCompId)
                .targetCompId(endpoint.targetCompId())
                .build();
        final Reply<Session> reply = fixLibrary.initiate(cfg);
        // For v1 we don't poll the reply — that's the integration-test
        // surface owned by the Topology A smoke. Production code will
        // poll reply.hasCompleted() on the agent process's main thread
        // and surface errors as connector FAILED.
        final Session result = reply.resultIfPresent();
        if (result == null) {
            throw new IllegalStateException(
                    "initiate() did not return a Session synchronously for " + senderCompId
                            + " (full async logon wiring lands with Topology A smoke)");
        }
        return result;
    }

    /**
     * Describes a remote FIX endpoint: host, port, expected counter-party
     * {@code SenderCompID} (used as {@code TargetCompID} from the
     * initiator's perspective).
     */
    public record SessionEndpoint(String host, int port, String targetCompId) { }

    /**
     * Bootstrap-time configuration. v1 carries only the engine log
     * directory; production deployments will grow TLS, sequence-number
     * persistence, heartbeat-interval defaults, etc.
     */
    public record BootstrapConfig(@Nullable Path engineLogDir) {

        public BootstrapConfig {
            // Reify File-based validation in the future; v1 accepts any
            // path (null means "use a temp dir").
            if (engineLogDir != null) {
                final File f = engineLogDir.toFile();
                if (f.exists() && !f.isDirectory()) {
                    throw new IllegalArgumentException(
                            "engineLogDir exists and is not a directory: " + engineLogDir);
                }
            }
        }

        public static BootstrapConfig defaults() {
            return new BootstrapConfig(null);
        }
    }
}

package com.soliscode.simulator.connector;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.connector.ArtioConnectorBootstrap.BootstrapConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Lifecycle tests for {@link ArtioConnectorBootstrap} (T-0024). They
 * start the real embedded MediaDriver, FixEngine, and FixLibrary — no
 * FIX counterparty is needed — and check that shutdown stops the poll
 * thread without it ever failing, and that nothing the runtime wrote
 * is left on disk afterwards (T-0048).
 */
final class ArtioConnectorBootstrapLifecycleTest {

    private static final int START_CLOSE_ITERATIONS = 20;
    private static final long POLL_THREAD_EXIT_TIMEOUT_MS = 5_000L;
    private static final long POLL_INTERVAL_NANOS = 10_000_000L;

    @Test
    void shouldStartAndCloseRepeatedlyWithoutPollThreadFailure() {
        for (int i = 0; i < START_CLOSE_ITERATIONS; i++) {
            final ArtioConnectorBootstrap bootstrap = new ArtioConnectorBootstrap(BootstrapConfig.defaults());
            bootstrap.ensureStarted();
            assertThat(bootstrap.isPollThreadAlive()).as("poll thread running, iteration %d", i).isTrue();

            bootstrap.close();

            assertThat(bootstrap.isPollThreadAlive()).as("poll thread stopped, iteration %d", i).isFalse();
            assertThat(bootstrap.pollFailure()).as("poll thread failure, iteration %d", i).isNull();
        }
    }

    @Test
    void shouldCloseImmediatelyAfterStart() {
        // No idle time between start and close: the poll thread is as likely
        // as it can be to be inside poll() when shutdown is requested.
        for (int i = 0; i < START_CLOSE_ITERATIONS; i++) {
            try (ArtioConnectorBootstrap bootstrap = new ArtioConnectorBootstrap(BootstrapConfig.defaults())) {
                bootstrap.ensureStarted();
                bootstrap.close();
                assertThat(bootstrap.pollFailure()).as("poll thread failure, iteration %d", i).isNull();
            }
        }
    }

    @Test
    void shouldBeIdempotentOnClose() {
        final ArtioConnectorBootstrap bootstrap = new ArtioConnectorBootstrap(BootstrapConfig.defaults());
        bootstrap.ensureStarted();

        bootstrap.close();
        assertThatCode(bootstrap::close).doesNotThrowAnyException();

        assertThat(bootstrap.pollFailure()).isNull();
    }

    @Test
    void shouldCloseWhenNeverStarted() {
        final ArtioConnectorBootstrap bootstrap = new ArtioConnectorBootstrap(BootstrapConfig.defaults());

        assertThatCode(bootstrap::close).doesNotThrowAnyException();

        assertThat(bootstrap.isPollThreadAlive()).isFalse();
        assertThat(bootstrap.pollFailure()).isNull();
    }

    @Test
    void shouldRefuseToStartOnceClosed() {
        final ArtioConnectorBootstrap bootstrap = new ArtioConnectorBootstrap(BootstrapConfig.defaults());
        bootstrap.close();

        assertThatThrownBy(bootstrap::ensureStarted)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
        assertThat(bootstrap.isPollThreadAlive()).isFalse();
    }

    @Test
    void shouldNotFailPollThreadWhenItCannotStopInTime() {
        final ArtioConnectorBootstrap bootstrap = new ArtioConnectorBootstrap(BootstrapConfig.defaults());
        bootstrap.ensureStarted();

        // Hold the library lock so the poll thread is stuck waiting for it and
        // cannot observe the shutdown request before close() stops waiting.
        bootstrap.libraryLock().lock();
        try {
            // Wait until it is actually queued on the lock; before that it may
            // be parked between polls, where it would see the request at once.
            final long queuedBy = System.nanoTime() + Duration.ofMillis(POLL_THREAD_EXIT_TIMEOUT_MS).toNanos();
            while (!bootstrap.libraryLock().hasQueuedThreads() && System.nanoTime() < queuedBy) {
                LockSupport.parkNanos(POLL_INTERVAL_NANOS);
            }
            assertThat(bootstrap.libraryLock().hasQueuedThreads()).as("poll thread waiting for the lock").isTrue();
            bootstrap.close();
            assertThat(bootstrap.isPollThreadAlive()).as("poll thread outlived close()").isTrue();
        } finally {
            bootstrap.libraryLock().unlock();
        }

        // Once it gets the lock it must see the shutdown request and exit
        // without polling the library whose engine has been closed under it.
        final long deadline = System.nanoTime() + Duration.ofMillis(POLL_THREAD_EXIT_TIMEOUT_MS).toNanos();
        while (bootstrap.isPollThreadAlive() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(POLL_INTERVAL_NANOS);
        }
        assertThat(bootstrap.isPollThreadAlive()).as("poll thread exited after the lock was released").isFalse();
        assertThat(bootstrap.pollFailure()).isNull();
    }

    @Test
    void shouldKeepEverythingItWritesInOneDirectoryAndRemoveItOnClose() throws IOException {
        final List<String> before = leftInTheTemporaryFolder();
        final ArtioConnectorBootstrap bootstrap = new ArtioConnectorBootstrap(BootstrapConfig.defaults());
        assertThat(bootstrap.workDirectory()).as("no directory before the first start").isNull();

        bootstrap.ensureStarted();

        final Path work = bootstrap.workDirectory();
        assertThat(work).isNotNull().isDirectory();
        assertThat(work.getFileName().toString()).startsWith("simulator-artio-");
        assertThat(work.resolve("aeron")).as("Aeron directory").isDirectory();
        assertThat(work.resolve("engine-logs")).as("engine log directory").isDirectory();
        assertThat(work.resolve("engine-monitoring")).as("engine monitoring file").isRegularFile();
        assertThat(work.resolve("library-monitoring")).as("library monitoring file").isRegularFile();

        bootstrap.close();

        assertThat(work).as("working directory after close").doesNotExist();
        assertThat(leftInTheTemporaryFolder()).as("the simulator's directories in the temporary folder")
                .isEqualTo(before);
    }

    @Test
    void shouldLeaveNothingBehindWhenStartFails() throws IOException {
        final List<String> before = leftInTheTemporaryFolder();
        // A logon timeout of one nanosecond: the library cannot have attached to the engine by
        // then, so the start fails after the driver, engine, library, and poll thread exist.
        final BootstrapConfig defaults = BootstrapConfig.defaults();
        final ArtioConnectorBootstrap bootstrap = new ArtioConnectorBootstrap(new BootstrapConfig(
                null, defaults.pollFragmentLimit(), defaults.idleParkNanos(), 1L, defaults.reconnectPolicy(),
                defaults.subscriptionConfirmPolicy(), defaults.subscriptionRequestMode()));

        assertThatThrownBy(bootstrap::ensureStarted)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to start");

        final Path work = bootstrap.workDirectory();
        assertThat(work).as("the start got as far as creating its directory").isNotNull();
        assertThat(work).as("working directory after a failed start").doesNotExist();
        assertThat(bootstrap.isPollThreadAlive()).as("poll thread after a failed start").isFalse();
        assertThat(leftInTheTemporaryFolder()).as("the simulator's directories in the temporary folder")
                .isEqualTo(before);
        assertThatCode(bootstrap::close).doesNotThrowAnyException();
    }

    @Test
    void shouldLeaveAnEngineLogDirectoryTheCallerSuppliedInPlace(@TempDir final Path supplied) {
        final Path logs = supplied.resolve("engine-logs");
        final BootstrapConfig defaults = BootstrapConfig.defaults();
        final ArtioConnectorBootstrap bootstrap = new ArtioConnectorBootstrap(new BootstrapConfig(
                logs, defaults.pollFragmentLimit(), defaults.idleParkNanos(), defaults.logonTimeoutNanos(),
                defaults.reconnectPolicy(), defaults.subscriptionConfirmPolicy(),
                defaults.subscriptionRequestMode()));
        bootstrap.ensureStarted();
        final Path work = bootstrap.workDirectory();
        assertThat(work).isNotNull();
        assertThat(work.resolve("engine-logs")).as("no log directory of its own").doesNotExist();
        assertThat(logs).as("the engine writes where it was told").isNotEmptyDirectory();

        bootstrap.close();

        assertThat(logs).as("the caller's directory after close").isNotEmptyDirectory();
        assertThat(work).as("working directory after close").doesNotExist();
    }

    /**
     * The simulator's own directories in the temporary folder. Artio's default monitoring
     * directories are not counted: other processes on the machine create those too, so their
     * number says nothing here. That the bootstrap does not use them is shown by its monitoring
     * files being in its working directory.
     */
    private static List<String> leftInTheTemporaryFolder() throws IOException {
        try (Stream<Path> entries = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            return entries.map(entry -> entry.getFileName().toString())
                    .filter(name -> name.startsWith("simulator-artio-") || name.startsWith("simulator-aeron-"))
                    .sorted()
                    .toList();
        }
    }
}

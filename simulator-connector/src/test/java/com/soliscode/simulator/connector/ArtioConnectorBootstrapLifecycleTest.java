package com.soliscode.simulator.connector;

import java.time.Duration;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.connector.ArtioConnectorBootstrap.BootstrapConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Lifecycle tests for {@link ArtioConnectorBootstrap} (T-0024). They
 * start the real embedded MediaDriver, FixEngine, and FixLibrary — no
 * FIX counterparty is needed — and check that shutdown stops the poll
 * thread without it ever failing.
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
}

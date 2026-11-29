/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.market;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.config.Deployment.MarketLaunch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * {@link MarketProcess#start} and {@link MarketProcess#close} against a
 * stand-in for the market's jar ({@link FakeMarketJar}) in a process of
 * its own: the start waits for the readiness file, and fails, leaving
 * nothing running, when the market exits first, when the run is stopped
 * while it starts, or when it is not ready in time.
 */
final class MarketProcessStartTest {

    private static final long MINUTE = 60_000_000_000L;
    private static final long ONE_NANO = 1L;

    @TempDir
    private Path directory;

    @Test
    void aMarketThatBecomesReadyRunsWithThePortsItBoundUntilClosed() throws IOException {
        final MarketLaunch launch = launch(FakeMarketJar.Mode.READY, MINUTE, MINUTE);

        final MarketProcess market = MarketProcess.start(launch, "", directory, () -> false);
        try {
            assertThat(market.isAlive()).isTrue();
            assertThat(market.exitStatus()).isNull();
            assertThat(market.ports()).isEqualTo(new MarketConfiguration.Ports(
                    FakeMarketMain.ORDER_ENTRY_PORT, FakeMarketMain.MARKET_DATA_PORT, 0, 0));
            assertThat(directory.resolve(MarketProcess.PID)).content().isEqualToIgnoringNewLines(
                    Long.toString(market.pid()));
        } finally {
            market.close();
        }

        assertThat(market.isAlive()).as("stopped by its SIGTERM").isFalse();
    }

    @Test
    void aMarketThatExitsBeforeItIsReadyFailsTheStartWithItsStatus() throws IOException {
        final MarketLaunch launch = launch(FakeMarketJar.Mode.EXIT, MINUTE, MINUTE);

        final MarketProcessException refused = catchThrowableOfType(MarketProcessException.class,
                () -> MarketProcess.start(launch, "", directory, () -> false));

        assertThat(refused.getMessage())
                .isEqualTo("the market exited with status " + FakeMarketMain.EXIT_STATUS + " before it was ready");
    }

    @Test
    void aRunStoppedWhileTheMarketStartsStopsTheMarket() throws IOException {
        final MarketLaunch launch = launch(FakeMarketJar.Mode.HANG, MINUTE, MINUTE);

        final MarketProcessException refused = catchThrowableOfType(MarketProcessException.class,
                () -> MarketProcess.start(launch, "", directory, () -> true));

        assertThat(refused.getMessage()).isEqualTo("the run was stopped while the market was starting");
        assertThat(processOf(directory)).as("stopped, not left running").isFalse();
    }

    @Test
    void aMarketNotReadyInTimeIsKilledWhenItDoesNotStopAtOnce() throws IOException {
        final MarketLaunch launch = launch(FakeMarketJar.Mode.HANG, ONE_NANO, ONE_NANO);

        final MarketProcessException refused = catchThrowableOfType(MarketProcessException.class,
                () -> MarketProcess.start(launch, "", directory, () -> false));

        assertThat(refused.getMessage()).isEqualTo("the market was not ready within 0 s");
        assertThat(processOf(directory)).as("killed, not left running").isFalse();
    }

    private MarketLaunch launch(final FakeMarketJar.Mode mode, final long readyTimeoutNanos,
                                final long stopTimeoutNanos) throws IOException {
        final Path jar = FakeMarketJar.write(directory.resolve("fake-market.jar"), mode);
        return new MarketLaunch(jar, null, Path.of("market.yaml"), readyTimeoutNanos, stopTimeoutNanos, "32m");
    }

    /** Whether the process whose id the start wrote to the run directory is still running. */
    private static boolean processOf(final Path runDirectory) {
        final long pid;
        try {
            pid = Long.parseLong(Files.readString(runDirectory.resolve(MarketProcess.PID)).trim());
        } catch (final IOException e) {
            throw new AssertionError("no pid file", e);
        }
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }
}

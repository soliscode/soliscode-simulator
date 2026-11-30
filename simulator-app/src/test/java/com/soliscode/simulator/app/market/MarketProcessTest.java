/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.market;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.config.Deployment.MarketLaunch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * Unit tests for the parts of {@link MarketProcess} that start nothing:
 * finding the jar, reading the readiness file and the ports it gives, and
 * reading the end of the log. Starting and stopping a process is in
 * {@code MarketProcessStartTest}, against a stand-in jar; starting the
 * real market, in the integration tests ({@code UpCommandTest}).
 */
final class MarketProcessTest {

    private static final long SECOND = 1_000_000_000L;

    @TempDir
    private Path directory;

    @Test
    void aReleaseShouldBeFoundInTheLocalRepository() {
        final MarketLaunch launch = new MarketLaunch(null, "0.1.13", Path.of("market.yaml"), SECOND, SECOND, "1g");
        final String before = System.getProperty("maven.repo.local");
        try {
            System.setProperty("maven.repo.local", directory.toString());
            assertThat(MarketProcess.jar(launch)).isEqualTo(directory.resolve(
                    "com/soliscode/market-app/0.1.13/market-app-0.1.13-boot.jar"));
        } finally {
            if (before == null) {
                System.clearProperty("maven.repo.local");
            } else {
                System.setProperty("maven.repo.local", before);
            }
        }
        final Path jar = Path.of("/opt/market.jar");
        assertThat(MarketProcess.jar(new MarketLaunch(jar, null, Path.of("m.yaml"), SECOND, SECOND, "1g")))
                .isEqualTo(jar);
    }

    @Test
    void aMissingJarShouldBeRefusedBeforeAnythingStarts() {
        final MarketLaunch launch = new MarketLaunch(directory.resolve("none.jar"), null, Path.of("m.yaml"), SECOND,
                SECOND, "1g");

        final MarketProcessException refused = catchThrowableOfType(MarketProcessException.class,
                () -> MarketProcess.start(launch, "", directory, () -> false));

        assertThat(refused.getMessage()).startsWith("the market's jar " + directory.resolve("none.jar")
                + " does not exist");
        assertThat(directory.resolve(MarketProcess.PID)).doesNotExist();
    }

    @Test
    void theReadinessFileShouldCountOnlyOnceItSaysReady() throws IOException {
        final Path ready = directory.resolve("market.ready");
        assertThat(MarketProcess.readiness(ready)).isNull();

        Files.writeString(ready, "pid=12345\norder-entry-port=20001\n");
        assertThat(MarketProcess.readiness(ready)).isNull();

        Files.writeString(ready, "ready=true\npid=12345\norder-entry-port=20001\n");
        assertThat(MarketProcess.readiness(ready)).containsEntry("ready", "true")
                .containsEntry("order-entry-port", "20001");
    }

    @Test
    void thePortsShouldBeTheOnesTheMarketBoundReadByKey() throws IOException {
        // Lines in another order, and one this release does not know: read by key (market release 0.1.18).
        final Path ready = directory.resolve("market.ready");
        Files.writeString(ready, String.join("\n", "ready=true", "pid=12345", "since=2026-10-22T19:29:46Z",
                "http-port=51003", "market-data-port=51001", "order-entry-port=51000", "drop-copy-port=51002",
                "some-later-line=x", ""));

        final MarketConfiguration.Ports ports = MarketProcess.boundPorts(ready, readiness(ready), false);

        assertThat(ports).isEqualTo(new MarketConfiguration.Ports(51000, 51001, 51002, 51003));
    }

    @Test
    void portsTheRunDoesNotUseMayBeMissing() throws IOException {
        final Path ready = directory.resolve("market.ready");
        Files.writeString(ready, "ready=true\norder-entry-port=51000\nmarket-data-port=51001\n");

        assertThat(MarketProcess.boundPorts(ready, readiness(ready), false))
                .isEqualTo(new MarketConfiguration.Ports(51000, 51001, 0, 0));
    }

    @Test
    void theBinaryOrderEntryPortShouldBeReadAndNeededOnlyWhenItIsOn() throws IOException {
        // T-0138, F-010 AC-29: release 0.1.34 on writes fixp-port while binary order entry is on.
        final Path ready = directory.resolve("market.ready");
        Files.writeString(ready, "ready=true\norder-entry-port=51000\nmarket-data-port=51001\nfixp-port=51004\n");
        assertThat(MarketProcess.boundPorts(ready, readiness(ready), true))
                .isEqualTo(new MarketConfiguration.Ports(51000, 51001, 0, 0, 51004));
        assertThat(MarketProcess.boundPorts(ready, readiness(ready), false).fixp()).as("off: not read").isZero();

        Files.writeString(ready, "ready=true\norder-entry-port=51000\nmarket-data-port=51001\n");
        assertThat(catchThrowableOfType(MarketProcessException.class,
                () -> MarketProcess.boundPorts(ready, readiness(ready), true)).getMessage())
                .isEqualTo("the market's readiness file " + ready + " does not give fixp-port, the port it bound");
    }

    @Test
    void aMissingPortShouldFailNamingTheFileAndTheKey() throws IOException {
        final Path ready = directory.resolve("market.ready");
        Files.writeString(ready, "ready=true\norder-entry-port=51000\n");

        final MarketProcessException refused = catchThrowableOfType(MarketProcessException.class,
                () -> MarketProcess.boundPorts(ready, readiness(ready), false));

        assertThat(refused.getMessage()).isEqualTo("the market's readiness file " + ready
                + " does not give market-data-port, the port it bound");
    }

    @Test
    void aPortOfZeroOrNotANumberShouldFailNamingTheFileAndTheKey() throws IOException {
        // An older market reports a port it was given as 0 as 0, and binds its default (M-12).
        final Path ready = directory.resolve("market.ready");
        Files.writeString(ready, "ready=true\norder-entry-port=0\nmarket-data-port=51001\n");
        assertThat(catchThrowableOfType(MarketProcessException.class,
                () -> MarketProcess.boundPorts(ready, readiness(ready), false)).getMessage())
                .isEqualTo("the market's readiness file " + ready + " gives order-entry-port=0, the port it bound");

        Files.writeString(ready, "ready=true\norder-entry-port=51000\nmarket-data-port=x\n");
        assertThat(catchThrowableOfType(MarketProcessException.class,
                () -> MarketProcess.boundPorts(ready, readiness(ready), false)).getMessage())
                .isEqualTo("the market's readiness file " + ready + " gives market-data-port=x, the port it bound");
    }

    @Test
    void theTailShouldBeTheLastLinesOfTheLog() throws IOException {
        final Path log = directory.resolve(MarketProcess.LOG);
        Files.writeString(log, IntStream.rangeClosed(1, 30).mapToObj(i -> "line " + i)
                .collect(Collectors.joining("\n")));

        assertThat(MarketProcess.tail(log)).hasSize(MarketProcess.LOG_TAIL_LINES)
                .startsWith("line 11").endsWith("line 30");
        assertThat(MarketProcess.tail(directory.resolve("missing.log"))).isEmpty();
    }

    private static Map<String, String> readiness(final Path ready) {
        return Objects.requireNonNull(MarketProcess.readiness(ready), "not ready");
    }
}

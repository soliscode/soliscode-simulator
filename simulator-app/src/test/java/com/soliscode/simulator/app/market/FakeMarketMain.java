/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.market;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.locks.LockSupport;

/**
 * A stand-in for the market, the main class of the jar {@link FakeMarketJar} writes, run by {@link
 * MarketProcess#start} as it runs the market. The jar says what it does ({@link FakeMarketJar.Mode}). It uses only
 * the JDK, so the jar needs nothing else.
 */
public final class FakeMarketMain {

    /** The status it exits with, when it exits by itself. */
    public static final int EXIT_STATUS = 3;
    /** The order-entry port its readiness file gives. */
    public static final int ORDER_ENTRY_PORT = 51000;
    /** The market-data port its readiness file gives. */
    public static final int MARKET_DATA_PORT = 51001;
    /** The binary order-entry port its readiness file gives, read only when binary order entry is on (T-0138). */
    public static final int FIXP_PORT = 51004;
    /** The resource in the jar that names the mode. */
    static final String MODE_RESOURCE = "fake-market-mode.txt";

    /** How long {@code READY_THEN_EXIT} runs once ready: long enough that the start sees it ready. */
    private static final long READY_FOR_NANOS = 500_000_000L;

    private FakeMarketMain() { }

    /**
     * Do what the jar says.
     *
     * @param args the arguments {@link MarketProcess#start} gives the market, unused
     * @throws IOException if the mode cannot be read or the readiness file written
     */
    public static void main(final String[] args) throws IOException {
        final String mode;
        try (InputStream in = FakeMarketMain.class.getClassLoader().getResourceAsStream(MODE_RESOURCE)) {
            mode = in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        }
        switch (mode) {
            case "EXIT" -> System.exit(EXIT_STATUS);
            case "READY" -> {
                writeReadiness();
                parkUntilStopped();
            }
            case "READY_THEN_EXIT" -> {
                writeReadiness();
                LockSupport.parkNanos(READY_FOR_NANOS);
                System.exit(EXIT_STATUS);
            }
            default -> parkUntilStopped();
        }
    }

    /** The readiness file, where the market writes it in the run directory, which is its working directory. */
    private static void writeReadiness() throws IOException {
        final Path venue = Path.of(MarketProcess.VENUE);
        final Path written = venue.resolve("market.ready.tmp");
        Files.writeString(written, "ready=true\norder-entry-port=" + ORDER_ENTRY_PORT + "\nmarket-data-port="
                + MARKET_DATA_PORT + "\nfixp-port=" + FIXP_PORT + "\n", StandardCharsets.UTF_8);
        Files.move(written, venue.resolve("market.ready"), StandardCopyOption.ATOMIC_MOVE);
    }

    private static void parkUntilStopped() {
        while (true) {
            LockSupport.park();
        }
    }
}

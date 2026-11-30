/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The FIXP side of one bootstrap (F-003 R-33): its I/O loops, its
 * sessions, and the counters of its session layer. Sessions are given the
 * loops in turn, as connectors are given libraries. Made by {@link
 * ArtioConnectorBootstrap} for its first FIXP endpoint, and closed in its
 * {@code close()}, after the connectors' {@code Terminate}s and before the
 * Artio runtime.
 */
final class FixpRuntime implements AutoCloseable {

    /** The most I/O threads a bootstrap may run. */
    static final int MAX_IO_THREADS = 64;

    private static final Logger LOG = LoggerFactory.getLogger(FixpRuntime.class);

    private final ArtioConnectorBootstrap.BootstrapConfig config;
    private final FixpCounters counters;
    private final PriceGrid prices;
    private final List<FixpIoLoop> loops;
    private final List<FixpSession> sessions = new CopyOnWriteArrayList<>();
    private final AtomicInteger nextLoop = new AtomicInteger();

    /**
     * Starts the I/O threads.
     *
     * @throws ArtioInitiationException if a selector cannot be opened
     */
    FixpRuntime(final ArtioConnectorBootstrap.BootstrapConfig configArg, final FixpCounters countersArg) {
        this.config = Objects.requireNonNull(configArg, "config");
        this.counters = countersArg;
        this.prices = configArg.prices().withTick(WireProtocol.FIXP_1_1.checkSymbol(), BigDecimal.ONE);
        final List<FixpIoLoop> started = new ArrayList<>(configArg.fixpIoThreads());
        try {
            for (int i = 0; i < configArg.fixpIoThreads(); i++) {
                started.add(new FixpIoLoop(i));
            }
        } catch (final IOException e) {
            started.forEach(FixpIoLoop::close);
            throw new ArtioInitiationException("the FIXP I/O threads could not start: " + e.getMessage(), e);
        }
        this.loops = List.copyOf(started);
    }

    /**
     * Makes the session of that name, connects it, and waits until it is established.
     *
     * @param name     the session's name, such as {@code AGENT.OE}
     * @param endpoint where the market's binary order entry listens, with the session's FIXP settings
     * @return the session, established
     * @throws ArtioInitiationException if it could not be established
     */
    FixpSession open(final String name, final ArtioConnectorBootstrap.SessionEndpoint endpoint) {
        final FixpIoLoop loop = loops.get(Math.floorMod(nextLoop.getAndIncrement(), loops.size()));
        final FixpSession session = new FixpSession(name, endpoint, loop, counters, config, prices);
        sessions.add(session);
        try {
            final boolean _ = session.connectAndWait();
        } catch (final RuntimeException e) {
            sessions.remove(session);
            throw e;
        }
        return session;
    }

    /**
     * The sessions made so far, open or not.
     *
     * @return the sessions
     */
    List<FixpSession> sessions() {
        return List.copyOf(sessions);
    }

    /** Stops the I/O threads, each closing the connections it holds. */
    @Override
    public void close() {
        LOG.info("Stopping the FIXP I/O threads");
        for (final FixpIoLoop loop : loops) {
            loop.close();
        }
        sessions.clear();
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ConnectorNotReadyException;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.agents.core.NoiseAgent;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Stress test for concurrent outbound sends (T-0025). Two threads, one
 * per connector as the kernel's per-agent guard allows, submit orders
 * as fast as they can while the Artio library thread polls and sends
 * its own session traffic. All three publish through the one outbound
 * publication the {@code FixLibrary} owns: the bootstrap runs one
 * library here, so that both connectors' sessions belong to it.
 *
 * <p>Before sends and polls were serialised this corrupted Artio's
 * shared outbound encoder and surfaced as an {@code
 * IndexOutOfBoundsException} from {@code Session.trySend}. The test
 * fails on any submit failure other than back-pressure.
 *
 * <p>The market rejects part of this flow on its open-exposure limit.
 * That does not matter here: the test is about the send path, and a
 * rejected order was still sent.
 */
final class ConcurrentSendStressTest {

    private static final int ORDERS_PER_THREAD = 20_000;
    private static final long PRICE_TICKS = 100L;
    private static final long BACKPRESSURE_PARK_NANOS = 50_000L;
    private static final long RUN_TIMEOUT_SECONDS = 120L;

    @Nullable private TopologyAFixture fixture;

    @BeforeEach
    void start() {
        // The market logs a WARN per order it rejects on its exposure limit;
        // at this volume that is thousands of lines of no interest here. One
        // library, so that both connectors and its poll share it (T-0062).
        fixture = TopologyAFixture.start(ArtioConnectorBootstrap.BootstrapConfig.defaults().withLibraries(1),
                "--logging.level.com.soliscode.market.session.ArtioMarketAcceptor=ERROR");
    }

    @AfterEach
    void stop() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    void concurrentSubmitsNeverCorruptTheOutboundPublication() throws InterruptedException {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();
        // Sinks for the execution reports the market sends back; the
        // scheduler is never run, so the agents submit nothing themselves.
        f.register(sink(TopologyAFixture.AGENT1_ID, f.connector1()));
        f.register(sink(TopologyAFixture.AGENT2_ID, f.connector2()));

        final List<Throwable> failures = new CopyOnWriteArrayList<>();
        final AtomicLong sent = new AtomicLong();
        final CountDownLatch startGate = new CountDownLatch(1);
        // Opposite sides at one price, so the orders match and the book stays shallow.
        final Thread buyer = submitter("stress-buyer", f.connector1(), Side.BUY, startGate, sent, failures);
        final Thread seller = submitter("stress-seller", f.connector2(), Side.SELL, startGate, sent, failures);
        buyer.start();
        seller.start();
        startGate.countDown();
        buyer.join(TimeUnit.SECONDS.toMillis(RUN_TIMEOUT_SECONDS));
        seller.join(TimeUnit.SECONDS.toMillis(RUN_TIMEOUT_SECONDS));

        assertThat(failures).as("submit failures other than back-pressure").isEmpty();
        assertThat(buyer.isAlive() || seller.isAlive()).as("submitters still running").isFalse();
        assertThat(sent.get()).as("orders accepted for send").isEqualTo(2L * ORDERS_PER_THREAD);
        assertThat(f.connector1().state()).isEqualTo(MarketConnectorState.READY);
        assertThat(f.connector2().state()).isEqualTo(MarketConnectorState.READY);
    }

    private static Thread submitter(final String name,
                                    final MarketConnector connector,
                                    final Side side,
                                    final CountDownLatch startGate,
                                    final AtomicLong sent,
                                    final List<Throwable> failures) {
        final Order order = new Order(
                TopologyAFixture.INSTRUMENT, side, OrderType.LIMIT, TimeInForce.DAY, 1L, PRICE_TICKS, null);
        final Thread t = new Thread(() -> {
            try {
                startGate.await();
                for (int i = 0; i < ORDERS_PER_THREAD && failures.isEmpty(); i++) {
                    submitWithRetry(connector, order);
                    sent.incrementAndGet();
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (final RuntimeException e) {
                failures.add(e);
            }
        }, name);
        t.setDaemon(true);
        return t;
    }

    private static void submitWithRetry(final MarketConnector connector, final Order order) {
        while (true) {
            try {
                connector.submit(order);
                return;
            } catch (final ConnectorNotReadyException e) {
                // A cause means the transport itself failed — the defect this test
                // exists to catch. Only plain back-pressure on a READY connector is retried.
                if (e.getCause() != null || e.observedState() != MarketConnectorState.READY) {
                    throw e;
                }
                // Back-pressure: the outbound buffer is full. Let the library drain it.
                LockSupport.parkNanos(BACKPRESSURE_PARK_NANOS);
            }
        }
    }

    private static NoiseAgent sink(final String agentId, final MarketConnector connector) {
        return new NoiseAgent(new AgentId(agentId), connector, new Random(1L), 1.0, 1L,
                TopologyAFixture.INSTRUMENT, 1L, PRICE_TICKS);
    }
}

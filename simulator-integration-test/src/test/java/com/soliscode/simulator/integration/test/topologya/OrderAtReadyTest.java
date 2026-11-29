/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.awaitility.Awaitility;
import org.awaitility.core.ConditionTimeoutException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.BootstrapConfig;
import com.soliscode.simulator.connector.ArtioMarketConnector;
import com.soliscode.simulator.connector.ReconnectPolicy;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An order sent the moment the connector is {@code READY} is answered
 * (T-0076): after a logon and after a reconnect, many times over, so
 * that the market's post-logon window (M-16), in which an order can be
 * lost without a reject, would be met if the connector let it through.
 * Without the connector's confirmation of order entry, a few of every
 * hundred such orders went unanswered.
 */
final class OrderAtReadyTest {

    private static final Logger LOG = LoggerFactory.getLogger(OrderAtReadyTest.class);
    private static final int CYCLES = 30;
    private static final long ANSWER_WAIT_MS = 5_000L;
    private static final long READY_WAIT_MS = 15_000L;
    private static final ReconnectPolicy POLICY = new ReconnectPolicy(
            TimeUnit.MILLISECONDS.toNanos(100L), TimeUnit.MILLISECONDS.toNanos(1_000L), 10);
    /// One share, immediate or cancel, at the lowest price: always answered, never resting.
    private static final Order ORDER = new Order(
            TopologyAFixture.INSTRUMENT, Side.BUY, OrderType.LIMIT, TimeInForce.IMMEDIATE_OR_CANCEL, 1L, 1L, null);
    private static final String OE_COMP_ID = TopologyAFixture.AGENT3_ID + ".OE";
    private static final String MD_COMP_ID = TopologyAFixture.AGENT3_ID + ".MD";

    @Nullable private TopologyAFixture fixture;

    @BeforeEach
    void start() {
        fixture = TopologyAFixture.startWithoutConnectors(BootstrapConfig.defaults().withReconnectPolicy(POLICY));
    }

    @AfterEach
    void stop() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    void anOrderSentAtReadyAfterALogonIsAnswered() {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();
        final List<ClOrdId> unanswered = new ArrayList<>();
        for (int cycle = 0; cycle < CYCLES; cycle++) {
            // The market lets go of the last cycle's sessions before they log on again.
            Awaitility.await("the market released " + OE_COMP_ID).atMost(READY_WAIT_MS, TimeUnit.MILLISECONDS)
                    .pollInterval(10, TimeUnit.MILLISECONDS)
                    .until(() -> !f.marketHasOrderEntrySession(OE_COMP_ID)
                            && !f.marketHasMarketDataSession(MD_COMP_ID));
            final Answers answers = new Answers();
            final ArtioMarketConnector connector =
                    f.createSplitConnector(TopologyAFixture.AGENT3_ID, f.marketDataPort(), answers);
            try {
                Awaitility.await("READY").atMost(READY_WAIT_MS, TimeUnit.MILLISECONDS)
                        .pollInterval(1, TimeUnit.MILLISECONDS)
                        .until(() -> connector.state() == MarketConnectorState.READY);
                final ClOrdId sent = connector.submit(ORDER);
                if (!answers.await(sent)) {
                    unanswered.add(sent);
                }
            } finally {
                connector.disconnect();
                assertThat(f.awaitLogouts(TimeUnit.SECONDS.toNanos(10))).as("logged out").isTrue();
            }
        }
        LOG.info("T-0076: orders sent at READY after {} logons, unanswered: {}", CYCLES, unanswered);
        assertThat(unanswered).as("orders sent at READY after a logon, not answered").isEmpty();
    }

    @Test
    void anOrderSentAtReadyAfterAReconnectIsAnswered() {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();
        final Answers answers = new Answers();
        final ArtioMarketConnector connector =
                f.createSplitConnector(TopologyAFixture.AGENT3_ID, f.marketDataPort(), answers);
        answers.submitAtReady(connector);
        final List<ClOrdId> unanswered = new ArrayList<>();
        try {
            for (int cycle = 0; cycle < CYCLES; cycle++) {
                Awaitility.await("READY").atMost(READY_WAIT_MS, TimeUnit.MILLISECONDS)
                        .pollInterval(1, TimeUnit.MILLISECONDS)
                        .until(() -> connector.state() == MarketConnectorState.READY);
                final int before = answers.sentAtReady().size();
                // An order sent at READY was answered, so the market holds the session to drop.
                Awaitility.await("the market holds " + OE_COMP_ID).atMost(READY_WAIT_MS, TimeUnit.MILLISECONDS)
                        .pollInterval(10, TimeUnit.MILLISECONDS).until(() -> f.marketHasOrderEntrySession(OE_COMP_ID));
                assertThat(f.dropSessionFromMarket(OE_COMP_ID)).as("the market had the session to drop").isTrue();
                Awaitility.await("an order sent at READY after the reconnect")
                        .atMost(READY_WAIT_MS, TimeUnit.MILLISECONDS).pollInterval(1, TimeUnit.MILLISECONDS)
                        .until(() -> answers.sentAtReady().size() > before);
                final ClOrdId sent = answers.sentAtReady().get(before);
                if (!answers.await(sent)) {
                    unanswered.add(sent);
                }
            }
        } finally {
            connector.disconnect();
            f.awaitLogouts(TimeUnit.SECONDS.toNanos(10));
        }
        LOG.info("T-0076: orders sent at READY after {} reconnects, unanswered: {}", CYCLES, unanswered);
        assertThat(unanswered).as("orders sent at READY after a reconnect, not answered").isEmpty();
    }

    /**
     * What the connector delivers: execution reports, by ClOrdID; and,
     * once a connector is given, an order sent from inside the delivery
     * of every {@code READY} that follows a {@code DEGRADED}, before
     * anything else can happen.
     */
    private static final class Answers implements MailboxSink {

        private final Set<ClOrdId> answered = ConcurrentHashMap.newKeySet();
        private final List<ClOrdId> sentAtReady = new CopyOnWriteArrayList<>();
        private final AtomicReference<@Nullable ArtioMarketConnector> submitter = new AtomicReference<>();
        private volatile boolean degraded;

        void submitAtReady(final ArtioMarketConnector connector) {
            submitter.set(connector);
        }

        List<ClOrdId> sentAtReady() {
            return sentAtReady;
        }

        @Override
        public void enqueue(final AgentId target, final Event event) {
            if (event instanceof ExecutionReportEvent report) {
                answered.add(report.clOrdId());
            } else if (event instanceof SessionStateEvent state) {
                if (MarketConnectorState.DEGRADED.name().equals(state.newState())) {
                    degraded = true;
                } else if (MarketConnectorState.READY.name().equals(state.newState()) && degraded) {
                    degraded = false;
                    final ArtioMarketConnector connector = submitter.get();
                    if (connector != null) {
                        sentAtReady.add(connector.submit(ORDER));
                    }
                }
            }
        }

        boolean await(final ClOrdId sent) {
            try {
                Awaitility.await("an answer to " + sent).atMost(ANSWER_WAIT_MS, TimeUnit.MILLISECONDS)
                        .pollInterval(5, TimeUnit.MILLISECONDS).until(() -> answered.contains(sent));
                return true;
            } catch (final ConditionTimeoutException _) {
                return false;
            }
        }
    }
}

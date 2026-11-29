/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.BootstrapConfig;
import com.soliscode.simulator.connector.ArtioMarketConnector;
import com.soliscode.simulator.connector.OrderEntryConfirmPolicy;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The connector's check of order entry (F-003 R-18, T-0076) against
 * the market, when checks are sent again: with a timeout shorter than
 * the market takes to answer, every logon sends several checks before
 * the first answer comes. The first answer confirms order entry; the
 * answers to the others, which come later, reach no agent.
 */
final class OrderEntryCheckResendTest {

    private static final int LOGONS = 5;
    /// Shorter than the market's answer, which takes some milliseconds.
    private static final long CHECK_TIMEOUT_NANOS = TimeUnit.MICROSECONDS.toNanos(200L);
    private static final int MAX_CHECKS = 1_000;
    private static final Order ORDER = new Order(
            TopologyAFixture.INSTRUMENT, Side.BUY, OrderType.LIMIT, TimeInForce.IMMEDIATE_OR_CANCEL, 1L, 1L, null);
    private static final String OE_COMP_ID = TopologyAFixture.AGENT3_ID + ".OE";
    private static final String MD_COMP_ID = TopologyAFixture.AGENT3_ID + ".MD";

    @Nullable private TopologyAFixture fixture;

    @BeforeEach
    void start() {
        fixture = TopologyAFixture.startWithoutConnectors(BootstrapConfig.defaults()
                .withOrderEntryConfirmPolicy(new OrderEntryConfirmPolicy(CHECK_TIMEOUT_NANOS, MAX_CHECKS)));
    }

    @AfterEach
    void stop() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    void theFirstAnswerConfirmsAndTheLaterOnesReachNoAgent() {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();
        long checksSentAgain = 0L;
        for (int logon = 0; logon < LOGONS; logon++) {
            Awaitility.await("the market released " + OE_COMP_ID).atMost(15, TimeUnit.SECONDS)
                    .pollInterval(10, TimeUnit.MILLISECONDS)
                    .until(() -> !f.marketHasOrderEntrySession(OE_COMP_ID)
                            && !f.marketHasMarketDataSession(MD_COMP_ID));
            final Reports reports = new Reports();
            final ArtioMarketConnector connector =
                    f.createSplitConnector(TopologyAFixture.AGENT3_ID, f.marketDataPort(), reports);
            try {
                assertThat(connector.state()).as("READY on return").isEqualTo(MarketConnectorState.READY);
                final ClOrdId sent = connector.submit(ORDER);
                Awaitility.await("an answer to " + sent).atMost(5, TimeUnit.SECONDS)
                        .pollInterval(5, TimeUnit.MILLISECONDS)
                        .until(() -> reports.clOrdIds().contains(sent));
                // Late answers to the checks sent again have had time to arrive by now.
                assertThat(reports.clOrdIds()).as("only the agent's own reports").containsOnly(sent);
                checksSentAgain += connector.orderEntryChecksSentAgain();
            } finally {
                connector.disconnect();
                assertThat(f.awaitLogouts(TimeUnit.SECONDS.toNanos(10))).as("logged out").isTrue();
            }
        }
        assertThat(checksSentAgain).as("checks sent again before the first answer").isPositive();
    }

    /** The ClOrdIDs of the execution reports a connector delivers. */
    private static final class Reports implements MailboxSink {

        private final List<ClOrdId> clOrdIds = new CopyOnWriteArrayList<>();

        List<ClOrdId> clOrdIds() {
            return clOrdIds;
        }

        @Override
        public void enqueue(final AgentId target, final Event event) {
            if (event instanceof ExecutionReportEvent report) {
                clOrdIds.add(report.clOrdId());
            }
        }
    }
}

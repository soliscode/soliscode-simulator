/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agents.core.NoiseAgent;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.BootstrapConfig;
import com.soliscode.simulator.connector.ArtioMarketConnector;
import com.soliscode.simulator.connector.SubscriptionConfirmPolicy;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * First-time subscription smoke (F-003 R-14 / T-0029, T-0064). Before
 * the market's release 1.0.4 it answered a client's Logon before its
 * market-data library had acquired the session, and dropped whatever
 * the client sent in between without a reject, so an agent that
 * subscribed the moment its connector was {@code READY} could lose its
 * request, and only the connector sending it again recovered it. Since
 * 1.0.4 the market hands the session to its library at logon, and a
 * request sent straight after the Logon reply is served.
 *
 * <p>The market's market-data library is slowed to poll once every
 * {@value #MARKET_MD_POLL_IDLE_MS} ms, which made the loss all but
 * certain before. The test checks that the agent's first request is
 * served, with no request sent again.
 */
final class FirstSubscribeSmokeTest {

    /// The market's market-data library polls this seldom. Before 1.0.4 a request sent
    /// a millisecond or two after logon was then lost about 999 times in 1,000.
    private static final int MARKET_MD_POLL_IDLE_MS = 3_000;
    /// Longer than the market can take to answer: two of its slow polls and some.
    private static final long CONFIRM_TIMEOUT_MS = 10_000L;
    private static final int MAX_SENDS = 2;
    private static final int MD_DEPTH = 5;

    @Nullable private TopologyAFixture fixture;

    @BeforeEach
    void start() {
        fixture = TopologyAFixture.startWithoutConnectors(
                BootstrapConfig.defaults().withSubscriptionConfirmPolicy(new SubscriptionConfirmPolicy(
                        TimeUnit.MILLISECONDS.toNanos(CONFIRM_TIMEOUT_MS), MAX_SENDS)),
                "--market.artio.market-data.library-poll-idle-ms=" + MARKET_MD_POLL_IDLE_MS);
    }

    @AfterEach
    void stop() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    void subscriptionSentRightAfterLogonIsServed() {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();

        // Log on, and subscribe in the same breath: the agent subscribes from
        // onStart, which runs inside register().
        final ArtioMarketConnector connector = f.connector1();
        final NoiseAgent subscriber = new NoiseAgent(
                new AgentId(TopologyAFixture.AGENT1_ID), connector, new Random(1L), 1.0, 1L,
                TopologyAFixture.INSTRUMENT, 1L, 100L,
                new MarketDataSubscriptionRequest(
                        List.of(TopologyAFixture.INSTRUMENT), MD_DEPTH, /* includeTrades */ false,
                        /* incremental */ false));
        f.register(subscriber);

        Awaitility.await("market data for the first request")
                .atMost(CONFIRM_TIMEOUT_MS - 1_000L, TimeUnit.MILLISECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                // Counted before it is kept: wait for both.
                .until(() -> subscriber.receivedMarketData() >= 1L && subscriber.lastMarketData() != null);

        final MarketDataEvent event = subscriber.lastMarketData();
        assertThat(event).isNotNull();
        assertThat(event.instrument()).isEqualTo(TopologyAFixture.INSTRUMENT);
        assertThat(connector.subscriptionResends())
                .as("requests sent again because the first went unanswered")
                .isZero();
        assertThat(f.inboundDecodeFailures()).as("inbound messages that failed to decode").isZero();
    }
}

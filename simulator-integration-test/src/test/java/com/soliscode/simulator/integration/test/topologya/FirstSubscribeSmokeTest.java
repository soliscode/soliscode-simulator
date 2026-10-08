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
 * First-time subscription smoke (F-003 R-14 / T-0029). The market
 * answers a client's Logon before its market-data library has acquired
 * the session, and drops whatever the client sends in between without
 * a reject. An agent that subscribes the moment its connector is
 * {@code READY} can lose its request that way.
 *
 * <p>To make that loss happen, the market's market-data library is
 * slowed to poll once every {@value #MARKET_MD_POLL_IDLE_MS} ms, so it
 * has not noticed the new session when the agent's request arrives.
 * The test checks that the agent receives market data anyway, and that
 * it did so because the connector sent the request again.
 */
final class FirstSubscribeSmokeTest {

    /// The market drops what a client sends between its logon and the
    /// market-data library first noticing the session, which happens on
    /// that library's next poll. The agent subscribes a millisecond or two
    /// after logon, so with a poll this slow the chance of the library
    /// noticing first is about one in a thousand.
    private static final int MARKET_MD_POLL_IDLE_MS = 3_000;
    private static final long CONFIRM_TIMEOUT_MS = 1_000L;
    /// Enough requests to outlast the two slow polls the market needs to
    /// notice and then acquire the session.
    private static final int MAX_SENDS = 12;
    private static final int MD_DEPTH = 5;
    private static final String MD_COMP_ID = TopologyAFixture.AGENT1_ID + ".MD";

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
    void subscriptionSentBeforeMarketAcquiresSessionStillTakesEffect() {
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
        final boolean acquiredWhenSubscribed = f.marketHasAcquiredMarketDataSession(MD_COMP_ID);

        // Necessary for the loss, though not sufficient by itself: the
        // request went out before the market had the session.
        assertThat(acquiredWhenSubscribed)
                .as("market had already acquired the MD session when the agent subscribed")
                .isFalse();

        Awaitility.await("market data reaches the agent despite the lost request")
                .atMost(CONFIRM_TIMEOUT_MS * MAX_SENDS + 5_000L, TimeUnit.MILLISECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> subscriber.receivedMarketData() >= 1L);

        final MarketDataEvent event = subscriber.lastMarketData();
        assertThat(event).isNotNull();
        assertThat(event.instrument()).isEqualTo(TopologyAFixture.INSTRUMENT);
        // The proof that the first request was lost and the retry is what
        // worked: market data arrived only after a re-send.
        assertThat(connector.subscriptionResends())
                .as("the subscription was sent again after the first request went unanswered")
                .isPositive();
        assertThat(f.inboundDecodeFailures()).as("inbound messages that failed to decode").isZero();
    }
}

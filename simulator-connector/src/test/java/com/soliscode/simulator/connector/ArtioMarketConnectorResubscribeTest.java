/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ConnectorNotReadyException;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionFailedEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.SessionStateEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests that {@link ArtioMarketConnector} restores market-data
 * subscriptions when the session carrying them is re-established
 * (F-003 R-10, T-0028), and only then; that it reports {@code READY}
 * again only once market data has arrived on each of them; and that
 * every subscription, first-time or restored, is re-sent on a timer
 * until confirmed and reported to the agent if it never is (F-003 R-14,
 * T-0029).
 */
final class ArtioMarketConnectorResubscribeTest {

    private static final AgentId AGENT = new AgentId("AGENT01");
    private static final MarketDataSubscriptionRequest AAPL =
            new MarketDataSubscriptionRequest(List.of("AAPL"), 5, true, false);
    private static final MarketDataSubscriptionRequest IBM =
            new MarketDataSubscriptionRequest(List.of("IBM"), 5, false, false);
    private static final long CONFIRM_TIMEOUT_NANOS = 1_000L;
    private static final int MAX_SENDS = 3;
    private static final MarketDataSubscriptionRequest MSFT =
            new MarketDataSubscriptionRequest(List.of("MSFT"), 10, false, true);

    private StubSessionSender oe;
    private StubSessionSender md;
    private CapturingMailboxSink mailbox;
    private DeterministicScheduler timer;
    private ArtioMarketConnector connector;

    @BeforeEach
    void setUp() {
        oe = new StubSessionSender("AGENT01.OE");
        md = new StubSessionSender("AGENT01.MD");
        mailbox = new CapturingMailboxSink();
        timer = new DeterministicScheduler();
        connector = new ArtioMarketConnector(AGENT, new FakeKernelHandle(1_000L), mailbox, oe, md);
        connector.setSubscriptionConfirmation(timer, new SubscriptionConfirmPolicy(CONFIRM_TIMEOUT_NANOS, MAX_SENDS));
        connector.connect();
        oe.setLoggedOn(true);
        md.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void shouldResendSubscriptionsWhenMarketDataSessionIsReestablished() {
        connector.subscribe(AAPL);
        connector.subscribe(MSFT);

        drop(md, SessionRole.MARKET_DATA);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);
        recover(md, SessionRole.MARKET_DATA);

        final List<FixOutboundMessage.MarketDataRequest> sent = marketDataRequests(md);
        assertThat(sent).hasSize(4);
        assertThat(sent.get(2).instruments()).containsExactly("AAPL");
        assertThat(sent.get(2).depth()).isEqualTo(5);
        assertThat(sent.get(2).includeTrades()).isTrue();
        assertThat(sent.get(2).incremental()).isFalse();
        assertThat(sent.get(3).instruments()).containsExactly("MSFT");
        assertThat(sent.get(3).incremental()).isTrue();
        assertThat(sent).extracting(FixOutboundMessage.MarketDataRequest::subscriptionType)
                .containsOnly(FixOutboundMessage.SubscriptionType.SUBSCRIBE);
        assertThat(sent).extracting(FixOutboundMessage.MarketDataRequest::mdReqId)
                .as("each re-sent subscription has a new MDReqID").doesNotHaveDuplicates();
        // On order entry, a status request for each instrument at each subscription; those owed after the
        // reconnect wait until the connector is READY again, which needs market data first.
        assertThat(oe.sent()).extracting(m -> ((FixOutboundMessage.SecurityStatusRequest) m).instrument())
                .as("only status requests on the order-entry session")
                .containsExactly("AAPL", "MSFT");
    }

    @Test
    void shouldStayDegradedUntilMarketDataArrivesForEveryRestoredInstrument() {
        connector.subscribe(AAPL);
        connector.subscribe(MSFT);
        drop(md, SessionRole.MARKET_DATA);
        final int readyBefore = readyEvents();

        recover(md, SessionRole.MARKET_DATA);
        assertThat(connector.state()).as("subscriptions sent but unconfirmed").isEqualTo(MarketConnectorState.DEGRADED);

        marketData("AAPL");
        assertThat(connector.state()).as("MSFT still silent").isEqualTo(MarketConnectorState.DEGRADED);
        assertThat(readyEvents()).isEqualTo(readyBefore);

        marketData("MSFT");
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(readyEvents()).isEqualTo(readyBefore + 1);
    }

    @Test
    void shouldTellAgentReadyBeforeDeliveringTheConfirmingMarketData() {
        connector.subscribe(AAPL);
        drop(md, SessionRole.MARKET_DATA);
        recover(md, SessionRole.MARKET_DATA);

        marketData("AAPL");

        final List<CapturingMailboxSink.Enqueued> entries = mailbox.entries();
        assertThat(entries.get(entries.size() - 1).event()).isInstanceOf(MarketDataEvent.class);
        assertThat(entries.get(entries.size() - 2).event()).isInstanceOf(SessionStateEvent.class);
        assertThat(((SessionStateEvent) entries.get(entries.size() - 2).event()).newState())
                .isEqualTo(MarketConnectorState.READY.name());
    }

    @Test
    void shouldResendOnlyUnconfirmedRestoredSubscriptionWhenItsTimeoutPasses() {
        connector.subscribe(AAPL);
        connector.subscribe(MSFT);
        drop(md, SessionRole.MARKET_DATA);
        recover(md, SessionRole.MARKET_DATA);
        marketData("AAPL");

        // The market lost the MSFT request. Every outstanding check fires:
        // those for the dead session and for AAPL do nothing.
        fireOutstandingChecks();

        final List<FixOutboundMessage.MarketDataRequest> sent = marketDataRequests(md);
        assertThat(sent).hasSize(5);
        assertThat(sent.get(4).instruments()).containsExactly("MSFT");
        assertThat(sent).extracting(FixOutboundMessage.MarketDataRequest::mdReqId).doesNotHaveDuplicates();
        assertThat(connector.subscriptionResends()).isEqualTo(1L);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);

        marketData("MSFT");
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void shouldNotResendConfirmedSubscriptions() {
        connector.subscribe(AAPL);
        marketData("AAPL");
        fireOutstandingChecks();
        assertThat(marketDataRequests(md)).hasSize(1);

        drop(md, SessionRole.MARKET_DATA);
        recover(md, SessionRole.MARKET_DATA);
        marketData("AAPL");
        fireOutstandingChecks();

        assertThat(marketDataRequests(md)).hasSize(2);
        assertThat(connector.subscriptionResends()).isZero();
    }

    @Test
    void shouldStartOverWhenSessionDropsAgainBeforeConfirmation() {
        connector.subscribe(AAPL);
        drop(md, SessionRole.MARKET_DATA);
        recover(md, SessionRole.MARKET_DATA);

        // Dropped again while still waiting: nothing is sent on a dead session...
        drop(md, SessionRole.MARKET_DATA);
        fireOutstandingChecks();
        assertThat(marketDataRequests(md)).hasSize(2);

        // ...and the next re-establishment sends the subscription afresh.
        recover(md, SessionRole.MARKET_DATA);
        assertThat(marketDataRequests(md)).hasSize(3);
        marketData("AAPL");
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void shouldReportFailureAndBecomeReadyWhenRestoredSubscriptionIsNeverConfirmed() {
        connector.subscribe(AAPL);
        marketData("AAPL");
        drop(md, SessionRole.MARKET_DATA);
        recover(md, SessionRole.MARKET_DATA);

        for (int i = 0; i < MAX_SENDS; i++) {
            fireOutstandingChecks();
        }

        assertThat(marketDataRequests(md)).as("original plus the allowed restore requests").hasSize(1 + MAX_SENDS);
        final MarketDataSubscriptionFailedEvent failed = onlyFailure();
        assertThat(failed.request()).isEqualTo(AAPL);
        assertThat(failed.reason()).isEqualTo(MarketDataSubscriptionFailedEvent.Reason.NO_MARKET_DATA);
        // The agent has been told; the connector no longer waits on it.
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void shouldEndReconnectCycleOnceSessionsAreUpAndRestartItOnAnotherDrop() {
        final DeterministicScheduler reconnectTimer = new DeterministicScheduler();
        final Reconnector reconnector = new Reconnector(
                reconnectTimer, ReconnectPolicy.defaults(), () -> { }, () -> { });
        connector.setReconnector(reconnector);
        connector.subscribe(AAPL);

        drop(md, SessionRole.MARKET_DATA);
        assertThat(reconnector.isActive()).isTrue();

        // Sessions are back, so there is nothing left to reconnect, although
        // the connector is still waiting for the restored subscription.
        recover(md, SessionRole.MARKET_DATA);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);
        assertThat(reconnector.isActive()).isFalse();

        // A drop during that wait must start a new cycle.
        drop(md, SessionRole.MARKET_DATA);
        assertThat(reconnector.isActive()).isTrue();
    }

    @Test
    void shouldResendSubscriptionsBeforeAgentIsToldReady() {
        final List<Integer> readyEventsSeenAtSend = new ArrayList<>();
        final SessionSender recordingMd = new SessionSender() {
            @Override
            public boolean send(final FixOutboundMessage message) {
                readyEventsSeenAtSend.add(readyEvents());
                return md.send(message);
            }

            @Override
            public boolean isLoggedOn() {
                return md.isLoggedOn();
            }

            @Override
            public boolean isConnected() {
                return md.isConnected();
            }

            @Override
            public void logout() {
                md.logout();
            }

            @Override
            public void requestDisconnect() {
                md.requestDisconnect();
            }

            @Override
            public String compId() {
                return md.compId();
            }
        };
        final ArtioMarketConnector c = new ArtioMarketConnector(
                AGENT, new FakeKernelHandle(1_000L), mailbox, oe, recordingMd);
        c.connect();
        // Both reported up, as the bootstrap does: a session counts up only once reported (T-0132).
        c.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        c.onSessionStateChange(SessionRole.MARKET_DATA, true);
        final int readyBeforeDrop = readyEvents();
        c.subscribe(AAPL);

        md.setLoggedOn(false);
        c.onSessionStateChange(SessionRole.MARKET_DATA, false);
        md.setLoggedOn(true);
        c.onSessionStateChange(SessionRole.MARKET_DATA, true);

        // The re-sent subscription went out while the agent had not yet been told READY again.
        assertThat(readyEventsSeenAtSend).hasSize(2);
        assertThat(readyEventsSeenAtSend.get(1)).isEqualTo(readyBeforeDrop);
        assertThat(readyEvents()).isEqualTo(readyBeforeDrop);
        c.onMarketData(event("AAPL"));
        assertThat(readyEvents()).isEqualTo(readyBeforeDrop + 1);
    }

    @Test
    void shouldNotResendSubscriptionsWhenOnlyOrderEntrySessionDrops() {
        connector.subscribe(AAPL);

        drop(oe, SessionRole.ORDER_ENTRY);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);
        recover(oe, SessionRole.ORDER_ENTRY);

        assertThat(marketDataRequests(md)).hasSize(1);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void shouldWaitForMarketDataSessionWhenBothSessionsDrop() {
        connector.subscribe(AAPL);
        drop(oe, SessionRole.ORDER_ENTRY);
        drop(md, SessionRole.MARKET_DATA);

        recover(oe, SessionRole.ORDER_ENTRY);
        assertThat(marketDataRequests(md)).as("market-data session still down").hasSize(1);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);

        recover(md, SessionRole.MARKET_DATA);
        assertThat(marketDataRequests(md)).hasSize(2);
        marketData("AAPL");
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void shouldResendSubscriptionsOnlyOncePerDrop() {
        connector.subscribe(AAPL);
        drop(md, SessionRole.MARKET_DATA);
        recover(md, SessionRole.MARKET_DATA);
        marketData("AAPL");

        // A later order-entry bounce must not replay them again.
        drop(oe, SessionRole.ORDER_ENTRY);
        recover(oe, SessionRole.ORDER_ENTRY);

        assertThat(marketDataRequests(md)).hasSize(2);
    }

    @Test
    void shouldResendSubscriptionsOnceInSharedMode() {
        final StubSessionSender shared = new StubSessionSender("AGENT01");
        final ArtioMarketConnector c = new ArtioMarketConnector(
                AGENT, new FakeKernelHandle(1_000L), mailbox, shared);
        c.connect();
        shared.setLoggedOn(true);
        c.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        c.subscribe(AAPL);

        // A shared session reports as ORDER_ENTRY; it still carries market data.
        shared.setLoggedOn(false);
        c.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        assertThat(c.state()).isEqualTo(MarketConnectorState.DEGRADED);
        shared.setLoggedOn(true);
        c.onSessionStateChange(SessionRole.ORDER_ENTRY, true);

        assertThat(marketDataRequests(shared)).hasSize(2);
        assertThat(c.state()).isEqualTo(MarketConnectorState.DEGRADED);
        c.onMarketData(event("AAPL"));
        assertThat(c.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void shouldStayDegradedAndDropSessionWhenResubscribeIsRefused() {
        connector.subscribe(AAPL);
        drop(md, SessionRole.MARKET_DATA);
        final int readyBefore = readyEvents();

        md.setAccepts(false);
        recover(md, SessionRole.MARKET_DATA);

        // The agent is not told READY while it would receive no market data.
        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);
        assertThat(readyEvents()).isEqualTo(readyBefore);
        assertThat(md.disconnectRequests()).as("session dropped so reconnect retries").isEqualTo(1);

        // The retry: the session drops, comes back, and this time takes the subscription.
        connector.onSessionStateChange(SessionRole.MARKET_DATA, false);
        md.setAccepts(true);
        recover(md, SessionRole.MARKET_DATA);

        assertThat(marketDataRequests(md)).hasSize(2);
        marketData("AAPL");
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(readyEvents()).isEqualTo(readyBefore + 1);
    }

    @Test
    void shouldStayDegradedWhenTransportFailsDuringResubscribe() {
        connector.subscribe(AAPL);
        drop(md, SessionRole.MARKET_DATA);

        md.setSendFailure(new IllegalStateException("md transport down"));
        recover(md, SessionRole.MARKET_DATA);

        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);
        assertThat(md.disconnectRequests()).isEqualTo(1);
    }

    @Test
    void shouldNotRememberSubscriptionThatWasNeverSent() {
        md.setAccepts(false);
        assertThatThrownBy(() -> connector.subscribe(AAPL)).isInstanceOf(ConnectorNotReadyException.class);
        md.setAccepts(true);

        drop(md, SessionRole.MARKET_DATA);
        recover(md, SessionRole.MARKET_DATA);

        assertThat(marketDataRequests(md)).isEmpty();
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void shouldReconnectCleanlyWithNoSubscriptions() {
        drop(md, SessionRole.MARKET_DATA);
        recover(md, SessionRole.MARKET_DATA);

        assertThat(md.sent()).isEmpty();
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }

    // ---- first-time subscriptions ------------------------------------------

    @Test
    void shouldNotResendFirstTimeSubscriptionConfirmedAtOnce() {
        connector.subscribe(AAPL);
        marketData("AAPL");

        fireOutstandingChecks();

        assertThat(marketDataRequests(md)).hasSize(1);
        assertThat(connector.subscriptionResends()).isZero();
        assertThat(failures()).isEmpty();
    }

    @Test
    void shouldResendFirstTimeSubscriptionWhenNoMarketDataArrives() {
        connector.subscribe(AAPL);
        assertThat(timer.pendingDelays()).containsExactly(CONFIRM_TIMEOUT_NANOS);

        fireOutstandingChecks();

        final List<FixOutboundMessage.MarketDataRequest> sent = marketDataRequests(md);
        assertThat(sent).hasSize(2);
        assertThat(sent.get(1).instruments()).containsExactly("AAPL");
        assertThat(sent.get(1).mdReqId()).isNotEqualTo(sent.get(0).mdReqId());
        assertThat(connector.subscriptionResends()).isEqualTo(1L);
        // Unlike a restore, an unconfirmed first-time subscription does not stop trading.
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);

        marketData("AAPL");
        fireOutstandingChecks();
        assertThat(marketDataRequests(md)).as("confirmed after the retry").hasSize(2);
        assertThat(failures()).isEmpty();
    }

    @Test
    void shouldReportFailureWhenFirstTimeSubscriptionIsNeverConfirmed() {
        connector.subscribe(AAPL);

        for (int i = 0; i < MAX_SENDS; i++) {
            fireOutstandingChecks();
        }

        assertThat(marketDataRequests(md)).hasSize(MAX_SENDS);
        final MarketDataSubscriptionFailedEvent failed = onlyFailure();
        assertThat(failed.request()).isEqualTo(AAPL);
        assertThat(failed.reason()).isEqualTo(MarketDataSubscriptionFailedEvent.Reason.NO_MARKET_DATA);
        assertThat(failed.isMustDeliver()).isTrue();
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);

        // A failed subscription is forgotten: not re-sent later, not restored after a reconnect.
        fireOutstandingChecks();
        drop(md, SessionRole.MARKET_DATA);
        recover(md, SessionRole.MARKET_DATA);
        assertThat(marketDataRequests(md)).hasSize(MAX_SENDS);
    }

    // ---- waiting for market data: backoff, progress, deadline (F-003 R-14) ---

    @Test
    void eachWaitWithNoMarketDataShouldBeTwiceTheOneBefore() {
        connector.subscribe(AAPL);
        assertThat(timer.pendingDelays()).as("after the first request").containsExactly(CONFIRM_TIMEOUT_NANOS);

        timer.fireNext();
        assertThat(timer.pendingDelays()).as("after the second").containsExactly(2 * CONFIRM_TIMEOUT_NANOS);

        timer.fireNext();
        assertThat(timer.pendingDelays()).as("after the third").containsExactly(4 * CONFIRM_TIMEOUT_NANOS);
        assertThat(marketDataRequests(md)).hasSize(MAX_SENDS);

        timer.fireNext();
        assertThat(onlyFailure().text()).isEqualTo("no market data for [AAPL] after 3 request(s)");
        assertThat(timer.pendingCount()).isZero();
    }

    @Test
    void theDefaultWaitsShouldBeTwoFourAndEightSecondsWithinSixteen() {
        final SubscriptionConfirmPolicy defaults = SubscriptionConfirmPolicy.defaults();

        assertThat(defaults.waitAfterSend(1)).isEqualTo(2_000_000_000L);
        assertThat(defaults.waitAfterSend(2)).isEqualTo(4_000_000_000L);
        assertThat(defaults.waitAfterSend(3)).isEqualTo(8_000_000_000L);
        assertThat(defaults.deadlineNanos()).isEqualTo(16_000_000_000L);
        assertThat(new SubscriptionConfirmPolicy(defaults.timeoutNanos(), 64).deadlineNanos())
                .as("too long to count is never").isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void aWaitInWhichSomeInstrumentsWereConfirmedShouldBeginAgainWithoutARequest() {
        connector.subscribe(new MarketDataSubscriptionRequest(List.of("AAPL", "MSFT", "IBM"), 5, false, false));
        assertThat(marketDataRequests(md)).hasSize(3);

        marketData("AAPL");
        timer.fireNext();

        assertThat(marketDataRequests(md)).as("progress is not failure: nothing sent").hasSize(3);
        assertThat(connector.subscriptionResends()).isZero();
        assertThat(timer.pendingDelays()).as("the same wait again, no request counted")
                .containsExactly(CONFIRM_TIMEOUT_NANOS);
        assertThat(failures()).isEmpty();

        marketData("MSFT");
        marketData("IBM");
        timer.fireAll();
        assertThat(marketDataRequests(md)).hasSize(3);
        assertThat(failures()).isEmpty();
    }

    @Test
    void aWaitInWhichNoInstrumentWasConfirmedShouldSendTheRestAgain() {
        connector.subscribe(new MarketDataSubscriptionRequest(List.of("AAPL", "MSFT"), 5, false, false));
        marketData("AAPL");
        timer.fireNext();

        timer.fireNext();

        final List<FixOutboundMessage.MarketDataRequest> sent = marketDataRequests(md);
        assertThat(sent).hasSize(3);
        assertThat(sent.get(2).instruments()).containsExactly("MSFT");
        assertThat(connector.subscriptionResends()).isEqualTo(1L);
        assertThat(timer.pendingDelays()).as("the second request's wait, twice the first")
                .containsExactly(2 * CONFIRM_TIMEOUT_NANOS);
    }

    @Test
    void theDeadlineShouldFailTheRemainderOfASubscriptionStillMakingProgress() {
        final List<String> nine = List.of("I1", "I2", "I3", "I4", "I5", "I6", "I7", "I8", "I9");
        final MarketDataSubscriptionRequest slow = new MarketDataSubscriptionRequest(nine, 5, false, false);
        connector.subscribe(slow);

        // One instrument a wait: progress every time, but the deadline, 2^3 first waits, still comes.
        for (int i = 0; i < 7; i++) {
            marketData(nine.get(i));
            timer.fireNext();
            assertThat(failures()).as("before the deadline, after wait %d", i + 1).isEmpty();
        }
        marketData(nine.get(7));
        timer.fireNext();

        final MarketDataSubscriptionFailedEvent failed = onlyFailure();
        assertThat(failed.request()).isEqualTo(slow);
        assertThat(failed.reason()).isEqualTo(MarketDataSubscriptionFailedEvent.Reason.NO_MARKET_DATA);
        assertThat(failed.text()).isEqualTo("no market data for [I9] after 1 request(s)");
        assertThat(marketDataRequests(md)).as("never sent again").hasSize(nine.size());
        assertThat(timer.pendingCount()).isZero();
    }

    @Test
    void aResendAfterWaitsWithProgressShouldWaitNoLongerThanTheDeadlineLeaves() {
        final MarketDataSubscriptionRequest three =
                new MarketDataSubscriptionRequest(List.of("AAPL", "MSFT", "IBM"), 5, false, false);
        connector.subscribe(three);

        timer.fireNext();                       // T: nothing, so all three again; waited T
        marketData("AAPL");
        timer.fireNext();                       // 2T more: progress, re-armed 2T; waited 3T
        marketData("MSFT");
        timer.fireNext();                       // progress again, re-armed 2T; waited 5T
        timer.fireNext();                       // nothing: IBM again; waited 7T, 1T left of 8T
        assertThat(marketDataRequests(md).getLast().instruments()).containsExactly("IBM");
        assertThat(timer.pendingDelays()).as("cut to the deadline, not the doubled 4T")
                .containsExactly(CONFIRM_TIMEOUT_NANOS);

        timer.fireNext();
        assertThat(onlyFailure().text()).isEqualTo("no market data for [IBM] after 3 request(s)");
        assertThat(timer.pendingCount()).isZero();
    }

    @Test
    void doublingShouldSaturateOnlyWhenTheProductDoesNotFit() {
        // 2^32 ns shifted 30 places is 2^62, which fits; 31 places would not.
        assertThat(new SubscriptionConfirmPolicy(1L << 32, 30).deadlineNanos()).isEqualTo(1L << 62);
        assertThat(new SubscriptionConfirmPolicy(1L << 32, 31).deadlineNanos()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void shouldConfirmEachInstrumentOfOneSubscriptionSeparately() {
        final MarketDataSubscriptionRequest both =
                new MarketDataSubscriptionRequest(List.of("AAPL", "MSFT"), 5, false, false);
        connector.subscribe(both);
        assertThat(marketDataRequests(md)).as("one request per instrument").hasSize(2);

        marketData("AAPL");
        fireOutstandingChecks();
        assertThat(marketDataRequests(md)).as("AAPL confirmed in the wait: progress, so nothing sent").hasSize(2);
        fireOutstandingChecks();
        final List<FixOutboundMessage.MarketDataRequest> sent = marketDataRequests(md);
        assertThat(sent).as("a wait with MSFT still silent, so MSFT alone is asked for again").hasSize(3);
        assertThat(sent.get(2).instruments()).containsExactly("MSFT");

        marketData("MSFT");
        fireOutstandingChecks();
        assertThat(marketDataRequests(md)).hasSize(3);
        assertThat(failures()).isEmpty();
    }

    @Test
    void combinedModeShouldSendOneRequestNamingEveryInstrument() {
        connector.setSubscriptionRequestMode(SubscriptionRequestMode.COMBINED);
        final MarketDataSubscriptionRequest both =
                new MarketDataSubscriptionRequest(List.of("AAPL", "MSFT"), 5, true, false);

        connector.subscribe(both);

        final List<FixOutboundMessage.MarketDataRequest> sent = marketDataRequests(md);
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).instruments()).containsExactly("AAPL", "MSFT");
        assertThat(sent.get(0).depth()).isEqualTo(5);
        assertThat(sent.get(0).includeTrades()).isTrue();
    }

    @Test
    void combinedModeShouldAskAgainOnlyForTheInstrumentsStillSilent() {
        connector.setSubscriptionRequestMode(SubscriptionRequestMode.COMBINED);
        connector.subscribe(new MarketDataSubscriptionRequest(List.of("AAPL", "MSFT", "IBM"), 5, false, false));

        marketData("MSFT");
        fireOutstandingChecks();
        assertThat(marketDataRequests(md)).as("MSFT confirmed in the wait: progress, so nothing sent").hasSize(1);
        fireOutstandingChecks();

        final List<FixOutboundMessage.MarketDataRequest> sent = marketDataRequests(md);
        assertThat(sent).as("one request again, for the two still silent").hasSize(2);
        assertThat(sent.get(1).instruments()).containsExactly("AAPL", "IBM");
        assertThat(sent.get(1).mdReqId()).isNotEqualTo(sent.get(0).mdReqId());
        assertThat(connector.subscriptionResends()).isEqualTo(1L);

        marketData("AAPL");
        marketData("IBM");
        fireOutstandingChecks();
        assertThat(marketDataRequests(md)).as("confirmed").hasSize(2);
        assertThat(failures()).isEmpty();
    }

    @Test
    void combinedModeShouldFailTheSubscriptionWhenTheMarketRejectsItsRequest() {
        connector.setSubscriptionRequestMode(SubscriptionRequestMode.COMBINED);
        final MarketDataSubscriptionRequest both =
                new MarketDataSubscriptionRequest(List.of("AAPL", "MSFT"), 5, false, false);
        connector.subscribe(both);

        connector.onMarketDataRequestReject(marketDataRequests(md).get(0).mdReqId(), "Unknown symbol: MSFT");

        final MarketDataSubscriptionFailedEvent failed = onlyFailure();
        assertThat(failed.request()).isEqualTo(both);
        assertThat(failed.reason()).isEqualTo(MarketDataSubscriptionFailedEvent.Reason.REJECTED);
        fireOutstandingChecks();
        assertThat(marketDataRequests(md)).as("a rejected subscription is not retried").hasSize(1);
    }

    @Test
    void combinedModeShouldRestoreASubscriptionAsOneRequestAfterAReconnect() {
        connector.setSubscriptionRequestMode(SubscriptionRequestMode.COMBINED);
        connector.subscribe(new MarketDataSubscriptionRequest(List.of("AAPL", "MSFT"), 5, false, false));
        marketData("AAPL");
        marketData("MSFT");

        drop(md, SessionRole.MARKET_DATA);
        recover(md, SessionRole.MARKET_DATA);

        final List<FixOutboundMessage.MarketDataRequest> sent = marketDataRequests(md);
        assertThat(sent).as("the first request and its restore").hasSize(2);
        assertThat(sent.get(1).instruments()).containsExactly("AAPL", "MSFT");
        assertThat(connector.state()).as("not READY until both instruments have market data again")
                .isNotEqualTo(MarketConnectorState.READY);
        marketData("AAPL");
        marketData("MSFT");
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void theRequestModeShouldBePerInstrumentUnlessChosenAndApplyFromThenOn() {
        final MarketDataSubscriptionRequest both =
                new MarketDataSubscriptionRequest(List.of("AAPL", "MSFT"), 5, false, false);
        connector.subscribe(both);
        assertThat(marketDataRequests(md)).as("the default: a request each").hasSize(2);

        // Changed while the subscription is still unconfirmed: the re-send follows the new mode.
        connector.setSubscriptionRequestMode(SubscriptionRequestMode.COMBINED);
        fireOutstandingChecks();

        final List<FixOutboundMessage.MarketDataRequest> sent = marketDataRequests(md);
        assertThat(sent).hasSize(3);
        assertThat(sent.get(2).instruments()).containsExactly("AAPL", "MSFT");
    }

    @Test
    void shouldFailTheWholeSubscriptionWhenTheMarketRejectsOneOfItsInstruments() {
        final MarketDataSubscriptionRequest both =
                new MarketDataSubscriptionRequest(List.of("AAPL", "MSFT"), 5, false, false);
        connector.subscribe(both);

        connector.onMarketDataRequestReject(marketDataRequests(md).get(1).mdReqId(), "Unknown symbol: MSFT");

        final MarketDataSubscriptionFailedEvent failed = onlyFailure();
        assertThat(failed.request()).isEqualTo(both);
        assertThat(failed.reason()).isEqualTo(MarketDataSubscriptionFailedEvent.Reason.REJECTED);
    }

    @Test
    void shouldFailSubscriptionTheMarketRejects() {
        connector.subscribe(AAPL);
        final String mdReqId = marketDataRequests(md).get(0).mdReqId();

        connector.onMarketDataRequestReject(mdReqId, "Unknown symbol: AAPL");

        final MarketDataSubscriptionFailedEvent failed = onlyFailure();
        assertThat(failed.request()).isEqualTo(AAPL);
        assertThat(failed.reason()).isEqualTo(MarketDataSubscriptionFailedEvent.Reason.REJECTED);
        assertThat(failed.text()).isEqualTo("Unknown symbol: AAPL");

        fireOutstandingChecks();
        assertThat(marketDataRequests(md)).as("a rejected subscription is not retried").hasSize(1);
    }

    @Test
    void shouldIgnoreRejectForRequestItIsNotWaitingOn() {
        connector.subscribe(AAPL);
        marketData("AAPL");

        connector.onMarketDataRequestReject("SOMEONE-ELSE-1", "n/a");
        connector.onMarketDataRequestReject(marketDataRequests(md).get(0).mdReqId(), "late");

        assertThat(failures()).isEmpty();
    }

    @Test
    void shouldRestoreFirstTimeSubscriptionThatWasUnconfirmedWhenSessionDropped() {
        connector.subscribe(AAPL);

        drop(md, SessionRole.MARKET_DATA);
        fireOutstandingChecks();
        assertThat(marketDataRequests(md)).as("nothing sent while the session is down").hasSize(1);

        recover(md, SessionRole.MARKET_DATA);
        assertThat(marketDataRequests(md)).hasSize(2);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);
        marketData("AAPL");
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(failures()).isEmpty();
    }

    @Test
    void shouldDropMarketDataSessionWhenTimedResendIsRefused() {
        connector.subscribe(AAPL);
        md.setAccepts(false);

        fireOutstandingChecks();

        assertThat(md.disconnectRequests()).isEqualTo(1);
        assertThat(failures()).as("the reconnect cycle retries; nothing has failed for good").isEmpty();
    }

    @Test
    void shouldRestoreEverySubscriptionAfterARefusedOneWhenItsDisconnectIsNotTaken() {
        connector.subscribe(AAPL);
        connector.subscribe(MSFT);
        connector.subscribe(IBM);
        drop(md, SessionRole.MARKET_DATA);
        final int sentBefore = marketDataRequests(md).size();

        // The first restore is refused, and so is the disconnect that follows: the session stays up, no drop comes.
        md.setAccepts(false);
        md.setIgnoresDisconnect(true);
        recover(md, SessionRole.MARKET_DATA);
        assertThat(md.disconnectRequests()).isEqualTo(1);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);

        // The session takes requests again; the checks armed at the restore send each subscription.
        md.setAccepts(true);
        fireOutstandingChecks();

        assertThat(marketDataRequests(md).subList(sentBefore, marketDataRequests(md).size()))
                .extracting(r -> r.instruments().get(0))
                .as("every subscription asked for once, the refused one and those after it")
                .containsExactlyInAnyOrder("AAPL", "MSFT", "IBM");
        marketData("AAPL");
        marketData("MSFT");
        marketData("IBM");
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(failures()).isEmpty();
    }

    @Test
    void shouldReportEverySubscriptionAfterARefusedOneAsFailedWhenNoneIsEverConfirmed() {
        connector.subscribe(AAPL);
        connector.subscribe(MSFT);
        connector.subscribe(IBM);
        drop(md, SessionRole.MARKET_DATA);

        md.setAccepts(false);
        md.setIgnoresDisconnect(true);
        recover(md, SessionRole.MARKET_DATA);
        md.setAccepts(true);
        timer.fireAll();

        assertThat(failures()).extracting(f -> f.request().instruments().get(0))
                .as("none is left without a request, a check or a failure")
                .containsExactlyInAnyOrder("AAPL", "MSFT", "IBM");
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void shouldNotRestoreAgainOnALaterLogonWhenTheRefusedRestoresDisconnectWasNotTaken() {
        connector.subscribe(AAPL);
        connector.subscribe(MSFT);
        drop(md, SessionRole.MARKET_DATA);
        md.setAccepts(false);
        md.setIgnoresDisconnect(true);
        recover(md, SessionRole.MARKET_DATA);
        md.setAccepts(true);
        fireOutstandingChecks();
        marketData("AAPL");
        marketData("MSFT");
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        final int sent = marketDataRequests(md).size();

        // Market data never went down: order entry's reconnect must not ask for every subscription again.
        drop(oe, SessionRole.ORDER_ENTRY);
        recover(oe, SessionRole.ORDER_ENTRY);

        assertThat(marketDataRequests(md)).hasSize(sent);
    }

    @Test
    void shouldKeepTheRestoreADropOwesWhenARefusedRestoresDisconnectIsNotTaken() {
        final ArtioMarketConnector[] holder = new ArtioMarketConnector[1];
        final int[] sends = {0};
        final int[] dropAtSend = {-1};
        // The market-data session: at the chosen send, it drops and is reported down (as on the poll thread while
        // the restore runs on the timer thread), is logged on again before its logon is reported, and refuses.
        final SessionSender droppingMd = new SessionSender() {
            @Override
            public boolean send(final FixOutboundMessage message) {
                if (++sends[0] == dropAtSend[0]) {
                    md.setLoggedOn(false);
                    holder[0].onSessionStateChange(SessionRole.MARKET_DATA, false);
                    md.setLoggedOn(true);
                    return false;
                }
                return md.send(message);
            }

            @Override
            public boolean isLoggedOn() {
                return md.isLoggedOn();
            }

            @Override
            public boolean isConnected() {
                return md.isConnected();
            }

            @Override
            public void logout() {
                md.logout();
            }

            @Override
            public void requestDisconnect() {
                md.requestDisconnect();
            }

            @Override
            public String compId() {
                return md.compId();
            }
        };
        final ArtioMarketConnector c = new ArtioMarketConnector(
                AGENT, new FakeKernelHandle(1_000L), mailbox, oe, droppingMd);
        holder[0] = c;
        c.setSubscriptionConfirmation(timer, new SubscriptionConfirmPolicy(CONFIRM_TIMEOUT_NANOS, MAX_SENDS));
        c.connect();
        c.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        c.onSessionStateChange(SessionRole.MARKET_DATA, true);
        c.subscribe(AAPL);
        c.subscribe(MSFT);
        c.subscribe(IBM);
        md.setLoggedOn(false);
        c.onSessionStateChange(SessionRole.MARKET_DATA, false);

        // The restore's second send (MSFT): the drop, the session back, the refusal, and a disconnect not taken.
        md.setIgnoresDisconnect(true);
        dropAtSend[0] = sends[0] + 2;
        md.setLoggedOn(true);
        c.onSessionStateChange(SessionRole.MARKET_DATA, true);
        assertThat(md.disconnectRequests()).isEqualTo(1);

        // The drop's own logon report: the restore the drop owed is still owed, and every subscription is sent.
        final int sentBefore = marketDataRequests(md).size();
        c.onSessionStateChange(SessionRole.MARKET_DATA, true);

        assertThat(marketDataRequests(md).subList(sentBefore, marketDataRequests(md).size()))
                .extracting(r -> r.instruments().get(0))
                .containsExactly("AAPL", "MSFT", "IBM");
        c.onMarketData(event("AAPL"));
        c.onMarketData(event("MSFT"));
        c.onMarketData(event("IBM"));
        assertThat(c.state()).isEqualTo(MarketConnectorState.READY);
    }

    @Test
    void shouldRestoreEachSubscriptionOnceOnTheNextLogonWhenTheRefusedRestoresDisconnectIsTaken() {
        connector.subscribe(AAPL);
        connector.subscribe(MSFT);
        connector.subscribe(IBM);
        drop(md, SessionRole.MARKET_DATA);

        md.setAccepts(false);
        recover(md, SessionRole.MARKET_DATA);
        assertThat(md.disconnectRequests()).isEqualTo(1);
        // The disconnect is taken: the drop is reported, and the session comes back taking requests.
        connector.onSessionStateChange(SessionRole.MARKET_DATA, false);
        md.setAccepts(true);
        final int sentBefore = marketDataRequests(md).size();
        final int firstRestoresChecks = timer.pendingCount();
        recover(md, SessionRole.MARKET_DATA);
        // The checks armed in the first restore, fired with the session back, find their subscriptions gone.
        for (int i = 0; i < firstRestoresChecks; i++) {
            timer.fireNext();
        }

        assertThat(marketDataRequests(md).subList(sentBefore, marketDataRequests(md).size()))
                .extracting(r -> r.instruments().get(0))
                .containsExactly("AAPL", "MSFT", "IBM");
        marketData("AAPL");
        marketData("MSFT");
        marketData("IBM");
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(failures()).isEmpty();
    }

    // ---- helpers -----------------------------------------------------------

    /** Fire every confirmation check scheduled so far, but not the ones those checks schedule. */
    private void fireOutstandingChecks() {
        final int outstanding = timer.pendingCount();
        for (int i = 0; i < outstanding; i++) {
            timer.fireNext();
        }
    }

    private List<MarketDataSubscriptionFailedEvent> failures() {
        return mailbox.entries().stream()
                .map(CapturingMailboxSink.Enqueued::event)
                .filter(MarketDataSubscriptionFailedEvent.class::isInstance)
                .map(MarketDataSubscriptionFailedEvent.class::cast)
                .toList();
    }

    private MarketDataSubscriptionFailedEvent onlyFailure() {
        final List<MarketDataSubscriptionFailedEvent> failures = failures();
        assertThat(failures).hasSize(1);
        return failures.get(0);
    }

    private void drop(final StubSessionSender session, final SessionRole role) {
        session.setLoggedOn(false);
        connector.onSessionStateChange(role, false);
    }

    private void recover(final StubSessionSender session, final SessionRole role) {
        session.setLoggedOn(true);
        connector.onSessionStateChange(role, true);
    }

    private void marketData(final String instrument) {
        connector.onMarketData(event(instrument));
    }

    private static MarketDataEvent event(final String instrument) {
        return new MarketDataEvent(2_000L, instrument, List.of(), List.of(), 0L, 0L);
    }

    private int readyEvents() {
        return (int) mailbox.entries().stream()
                .map(CapturingMailboxSink.Enqueued::event)
                .filter(SessionStateEvent.class::isInstance)
                .map(SessionStateEvent.class::cast)
                .filter(e -> MarketConnectorState.READY.name().equals(e.newState()))
                .count();
    }

    private static List<FixOutboundMessage.MarketDataRequest> marketDataRequests(final StubSessionSender session) {
        return session.sent().stream()
                .filter(FixOutboundMessage.MarketDataRequest.class::isInstance)
                .map(FixOutboundMessage.MarketDataRequest.class::cast)
                .toList();
    }
}

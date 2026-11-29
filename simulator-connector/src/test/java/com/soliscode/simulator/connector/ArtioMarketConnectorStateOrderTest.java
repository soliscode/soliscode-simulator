/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionFailedEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.SessionStateEvent;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests that the connector's state follows the latest decision when two
 * threads decide it at once (F-003 R-04, AC-56, T-0132): a decision taken
 * from the sessions as they were before a drop, or before {@code
 * disconnect()}, is not reported after it, and does not end the reconnect
 * cycle the drop started.
 *
 * <p>The timer thread is held, by latches, just after it has read the
 * order-entry session as logged on, while the test's thread changes the
 * sessions; no sleep.
 */
final class ArtioMarketConnectorStateOrderTest {

    private static final AgentId AGENT = new AgentId("AGENT01");
    private static final MarketDataSubscriptionRequest AAPL =
            new MarketDataSubscriptionRequest(List.of("AAPL"), 5, true, false);
    private static final long CONFIRM_TIMEOUT_NANOS = 1_000L;
    /** One request only, so the restored subscription fails at its first check. */
    private static final int MAX_SENDS = 1;
    private static final long WAIT_SECONDS = 10L;

    private GatedSessionSender oe;
    private StubSessionSender md;
    private CapturingMailboxSink mailbox;
    private DeterministicScheduler confirmTimer;
    private DeterministicScheduler reconnectTimer;
    private Reconnector reconnector;
    private ArtioMarketConnector connector;

    @BeforeEach
    void setUp() {
        oe = new GatedSessionSender(new StubSessionSender("AGENT01.OE"));
        md = new StubSessionSender("AGENT01.MD");
        mailbox = new CapturingMailboxSink();
        confirmTimer = new DeterministicScheduler();
        reconnectTimer = new DeterministicScheduler();
        connector = new ArtioMarketConnector(AGENT, new FakeKernelHandle(1_000L), mailbox, oe, md);
        connector.setSubscriptionConfirmation(confirmTimer,
                new SubscriptionConfirmPolicy(CONFIRM_TIMEOUT_NANOS, MAX_SENDS));
        reconnector = new Reconnector(reconnectTimer, new ReconnectPolicy(1_000L, 4_000L, 0), () -> { }, () -> { });
        connector.setReconnector(reconnector);
        connector.connect();
        oe.delegate.setLoggedOn(true);
        md.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);

        // A subscription in effect, then market data drops and comes back: the restored subscription is pending.
        connector.subscribe(AAPL);
        connector.onMarketData(new MarketDataEvent(2_000L, "AAPL", List.of(), List.of(), 0L, 0L));
        md.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, false);
        md.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
        assertThat(connector.state()).as("waiting for the restored subscription")
                .isEqualTo(MarketConnectorState.DEGRADED);
        assertThat(reconnector.isActive()).as("every session is back").isFalse();
    }

    @Test
    void shouldNotReportStaleReadyAfterOrderEntryDropsWhileTheTimerDecides() throws InterruptedException {
        final int readyBefore = readyEvents();
        // The setup's drop of market data left its cycle's task queued; it does nothing once that cycle ended.
        final int attemptsQueuedBefore = reconnectTimer.pendingCount();

        // The timer fails the restored subscription and decides from order entry read as up; meanwhile it drops.
        runOnHeldTimer(() -> {
            oe.delegate.setLoggedOn(false);
            connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        });

        assertThat(connector.state()).as("order entry is down").isEqualTo(MarketConnectorState.DEGRADED);
        assertThat(readyEvents()).as("no READY after the drop").isEqualTo(readyBefore);
        assertThat(lastSessionState()).isEqualTo(MarketConnectorState.DEGRADED.name());
        assertThat(reconnector.isActive()).as("the reconnect the drop started is still running").isTrue();
        assertThat(reconnectTimer.pendingCount()).as("its first attempt is scheduled")
                .isEqualTo(attemptsQueuedBefore + 1);

        // Order entry comes back: the READY says so, the drop's flag not taken by a stale READY.
        oe.delegate.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(lastSessionStateEvent().orderEntryReconnected()).isTrue();
        assertThat(reconnector.isActive()).isFalse();
    }

    @Test
    void shouldNotReportReadyBetweenALogonAndItsReport() {
        oe.delegate.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        final int readyBefore = readyEvents();

        // Logged on again in Artio, as during a reconnect's wait for the resend, but not yet reported; market
        // data then confirms the restored subscription, leaving the order-entry session the only thing missing.
        oe.delegate.setLoggedOn(true);
        connector.onMarketData(new MarketDataEvent(3_000L, "AAPL", List.of(), List.of(), 0L, 0L));

        assertThat(connector.state()).as("order entry not yet reported").isEqualTo(MarketConnectorState.DEGRADED);
        assertThat(readyEvents()).isEqualTo(readyBefore);

        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(lastSessionStateEvent().orderEntryReconnected()).isTrue();
    }

    @Test
    void shouldNotStayDegradedWhenARefusedRestoreDisconnectIsNotTaken() {
        md.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, false);
        // The restore is refused, and so is the disconnect the connector then asks for: the session stays up.
        md.setAccepts(false);
        md.setIgnoresDisconnect(true);
        md.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
        assertThat(md.disconnectRequests()).isEqualTo(1);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);

        // Its check still runs: with the one request allowed used, the subscription fails and no longer holds it.
        md.setAccepts(true);
        confirmTimer.fireAll();

        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(mailbox.countOf(MarketDataSubscriptionFailedEvent.class)).isEqualTo(1);
    }

    @Test
    void shouldStopAtOnceAndEndTheCycleWhenDisconnectFindsNoSessionConnected() {
        oe.delegate.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        md.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, false);
        assertThat(reconnector.isActive()).isTrue();

        // Neither session is connected, so no close will be reported.
        connector.disconnect();

        assertThat(connector.state()).isEqualTo(MarketConnectorState.STOPPED);
        assertThat(sessionStates()).endsWith(MarketConnectorState.STOPPING.name(), MarketConnectorState.STOPPED.name());
        assertThat(reconnector.isActive()).as("no reconnect after disconnect").isFalse();
    }

    @Test
    void shouldStayStoppingWhenDisconnectOvertakesTheTimersDecision() throws InterruptedException {
        runOnHeldTimer(connector::disconnect);

        assertThat(connector.state()).isEqualTo(MarketConnectorState.STOPPING);
        assertThat(lastSessionState()).isEqualTo(MarketConnectorState.STOPPING.name());
    }

    /**
     * Fire the restored subscription's check on a thread of its own, hold
     * it just after it has read order entry, run {@code whileHeld} on this
     * thread, then let it finish.
     */
    private void runOnHeldTimer(final Runnable whileHeld) throws InterruptedException {
        final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
        final Thread timer = new Thread(() -> {
            try {
                confirmTimer.fireAll();
            } catch (final Throwable t) {
                failure.set(t);
            }
        }, "test-timer");
        oe.holdNextReadOn(timer);
        timer.start();
        try {
            assertThat(oe.held.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the timer reached its decision").isTrue();
            whileHeld.run();
        } finally {
            oe.release.countDown();
            timer.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        }
        assertThat(timer.isAlive()).as("the timer finished").isFalse();
        assertThat(failure.get()).isNull();
    }

    private int readyEvents() {
        return (int) sessionStates().stream().filter(MarketConnectorState.READY.name()::equals).count();
    }

    private String lastSessionState() {
        final List<String> states = sessionStates();
        return states.get(states.size() - 1);
    }

    private List<String> sessionStates() {
        return sessionStateEvents().stream().map(SessionStateEvent::newState).toList();
    }

    private SessionStateEvent lastSessionStateEvent() {
        final List<SessionStateEvent> events = sessionStateEvents();
        return events.get(events.size() - 1);
    }

    private List<SessionStateEvent> sessionStateEvents() {
        return mailbox.entries().stream()
                .map(CapturingMailboxSink.Enqueued::event)
                .filter(SessionStateEvent.class::isInstance)
                .map(SessionStateEvent.class::cast)
                .toList();
    }

    /**
     * A session whose next {@link #isLoggedOn} on a chosen thread takes
     * its answer and then waits, so that the caller acts on a reading the
     * test has since made stale.
     */
    private static final class GatedSessionSender implements SessionSender {

        private final StubSessionSender delegate;
        private final CountDownLatch held = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private volatile @Nullable Thread gatedThread;

        GatedSessionSender(final StubSessionSender delegateArg) {
            this.delegate = delegateArg;
        }

        void holdNextReadOn(final Thread thread) {
            this.gatedThread = thread;
        }

        @Override
        public boolean send(final FixOutboundMessage message) {
            return delegate.send(message);
        }

        @Override
        public boolean isLoggedOn() {
            final boolean answer = delegate.isLoggedOn();
            if (Thread.currentThread() == gatedThread) {
                gatedThread = null;
                held.countDown();
                try {
                    if (!release.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("never released");
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            return answer;
        }

        @Override
        public boolean isConnected() {
            return delegate.isConnected();
        }

        @Override
        public void logout() {
            delegate.logout();
        }

        @Override
        public void requestDisconnect() {
            delegate.requestDisconnect();
        }

        @Override
        public String compId() {
            return delegate.compId();
        }
    }
}

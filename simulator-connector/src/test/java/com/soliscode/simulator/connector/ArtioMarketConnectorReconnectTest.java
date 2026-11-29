/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnectorState;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration tests for {@link ArtioMarketConnector} wired with a
 * {@link Reconnector}. Verifies that an unexpected session drop
 * triggers the reconnect cycle, recovery resets it, and
 * max-attempts exhaustion transitions the connector to {@code FAILED}.
 */
final class ArtioMarketConnectorReconnectTest {

    private static final AgentId AGENT = new AgentId("AGENT01");

    private StubSessionSender oe;
    private StubSessionSender md;
    private CapturingMailboxSink mailbox;
    private FakeKernelHandle kernel;
    private DeterministicScheduler scheduler;
    private ArtioMarketConnector connector;

    @BeforeEach
    void setUp() {
        oe = new StubSessionSender("AGENT01.OE");
        md = new StubSessionSender("AGENT01.MD");
        mailbox = new CapturingMailboxSink();
        kernel = new FakeKernelHandle(0L);
        scheduler = new DeterministicScheduler();
        connector = new ArtioMarketConnector(AGENT, kernel, mailbox, oe, md);
    }

    @Test
    void shouldStartReconnectCycleOnUnexpectedSessionDrop() {
        final Reconnector r = new Reconnector(scheduler,
                new ReconnectPolicy(1_000L, 4_000L, 0),
                () -> { },
                () -> connector.onFailure("max attempts"));
        connector.setReconnector(r);

        bringToReady();
        assertThat(r.isActive()).isFalse();

        // OE drops unexpectedly.
        oe.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);

        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);
        assertThat(r.isActive()).isTrue();
        assertThat(scheduler.pendingDelays()).containsExactly(1_000L);
    }

    @Test
    void shouldResetReconnectCycleOnRecovery() {
        final Reconnector r = new Reconnector(scheduler,
                new ReconnectPolicy(1_000L, 4_000L, 0),
                () -> { },
                () -> connector.onFailure("max attempts"));
        connector.setReconnector(r);

        bringToReady();
        oe.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        assertThat(r.isActive()).isTrue();

        // OE comes back up.
        oe.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);

        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
        assertThat(r.isActive()).isFalse();
    }

    @Test
    void shouldTransitionToFailedOnMaxAttemptsExhaustion() {
        final Reconnector r = new Reconnector(scheduler,
                new ReconnectPolicy(1_000L, 1_000L, 2),
                () -> { },                                        // attempt = no-op for this test
                () -> connector.onFailure("max attempts"));
        connector.setReconnector(r);

        bringToReady();
        oe.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.DEGRADED);

        scheduler.fireNext();   // attempt 1 (session still down)
        scheduler.fireNext();   // attempt 2 → max reached → fires failureCallback

        assertThat(connector.state()).isEqualTo(MarketConnectorState.FAILED);
    }

    @Test
    void shouldNotTriggerReconnectOnGracefulDisconnect() {
        final Reconnector r = new Reconnector(scheduler,
                new ReconnectPolicy(1_000L, 4_000L, 0),
                () -> { },
                () -> connector.onFailure("max attempts"));
        connector.setReconnector(r);

        bringToReady();

        // Graceful operator-initiated disconnect — STOPPING is not READY→DEGRADED.
        connector.disconnect();
        oe.setLoggedOn(false);
        md.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, false);

        assertThat(connector.state()).isEqualTo(MarketConnectorState.STOPPED);
        assertThat(r.isActive()).isFalse();
        assertThat(scheduler.pendingCount()).isZero();
    }

    private void bringToReady() {
        connector.connect();
        oe.setLoggedOn(true);
        md.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.READY);
    }
}

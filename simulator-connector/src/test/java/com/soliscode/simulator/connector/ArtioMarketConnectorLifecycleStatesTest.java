/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.SessionStateEvent;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The connector's state machine at its edges: {@code connect()} is
 * ignored once the connector is past {@code NEW}, whichever state it is
 * in; a logon reported before {@code connect()} counts as connecting;
 * and {@code STOPPING} becomes {@code STOPPED} only once neither session
 * is still logged on, whichever of the two outlasts the other.
 */
final class ArtioMarketConnectorLifecycleStatesTest {

    private static final AgentId AGENT = new AgentId("AGENT01");

    private StubSessionSender oe;
    private StubSessionSender md;
    private CapturingMailboxSink mailbox;
    private ArtioMarketConnector connector;

    @BeforeEach
    void setUp() {
        oe = new StubSessionSender("AGENT01.OE");
        md = new StubSessionSender("AGENT01.MD");
        mailbox = new CapturingMailboxSink();
        connector = new ArtioMarketConnector(AGENT, new FakeKernelHandle(1_000L), mailbox, oe, md);
    }

    @ParameterizedTest
    @EnumSource(value = MarketConnectorState.class, names = {"READY", "DEGRADED", "STOPPING", "STOPPED", "FAILED"})
    void connectIsIgnoredOnceTheConnectorIsPastNew(final MarketConnectorState reached) {
        bringTo(reached);
        assertThat(connector.state()).isEqualTo(reached);
        final int told = mailbox.countOf(SessionStateEvent.class);

        connector.connect();

        assertThat(connector.state()).isEqualTo(reached);
        assertThat(mailbox.countOf(SessionStateEvent.class)).as("the agent is told of no change").isEqualTo(told);
    }

    @Test
    void aLogonReportedBeforeConnectCountsAsConnecting() {
        oe.setLoggedOn(true);

        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);

        assertThat(connector.state()).isEqualTo(MarketConnectorState.CONNECTING);
    }

    @Test
    void stoppingWaitsForTheOrderEntrySessionWhenItOutlastsMarketData() {
        bringTo(MarketConnectorState.STOPPING);
        // The order-entry session is still logged on, its Logout not yet answered.
        oe.setLoggedOn(true);
        md.setLoggedOn(false);

        connector.onSessionStateChange(SessionRole.MARKET_DATA, false);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.STOPPING);

        oe.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.STOPPED);
    }

    @Test
    void stoppingWaitsForTheMarketDataSessionWhenItOutlastsOrderEntry() {
        bringTo(MarketConnectorState.STOPPING);
        md.setLoggedOn(true);
        oe.setLoggedOn(false);

        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.STOPPING);

        md.setLoggedOn(false);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, false);
        assertThat(connector.state()).isEqualTo(MarketConnectorState.STOPPED);
    }

    private void bringTo(final MarketConnectorState target) {
        connector.connect();
        oe.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.ORDER_ENTRY, true);
        md.setLoggedOn(true);
        connector.onSessionStateChange(SessionRole.MARKET_DATA, true);
        switch (target) {
            case READY -> { }
            case DEGRADED -> {
                oe.setLoggedOn(false);
                connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
            }
            case STOPPING -> connector.disconnect();
            case STOPPED -> {
                connector.disconnect();
                oe.setLoggedOn(false);
                md.setLoggedOn(false);
                connector.onSessionStateChange(SessionRole.ORDER_ENTRY, false);
                connector.onSessionStateChange(SessionRole.MARKET_DATA, false);
            }
            case FAILED -> connector.onFailure("for the test");
            default -> throw new IllegalArgumentException("not reached by this test: " + target);
        }
    }
}

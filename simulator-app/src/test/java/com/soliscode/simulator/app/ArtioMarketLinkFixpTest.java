/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.SessionMode;
import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.config.DeploymentLoader;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.ScenarioLoader;
import com.soliscode.simulator.connector.PriceGrid;
import com.soliscode.simulator.connector.SubscriptionRequestMode;
import com.soliscode.simulator.connector.TradingStatusRequestType;
import com.soliscode.simulator.connector.TradingStatusRequests;
import com.soliscode.simulator.connector.VenueClock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F-003 R-33, F-009 R-11 (T-0138): an agent on {@code fixp-1.1} order
 * entry dials the market's binary port with its protocol's settings, the
 * link probes that port, and the deployment's {@code port_fixp} reaches
 * the address the connectors are built from.
 */
final class ArtioMarketLinkFixpTest {

    private static final KernelHandle KERNEL = new KernelHandle() {
        @Override
        public long currentTime() {
            return 0L;
        }

        @Override
        public void scheduleWakeup(final long delayNanos, final String reasonTag) {
            // Never reached: the open fails first.
        }
    };
    private static final MailboxSink MAILBOX = (target, event) -> { };
    private static final Scenario SCENARIO = ScenarioLoader.parse("t", """
            schema_version: 1
            scenario: { id: fixp }
            instruments:
              - { id: AAA, starting_price: 10, tick_size: 0.01 }
            populations:
              noise:
                kind: NoiseAgent
                count: 1
                instruments: ALL
                parameters: { wakeup_rate_hz: 1, order_size: 1 }
            """);
    private static final Map<String, String> SETTINGS = Map.of("application", "oe-sbe-v1");
    private static final Deployment.AgentProtocols ON_FIXP = new Deployment.AgentProtocols(
            new Deployment.Protocol("fixp-1.1", SETTINGS,
                    BuiltProtocols.CATALOG.traits(Deployment.Role.ORDER_ENTRY, "fixp-1.1", SETTINGS)),
            Deployment.Protocol.FIX_4_4);

    @Test
    void theDeploymentsBinaryPortReachesTheConnectorsAddress() {
        final Deployment deployment = DeploymentLoader.parse("d.yaml", """
                schema_version: 1
                deployment:
                  sessions: { status_requests: market_data }
                  market:
                    connect_to: { host: market.local, port_a: 9876, port_b: 9877, port_fixp: 9878 }
                  protocols:
                    order_entry: { protocol: fixp-1.1, application: oe-sbe-v1 }
                """, BuiltProtocols.CATALOG);

        final ArtioMarketLink.Address address = ArtioMarketLink.Address.of(deployment, SCENARIO);
        assertThat(address.fixpPort()).isEqualTo(9878);
        assertThat(address.withVenueClock(VenueClock.MACHINE).fixpPort()).isEqualTo(9878);
        assertThat(address.statusRequests()).isEqualTo(TradingStatusRequests.MARKET_DATA);
    }

    @Test
    void aBinaryPortNoAgentDialsIsLeftOutOfTheAddressSoThatNothingProbesIt() {
        final Deployment deployment = DeploymentLoader.parse("d.yaml", """
                schema_version: 1
                deployment:
                  sessions: { status_requests: market_data }
                  market:
                    connect_to: { host: market.local, port_a: 9876, port_b: 9877, port_fixp: 9878 }
                  protocols:
                    order_entry: { protocol: fixp-1.1, application: oe-sbe-v1 }
                    populations:
                %s
                """.formatted(SCENARIO.populations().stream()
                        .map(p -> "      - { population: " + p.name() + ", order_entry: { protocol: fix-4.4 } }")
                        .collect(java.util.stream.Collectors.joining("\n"))), BuiltProtocols.CATALOG);

        assertThat(ArtioMarketLink.Address.of(deployment, SCENARIO).fixpPort()).isZero();
    }

    @Test
    void theBinaryPortIsProbed() throws IOException {
        final int closed;
        try (ServerSocket gone = listening()) {
            closed = gone.getLocalPort();
        }
        try (ServerSocket market = listening()) {
            assertThatThrownBy(() -> ArtioMarketLink.connect(address(market.getLocalPort(), closed,
                    TradingStatusRequests.NONE)))
                    .isInstanceOf(ScenarioRunException.class)
                    .hasMessageStartingWith("cannot reach the market's binary order-entry port at 127.0.0.1:" + closed);
        }
    }

    @Test
    void anAgentOnFixpDialsTheBinaryPortWithItsProtocolsSettings() throws IOException {
        try (ServerSocket market = listening()) {
            final int port = market.getLocalPort();
            final ArtioMarketLink link = ArtioMarketLink.connect(address(port, port,
                    TradingStatusRequests.ORDER_ENTRY));
            link.close();

            // The bootstrap refuses a FIXP order entry beside status requests on order entry: the FIXP endpoint
            // reached it.
            assertThatThrownBy(() -> link.open(new AgentId("noise-1"), ON_FIXP, KERNEL, MAILBOX))
                    .isInstanceOf(ScenarioRunException.class)
                    .hasMessageStartingWith("could not log on the sessions of noise-1")
                    .hasMessageContaining("which speaks fixp-1.1");
        }
    }

    @Test
    void anAgentOnFixpWithoutTheMarketsBinaryPortIsRefused() throws IOException {
        try (ServerSocket market = listening()) {
            final int port = market.getLocalPort();
            final ArtioMarketLink link = ArtioMarketLink.connect(address(port, 0, TradingStatusRequests.NONE));
            link.close();

            assertThatThrownBy(() -> link.open(new AgentId("noise-1"), ON_FIXP, KERNEL, MAILBOX))
                    .isInstanceOf(ScenarioRunException.class)
                    .hasMessage("the order entry of noise-1 is fixp-1.1, but the market's binary order-entry port "
                            + "is not known; give connect_to.port_fixp");
        }
    }

    private static ServerSocket listening() throws IOException {
        return new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
    }

    private static ArtioMarketLink.Address address(final int port, final int fixpPort,
                                                   final TradingStatusRequests statusRequests) {
        return new ArtioMarketLink.Address("127.0.0.1", port, port, fixpPort, "MARKET",
                SubscriptionRequestMode.PER_INSTRUMENT, statusRequests, TradingStatusRequestType.SUBSCRIBE,
                SessionMode.SPLIT, Deployment.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, VenueClock.MACHINE, PriceGrid.NONE);
    }
}

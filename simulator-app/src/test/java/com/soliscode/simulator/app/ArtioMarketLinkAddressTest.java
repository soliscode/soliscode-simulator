/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.config.DeploymentLoader;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.ScenarioLoader;
import com.soliscode.simulator.connector.TradingStatusRequestType;
import com.soliscode.simulator.connector.TradingStatusRequests;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The deployment's {@code sessions.status_requests} and {@code
 * sessions.status_request_type} reach the address the connector is built
 * from (T-0088, F-003 R-22, F-009): which session asks for each
 * instrument's status, or none, and whether it subscribes to changes.
 */
final class ArtioMarketLinkAddressTest {

    private static final Scenario SCENARIO = ScenarioLoader.parse("t", """
            schema_version: 1
            scenario: { id: address }
            instruments:
              - { id: AAA, starting_price: 10, tick_size: 0.01 }
            populations:
              noise:
                kind: NoiseAgent
                count: 1
                instruments: ALL
                parameters: { wakeup_rate_hz: 1, order_size: 1 }
            """);

    @Test
    void theDeploymentsStatusRequestsReachTheConnectorsAddress() {
        assertThat(addressFor("").statusRequests()).as("the default")
                .isEqualTo(TradingStatusRequests.ORDER_ENTRY);
        assertThat(addressFor("order_entry").statusRequests()).isEqualTo(TradingStatusRequests.ORDER_ENTRY);
        assertThat(addressFor("market_data").statusRequests()).isEqualTo(TradingStatusRequests.MARKET_DATA);
        assertThat(addressFor("none").statusRequests()).isEqualTo(TradingStatusRequests.NONE);
    }

    @Test
    void theDeploymentsStatusRequestTypeReachesTheConnectorsAddress() {
        assertThat(addressFor("").statusRequestType()).as("the default")
                .isEqualTo(TradingStatusRequestType.SUBSCRIBE);
        assertThat(addressWith("status_request_type: subscribe").statusRequestType())
                .isEqualTo(TradingStatusRequestType.SUBSCRIBE);
        assertThat(addressWith("status_request_type: snapshot").statusRequestType())
                .isEqualTo(TradingStatusRequestType.SNAPSHOT);
    }

    private static ArtioMarketLink.Address addressFor(final String statusRequests) {
        return addressWith(statusRequests.isEmpty() ? "" : "status_requests: " + statusRequests);
    }

    private static ArtioMarketLink.Address addressWith(final String sessionsKey) {
        final String sessions = sessionsKey.isEmpty() ? ""
                : "  sessions: { " + sessionsKey + " }\n";
        final Deployment deployment = DeploymentLoader.parse("d.yaml", """
                schema_version: 1
                deployment:
                """ + sessions + """
                  market:
                    connect_to: { host: market.local, port_a: 9876, port_b: 9877 }
                """, BuiltProtocols.CATALOG);
        return ArtioMarketLink.Address.of(deployment, SCENARIO);
    }
}

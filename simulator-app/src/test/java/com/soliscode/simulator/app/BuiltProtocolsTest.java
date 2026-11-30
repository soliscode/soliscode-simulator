/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.connector.FixpApplications;
import com.soliscode.simulator.connector.FixpSettings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The build's protocols as the configuration sees them (F-009 R-11),
 * {@code fixp-1.1} among them (T-0138): its settings, the values of
 * {@code application}, and its traits from the application's limits.
 */
final class BuiltProtocolsTest {

    private static final Deployment.Role OE = Deployment.Role.ORDER_ENTRY;
    private static final Deployment.Role MD = Deployment.Role.MARKET_DATA;

    @Test
    void shouldHaveFixpForOrderEntryAlone() {
        assertThat(BuiltProtocols.CATALOG.names(OE)).containsExactly("fix-4.4", "fixp-1.1");
        assertThat(BuiltProtocols.CATALOG.names(MD)).containsExactly("fix-4.4", "fix-5.0sp2");
        assertThat(BuiltProtocols.CATALOG.settings(OE, "fixp-1.1")).containsExactlyInAnyOrder(
                Deployment.Protocol.APPLICATION, Deployment.Protocol.KEEPALIVE_INTERVAL);
        assertThat(BuiltProtocols.CATALOG.settings(MD, "fixp-1.1")).isEmpty();
    }

    @Test
    void shouldFixTheValuesOfApplicationAlone() {
        assertThat(BuiltProtocols.CATALOG.values(OE, "fixp-1.1", "application"))
                .isEqualTo(FixpApplications.names()).containsExactly("oe-sbe-v1");
        assertThat(BuiltProtocols.CATALOG.values(OE, "fixp-1.1", "keepalive_interval")).isEmpty();
        assertThat(BuiltProtocols.CATALOG.values(MD, "fixp-1.1", "application")).isEmpty();
        assertThat(BuiltProtocols.CATALOG.values(MD, "fix-4.4", "requests")).isEmpty();
        assertThat(BuiltProtocols.CATALOG.values(OE, "fix-9", "application")).isEmpty();
    }

    @Test
    void shouldTakeFixpsTraitsFromItsApplicationsLimits() {
        assertThat(BuiltProtocols.CATALOG.traits(OE, "fixp-1.1", Map.of("application", "oe-sbe-v1")))
                .isEqualTo(new Deployment.Traits(false, false, 16, 9, true, Set.of("application"), "SIM-OE-CHECK",
                        true));
        assertThat(BuiltProtocols.CATALOG.traits(OE, "fixp-1.1", Map.of()))
                .as("no application: no limits known").isEqualTo(new Deployment.Traits(false, false, 0, 0, true,
                        Set.of("application"), "SIM-OE-CHECK"));
        assertThat(BuiltProtocols.CATALOG.traits(OE, "fixp-1.1", Map.of("application", "none")).symbolLength())
                .isZero();
        assertThat(BuiltProtocols.CATALOG.traits(OE, "fix-4.4", Map.of()))
                .isEqualTo(Deployment.Traits.FIX.withCheckSymbol("SIM-ORDER-ENTRY-CHECK"));
        assertThat(BuiltProtocols.CATALOG.traits(MD, "fix-5.0sp2", Map.of())).isEqualTo(Deployment.Traits.FIX);
    }

    @Test
    void shouldCheckTheKeepaliveIntervalInTheConnectorsRange() {
        assertThat(Deployment.Protocol.MIN_KEEPALIVE_MILLIS).isEqualTo(FixpSettings.MIN_KEEPALIVE_MILLIS);
        assertThat(Deployment.Protocol.MAX_KEEPALIVE_MILLIS).isEqualTo(FixpSettings.MAX_KEEPALIVE_MILLIS);
    }

    @Test
    void shouldGiveTheConnectorAFixpProtocolsSettings() {
        assertThat(BuiltProtocols.fixpSettings(new Deployment.Protocol("fixp-1.1", Map.of("application", "oe-sbe-v1",
                "keepalive_interval", "1500ms")))).isEqualTo(new FixpSettings("oe-sbe-v1", Duration.ofMillis(1500)));
        assertThat(BuiltProtocols.fixpSettings(new Deployment.Protocol("fixp-1.1", Map.of("application",
                "oe-sbe-v1")))).isEqualTo(new FixpSettings("oe-sbe-v1"));
        assertThatThrownBy(() -> BuiltProtocols.fixpSettings(Deployment.Protocol.FIX_4_4))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("fix-4.4 is not a FIXP protocol");
        assertThatThrownBy(() -> BuiltProtocols.fixpSettings(new Deployment.Protocol("fixp-1.1", Map.of())))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("fixp-1.1 needs application");
    }

    @Test
    void shouldSayWhetherAnyAgentIsOnFixpOrderEntry() {
        final Deployment.AgentProtocols fixp = new Deployment.AgentProtocols(new Deployment.Protocol("fixp-1.1",
                Map.of("application", "oe-sbe-v1")), Deployment.Protocol.FIX_4_4);
        assertThat(BuiltProtocols.anyFixp(List.of(Deployment.AgentProtocols.FIX_4_4, fixp))).isTrue();
        assertThat(BuiltProtocols.anyFixp(List.of(Deployment.AgentProtocols.FIX_4_4))).isFalse();
        assertThat(BuiltProtocols.anyFixp(List.of())).isFalse();
    }
}

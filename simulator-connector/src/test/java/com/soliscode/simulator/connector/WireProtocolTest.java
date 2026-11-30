/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.connector.artiogen.fix50sp2.FixDictionaryImpl;

import static org.assertj.core.api.Assertions.assertThat;

/** F-003 R-32, AC-75 (T-0136): the build's protocols, by name, with the roles and settings of each. */
final class WireProtocolTest {

    @Test
    void shouldListFix44ForBothRolesAndFix50Sp2ForMarketData() {
        assertThat(WireProtocol.byName("fix-4.4")).contains(WireProtocol.FIX_4_4);
        assertThat(WireProtocol.byName("fix-5.0sp2")).contains(WireProtocol.FIX_5_0_SP2);
        assertThat(WireProtocol.byName("fixp-1.1")).contains(WireProtocol.FIXP_1_1);
        assertThat(WireProtocol.byName("fix-5.0")).isEmpty();

        assertThat(WireProtocol.FIX_4_4.serves(SessionRole.ORDER_ENTRY)).isTrue();
        assertThat(WireProtocol.FIX_4_4.serves(SessionRole.MARKET_DATA)).isTrue();
        assertThat(WireProtocol.FIX_5_0_SP2.serves(SessionRole.ORDER_ENTRY)).isFalse();
        assertThat(WireProtocol.FIX_5_0_SP2.serves(SessionRole.MARKET_DATA)).isTrue();
    }

    @Test
    void shouldListFixp11ForOrderEntryAloneWithItsApplicationAndKeepalive() {
        assertThat(WireProtocol.FIXP_1_1.serves(SessionRole.ORDER_ENTRY)).isTrue();
        assertThat(WireProtocol.FIXP_1_1.serves(SessionRole.MARKET_DATA)).isFalse();
        assertThat(WireProtocol.FIXP_1_1.settings(SessionRole.ORDER_ENTRY))
                .isEqualTo(Set.of(WireProtocol.APPLICATION, WireProtocol.KEEPALIVE_INTERVAL));
        assertThat(WireProtocol.FIXP_1_1.settings(SessionRole.MARKET_DATA)).isEmpty();
        assertThat(WireProtocol.FIXP_1_1.dictionary()).isNull();
        assertThat(WireProtocol.FIXP_1_1.defaultApplVerId()).isNull();
        assertThat(WireProtocol.FIXP_1_1.isFixp()).isTrue();
        assertThat(WireProtocol.FIX_4_4.isFixp()).isFalse();
        assertThat(FixpApplications.names()).containsExactly("oe-sbe-v1");
        assertThat(FixpApplications.byName("oe-sbe-v1")).hasValueSatisfying(application -> {
            assertThat(application.schemaId()).isEqualTo(300);
            assertThat(application.version()).isEqualTo(1);
            assertThat(application.limits().symbolLength()).isEqualTo(16);
            assertThat(application.limits().priceDecimals()).isEqualTo(9);
        });
        assertThat(FixpApplications.byName("pillar")).isEmpty();
    }

    @Test
    void shouldCheckOrderEntryWithASymbolThatFitsEachProtocol() {
        assertThat(WireProtocol.FIXP_1_1.checkSymbol()).isEqualTo("SIM-OE-CHECK").hasSizeLessThanOrEqualTo(16);
        assertThat(WireProtocol.FIX_4_4.checkSymbol()).isEqualTo(ArtioMarketConnector.CHECK_SYMBOL);
    }

    @Test
    void shouldTakeRequestsForMarketDataAndNothingForOrderEntry() {
        assertThat(WireProtocol.FIX_4_4.settings(SessionRole.MARKET_DATA)).isEqualTo(Set.of(WireProtocol.REQUESTS));
        assertThat(WireProtocol.FIX_4_4.settings(SessionRole.ORDER_ENTRY)).isEmpty();
        assertThat(WireProtocol.FIX_5_0_SP2.settings(SessionRole.MARKET_DATA))
                .isEqualTo(Set.of(WireProtocol.REQUESTS));
        assertThat(WireProtocol.FIX_5_0_SP2.settings(SessionRole.ORDER_ENTRY)).as("a role it does not serve")
                .isEmpty();
    }

    @Test
    void shouldInitiateFix50Sp2OverFixt11AndFix44WithArtiosDefault() {
        assertThat(WireProtocol.FIX_4_4.dictionary()).isNull();
        assertThat(WireProtocol.FIX_4_4.defaultApplVerId()).isNull();
        assertThat(WireProtocol.FIX_5_0_SP2.dictionary()).isEqualTo(FixDictionaryImpl.class);
        assertThat(new FixDictionaryImpl().beginString()).isEqualTo("FIXT.1.1");
        assertThat(WireProtocol.FIX_5_0_SP2.defaultApplVerId()).isEqualTo("9");
    }

    @Test
    void shouldGiveAFixt11LogonDefaultApplVerId9AndLeaveAFix44LogonAlone() {
        final FixtLogons logons = new FixtLogons();
        final var fixt = new com.soliscode.simulator.connector.artiogen.fix50sp2.builder.LogonEncoder();
        logons.configureLogon(fixt, 1L);
        assertThat(fixt.defaultApplVerIDAsString()).isEqualTo("9");

        final var fix44 = new uk.co.real_logic.artio.builder.LogonEncoder();
        logons.configureLogon(fix44, 1L);
        assertThat(fix44.toString()).doesNotContain("1137").doesNotContain("efaultApplVer");
    }
}

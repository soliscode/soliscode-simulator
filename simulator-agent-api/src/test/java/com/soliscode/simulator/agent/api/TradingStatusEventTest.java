/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.TradingStatusEvent.Phase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

/** Unit tests for {@link TradingStatusEvent}: tag 326 read by FIX 4.4's meaning, and tag 625 (T-0088). */
final class TradingStatusEventTest {

    @Test
    void readsEachSecurityTradingStatusByFix44sMeaning() {
        assertPhases(Phase.TRADING, 3, 17, 23);
        assertPhases(Phase.CALL, 1, 14, 21, 22);
        assertPhases(Phase.HALTED, 2);
        assertPhases(Phase.CLOSED, 4, 18, 19);
        assertPhases(Phase.INFORMATION, 5, 6, 7, 8, 9, 10, 12, 13, 15, 16);
        assertPhases(Phase.UNKNOWN, 0, 11, 20, 24, 99, -1);
    }

    @Test
    void readsContinuousTradingInAPreOrPostTradingSessionAsExtendedHours() {
        assertThat(event(17, TradingStatusEvent.PRE_TRADING).phase()).isEqualTo(Phase.EXTENDED);
        assertThat(event(17, TradingStatusEvent.POST_TRADING).phase()).isEqualTo(Phase.EXTENDED);
        assertThat(event(3, TradingStatusEvent.POST_TRADING).phase()).isEqualTo(Phase.EXTENDED);
        assertThat(event(17, "3").phase()).as("the trading session").isEqualTo(Phase.TRADING);
        assertThat(event(17, "PRE").phase()).as("a venue's own name is not read").isEqualTo(Phase.TRADING);
    }

    @Test
    void aSessionSubIdDoesNotTurnACallOrAClosedInstrumentIntoExtendedHours() {
        assertThat(event(21, TradingStatusEvent.PRE_TRADING).phase()).isEqualTo(Phase.CALL);
        assertThat(event(18, TradingStatusEvent.POST_TRADING).phase()).isEqualTo(Phase.CLOSED);
    }

    @Test
    void saysWhichCallItIsOnlyWhenTheMarketDoes() {
        assertThat(event(21, TradingStatusEvent.CLOSING).saysClosing()).isTrue();
        assertThat(event(21, TradingStatusEvent.CLOSING).saysOpening()).isFalse();
        assertThat(event(21, TradingStatusEvent.OPENING).saysOpening()).isTrue();
        assertThat(event(21, TradingStatusEvent.OPENING).saysClosing()).isFalse();
        assertThat(event(21, null).saysOpening()).isFalse();
        assertThat(event(21, null).saysClosing()).isFalse();
        assertThat(event(21, TradingStatusEvent.INTRADAY_AUCTION).saysIntradayAuction()).isTrue();
        assertThat(event(21, TradingStatusEvent.OPENING).saysIntradayAuction()).isFalse();
    }

    @Test
    void mustBeDeliveredAndNeedsAnInstrument() {
        assertThat(event(17, null).isMustDeliver()).isTrue();
        assertThatNullPointerException().isThrownBy(() -> new TradingStatusEvent(1L, null, 17, null));
    }

    private static void assertPhases(final Phase phase, final int... statuses) {
        for (final int status : statuses) {
            assertThat(event(status, null).phase()).as("326=%d", status).isEqualTo(phase);
        }
    }

    private static TradingStatusEvent event(final int status, final String subId) {
        return new TradingStatusEvent(1L, "XYZ", status, subId);
    }
}

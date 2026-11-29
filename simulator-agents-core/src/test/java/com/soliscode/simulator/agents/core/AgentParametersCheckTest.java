/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;

/**
 * The checks the order-book agents' settings make: each setting out of range is refused, one at a time, from
 * settings that are otherwise accepted.
 */
final class AgentParametersCheckTest {

    private static final double INF = Double.POSITIVE_INFINITY;
    private static final double NAN = Double.NaN;
    private static final int DEEPEST = TradingAgent.MAX_DEPTH;

    @Test
    void marketMakerSettingsOutOfRangeAreRefused() {
        assertThatNoException().isThrownBy(() -> marketMaker(0L, 0L, 1));
        assertThatNoException().isThrownBy(() -> marketMaker(1L, 2L, DEEPEST));
        refused(() -> marketMaker(-1L, 0L, 1));
        refused(() -> marketMaker(0L, -1L, 1));
        refused(() -> marketMaker(0L, 0L, 0));
        refused(() -> marketMaker(0L, 0L, DEEPEST + 1));
    }

    @Test
    void momentumSettingsOutOfRangeAreRefused() {
        assertThatNoException().isThrownBy(() -> new MomentumAgent.Parameters(1, 2, 10L, 10L, 1));
        assertThatNoException().isThrownBy(() -> new MomentumAgent.Parameters(1, 2, 10L, 20L, DEEPEST));
        refused(() -> new MomentumAgent.Parameters(0, 2, 10L, 20L, 5));
        refused(() -> new MomentumAgent.Parameters(1, 2, 0L, 20L, 5));
        refused(() -> new MomentumAgent.Parameters(1, 2, 10L, 9L, 5));
        refused(() -> new MomentumAgent.Parameters(1, 2, 10L, 20L, 0));
        refused(() -> new MomentumAgent.Parameters(1, 2, 10L, 20L, DEEPEST + 1));
    }

    @Test
    void valueAgentSettingsOutOfRangeAreRefused() {
        assertThatNoException().isThrownBy(() -> new ValueAgent.Parameters(100.0, 0.0, 0.0, 0.0, 0.0, 10L, 10L, 1));
        assertThatNoException().isThrownBy(() -> new ValueAgent.Parameters(-5.0, 1.0, 1.0, 1.0, 1.0, 10L, 20L,
                DEEPEST));
        refused(() -> new ValueAgent.Parameters(100.0, -0.1, 1.0, 1.0, 1.0, 10L, 20L, 5));
        refused(() -> new ValueAgent.Parameters(100.0, NAN, 1.0, 1.0, 1.0, 10L, 20L, 5));
        refused(() -> new ValueAgent.Parameters(100.0, 1.0, -0.1, 1.0, 1.0, 10L, 20L, 5));
        refused(() -> new ValueAgent.Parameters(100.0, 1.0, 1.0, -0.1, 1.0, 10L, 20L, 5));
        refused(() -> new ValueAgent.Parameters(100.0, 1.0, 1.0, 1.0, -0.1, 10L, 20L, 5));
        refused(() -> new ValueAgent.Parameters(NAN, 1.0, 1.0, 1.0, 1.0, 10L, 20L, 5));
        refused(() -> new ValueAgent.Parameters(INF, 1.0, 1.0, 1.0, 1.0, 10L, 20L, 5));
        refused(() -> new ValueAgent.Parameters(100.0, 1.0, 1.0, 1.0, 1.0, 0L, 20L, 5));
        refused(() -> new ValueAgent.Parameters(100.0, 1.0, 1.0, 1.0, 1.0, 10L, 9L, 5));
        refused(() -> new ValueAgent.Parameters(100.0, 1.0, 1.0, 1.0, 1.0, 10L, 20L, 0));
        refused(() -> new ValueAgent.Parameters(100.0, 1.0, 1.0, 1.0, 1.0, 10L, 20L, DEEPEST + 1));
    }

    @Test
    void valueModelOutOfRangeIsRefused() {
        assertThatNoException().isThrownBy(() -> new ValueModel(100.0, 0.0, 0.0, 0.0));
        refused(() -> new ValueModel(100.0, -0.1, 1.0, 1.0));
        refused(() -> new ValueModel(100.0, NAN, 1.0, 1.0));
        refused(() -> new ValueModel(100.0, 1.0, -0.1, 1.0));
        refused(() -> new ValueModel(100.0, 1.0, 1.0, -0.1));
        refused(() -> new ValueModel(NAN, 1.0, 1.0, 1.0));
        refused(() -> new ValueModel(INF, 1.0, 1.0, 1.0));
        refused(() -> new ValueModel(Double.NEGATIVE_INFINITY, 1.0, 1.0, 1.0));
    }

    private static MarketMakerAgent.Parameters marketMaker(final long skewTicksPerLot, final long maxSkewTicks,
                                                           final int depth) {
        return new MarketMakerAgent.Parameters(1_000L, 2L, 10L, 10L, skewTicksPerLot, maxSkewTicks, 100L,
                1_000_000L, depth);
    }

    private static void refused(final ThrowingCallable build) {
        assertThatIllegalArgumentException().isThrownBy(build);
    }
}

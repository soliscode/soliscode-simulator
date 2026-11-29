/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.List;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;

/**
 * The checks the RFQ agents' settings make: each setting out of range is refused, one at a time, from settings that
 * are otherwise accepted.
 */
final class RfqParametersCheckTest {

    private static final double INF = Double.POSITIVE_INFINITY;
    private static final double NAN = Double.NaN;
    private static final long SECOND = 1_000_000_000L;
    private static final ValueModel VALUE = new ValueModel(100.0, 0.0, 1.0, 0.0);
    private static final double MOST_PANEL_POWER = RfqRequesterAgent.Panel.MOST_POWER;
    private static final double MOST_TWO_WAY_POWER = RfqRequesterAgent.TwoWay.MOST_POWER;

    @Test
    void dealerSettingsOutOfRangeAreRefused() {
        assertThatNoException().isThrownBy(() -> dealerSettings(1.0, 1.0, SECOND, 10 * SECOND, 5 * SECOND,
                SECOND, 0L, 0L));
        refused(() -> dealerSettings(0.0, 2.0, SECOND, 10 * SECOND, 5 * SECOND, SECOND, 0L, 0L));
        refused(() -> dealerSettings(1.5, 2.0, SECOND, 10 * SECOND, 5 * SECOND, SECOND, 0L, 0L));
        refused(() -> dealerSettings(0.5, 0.9, SECOND, 10 * SECOND, 5 * SECOND, SECOND, 0L, 0L));
        refused(() -> dealerSettings(0.5, INF, SECOND, 10 * SECOND, 5 * SECOND, SECOND, 0L, 0L));
        refused(() -> dealerSettings(0.5, 2.0, 0L, 10 * SECOND, 5 * SECOND, SECOND, 0L, 0L));
        refused(() -> dealerSettings(0.5, 2.0, SECOND, 0L, 5 * SECOND, SECOND, 0L, 0L));
        refused(() -> dealerSettings(0.5, 2.0, SECOND, 10 * SECOND, 0L, SECOND, 0L, 0L));
        refused(() -> dealerSettings(0.5, 2.0, SECOND, 10 * SECOND, 10 * SECOND, SECOND, 0L, 0L));
        refused(() -> dealerSettings(0.5, 2.0, SECOND, 10 * SECOND, 5 * SECOND, 0L, 0L, 0L));
        refused(() -> dealerSettings(0.5, 2.0, SECOND, 10 * SECOND, 5 * SECOND, SECOND, -1L, 0L));
        refused(() -> dealerSettings(0.5, 2.0, SECOND, 10 * SECOND, 5 * SECOND, SECOND, 0L, -1L));
    }

    @Test
    void dealerParametersOutOfRangeAreRefused() {
        assertThatNoException().isThrownBy(() -> dealer(2.0, 10L, 10L, 10L, 0.0, 0.0, 1.0, 0.0));
        assertThatNoException().isThrownBy(() -> dealer(2.0, 10L, 30L, 10L, 0.5, 2.0, 1.0, NAN));
        refused(() -> dealer(0.0, 10L, 30L, 10L, 0.5, 2.0, 1.0, 1.0));
        refused(() -> dealer(NAN, 10L, 30L, 10L, 0.5, 2.0, 1.0, 1.0));
        refused(() -> dealer(INF, 10L, 30L, 10L, 0.5, 2.0, 1.0, 1.0));
        refused(() -> dealer(2.0, 0L, 30L, 10L, 0.5, 2.0, 1.0, 1.0));
        refused(() -> dealer(2.0, 10L, 9L, 10L, 0.5, 2.0, 1.0, 1.0));
        refused(() -> dealer(2.0, 10L, 30L, 0L, 0.5, 2.0, 1.0, 1.0));
        refused(() -> dealer(2.0, 10L, 30L, 10L, -0.5, 2.0, 1.0, 1.0));
        refused(() -> dealer(2.0, 10L, 30L, 10L, 0.5, -2.0, 1.0, 1.0));
        refused(() -> dealer(2.0, 10L, 30L, 10L, 0.5, 2.0, 0.0, 1.0));
        refused(() -> dealer(2.0, 10L, 30L, 10L, 0.5, 2.0, 1.0, -1.0));
        refused(() -> dealer(2.0, 10L, 30L, 10L, 0.5, 2.0, 1.0, INF));
    }

    @Test
    void panelOutOfRangeIsRefused() {
        assertThatNoException().isThrownBy(() -> new RfqRequesterAgent.Panel(List.of("A", "B"), 0.0, 0.0));
        assertThatNoException().isThrownBy(() -> new RfqRequesterAgent.Panel(List.of("A"), MOST_PANEL_POWER,
                MOST_PANEL_POWER));
        refused(() -> new RfqRequesterAgent.Panel(List.of("A", "A"), 1.0, 1.0));
        refused(() -> new RfqRequesterAgent.Panel(List.of("A", " "), 1.0, 1.0));
        refused(() -> new RfqRequesterAgent.Panel(List.of("A"), -0.1, 1.0));
        refused(() -> new RfqRequesterAgent.Panel(List.of("A"), MOST_PANEL_POWER + 0.1, 1.0));
        refused(() -> new RfqRequesterAgent.Panel(List.of("A"), NAN, 1.0));
        refused(() -> new RfqRequesterAgent.Panel(List.of("A"), 1.0, -0.1));
        refused(() -> new RfqRequesterAgent.Panel(List.of("A"), 1.0, MOST_PANEL_POWER + 0.1));
    }

    @Test
    void timingOutOfRangeIsRefused() {
        assertThatNoException().isThrownBy(() -> new RfqRequesterAgent.Timing(1.0, SECOND, 1L, 2 * SECOND, 1L));
        refused(() -> new RfqRequesterAgent.Timing(0.0, SECOND, 1L, 10 * SECOND, SECOND));
        refused(() -> new RfqRequesterAgent.Timing(NAN, SECOND, 1L, 10 * SECOND, SECOND));
        refused(() -> new RfqRequesterAgent.Timing(INF, SECOND, 1L, 10 * SECOND, SECOND));
        refused(() -> new RfqRequesterAgent.Timing(1.0, 0L, 1L, 10 * SECOND, SECOND));
        refused(() -> new RfqRequesterAgent.Timing(1.0, SECOND, 0L, 10 * SECOND, SECOND));
        refused(() -> new RfqRequesterAgent.Timing(1.0, SECOND, 1L, SECOND, 1L));
        refused(() -> new RfqRequesterAgent.Timing(1.0, SECOND, 1L, 10 * SECOND, 0L));
        refused(() -> new RfqRequesterAgent.Timing(1.0, SECOND, 1L, 10 * SECOND, 10 * SECOND));
    }

    @Test
    void requesterParametersOutOfRangeAreRefused() {
        assertThatNoException().isThrownBy(() -> requester(10L, 10L, 10L, 1, 1, 0L));
        assertThatNoException().isThrownBy(() -> requester(10L, 50L, 5L, 3, 5, SECOND));
        refused(() -> requester(0L, 50L, 5L, 3, 5, 0L));
        refused(() -> requester(10L, 9L, 5L, 3, 5, 0L));
        refused(() -> requester(10L, 50L, 0L, 3, 5, 0L));
        refused(() -> requester(10L, 50L, 60L, 3, 5, 0L));
        refused(() -> requester(10L, 50L, 5L, 0, 5, 0L));
        refused(() -> requester(10L, 50L, 5L, 3, 2, 0L));
        refused(() -> requester(10L, 50L, 5L, 3, 5, -1L));
    }

    @Test
    void twoWayAndCounterSharesOutOfRangeAreRefused() {
        assertThatNoException().isThrownBy(() -> RfqRequesterAgent.TwoWay.check(0.0, 1L, 1.0, 0.0, 0.0));
        assertThatNoException().isThrownBy(() -> RfqRequesterAgent.TwoWay.check(1.0, 1L, 1.0, MOST_TWO_WAY_POWER,
                MOST_TWO_WAY_POWER));
        refused(() -> RfqRequesterAgent.TwoWay.check(-0.1, 1L, 1.0, 1.0, 1.0));
        refused(() -> RfqRequesterAgent.TwoWay.check(1.1, 1L, 1.0, 1.0, 1.0));
        refused(() -> RfqRequesterAgent.TwoWay.check(0.5, 0L, 1.0, 1.0, 1.0));
        refused(() -> RfqRequesterAgent.TwoWay.check(0.5, 1L, 0.0, 1.0, 1.0));
        refused(() -> RfqRequesterAgent.TwoWay.check(0.5, 1L, INF, 1.0, 1.0));
        refused(() -> RfqRequesterAgent.TwoWay.check(0.5, 1L, 1.0, -0.1, 1.0));
        refused(() -> RfqRequesterAgent.TwoWay.check(0.5, 1L, 1.0, MOST_TWO_WAY_POWER + 0.1, 1.0));
        refused(() -> RfqRequesterAgent.TwoWay.check(0.5, 1L, 1.0, 1.0, -0.1));
        refused(() -> RfqRequesterAgent.TwoWay.check(0.5, 1L, 1.0, 1.0, MOST_TWO_WAY_POWER + 0.1));
        refused(() -> new RfqRequesterAgent.TwoWay(0.5, 1L, 1.0, 1.0, NAN));
    }

    @Test
    void listsOutOfRangeAreRefused() {
        assertThatNoException().isThrownBy(() -> new RfqRequesterAgent.Lists(0.0, 2, 2, 1L, 0L));
        assertThatNoException().isThrownBy(() -> new RfqRequesterAgent.Lists(1.0, 2, 4, 1L, SECOND));
        refused(() -> new RfqRequesterAgent.Lists(-0.1, 2, 2, 1L, 0L));
        refused(() -> new RfqRequesterAgent.Lists(1.1, 2, 2, 1L, 0L));
        refused(() -> new RfqRequesterAgent.Lists(0.5, 1, 2, 1L, 0L));
        refused(() -> new RfqRequesterAgent.Lists(0.5, 3, 2, 1L, 0L));
        refused(() -> new RfqRequesterAgent.Lists(0.5, 2, 2, 0L, 0L));
        refused(() -> new RfqRequesterAgent.Lists(0.5, 2, 2, 1L, -1L));
    }

    private static RfqDealerAgent.Settings dealerSettings(final double spreadMin, final double spreadMax,
                                                          final long responseTime, final long requestTimeout,
                                                          final long statusWait, final long listResponseTime,
                                                          final long quoteLife, final long listQuoteLife) {
        return new RfqDealerAgent.Settings(0.5, 0.0, responseTime, 0.0, spreadMin, spreadMax, requestTimeout,
                statusWait, 0.0, listResponseTime, false, 0.0, 0.0, 0.0, 0.0, quoteLife, listQuoteLife);
    }

    private static RfqDealerAgent.Parameters dealer(final double halfSpread, final long referenceSize,
                                                    final long inventoryLimit, final long skewLotSize,
                                                    final double skewPerLot, final double maxSkew,
                                                    final double requoteThreshold, final double counterMinEdge) {
        return new RfqDealerAgent.Parameters(VALUE, halfSpread, referenceSize, inventoryLimit, skewLotSize,
                skewPerLot, maxSkew, requoteThreshold, counterMinEdge);
    }

    private static RfqRequesterAgent.Parameters requester(final long orderSize, final long maxPosition,
                                                          final long listOrderSize, final int dealersMin,
                                                          final int dealersMax, final long window) {
        return new RfqRequesterAgent.Parameters(VALUE, orderSize, maxPosition, 1.0, listOrderSize, dealersMin,
                dealersMax, 0.0, 0.0, window);
    }

    private static void refused(final ThrowingCallable build) {
        assertThatIllegalArgumentException().isThrownBy(build);
    }
}

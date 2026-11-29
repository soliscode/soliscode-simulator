/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The market's clock read against this machine's (T-0080, T-0081). */
final class VenueClockTest {

    private static final Instant ANCHOR = Instant.parse("2026-10-29T18:00:00Z");
    private static final Instant START = Instant.parse("2026-10-28T20:30:00Z");

    @Test
    void aClockOnTheMachinesTimeReadsTheMachinesTime() {
        final Instant now = Instant.parse("2026-10-29T18:01:02.345Z");

        assertThat(VenueClock.MACHINE.at(now)).isEqualTo(now);
    }

    @Test
    void aMovedClockReadsItsStartPlusTheTimeSinceTheAnchor() {
        final VenueClock moved = new VenueClock(ANCHOR, START, 1.0);

        assertThat(moved.at(ANCHOR.plusSeconds(90))).isEqualTo(START.plusSeconds(90));
        assertThat(VenueClock.offset(Duration.ofHours(-6)).at(ANCHOR)).isEqualTo(ANCHOR.minus(Duration.ofHours(6)));
    }

    @Test
    void aFasterClockRunsItsRateTimesTheMachinesSpeedFromItsStart() {
        final VenueClock fast = new VenueClock(ANCHOR, START, 20.0);

        assertThat(fast.at(ANCHOR)).isEqualTo(START);
        assertThat(fast.at(ANCHOR.plusSeconds(180))).as("three minutes are an hour at 20 times")
                .isEqualTo(START.plus(Duration.ofHours(1)));
        assertThat(fast.at(ANCHOR.plusMillis(1))).isEqualTo(START.plusMillis(20));
        assertThat(fast.at(ANCHOR.minusSeconds(1))).as("before the anchor, as far before")
                .isEqualTo(START.minusSeconds(20));
    }

    @Test
    void aRateThatIsNotPositiveIsRefused() {
        assertThatThrownBy(() -> new VenueClock(ANCHOR, START, 0.0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new VenueClock(ANCHOR, START, Double.POSITIVE_INFINITY))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

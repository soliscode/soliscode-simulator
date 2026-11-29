/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

/** Unit tests for {@link RfqRequest}'s checks (T-0087, T-0129). */
final class RfqRequestTest {

    @Test
    void takesAOneWayAndATwoWayRequestAndCopiesTheDealers() {
        final List<String> dealers = new ArrayList<>(List.of("d-1", "d-2"));
        final RfqRequest oneWay = new RfqRequest("ABC", Side.SELL, 10L, dealers, 5L);
        final RfqRequest twoWay = RfqRequest.twoWay("ABC", 10L, dealers);
        dealers.add("d-3");

        assertThat(oneWay.twoWay()).isFalse();
        assertThat(oneWay.dealers()).containsExactly("d-1", "d-2");
        assertThat(oneWay.windowNanos()).isEqualTo(5L);
        assertThat(twoWay.twoWay()).isTrue();
        assertThat(twoWay.dealers()).containsExactly("d-1", "d-2");
        assertThat(new RfqRequest("ABC", Side.BUY, 1L).dealers()).isEmpty();
    }

    @Test
    void refusesAMissingInstrumentAndASideThatIsNeitherBuyNorSell() {
        assertThatNullPointerException().isThrownBy(() -> new RfqRequest(null, Side.BUY, 10L))
                .withMessage("instrument");
        assertThatIllegalArgumentException().isThrownBy(() -> new RfqRequest("ABC", Side.CROSS, 10L))
                .withMessage("side must be BUY or SELL, was: CROSS");
    }

    @Test
    void refusesAQuantityThatIsNotPositive() {
        assertThatIllegalArgumentException().isThrownBy(() -> new RfqRequest("ABC", Side.BUY, 0L))
                .withMessage("quantity must be positive, was: 0");
    }

    @Test
    void refusesABlankDealerAndADealerNamedTwice() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new RfqRequest("ABC", Side.BUY, 10L, List.of("d-1", " ")))
                .withMessage("a dealer's party id must not be blank");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new RfqRequest("ABC", null, 10L, List.of("d-1", "d-2", "d-1")))
                .withMessage("dealer d-1 is named twice");
    }

    @Test
    void refusesANegativeWindow() {
        final RfqRequest request = new RfqRequest("ABC", Side.BUY, 10L, List.of("d-1"));

        assertThat(request.withWindow(0L).windowNanos()).isZero();
        assertThatIllegalArgumentException().isThrownBy(() -> request.withWindow(-1L))
                .withMessage("windowNanos must not be negative, was: -1");
    }
}

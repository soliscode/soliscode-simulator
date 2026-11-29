/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

/** Unit tests for {@link QuoteRequestEvent}'s checks: the request, the quantity and the response window. */
final class QuoteRequestEventTest {

    private static final QuoteReqId REQUEST = new QuoteReqId("r-1");

    @Test
    void takesAWindowOfZeroOrMoreOrNoWindowAtAll() {
        assertThat(event(10L, 0L).windowNanos()).isZero();
        assertThat(event(10L, 5L).windowNanos()).isEqualTo(5L);
        assertThat(new QuoteRequestEvent(1L, REQUEST, "ABC", Side.BUY, 10L, true, null).windowNanos())
                .isEqualTo(RfqEvent.NO_WINDOW);
    }

    @Test
    void refusesANegativeWindowOtherThanNoWindow() {
        assertThatIllegalArgumentException().isThrownBy(() -> event(10L, -2L))
                .withMessage("windowNanos must not be negative, was: -2");
    }

    @Test
    void takesAZeroQuantityButRefusesANegativeOne() {
        assertThat(event(0L, 0L).quantity()).isZero();
        assertThatIllegalArgumentException().isThrownBy(() -> event(-1L, 0L))
                .withMessage("quantity must not be negative, was: -1");
    }

    @Test
    void refusesAMissingRequestOrInstrument() {
        assertThatNullPointerException()
                .isThrownBy(() -> new QuoteRequestEvent(1L, null, "ABC", null, 10L, true, null))
                .withMessage("request");
        assertThatNullPointerException()
                .isThrownBy(() -> new QuoteRequestEvent(1L, REQUEST, null, null, 10L, true, null))
                .withMessage("instrument");
    }

    private static QuoteRequestEvent event(final long quantity, final long windowNanos) {
        return new QuoteRequestEvent(1L, REQUEST, "ABC", Side.SELL, quantity, false, null, null, windowNanos);
    }
}

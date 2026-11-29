/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.QuoteResponseEvent.ResponseType;
import com.soliscode.simulator.agent.api.QuoteStatusEvent.Status;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for the RFQ enums' {@code fromWire}: each listed code, and every other value as {@code OTHER}. */
final class RfqWireValuesTest {

    @Test
    void readsEachQuoteRespTypeByItsCode() {
        assertThat(ResponseType.fromWire(1)).isEqualTo(ResponseType.HIT_LIFT);
        assertThat(ResponseType.fromWire(2)).isEqualTo(ResponseType.COUNTER);
        assertThat(ResponseType.fromWire(3)).isEqualTo(ResponseType.EXPIRED);
        assertThat(ResponseType.fromWire(4)).isEqualTo(ResponseType.COVER);
        assertThat(ResponseType.fromWire(5)).isEqualTo(ResponseType.DONE_AWAY);
        assertThat(ResponseType.fromWire(6)).isEqualTo(ResponseType.PASS);
    }

    @Test
    void readsAnUnlistedQuoteRespTypeAsOtherEvenOthersOwnCode() {
        assertThat(ResponseType.fromWire(0)).isEqualTo(ResponseType.OTHER);
        assertThat(ResponseType.fromWire(7)).isEqualTo(ResponseType.OTHER);
        assertThat(ResponseType.fromWire(ResponseType.OTHER.code())).isEqualTo(ResponseType.OTHER);
    }

    @Test
    void readsEachQuoteStatusByItsCode() {
        for (final Status status : Status.values()) {
            if (status != Status.OTHER) {
                assertThat(Status.fromWire(status.code())).as("code %d", status.code()).isEqualTo(status);
            }
        }
        assertThat(Status.fromWire(0)).isEqualTo(Status.ACCEPTED);
        assertThat(Status.fromWire(11)).isEqualTo(Status.PASS);
    }

    @Test
    void readsAnUnlistedQuoteStatusAsOtherEvenOthersOwnCode() {
        assertThat(Status.fromWire(2)).isEqualTo(Status.OTHER);
        assertThat(Status.fromWire(99)).isEqualTo(Status.OTHER);
        assertThat(Status.fromWire(Status.OTHER.code())).isEqualTo(Status.OTHER);
    }
}

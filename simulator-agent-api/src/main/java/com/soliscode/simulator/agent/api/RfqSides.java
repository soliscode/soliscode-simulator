/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.Objects;

/** The sides an RFQ takes: buy or sell (T-0087). */
final class RfqSides {

    private RfqSides() {
    }

    static void requireBuyOrSell(final Side side, final String name) {
        Objects.requireNonNull(side, name);
        if (side != Side.BUY && side != Side.SELL) {
            throw new IllegalArgumentException(name + " must be BUY or SELL, was: " + side);
        }
    }
}

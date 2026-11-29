/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.math.BigDecimal;
import java.util.Map;

/** Price grids for the connector's tests. */
final class TestPrices {

    /**
     * The tests' symbols at a tick of one, so that a price on the wire is
     * the same number as its ticks; the conversion itself is tested on
     * other ticks in {@code PriceGridTest} and the encoding tests.
     */
    static final PriceGrid UNIT = PriceGrid.of(Map.of("AAPL", BigDecimal.ONE, "MSFT", BigDecimal.ONE));

    private TestPrices() {
    }
}

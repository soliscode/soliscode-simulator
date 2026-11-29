/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import uk.co.real_logic.artio.fields.DecimalFloat;

/**
 * Reads inbound FIX decimal quantities as the whole units the simulator
 * works in. Prices are read on their instrument's tick by {@link
 * PriceGrid}.
 *
 * <p>A FIX decimal arrives as digits and a scale, so {@code 100},
 * {@code 100.0}, and {@code 100.00} are one number written three ways.
 * {@link DecimalFloat#value()} alone is the digits without the scale,
 * and must never be taken for the number. A value with a non-zero
 * fractional part cannot be represented and is refused.
 */
final class FixDecimals {

    private static final long TEN = 10L;

    private FixDecimals() {
    }

    /**
     * Convert a FIX decimal to a long.
     *
     * @param value the decoded field
     * @param field the field's name and tag, for the message
     * @return the value, whatever scale it was written with
     * @throws IllegalArgumentException if the field is absent or not a
     *         number, or has a non-zero fractional part
     */
    static long wholeNumber(final DecimalFloat value, final String field) {
        if (value.isNaNValue()) {
            throw new IllegalArgumentException(field + " is not numeric");
        }
        long unscaled = value.value();
        for (int i = value.scale(); i > 0; i--) {
            if (unscaled % TEN != 0L) {
                throw new IllegalArgumentException(
                        field + " has a fractional value, which whole units cannot represent");
            }
            unscaled /= TEN;
        }
        return unscaled;
    }
}

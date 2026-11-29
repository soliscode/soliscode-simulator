/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.controller;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.controller.FundamentalParameters.JumpSizes;
import com.soliscode.simulator.controller.FundamentalParameters.Jumps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/** Unit tests for {@link Jumps}' checks: a finite rate and size of zero or more, and a distribution. */
final class FundamentalJumpsTest {

    @Test
    void takesARateAndASizeOfZeroOrMore() {
        assertThat(new Jumps(0.0, 0.0, JumpSizes.NORMAL).variancePerSecond()).isZero();
        assertThat(new Jumps(0.5, 2.0, JumpSizes.LAPLACE).variancePerSecond()).isEqualTo(2.0);
    }

    @Test
    void refusesARateThatIsNegativeNotANumberOrInfinite() {
        for (final double rate : new double[] {-0.1, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new Jumps(rate, 1.0, JumpSizes.NORMAL))
                    .withMessage("ratePerSecond must be zero or positive, was: " + rate);
        }
    }

    @Test
    void refusesASizeThatIsNegativeNotANumberOrInfinite() {
        for (final double size : new double[] {-1.0, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new Jumps(1.0, size, JumpSizes.NORMAL))
                    .withMessage("sizeStdDev must be zero or positive, was: " + size);
        }
    }

    @Test
    void refusesJumpsWithoutADistribution() {
        assertThatIllegalArgumentException().isThrownBy(() -> new Jumps(1.0, 1.0, null))
                .withMessage("sizes must be given");
    }
}

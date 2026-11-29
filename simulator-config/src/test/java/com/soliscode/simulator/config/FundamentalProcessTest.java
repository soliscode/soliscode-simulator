/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.config.Scenario.FundamentalSpec;
import com.soliscode.simulator.config.ScenarioException.Problem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * Unit tests for how {@link ScenarioLoader} reads an instrument's
 * fundamental process (T-0073, F-010): its reversion, its volatility in
 * each form, its jumps and a volatility that varies, and each value it
 * refuses, named where it was given.
 */
final class FundamentalProcessTest {

    private static final String AT = "instruments[0].fundamental";
    private static final String PER_INSTRUMENT_TIMES = "per_instrument stands alone; it takes no column or times";

    // ---- reversion ---------------------------------------------------------

    @Test
    void aNegativeKappaShouldBeRefused() {
        assertThat(problemsOf("{ kappa: { per_instrument: { AAA: -0.5 } }, sigma_s: 1 }")).extracting(Problem::toString)
                .containsExactly(AT + ".kappa: the value -0.5 for AAA is negative");
    }

    @Test
    void aKappaThatCannotBeReadShouldBeItsOnlyProblem() {
        assertThat(problemsOf("{ kappa: { per_instrument: { AAA: 1 }, times: 2 }, sigma_s: 1 }"))
                .extracting(Problem::toString).containsExactly(AT + ".kappa: " + PER_INSTRUMENT_TIMES);
        assertThat(problemsOf("{ kappa: { per_instrument: { BBB: 0.5 } }, sigma_s: 1 }"))
                .as("a kappa for another instrument only").extracting(Problem::toString).containsExactly(
                        AT + ".kappa.per_instrument: no value for AAA; give one for each instrument the population "
                                + "trades: [AAA]",
                        AT + ".kappa.per_instrument.BBB: the population does not trade BBB");
    }

    @Test
    void aZeroKappaShouldGiveNoReversion() {
        assertThat(fundamental("{ kappa: 0, sigma_s: 1 }").reversionPerSecond()).isZero();
    }

    // ---- volatility --------------------------------------------------------

    @Test
    void aProcessWithoutAVolatilityShouldBeRefused() {
        assertThat(problemsOf("{ kappa: 0 }")).extracting(Problem::toString)
                .containsExactly(AT + ": needs sigma_s, sigma_s_bps, or daily_volatility_pct");
    }

    @Test
    void aSessionLengthThatIsNotADurationShouldBeRefused() {
        assertThat(problemsOf("{ kappa: 0, sigma_s: 1, session_length: soon }")).extracting(Problem::toString)
                .containsExactly(AT + ".session_length: 'soon' is not a duration; write e.g. 6h30m");
    }

    @Test
    void aNegativeOrUnreadableDailyVolatilityShouldBeRefused() {
        assertThat(problemsOf("{ kappa: 0, daily_volatility_pct: { per_instrument: { AAA: -1 } } }"))
                .extracting(Problem::toString)
                .containsExactly(AT + ".daily_volatility_pct: the value -1.0 for AAA is negative");
        assertThat(problemsOf("{ kappa: 0, daily_volatility_pct: { per_instrument: { AAA: 1 }, times: 2 } }"))
                .extracting(Problem::toString).containsExactly(AT + ".daily_volatility_pct: " + PER_INSTRUMENT_TIMES);
        assertThat(problemsOf("{ kappa: 0, daily_volatility_pct: { per_instrument: { BBB: 1 } } }"))
                .extracting(Problem::location)
                .containsExactly(AT + ".daily_volatility_pct.per_instrument",
                        AT + ".daily_volatility_pct.per_instrument.BBB");
    }

    // ---- jumps -------------------------------------------------------------

    @Test
    void jumpsWithoutASizeShouldBeRefused() {
        assertThat(problemsOf("{ kappa: 0, sigma_s: 1, jumps: { rate_per_hour: 3 } }")).extracting(Problem::toString)
                .containsExactly(AT + ".jumps: needs size, size_bps, or variance_share");
    }

    @Test
    void aNegativeOrUnreadableJumpRateShouldBeRefused() {
        assertThat(problemsOf("{ kappa: 0, sigma_s: 1, "
                + "jumps: { rate_per_hour: { per_instrument: { AAA: -1 } }, size: 0.01 } }"))
                .extracting(Problem::toString).containsExactly(AT + ".jumps.rate_per_hour: the value -1.0 for AAA is "
                        + "negative");
        assertThat(problemsOf("{ kappa: 0, sigma_s: 1, "
                + "jumps: { rate_per_hour: { per_instrument: { AAA: 1 }, times: 2 }, size: 0.01 } }"))
                .extracting(Problem::toString).containsExactly(AT + ".jumps.rate_per_hour: " + PER_INSTRUMENT_TIMES);
        assertThat(problemsOf("{ kappa: 0, sigma_s: 1, "
                + "jumps: { rate_per_hour: { per_instrument: { BBB: 1 } }, size: 0.01 } }"))
                .extracting(Problem::location).containsExactly(AT + ".jumps.rate_per_hour.per_instrument",
                        AT + ".jumps.rate_per_hour.per_instrument.BBB");
    }

    @Test
    void aNegativeOrUnreadableVarianceShareShouldBeRefused() {
        assertThat(problemsOf("{ kappa: 0, sigma_s: 1, "
                + "jumps: { rate_per_hour: 1, variance_share: { per_instrument: { AAA: -0.1 } } } }"))
                .extracting(Problem::toString)
                .containsExactly(AT + ".jumps.variance_share: the value -0.1 for AAA is not a fraction from 0 to 1");
        assertThat(problemsOf("{ kappa: 0, sigma_s: 1, "
                + "jumps: { rate_per_hour: 1, variance_share: { per_instrument: { AAA: 0.1 }, times: 2 } } }"))
                .extracting(Problem::toString).containsExactly(AT + ".jumps.variance_share: " + PER_INSTRUMENT_TIMES);
        assertThat(problemsOf("{ kappa: 0, sigma_s: 1, "
                + "jumps: { rate_per_hour: 1, variance_share: { per_instrument: { BBB: 0.1 } } } }"))
                .extracting(Problem::location).containsExactly(AT + ".jumps.variance_share.per_instrument",
                        AT + ".jumps.variance_share.per_instrument.BBB");
    }

    @Test
    void aVarianceShareWithARateThatCannotBeReadShouldNameOnlyTheRate() {
        assertThat(problemsOf("{ kappa: 0, sigma_s: 1, "
                + "jumps: { rate_per_hour: { per_instrument: { AAA: 1 }, times: 2 }, variance_share: 0.1 } }"))
                .extracting(Problem::toString).containsExactly(AT + ".jumps.rate_per_hour: " + PER_INSTRUMENT_TIMES);
        assertThat(problemsOf("{ kappa: 0, sigma_s: 1, "
                + "jumps: { rate_per_hour: { per_instrument: { BBB: 1 } }, variance_share: 0.1 } }"))
                .extracting(Problem::location).containsExactly(AT + ".jumps.rate_per_hour.per_instrument",
                        AT + ".jumps.rate_per_hour.per_instrument.BBB");
    }

    @Test
    void jumpsThatNeverArriveAndCarryNoShareShouldHaveNoSize() {
        final FundamentalSpec fundamental =
                fundamental("{ kappa: 0, sigma_s: 1, jumps: { rate_per_hour: 0, variance_share: 0 } }");

        assertThat(fundamental.jumps()).isEqualTo(new Scenario.JumpSpec(0.0, 0.0, Scenario.JumpDistribution.NORMAL));
    }

    // ---- a volatility that varies ------------------------------------------

    @Test
    void aHalfLifeThatIsNotTextShouldBeRefused() {
        assertThat(problemsOf("{ kappa: 0, sigma_s: 1, "
                + "stochastic_volatility: { half_life: 7200, volatility_of_volatility: 0.5 } }"))
                .extracting(Problem::toString).contains(
                        AT + ".stochastic_volatility.half_life: '7200' is not a duration; write e.g. 2h");
    }

    @Test
    void aNegativeOrUnreadableVolatilityOfVolatilityShouldBeRefused() {
        final String at = AT + ".stochastic_volatility.volatility_of_volatility";
        assertThat(problemsOf("{ kappa: 0, sigma_s: 1, stochastic_volatility: "
                + "{ half_life: 2h, volatility_of_volatility: { per_instrument: { AAA: -0.5 } } } }"))
                .extracting(Problem::toString).containsExactly(at + ": the value -0.5 for AAA is negative");
        assertThat(problemsOf("{ kappa: 0, sigma_s: 1, stochastic_volatility: "
                + "{ half_life: 2h, volatility_of_volatility: { per_instrument: { AAA: 0.5 }, times: 2 } } }"))
                .extracting(Problem::toString).containsExactly(at + ": " + PER_INSTRUMENT_TIMES);
        assertThat(problemsOf("{ kappa: 0, sigma_s: 1, stochastic_volatility: "
                + "{ half_life: 2h, volatility_of_volatility: { per_instrument: { BBB: 0.5 } } } }"))
                .extracting(Problem::location).containsExactly(at + ".per_instrument", at + ".per_instrument.BBB");
    }

    // ---- helpers -----------------------------------------------------------

    private static String scenario(final String fundamental) {
        return """
                schema_version: 1
                scenario: { id: fundamental }
                instruments:
                  - { id: AAA, tick_size: 0.01, starting_price: 100, fundamental: %s }
                populations:
                  noise:
                    kind: NoiseAgent
                    count: 1
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                """.formatted(fundamental);
    }

    private static FundamentalSpec fundamental(final String fundamental) {
        final FundamentalSpec spec =
                ScenarioLoader.parse("test", scenario(fundamental)).instrument("AAA").fundamental();
        assertThat(spec).as("the fundamental").isNotNull();
        return spec;
    }

    private static List<Problem> problemsOf(final String fundamental) {
        final ScenarioException refused = catchThrowableOfType(ScenarioException.class,
                () -> ScenarioLoader.parse("test", scenario(fundamental)));
        assertThat(refused).as("the scenario should have been refused").isNotNull();
        return refused.problems();
    }
}

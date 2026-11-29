/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.controller;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.PrivateSignal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * Unit tests for {@link FundamentalEngine}. The statistical tests use
 * fixed seeds, so they are deterministic; their tolerances are several
 * standard errors wide, so a correct implementation passes on any seed
 * and a wrong formula does not.
 */
final class FundamentalEngineTest {

    private static final String AAPL = "AAPL";
    private static final AgentId AGENT = new AgentId("VALUE01");
    private static final long SECOND = 1_000_000_000L;

    private ManualClock clock;
    private Recorder mailbox;
    private FundamentalEngine engine;

    @BeforeEach
    void setUp() {
        clock = new ManualClock();
        mailbox = new Recorder();
        engine = new FundamentalEngine(clock, mailbox, new Random(20261008L));
    }

    // ---- the process -------------------------------------------------------

    @Test
    void shouldStartAtInitialValueAndNotMoveWithoutTimePassing() {
        engine.addInstrument(AAPL, new FundamentalParameters(100.0, 1.0, 5.0, 80.0, true));

        assertThat(engine.value(AAPL)).isEqualTo(80.0);
        assertThat(engine.value(AAPL)).as("asked again at the same instant").isEqualTo(80.0);
    }

    @Test
    void shouldHoldOneValueAtOneTime() {
        engine.addInstrument(AAPL, FundamentalParameters.price(100.0, 1.0, 5.0));
        clock.advanceSeconds(2.0);

        final double first = engine.value(AAPL);

        assertThat(engine.value(AAPL)).isEqualTo(first);
    }

    @Test
    void shouldRevertToTheMean() {
        // No shocks: the path is the deterministic pull to the mean.
        engine.addInstrument(AAPL, new FundamentalParameters(100.0, 2.0, 0.0, 60.0, true));

        clock.advanceSeconds(0.5);

        // 100 + (60 - 100) * e^(-2 * 0.5)
        assertThat(engine.value(AAPL)).isCloseTo(100.0 - 40.0 * Math.exp(-1.0), within(1e-9));

        clock.advanceSeconds(20.0);
        assertThat(engine.value(AAPL)).isCloseTo(100.0, within(1e-6));
    }

    @Test
    void shouldSettleIntoTheStationarySpreadAroundTheMean() {
        final double mean = 1_000.0;
        final double reversion = 2.0;
        final double volatility = 6.0;
        engine.addInstrument(AAPL, FundamentalParameters.price(mean, reversion, volatility));

        // Samples five seconds apart: ten reversion times, so effectively independent.
        final int samples = 20_000;
        double sum = 0.0;
        double sumOfSquares = 0.0;
        for (int i = 0; i < samples; i++) {
            clock.advanceSeconds(5.0);
            final double value = engine.value(AAPL);
            sum += value;
            sumOfSquares += value * value;
        }
        final double sampleMean = sum / samples;
        final double sampleStdDev = Math.sqrt(sumOfSquares / samples - sampleMean * sampleMean);

        // Stationary standard deviation: volatility / sqrt(2 * reversion) = 3.
        assertThat(sampleMean).isCloseTo(mean, within(0.1));
        assertThat(sampleStdDev).isCloseTo(3.0, within(0.1));
    }

    @Test
    void shouldGiveTheSameDistributionWhetherAskedOnceOrOften() {
        final FundamentalParameters parameters = new FundamentalParameters(100.0, 1.5, 4.0, 90.0, false);
        final int paths = 20_000;

        final double[] oneStep = endValues(parameters, paths, 1, 11L);
        final double[] manySteps = endValues(parameters, paths, 200, 12L);

        // After one second from 90: mean 100 - 10 e^(-1.5), variance 16 (1 - e^(-3)) / 3.
        final double expectedMean = 100.0 - 10.0 * Math.exp(-1.5);
        final double expectedStdDev = Math.sqrt(16.0 * (1.0 - Math.exp(-3.0)) / 3.0);
        assertThat(mean(oneStep)).isCloseTo(expectedMean, within(0.08));
        assertThat(mean(manySteps)).isCloseTo(expectedMean, within(0.08));
        assertThat(stdDev(oneStep)).isCloseTo(expectedStdDev, within(0.06));
        assertThat(stdDev(manySteps)).isCloseTo(expectedStdDev, within(0.06));
    }

    @Test
    void shouldBehaveAsRandomWalkWithNoReversion() {
        final FundamentalParameters parameters = new FundamentalParameters(0.0, 0.0, 3.0, 50.0, false);

        final double[] ends = endValues(parameters, 20_000, 4, 13L);

        // A random walk keeps its mean and spreads as volatility * sqrt(time).
        assertThat(mean(ends)).isCloseTo(50.0, within(0.1));
        assertThat(stdDev(ends)).isCloseTo(3.0, within(0.06));
    }

    @Test
    void shouldKeepInstrumentsIndependent() {
        engine.addInstrument(AAPL, FundamentalParameters.price(100.0, 1.0, 5.0));
        engine.addInstrument("MSFT", FundamentalParameters.price(400.0, 1.0, 0.0));

        clock.advanceSeconds(3.0);

        assertThat(engine.value("MSFT")).as("no volatility, started at its mean").isEqualTo(400.0);
        assertThat(engine.value(AAPL)).isNotEqualTo(100.0);
    }

    @Test
    void theLastValueIsTheOneLastComputedAndAskingForItMovesNothing() {
        // Two engines from one seed, one asked for its last value over and over between steps (#116).
        final ManualClock otherClock = new ManualClock();
        final FundamentalEngine other = new FundamentalEngine(otherClock, mailbox, new Random(20261008L));
        engine.addInstrument("TEN", FundamentalParameters.price(100.0, 0.5, 2.0), Map.of("level", 1.0));
        other.addInstrument("TEN", FundamentalParameters.price(100.0, 0.5, 2.0), Map.of("level", 1.0));

        double last = other.value("TEN");
        assertThat(engine.value("TEN")).isEqualTo(last);
        for (int i = 0; i < 20; i++) {
            clock.advanceSeconds(1.5);
            otherClock.advanceSeconds(1.5);
            final double before = other.lastValue("TEN");
            assertThat(before).as("the value computed at the last step").isEqualTo(last);
            for (int k = 0; k < 5; k++) {
                assertThat(other.lastValue("TEN")).as("unmoved by the time passed").isEqualTo(before);
            }
            final double now = other.value("TEN");
            assertThat(now).as("the same path as an engine never asked").isEqualTo(engine.value("TEN"));
            assertThat(other.lastValue("TEN")).isEqualTo(now);
            last = now;
        }
    }

    // ---- common factors (T-0081) ---------------------------------------------

    @Test
    void instrumentsOnOneFactorAloneMoveInProportionToTheirLoadings() {
        // No volatility of their own: each moves only with the factor.
        engine.addInstrument("TWO", new FundamentalParameters(100.0, 0.0, 0.0, 100.0, false),
                Map.of("level", 0.5));
        engine.addInstrument("TEN", new FundamentalParameters(100.0, 0.0, 0.0, 100.0, false),
                Map.of("level", 2.0));
        engine.addInstrument("BILL", new FundamentalParameters(100.0, 0.0, 0.0, 100.0, false),
                Map.of("level", -1.0));

        for (int i = 0; i < 5; i++) {
            clock.advanceSeconds(7.0);
            final double two = engine.value("TWO") - 100.0;
            final double ten = engine.value("TEN") - 100.0;
            final double bill = engine.value("BILL") - 100.0;

            assertThat(two).isNotZero();
            assertThat(ten).as("four times the loading, four times the move").isCloseTo(4.0 * two, within(1e-9));
            assertThat(bill).as("the opposite sign, the opposite way").isCloseTo(-2.0 * two, within(1e-9));
        }
    }

    @Test
    void anInstrumentsVarianceIsItsOwnPlusItsLoadingsSquaredAndOthersCorrelateThroughTheFactors() {
        final int paths = 20_000;
        final double[] a = new double[paths];
        final double[] b = new double[paths];
        for (int p = 0; p < paths; p++) {
            final ManualClock pathClock = new ManualClock();
            final FundamentalEngine pathEngine = new FundamentalEngine(pathClock, mailbox, new Random(1_000L + p));
            // a: own 1.0, level 2.0, slope 2.0, a variance of 9 a second; b: own 0, level 2.0, slope -1.0.
            pathEngine.addInstrument("A", new FundamentalParameters(0.0, 0.0, 1.0, 0.0, false),
                    Map.of("level", 2.0, "slope", 2.0));
            pathEngine.addInstrument("B", new FundamentalParameters(0.0, 0.0, 0.0, 0.0, false),
                    Map.of("level", 2.0, "slope", -1.0));
            pathClock.advanceSeconds(1.0);
            a[p] = pathEngine.value("A");
            b[p] = pathEngine.value("B");
        }

        assertThat(stdDev(a)).isCloseTo(3.0, within(0.06));
        assertThat(stdDev(b)).isCloseTo(Math.sqrt(5.0), within(0.05));
        // Covariance 2 * 2 + 2 * (-1) = 2, so the correlation is 2 / (3 * sqrt 5).
        assertThat(correlation(a, b)).isCloseTo(2.0 / (3.0 * Math.sqrt(5.0)), within(0.02));
    }

    @Test
    void shouldRejectALoadingThatIsNotFinite() {
        assertThatThrownBy(() -> engine.addInstrument(AAPL, FundamentalParameters.price(100.0, 1.0, 5.0),
                Map.of("level", Double.NaN)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("level");
    }

    // ---- jumps and the floor -----------------------------------------------

    @Test
    void shouldApplyJumpAndContinueFromTheNewValue() {
        engine.addInstrument(AAPL, new FundamentalParameters(100.0, 1.0, 0.0, 100.0, true));

        assertThat(engine.applyJump(AAPL, 12.5)).isEqualTo(112.5);
        assertThat(engine.value(AAPL)).isEqualTo(112.5);

        // The jump is not permanent: the process reverts from where it landed.
        clock.advanceSeconds(1.0);
        assertThat(engine.value(AAPL)).isCloseTo(100.0 + 12.5 * Math.exp(-1.0), within(1e-9));
    }

    @Test
    void shouldApplyJumpAtTheTimeItIsMade() {
        engine.addInstrument(AAPL, new FundamentalParameters(100.0, 1.0, 0.0, 60.0, true));
        clock.advanceSeconds(1.0);
        final double before = 100.0 - 40.0 * Math.exp(-1.0);

        assertThat(engine.applyJump(AAPL, -5.0)).isCloseTo(before - 5.0, within(1e-9));
    }

    @Test
    void shouldReflectAtZeroWhenFloored() {
        engine.addInstrument(AAPL, new FundamentalParameters(1.0, 0.5, 4.0, 1.0, true));
        engine.addInstrument("SPREAD", new FundamentalParameters(1.0, 0.5, 4.0, 1.0, false));

        double flooredMinimum = Double.MAX_VALUE;
        double unflooredMinimum = Double.MAX_VALUE;
        for (int i = 0; i < 2_000; i++) {
            clock.advanceSeconds(0.5);
            flooredMinimum = Math.min(flooredMinimum, engine.value(AAPL));
            unflooredMinimum = Math.min(unflooredMinimum, engine.value("SPREAD"));
        }

        assertThat(flooredMinimum).isNotNegative();
        assertThat(unflooredMinimum).as("the same process without a floor does go negative").isNegative();
        assertThat(engine.applyJump(AAPL, -1_000.0)).as("a jump through the floor is reflected too").isNotNegative();
    }

    // ---- observations ------------------------------------------------------

    @Test
    void shouldDeliverObservationsAtTheSubscribedRate() {
        engine.addInstrument(AAPL, FundamentalParameters.price(100.0, 1.0, 5.0));
        engine.subscribe(AGENT, AAPL, 2.0, 10.0);

        clock.advanceSeconds(1.0);

        final List<PrivateSignal> signals = mailbox.signals();
        assertThat(signals).hasSize(10);
        for (int i = 0; i < signals.size(); i++) {
            final PrivateSignal signal = signals.get(i);
            assertThat(signal.deliveredAt()).isEqualTo((i + 1) * SECOND / 10);
            assertThat(signal.category()).isEqualTo(PrivateSignal.FUNDAMENTAL_OBSERVATION);
            assertThat(signal.instrument()).isEqualTo(AAPL);
            assertThat(signal.isMustDeliver()).isTrue();
        }
        assertThat(mailbox.targets()).containsOnly(AGENT);
        assertThat(engine.observationsDelivered()).isEqualTo(10L);
    }

    @Test
    void shouldObserveTheValueItselfWithNoNoise() {
        engine.addInstrument(AAPL, FundamentalParameters.price(100.0, 1.0, 5.0));
        engine.subscribe(AGENT, AAPL, 0.0, 1.0);

        clock.advanceSeconds(1.0);

        assertThat(mailbox.signals()).hasSize(1);
        assertThat(mailbox.signals().get(0).value()).isEqualTo(engine.value(AAPL));
    }

    @Test
    void shouldAddNoiseOfTheSubscribedSize() {
        // A constant value, so everything that varies is observation noise.
        engine.addInstrument(AAPL, new FundamentalParameters(100.0, 1.0, 0.0, 100.0, true));
        engine.subscribe(AGENT, AAPL, 4.0, 1_000.0);

        clock.advanceSeconds(20.0);

        final double[] observed = mailbox.signals().stream().mapToDouble(PrivateSignal::value).toArray();
        assertThat(observed).hasSize(20_000);
        assertThat(mean(observed)).isCloseTo(100.0, within(0.12));
        assertThat(stdDev(observed)).isCloseTo(4.0, within(0.08));
    }

    @Test
    void shouldGiveEachSubscriberItsOwnNoiseOnTheSameValue() {
        final AgentId other = new AgentId("VALUE02");
        engine.addInstrument(AAPL, FundamentalParameters.price(100.0, 1.0, 5.0));
        engine.subscribe(AGENT, AAPL, 3.0, 1.0);
        engine.subscribe(other, AAPL, 3.0, 1.0);
        engine.subscribe(new AgentId("INFORMED"), AAPL, 0.0, 1.0);

        clock.advanceSeconds(1.0);

        final List<PrivateSignal> signals = mailbox.signals();
        assertThat(signals).hasSize(3);
        final double truth = signals.get(2).value();
        assertThat(truth).isEqualTo(engine.value(AAPL));
        assertThat(signals.get(0).value()).isNotEqualTo(truth);
        assertThat(signals.get(1).value()).isNotEqualTo(truth);
        assertThat(signals.get(0).value()).as("independent noise").isNotEqualTo(signals.get(1).value());
    }

    @Test
    void shouldShowAJumpInLaterObservations() {
        engine.addInstrument(AAPL, new FundamentalParameters(100.0, 0.0, 0.0, 100.0, true));
        engine.subscribe(AGENT, AAPL, 0.0, 1.0);
        clock.advanceSeconds(1.0);

        engine.applyJump(AAPL, 25.0);
        clock.advanceSeconds(1.0);

        assertThat(mailbox.signals()).extracting(PrivateSignal::value).containsExactly(100.0, 125.0);
    }

    @Test
    void shouldStopObservingWhenStopped() {
        engine.addInstrument(AAPL, FundamentalParameters.price(100.0, 1.0, 5.0));
        engine.subscribe(AGENT, AAPL, 2.0, 10.0);
        clock.advanceSeconds(0.5);

        engine.stop();
        clock.advanceSeconds(5.0);

        assertThat(mailbox.signals()).hasSize(5);
        assertThat(clock.pendingTimes()).as("no further observation is scheduled").isEmpty();
        assertThat(engine.value(AAPL)).as("the process can still be read").isPositive();
    }

    // ---- configuration errors ----------------------------------------------

    @Test
    void shouldRejectUnknownAndDuplicateInstruments() {
        engine.addInstrument(AAPL, FundamentalParameters.price(100.0, 1.0, 5.0));

        assertThatThrownBy(() -> engine.addInstrument(AAPL, FundamentalParameters.price(100.0, 1.0, 5.0)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> engine.value("MSFT")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> engine.applyJump("MSFT", 1.0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> engine.subscribe(AGENT, "MSFT", 1.0, 1.0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRejectInvalidParameters() {
        engine.addInstrument(AAPL, FundamentalParameters.price(100.0, 1.0, 5.0));

        assertThatThrownBy(() -> new FundamentalParameters(100.0, -1.0, 5.0, 100.0, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FundamentalParameters(100.0, 1.0, -5.0, 100.0, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FundamentalParameters(Double.NaN, 1.0, 5.0, 100.0, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FundamentalParameters(100.0, 1.0, 5.0, -1.0, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> engine.subscribe(AGENT, AAPL, -1.0, 1.0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> engine.subscribe(AGENT, AAPL, 1.0, 0.0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> engine.applyJump(AAPL, Double.POSITIVE_INFINITY))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- isolation ---------------------------------------------------------

    @Test
    void agentCodeHasNoRouteToTheEngine() throws IOException {
        // The engine lives in this module. Agents live in simulator-agents-core,
        // which must not depend on it: then no agent can be handed the engine.
        final String agentsPom = Files.readString(Path.of("../simulator-agents-core/pom.xml"));
        final String agentApiPom = Files.readString(Path.of("../simulator-agent-api/pom.xml"));

        assertThat(agentsPom).doesNotContain("<artifactId>simulator-controller</artifactId>");
        assertThat(agentApiPom).doesNotContain("<artifactId>simulator-controller</artifactId>");
    }

    // ---- helpers -----------------------------------------------------------

    /** The value after one second, on each of {@code paths} independent paths asked {@code steps} times. */
    private static double[] endValues(final FundamentalParameters parameters, final int paths,
                                      final int steps, final long seed) {
        final Random seeds = new Random(seed);
        final double[] ends = new double[paths];
        for (int p = 0; p < paths; p++) {
            final ManualClock pathClock = new ManualClock();
            final FundamentalEngine pathEngine = new FundamentalEngine(pathClock, (target, event) -> { }, seeds);
            pathEngine.addInstrument(AAPL, parameters);
            for (int s = 1; s <= steps; s++) {
                pathClock.advanceTo(SECOND * s / steps);
                pathEngine.value(AAPL);
            }
            ends[p] = pathEngine.value(AAPL);
        }
        return ends;
    }

    private static double mean(final double[] values) {
        double sum = 0.0;
        for (final double v : values) {
            sum += v;
        }
        return sum / values.length;
    }

    private static double correlation(final double[] x, final double[] y) {
        final double mx = mean(x);
        final double my = mean(y);
        double sxy = 0.0;
        double sxx = 0.0;
        double syy = 0.0;
        for (int i = 0; i < x.length; i++) {
            sxy += (x[i] - mx) * (y[i] - my);
            sxx += (x[i] - mx) * (x[i] - mx);
            syy += (y[i] - my) * (y[i] - my);
        }
        return sxy / Math.sqrt(sxx * syy);
    }

    private static double stdDev(final double[] values) {
        final double m = mean(values);
        double sumOfSquares = 0.0;
        for (final double v : values) {
            sumOfSquares += (v - m) * (v - m);
        }
        return Math.sqrt(sumOfSquares / values.length);
    }

    /** Records everything the engine delivers. */
    private static final class Recorder implements MailboxSink {

        private final List<AgentId> targets = new ArrayList<>();
        private final List<PrivateSignal> signals = new ArrayList<>();

        @Override
        public void enqueue(final AgentId target, final Event event) {
            targets.add(target);
            signals.add((PrivateSignal) event);
        }

        List<AgentId> targets() {
            return List.copyOf(targets);
        }

        List<PrivateSignal> signals() {
            return List.copyOf(signals);
        }
    }
}

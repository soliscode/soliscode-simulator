/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.kernel;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link WallClockPacer}, on a wall clock the test
 * controls: waiting moves it forward, and nothing really waits.
 */
final class WallClockPacerTest {

    private static final long MILLI = 1_000_000L;
    private static final long STEP = 50 * MILLI;

    private final DefaultScheduler scheduler = new DefaultScheduler();
    private final FakeWallClock wall = new FakeWallClock();

    @Test
    void shouldCoverTheDurationInStepsAndKeepStepWithTheWallClock() {
        final WallClockPacer pacer = new WallClockPacer(scheduler, STEP, wall);

        final long covered = pacer.run(220 * MILLI, () -> false);

        assertThat(covered).isEqualTo(220 * MILLI);
        assertThat(scheduler.currentTime()).isEqualTo(220 * MILLI);
        assertThat(wall.parks).as("four full steps and one of 20 ms")
                .containsExactly(STEP, STEP, STEP, STEP, 20 * MILLI);
        assertThat(wall.now).as("wall clock covered the same span").isEqualTo(220 * MILLI);
    }

    /** ACCELERATED (T-0081): at a rate of 10, each 50 ms step of simulated time takes 5 ms of the wall clock. */
    @Test
    void shouldRunSimulatedTimeAtItsRateTimesTheWallClock() {
        final WallClockPacer pacer = new WallClockPacer(scheduler, STEP, wall, Long.MAX_VALUE,
                WallClockPacer.UNWATCHED, 10.0);

        final long covered = pacer.run(220 * MILLI, () -> false);

        assertThat(covered).isEqualTo(220 * MILLI);
        assertThat(scheduler.currentTime()).isEqualTo(220 * MILLI);
        assertThat(wall.parks).containsExactly(5 * MILLI, 5 * MILLI, 5 * MILLI, 5 * MILLI, 2 * MILLI);
        assertThat(wall.now).as("a tenth of the simulated span").isEqualTo(22 * MILLI);
        assertThat(pacer.pacing().simulatedNanos()).isEqualTo(220 * MILLI);
    }

    @Test
    void shouldCountHowFarBehindAnAcceleratedRunIsInSimulatedTime() {
        // The first step's work takes 13 ms of wall time, 130 ms of simulated time at a rate of 10.
        scheduler.scheduleAt(10 * MILLI, () -> wall.now += 13 * MILLI);
        final WallClockPacer pacer = new WallClockPacer(scheduler, STEP, wall, Long.MAX_VALUE,
                WallClockPacer.UNWATCHED, 10.0);

        pacer.run(200 * MILLI, () -> false);

        assertThat(pacer.pacing().mostBehindNanos()).as("80 ms of simulated time behind after the first step")
                .isEqualTo(80 * MILLI);
        assertThat(wall.now).isEqualTo(20 * MILLI);
        assertThatThrownBy(() -> new WallClockPacer(scheduler, STEP, wall, Long.MAX_VALUE,
                WallClockPacer.UNWATCHED, 0.0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRunTasksAtTheirSimulatedTimesInOrder() {
        final List<Long> ranAt = new ArrayList<>();
        scheduler.scheduleAt(120 * MILLI, () -> ranAt.add(scheduler.currentTime()));
        scheduler.scheduleAt(10 * MILLI, () -> ranAt.add(scheduler.currentTime()));
        scheduler.scheduleAt(500 * MILLI, () -> ranAt.add(scheduler.currentTime()));

        new WallClockPacer(scheduler, STEP, wall).run(200 * MILLI, () -> false);

        assertThat(ranAt).as("the task due after the run is left for later").containsExactly(10 * MILLI, 120 * MILLI);
    }

    @Test
    void shouldNotWaitForAStepWhoseWorkOverranAndShouldCatchUp() {
        // The first step's work takes 130 ms of wall time: longer than two steps.
        scheduler.scheduleAt(10 * MILLI, () -> wall.now += 130 * MILLI);

        new WallClockPacer(scheduler, STEP, wall).run(200 * MILLI, () -> false);

        assertThat(wall.parks).as("steps one and two are behind, step three waits the 20 ms it is ahead")
                .containsExactly(20 * MILLI, STEP);
        assertThat(wall.now).isEqualTo(200 * MILLI);
    }

    @Test
    void shouldCountHowFarBehindTheRunFellAndHowLongItsStepsWorked() {
        // The first step's work takes 130 ms of wall time: the run is 80 ms behind after it.
        scheduler.scheduleAt(10 * MILLI, () -> wall.now += 130 * MILLI);
        final WallClockPacer pacer = new WallClockPacer(scheduler, STEP, wall);

        pacer.run(200 * MILLI, () -> false);

        final WallClockPacer.Pacing pacing = pacer.pacing();
        assertThat(pacing.simulatedNanos()).isEqualTo(200 * MILLI);
        assertThat(pacing.wallNanos()).isEqualTo(200 * MILLI);
        assertThat(pacing.workingNanos()).as("the one step that did work").isEqualTo(130 * MILLI);
        assertThat(pacing.mostBehindNanos()).isEqualTo(80 * MILLI);
        assertThat(pacing.behindNanos()).as("caught up by the end").isZero();
    }

    @Test
    void shouldTellTheWatcherOnceWhenTheRunFallsBehindByMoreThanTheMarginAndWhenItCatchesUp() {
        // Steps two to four each work 100 ms: the run falls 50 ms further behind with each.
        for (int step = 1; step <= 3; step++) {
            scheduler.scheduleAt(step * STEP + MILLI, () -> wall.now += 100 * MILLI);
        }
        final Watching watcher = new Watching();
        final WallClockPacer pacer = new WallClockPacer(scheduler, STEP, wall, 60 * MILLI, watcher);

        pacer.run(1_000 * MILLI, () -> false);

        // 50, 100, and 150 ms behind after steps two to four; steps five and six do no work and
        // win back 50 ms each, so the run is within a step of the wall clock again after step six.
        assertThat(watcher.told).as("behind by 100 ms after step three, more than the 60 ms margin, then caught up")
                .containsExactly("behind 100 ms at 150 ms", "caught up at 300 ms, at most 150 ms behind");
        assertThat(pacer.pacing().mostBehindNanos()).isEqualTo(150 * MILLI);
    }

    @Test
    void shouldRejectANonPositiveMargin() {
        assertThatThrownBy(() -> new WallClockPacer(scheduler, STEP, wall, 0L, WallClockPacer.UNWATCHED))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldStopAtTheNextStepBoundaryWhenAsked() {
        final WallClockPacer pacer = new WallClockPacer(scheduler, STEP, wall);

        final long covered = pacer.run(Long.MAX_VALUE, () -> wall.parks.size() >= 3);

        assertThat(covered).isEqualTo(3 * STEP);
        assertThat(scheduler.currentTime()).isEqualTo(3 * STEP);
    }

    @Test
    void shouldCoverNothingWhenStoppedBeforeItStarts() {
        assertThat(new WallClockPacer(scheduler, STEP, wall).run(Long.MAX_VALUE, () -> true)).isZero();
        assertThat(new WallClockPacer(scheduler, STEP, wall).run(0L, () -> false)).isZero();
        assertThat(wall.parks).isEmpty();
    }

    @Test
    void shouldContinueFromWhereTheSchedulerIs() {
        final WallClockPacer pacer = new WallClockPacer(scheduler, STEP, wall);
        pacer.run(100 * MILLI, () -> false);

        pacer.run(100 * MILLI, () -> false);

        assertThat(scheduler.currentTime()).isEqualTo(200 * MILLI);
    }

    @Test
    void shouldRejectANonPositiveStepAndANegativeDuration() {
        assertThatThrownBy(() -> new WallClockPacer(scheduler, 0L, wall))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WallClockPacer(scheduler, STEP, wall).run(-1L, () -> false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** Writes down what it is told. */
    private static final class Watching implements WallClockPacer.Watcher {

        private final List<String> told = new ArrayList<>();

        @Override
        public void fellBehind(final long simulatedNanos, final long behindNanos) {
            told.add("behind " + behindNanos / MILLI + " ms at " + simulatedNanos / MILLI + " ms");
        }

        @Override
        public void caughtUp(final long simulatedNanos, final long mostBehindNanos) {
            told.add("caught up at " + simulatedNanos / MILLI + " ms, at most " + mostBehindNanos / MILLI
                    + " ms behind");
        }
    }

    /** A wall clock on which waiting takes no real time. */
    private static final class FakeWallClock implements WallClockPacer.WallClock {

        private final List<Long> parks = new ArrayList<>();
        private long now;

        @Override
        public long nanoTime() {
            return now;
        }

        @Override
        public void parkNanos(final long nanos) {
            parks.add(nanos);
            now += nanos;
        }
    }
}

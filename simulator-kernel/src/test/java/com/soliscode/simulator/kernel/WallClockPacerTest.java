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

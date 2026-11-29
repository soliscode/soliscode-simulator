/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.kernel;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for {@link DefaultScheduler#runForever}: it runs tasks in time order until a stop is asked for. */
final class DefaultSchedulerRunForeverTest {

    private final DefaultScheduler scheduler = new DefaultScheduler();
    private final List<String> ran = new ArrayList<>();

    @Test
    void runsTasksInTimeOrderAtTheirTimesUntilOneAsksToStop() {
        scheduler.scheduleAt(30L, () -> ran.add("c@" + scheduler.currentTime()));
        scheduler.scheduleAt(10L, () -> ran.add("a@" + scheduler.currentTime()));
        scheduler.scheduleAt(20L, () -> ran.add("b@" + scheduler.currentTime()));
        scheduler.scheduleAt(40L, scheduler::requestStop);
        scheduler.scheduleAt(50L, () -> ran.add("after the stop"));

        scheduler.runForever();

        assertThat(ran).containsExactly("a@10", "b@20", "c@30");
        assertThat(scheduler.currentTime()).isEqualTo(40L);
    }

    @Test
    void skipsACancelledTask() {
        scheduler.scheduleAt(10L, () -> ran.add("cancelled")).cancel();
        scheduler.scheduleAt(20L, () -> ran.add("kept"));
        scheduler.scheduleAt(30L, scheduler::requestStop);

        scheduler.runForever();

        assertThat(ran).containsExactly("kept");
    }

    @Test
    void carriesOnPastATaskThatThrows() {
        scheduler.scheduleAt(10L, () -> {
            throw new IllegalStateException("broken task");
        });
        scheduler.scheduleAt(20L, () -> ran.add("next"));
        scheduler.scheduleAt(30L, scheduler::requestStop);

        scheduler.runForever();

        assertThat(ran).containsExactly("next");
    }

    @Test
    void returnsAtOnceWhenAStopWasAskedForBeforeItStarted() {
        scheduler.scheduleAt(10L, () -> ran.add("never"));
        scheduler.requestStop();

        scheduler.runForever();

        assertThat(ran).isEmpty();
        assertThat(scheduler.currentTime()).isZero();
    }

    @Test
    void waitsWithNothingQueuedForATaskScheduledFromAnotherThread() throws InterruptedException {
        final CountDownLatch firstRan = new CountDownLatch(1);
        scheduler.scheduleAt(1L, () -> {
            ran.add("first");
            firstRan.countDown();
        });
        final Thread driver = new Thread(scheduler::runForever, "driver");
        driver.start();
        assertThat(firstRan.await(10, TimeUnit.SECONDS)).isTrue();

        scheduler.scheduleAt(5L, () -> {
            ran.add("late");
            scheduler.requestStop();
        });
        driver.join(TimeUnit.SECONDS.toMillis(10));

        assertThat(driver.isAlive()).isFalse();
        assertThat(ran).containsExactly("first", "late");
        assertThat(scheduler.currentTime()).isEqualTo(5L);
    }
}

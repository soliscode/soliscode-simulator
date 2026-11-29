/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link Reconnector}. Covers F-003 R-10 — exponential
 * backoff, reset on recovery, terminal after maxAttempts.
 */
final class ReconnectorTest {

    private DeterministicScheduler scheduler;
    private AtomicInteger attempts;
    private AtomicInteger failures;

    @BeforeEach
    void setUp() {
        scheduler = new DeterministicScheduler();
        attempts = new AtomicInteger();
        failures = new AtomicInteger();
    }

    @Test
    void shouldStartInactive() {
        final Reconnector r = new Reconnector(scheduler, ReconnectPolicy.defaults(),
                attempts::incrementAndGet, failures::incrementAndGet);
        assertThat(r.isActive()).isFalse();
        assertThat(r.attemptsTaken()).isZero();
    }

    @Test
    void shouldScheduleFirstAttemptOnSessionDropped() {
        final ReconnectPolicy policy = new ReconnectPolicy(1_000_000L, 30_000_000L, 0);
        final Reconnector r = new Reconnector(scheduler, policy,
                attempts::incrementAndGet, failures::incrementAndGet);

        r.sessionDropped();

        assertThat(r.isActive()).isTrue();
        assertThat(scheduler.pendingDelays()).containsExactly(1_000_000L);
    }

    @Test
    void shouldUseExponentialBackoffUpToMaxBackoff() {
        // initial = 100us, max = 800us → expected sequence: 100, 200, 400, 800, 800, 800...
        final ReconnectPolicy policy = new ReconnectPolicy(100_000L, 800_000L, 0);
        final Reconnector r = new Reconnector(scheduler, policy,
                attempts::incrementAndGet, failures::incrementAndGet);

        r.sessionDropped();
        // first scheduled at 100us
        assertThat(scheduler.pendingDelays()).containsExactly(100_000L);
        scheduler.fireNext();  // attempt 1
        // second scheduled at 200us
        assertThat(scheduler.pendingDelays()).containsExactly(200_000L);
        scheduler.fireNext();  // attempt 2
        assertThat(scheduler.pendingDelays()).containsExactly(400_000L);
        scheduler.fireNext();  // attempt 3
        assertThat(scheduler.pendingDelays()).containsExactly(800_000L);
        scheduler.fireNext();  // attempt 4 — capped at max
        assertThat(scheduler.pendingDelays()).containsExactly(800_000L);
        scheduler.fireNext();  // attempt 5 — still capped
        assertThat(scheduler.pendingDelays()).containsExactly(800_000L);

        assertThat(attempts.get()).isEqualTo(5);
        assertThat(failures.get()).isZero();
    }

    @Test
    void shouldFireFailureAfterMaxAttempts() {
        final ReconnectPolicy policy = new ReconnectPolicy(1_000L, 1_000L, 3);
        final Reconnector r = new Reconnector(scheduler, policy,
                attempts::incrementAndGet, failures::incrementAndGet);

        r.sessionDropped();
        scheduler.fireNext();   // attempt 1
        scheduler.fireNext();   // attempt 2
        scheduler.fireNext();   // attempt 3 — fires failure and stops

        assertThat(attempts.get()).isEqualTo(3);
        assertThat(failures.get()).isEqualTo(1);
        assertThat(r.isActive()).isFalse();
        assertThat(scheduler.pendingDelays()).isEmpty();
    }

    @Test
    void shouldStopOnSessionRecovered() {
        final ReconnectPolicy policy = new ReconnectPolicy(1_000L, 1_000L, 0);
        final Reconnector r = new Reconnector(scheduler, policy,
                attempts::incrementAndGet, failures::incrementAndGet);

        r.sessionDropped();
        scheduler.fireNext();   // attempt 1
        scheduler.fireNext();   // attempt 2
        assertThat(scheduler.pendingCount()).isEqualTo(1);  // next attempt pending

        r.sessionRecovered();

        assertThat(r.isActive()).isFalse();
        assertThat(r.attemptsTaken()).isZero();

        // Even if the late task happens to fire (cycle was cancelled),
        // it's a no-op — no new schedule.
        scheduler.fireAll();
        assertThat(attempts.get()).isEqualTo(2);
        assertThat(failures.get()).isZero();
    }

    @Test
    void shouldBeIdempotentOnDuplicateDropped() {
        final ReconnectPolicy policy = new ReconnectPolicy(1_000L, 1_000L, 0);
        final Reconnector r = new Reconnector(scheduler, policy,
                attempts::incrementAndGet, failures::incrementAndGet);

        r.sessionDropped();
        r.sessionDropped();
        r.sessionDropped();

        // Only one cycle started.
        assertThat(scheduler.pendingCount()).isEqualTo(1);
    }

    @Test
    void shouldResetAfterRecoverAndAcceptNewCycle() {
        final ReconnectPolicy policy = new ReconnectPolicy(100L, 800L, 0);
        final Reconnector r = new Reconnector(scheduler, policy,
                attempts::incrementAndGet, failures::incrementAndGet);

        r.sessionDropped();
        scheduler.fireNext();  // attempt 1
        scheduler.fireNext();  // attempt 2
        r.sessionRecovered();

        // The DeterministicScheduler keeps a stale leftover task that
        // sessionRecovered cannot remove (the real Scheduler exposes
        // cancellation; this test double doesn't). The Reconnector's
        // stale-task guard makes the leftover a no-op when fired.
        scheduler.clear();
        final int attemptsBefore = attempts.get();

        // Drop again — should restart from initial backoff.
        r.sessionDropped();
        assertThat(scheduler.pendingDelays()).containsExactly(100L);

        scheduler.fireNext();
        assertThat(attempts.get()).isEqualTo(attemptsBefore + 1);
    }

    @Test
    void shouldIgnoreStaleTaskFromAnEarlierCycle() {
        final int[] fired = new int[1];
        final Reconnector r = new Reconnector(scheduler, ReconnectPolicy.defaults(),
                () -> fired[0]++, () -> { });

        // First cycle is recovered before its task fires; a second cycle starts.
        r.sessionDropped();
        r.sessionRecovered();
        r.sessionDropped();
        assertThat(scheduler.pendingCount()).isEqualTo(2);

        // The first cycle's task is stale and must not count as an attempt
        // or schedule a follow-up; the second cycle's task is the live one.
        scheduler.fireNext();
        assertThat(fired[0]).isZero();
        assertThat(scheduler.pendingCount()).isEqualTo(1);

        scheduler.fireNext();
        assertThat(fired[0]).isEqualTo(1);
        assertThat(r.attemptsTaken()).isEqualTo(1);
    }
}

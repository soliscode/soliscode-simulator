/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.ClOrdId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The connector's ClOrdIDs (F-003 R-19, T-0078): 18 digits that never
 * repeat and sort after every ID issued before them, as text and as
 * numbers, within a source, across sources, and when the counter runs
 * out.
 */
final class ClOrdIdSourceTest {

    /** 2026-10-23T12:00:00Z. */
    private static final long NOW_MILLIS = 1_792_756_800_000L;

    @Test
    void shouldIssueEighteenDigitsInOrder() {
        final ClOrdIdSource source = new ClOrdIdSource(() -> NOW_MILLIS, new AtomicLong());

        final List<ClOrdId> ids = List.of(source.next(), source.next(), source.next());

        assertThat(ids).extracting(ClOrdId::value).allMatch(v -> v.matches("[0-9]{18}"));
        assertThat(ids.get(0).value())
                .isEqualTo(String.format("%012d%06d", NOW_MILLIS - ClOrdIdSource.BASE_EPOCH_MILLIS, 1));
        assertInOrder(ids);
    }

    @Test
    void shouldSortASourceMadeLaterAfterOneMadeEarlierInTheSameMillisecond() {
        // As a connector made again for the same agent at once: the clock has not moved on.
        final AtomicLong last = new AtomicLong();
        final ClOrdIdSource first = new ClOrdIdSource(() -> NOW_MILLIS, last);
        final List<ClOrdId> ids = new ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            ids.add(first.next());
        }
        final ClOrdIdSource second = new ClOrdIdSource(() -> NOW_MILLIS, last);
        ids.add(second.next());

        assertInOrder(ids);
    }

    @Test
    void shouldSortAfterEarlierIdsWhenTheClockGoesBack() {
        final long[] clock = {NOW_MILLIS};
        final AtomicLong last = new AtomicLong();
        final ClOrdId before = new ClOrdIdSource(() -> clock[0], last).next();
        clock[0] -= 60_000L;

        final ClOrdId after = new ClOrdIdSource(() -> clock[0], last).next();

        assertInOrder(List.of(before, after));
    }

    @Test
    void shouldTakeANewBaseWhenTheCounterRunsOut() {
        final ClOrdIdSource source = new ClOrdIdSource(() -> NOW_MILLIS, new AtomicLong());
        ClOrdId lastOfBase = null;
        for (long i = 0; i < ClOrdIdSource.MAX_COUNTER; i++) {
            lastOfBase = source.next();
        }
        assertThat(lastOfBase).isNotNull();
        assertThat(lastOfBase.value()).endsWith("999999");

        final ClOrdId next = source.next();

        assertThat(next.value()).endsWith("000001");
        assertInOrder(List.of(lastOfBase, next));
    }

    @Test
    void shouldNeverRepeatAcrossThreads() throws InterruptedException {
        final ClOrdIdSource source = new ClOrdIdSource(() -> NOW_MILLIS, new AtomicLong());
        final Set<ClOrdId> seen = ConcurrentHashMap.newKeySet();
        final List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            threads.add(new Thread(() -> {
                for (int i = 0; i < 10_000; i++) {
                    seen.add(source.next());
                }
            }));
        }
        threads.forEach(Thread::start);
        for (final Thread thread : threads) {
            thread.join();
        }

        assertThat(seen).hasSize(40_000);
    }

    @Test
    void shouldRefuseAClockOutsideTheYearsItCanEncode() {
        assertThatThrownBy(() -> new ClOrdIdSource(() -> ClOrdIdSource.BASE_EPOCH_MILLIS - 1L, new AtomicLong()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("2020 to 2051");
    }

    /** Every ID sorts after the one before it, as text and as a number, and none repeats. */
    private static void assertInOrder(final List<ClOrdId> ids) {
        final Set<String> distinct = new HashSet<>();
        for (int i = 0; i < ids.size(); i++) {
            final String value = ids.get(i).value();
            assertThat(distinct.add(value)).as("repeated: %s", value).isTrue();
            if (i > 0) {
                final String before = ids.get(i - 1).value();
                assertThat(value).as("as text").isGreaterThan(before);
                assertThat(Long.parseLong(value)).as("as a number").isGreaterThan(Long.parseLong(before));
            }
        }
    }
}

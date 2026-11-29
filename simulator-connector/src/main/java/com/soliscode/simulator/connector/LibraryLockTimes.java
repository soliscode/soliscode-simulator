/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * How the Artio library locks are used (T-0062): how long the poll threads
 * wait for them and hold them, and over how many inbound fragments, and how
 * long sends wait for them and hold them, summed over every library. Every
 * poll and every send takes its library's lock, so these say how much of the
 * connector's time is spent queueing for one. Counted by {@link ArtioConnectorBootstrap}
 * and its {@link ArtioSessionSender}s; read with {@link #snapshot}.
 */
public final class LibraryLockTimes {

    private final LongAdder polls = new LongAdder();
    private final LongAdder busyPolls = new LongAdder();
    private final LongAdder pollFragments = new LongAdder();
    private final LongAdder pollWaitNanos = new LongAdder();
    private final LongAdder busyPollHeldNanos = new LongAdder();
    private final AtomicLong longestPollHeldNanos = new AtomicLong();
    private final LongAdder sends = new LongAdder();
    private final LongAdder sendWaitNanos = new LongAdder();
    private final LongAdder sendHeldNanos = new LongAdder();
    private final AtomicLong longestSendWaitNanos = new AtomicLong();

    /** Counters at zero. */
    public LibraryLockTimes() {
        // Every counter starts at zero.
    }

    /** One poll: how long it waited for the lock, how long it held it, and how many fragments it read. */
    void poll(final long waitNanos, final long heldNanos, final int fragments) {
        polls.increment();
        pollWaitNanos.add(waitNanos);
        if (fragments > 0) {
            busyPolls.increment();
            pollFragments.add(fragments);
            busyPollHeldNanos.add(heldNanos);
            longestPollHeldNanos.accumulateAndGet(heldNanos, Math::max);
        }
    }

    /** One send: how long it waited for the lock and how long it held it. */
    void send(final long waitNanos, final long heldNanos) {
        sends.increment();
        sendWaitNanos.add(waitNanos);
        sendHeldNanos.add(heldNanos);
        longestSendWaitNanos.accumulateAndGet(waitNanos, Math::max);
    }

    /**
     * The totals so far.
     *
     * @return each counter's value now
     */
    public Snapshot snapshot() {
        return new Snapshot(polls.sum(), busyPolls.sum(), pollFragments.sum(), pollWaitNanos.sum(),
                busyPollHeldNanos.sum(), longestPollHeldNanos.get(), sends.sum(), sendWaitNanos.sum(),
                sendHeldNanos.sum(), longestSendWaitNanos.get());
    }

    /**
     * Totals since the bootstrap started.
     *
     * @param polls                every poll, whether or not it read anything
     * @param busyPolls            polls that read at least one fragment
     * @param pollFragments        inbound fragments read
     * @param pollWaitNanos        time the poll thread waited for the lock
     * @param busyPollHeldNanos    time the lock was held by polls that read something
     * @param longestPollHeldNanos the longest one poll held the lock
     * @param sends                messages sent by agents' connectors
     * @param sendWaitNanos        time sends waited for the lock
     * @param sendHeldNanos        time sends held the lock: encoding and handing the message to Artio
     * @param longestSendWaitNanos the longest one send waited for the lock
     */
    public record Snapshot(long polls, long busyPolls, long pollFragments, long pollWaitNanos,
                           long busyPollHeldNanos, long longestPollHeldNanos, long sends, long sendWaitNanos,
                           long sendHeldNanos, long longestSendWaitNanos) {
    }
}

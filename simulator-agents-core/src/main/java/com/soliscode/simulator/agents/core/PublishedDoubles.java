/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.concurrent.atomic.AtomicLongArray;

/**
 * A fixed number of {@code double}s that an agent's handlers write and
 * any thread may read (T-0155): each is written with release and read
 * with acquire, so a reader sees it as the handlers last wrote it. Only
 * the handlers write, one event at a time, so nothing here needs to be
 * a read-modify-write.
 */
final class PublishedDoubles {

    private final AtomicLongArray bits;

    PublishedDoubles(final int count, final double initial) {
        this.bits = new AtomicLongArray(count);
        final long initialBits = Double.doubleToRawLongBits(initial);
        for (int i = 0; i < count; i++) {
            bits.set(i, initialBits);
        }
    }

    double get(final int index) {
        return Double.longBitsToDouble(bits.getAcquire(index));
    }

    void set(final int index, final double value) {
        bits.setRelease(index, Double.doubleToRawLongBits(value));
    }
}

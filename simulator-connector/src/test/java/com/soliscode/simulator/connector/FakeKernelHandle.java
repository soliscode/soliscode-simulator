/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import com.soliscode.simulator.agent.api.KernelHandle;

/**
 * Fixed-time {@link KernelHandle} used by connector unit tests. The
 * scheduler-wakeup hook is not exercised by the connector and throws
 * if called.
 */
final class FakeKernelHandle implements KernelHandle {

    private long currentTime;

    FakeKernelHandle(final long initialTime) {
        this.currentTime = initialTime;
    }

    @Override
    public long currentTime() {
        return currentTime;
    }

    @Override
    public void scheduleWakeup(final long delayNanos, final String reasonTag) {
        throw new UnsupportedOperationException("scheduleWakeup not used by connector tests");
    }

    void setCurrentTime(final long t) {
        this.currentTime = t;
    }
}

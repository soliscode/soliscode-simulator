/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.List;

import com.soliscode.simulator.agent.api.KernelHandle;

/** {@link KernelHandle} for agent unit tests: a settable clock, and a record of the wakeups asked for. */
final class FakeKernel implements KernelHandle {

    private final List<Long> wakeupDelays = new ArrayList<>();
    private final List<String> wakeupTags = new ArrayList<>();
    private long now;

    @Override
    public long currentTime() {
        return now;
    }

    @Override
    public void scheduleWakeup(final long delayNanos, final String reasonTag) {
        wakeupDelays.add(delayNanos);
        wakeupTags.add(reasonTag);
    }

    void advanceSeconds(final double seconds) {
        now += Math.round(seconds * 1_000_000_000.0);
    }

    List<Long> wakeupDelays() {
        return List.copyOf(wakeupDelays);
    }

    /** The tags of the wakeups asked for, in order. */
    List<String> wakeupTags() {
        return List.copyOf(wakeupTags);
    }
}

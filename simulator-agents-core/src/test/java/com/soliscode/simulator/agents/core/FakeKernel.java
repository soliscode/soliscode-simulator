package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.List;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.KernelHandle;

/** {@link KernelHandle} for agent unit tests: a settable clock, and a record of the wakeups asked for. */
final class FakeKernel implements KernelHandle {

    private final List<Long> wakeupDelays = new ArrayList<>();
    private long now;

    @Override
    public long currentTime() {
        return now;
    }

    @Override
    public void scheduleWakeup(final AgentId target, final long delayNanos, final String reasonTag) {
        wakeupDelays.add(delayNanos);
    }

    List<Long> wakeupDelays() {
        return List.copyOf(wakeupDelays);
    }
}

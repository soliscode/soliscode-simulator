package com.soliscode.simulator.agents.core;

import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.WakeupContext;

/**
 * Walking-skeleton {@link NoiseAgent} stub.
 *
 * <p>Self-schedules its next wakeup at exponentially-distributed
 * inter-arrival times (Poisson arrival process) and counts the number
 * of wakeups it has processed. Used by the v1 smoke test to demonstrate
 * the agent execution loop on the FJP with a synthetic event source.
 *
 * <p>The full {@code NoiseAgent} contract from ADR-005 — random-direction
 * order submission, fixed size, integration with the {@code
 * MarketConnector} — lands in a later session when {@code
 * simulator-connector} is implemented.
 */
public final class NoiseAgent extends Agent {

    private final Random rng;
    private final double arrivalRateHz;
    private final long stopAfterWakeups;
    private final AtomicLong wakeupCount = new AtomicLong();

    public NoiseAgent(final AgentId idArg,
                      final Random rngArg,
                      final double arrivalRateHzArg,
                      final long stopAfterWakeupsArg) {
        super(idArg);
        this.rng = rngArg;
        this.arrivalRateHz = arrivalRateHzArg;
        this.stopAfterWakeups = stopAfterWakeupsArg;
    }

    /** Counter for the smoke test to verify the loop executed. */
    public long wakeupCount() {
        return wakeupCount.get();
    }

    @Override
    public void onStart(final StartContext ctx) {
        // Kick off the wakeup chain with the first scheduled tick.
        scheduleNext();
    }

    @Override
    public void onWakeup(final WakeupContext ctx) {
        final long count = wakeupCount.incrementAndGet();
        if (count < stopAfterWakeups) {
            scheduleNext();
        }
        // In a real NoiseAgent we'd submit a market order here; the v1
        // stub just counts wakeups so the smoke test can assert the
        // execution loop fired.
    }

    private void scheduleNext() {
        final double seconds = sampleExponential();
        final long delayNanos = Math.max(1L, (long) (seconds * 1_000_000_000L));
        kernel().scheduleWakeup(id(), delayNanos, "next");
    }

    private double sampleExponential() {
        // Inverse-CDF sampling. Standard Poisson inter-arrival.
        final double u = 1.0 - rng.nextDouble();
        return -Math.log(u) / arrivalRateHz;
    }
}

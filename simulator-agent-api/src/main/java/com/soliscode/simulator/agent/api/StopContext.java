package com.soliscode.simulator.agent.api;

import org.jspecify.annotations.Nullable;

/** Context passed to {@link Agent#onStop}. */
public record StopContext(KernelHandle kernel, @Nullable String reason) {
    public static StopContext fromEvent(final KernelHandle kernel, final StopEvent e) {
        return new StopContext(kernel, e.reason());
    }
}

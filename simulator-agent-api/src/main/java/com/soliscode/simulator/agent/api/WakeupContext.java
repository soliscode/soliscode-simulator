package com.soliscode.simulator.agent.api;

/** Context passed to {@link Agent#onWakeup}. */
public record WakeupContext(KernelHandle kernel, long simulatedTime, String reasonTag) {
    public static WakeupContext fromEvent(final KernelHandle kernel, final WakeupEvent e) {
        return new WakeupContext(kernel, e.deliveredAt(), e.reasonTag());
    }
}

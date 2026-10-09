package com.soliscode.simulator.app;

/** A request, from any thread, that a run end at its next step. Once made it stays made. */
public final class StopSignal {

    private volatile boolean requested;

    public void request() {
        requested = true;
    }

    public boolean isRequested() {
        return requested;
    }
}

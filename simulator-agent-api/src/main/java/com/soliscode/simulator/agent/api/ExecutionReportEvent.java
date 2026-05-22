package com.soliscode.simulator.agent.api;

import org.jspecify.annotations.Nullable;

/**
 * Execution report from the market. Must-deliver — losing a fill
 * desyncs the agent's position view.
 *
 * <p>v1 carries only the bare minimum fields; full FIX ExecutionReport
 * mapping arrives with the F-003 connector.
 */
public record ExecutionReportEvent(long deliveredAt, String clOrdId, @Nullable String detail)
        implements Event {
    @Override
    public boolean isMustDeliver() {
        return true;
    }
}

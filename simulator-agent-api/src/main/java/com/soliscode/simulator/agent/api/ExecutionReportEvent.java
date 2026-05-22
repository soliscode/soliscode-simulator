package com.soliscode.simulator.agent.api;

import org.jspecify.annotations.Nullable;

/**
 * Execution report from the market. Must-deliver — losing a fill
 * desyncs the agent's position view.
 *
 * <p>Field set matches the FIX 4.4 {@code ExecutionReport} (35=8) subset
 * the market under test produces. Prices are long-valued ticks; quantities
 * are absolute share counts. {@code lastQty} and {@code lastPriceTicks}
 * are 0 for non-fill report types (e.g., {@link ExecType#NEW}, {@link
 * ExecType#CANCELED}).
 *
 * @param deliveredAt    simulated time the event was enqueued
 * @param clOrdId        agent-generated client order id this report relates to
 * @param origClOrdId    for cancels/replaces, the prior {@code ClOrdId}; null otherwise
 * @param instrument     instrument id
 * @param side           order side
 * @param execType       FIX tag-150
 * @param leavesQty      remaining unfilled quantity (FIX tag-151)
 * @param cumQty         cumulative filled quantity (FIX tag-14)
 * @param lastQty        last-fill quantity (FIX tag-32); 0 for non-fill reports
 * @param lastPriceTicks last-fill price in ticks (FIX tag-31); 0 for non-fill reports
 * @param text           optional FIX tag-58 free-form text
 */
public record ExecutionReportEvent(
        long deliveredAt,
        ClOrdId clOrdId,
        @Nullable ClOrdId origClOrdId,
        String instrument,
        Side side,
        ExecType execType,
        long leavesQty,
        long cumQty,
        long lastQty,
        long lastPriceTicks,
        @Nullable String text
) implements Event {

    @Override
    public boolean isMustDeliver() {
        return true;
    }
}

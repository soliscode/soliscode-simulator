/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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
 * @param previouslyQuoted whether {@code OrdType} (40) was {@code D}, Previously Quoted: an RFQ trade or a
 *                       refused acceptance (T-0087, F-003 R-23)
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
        @Nullable String text,
        boolean previouslyQuoted
) implements Event {

    /**
     * An order's report: not {@link #previouslyQuoted()}.
     *
     * @param deliveredAtArg    simulated time the event was enqueued
     * @param clOrdIdArg        the client order id this report relates to
     * @param origClOrdIdArg    for cancels and replaces, the prior {@code ClOrdId}; null otherwise
     * @param instrumentArg     instrument id
     * @param sideArg           order side
     * @param execTypeArg       FIX tag 150
     * @param leavesQtyArg      remaining unfilled quantity (FIX tag 151)
     * @param cumQtyArg         cumulative filled quantity (FIX tag 14)
     * @param lastQtyArg        last-fill quantity (FIX tag 32); 0 for non-fill reports
     * @param lastPriceTicksArg last-fill price in ticks (FIX tag 31); 0 for non-fill reports
     * @param textArg           optional FIX tag-58 free-form text
     */
    public ExecutionReportEvent(final long deliveredAtArg, final ClOrdId clOrdIdArg,
                                final @Nullable ClOrdId origClOrdIdArg, final String instrumentArg,
                                final Side sideArg, final ExecType execTypeArg, final long leavesQtyArg,
                                final long cumQtyArg, final long lastQtyArg, final long lastPriceTicksArg,
                                final @Nullable String textArg) {
        this(deliveredAtArg, clOrdIdArg, origClOrdIdArg, instrumentArg, sideArg, execTypeArg, leavesQtyArg,
                cumQtyArg, lastQtyArg, lastPriceTicksArg, textArg, false);
    }

    @Override
    public boolean isMustDeliver() {
        return true;
    }
}

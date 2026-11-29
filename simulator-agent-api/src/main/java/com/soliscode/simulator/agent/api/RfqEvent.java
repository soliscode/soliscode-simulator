/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

/**
 * What the market says about RFQ, as FIX 4.4's quote messages carry it
 * (T-0087, F-003 R-23): an invitation to quote, a quote shown, the
 * status of a quote or a request, a request refused, a dealer told an
 * outcome. Each reaches the agent through {@link Agent#onRfq}, and each
 * is must-deliver. RFQ fills are {@link ExecutionReportEvent}s, marked
 * {@link ExecutionReportEvent#previouslyQuoted()}.
 */
public sealed interface RfqEvent extends Event
        permits QuoteRequestEvent, QuoteEvent, QuoteStatusEvent, QuoteRequestRejectEvent, QuoteResponseEvent {

    /** A price the market did not send. */
    long NO_PRICE = Long.MIN_VALUE;

    /** An invitation without {@code ExpireTime}: no window (T-0129, F-003 R-31). */
    long NO_WINDOW = -1L;

    @Override
    default boolean isMustDeliver() {
        return true;
    }
}

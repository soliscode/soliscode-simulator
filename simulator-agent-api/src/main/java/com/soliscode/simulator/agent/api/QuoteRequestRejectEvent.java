/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * The market's refusal of a request for quotes, a FIX {@code
 * QuoteRequestReject} (35=AG) (T-0087). A refusal of a list's lines, or
 * of the whole list, names each line's instrument (T-0119, F-003 R-26).
 *
 * @param deliveredAt simulated time the event was enqueued
 * @param request     the requester's id of the request
 * @param instruments the instruments its {@code NoRelatedSym} entries name, in order; perhaps none
 * @param reason      {@code QuoteRequestRejectReason} (658), 0 if absent
 * @param text        tag 58, if sent
 */
public record QuoteRequestRejectEvent(
        long deliveredAt,
        QuoteReqId request,
        List<String> instruments,
        int reason,
        @Nullable String text
) implements RfqEvent {

    /**
     * Checks the request's id is present, and copies the instruments.
     *
     * @param deliveredAt simulated time the event was enqueued
     * @param request     the requester's id of the request
     * @param instruments the instruments its {@code NoRelatedSym} entries name, in order; perhaps none
     * @param reason      {@code QuoteRequestRejectReason} (658), 0 if absent
     * @param text        tag 58, if sent
     */
    public QuoteRequestRejectEvent {
        Objects.requireNonNull(request, "request");
        instruments = List.copyOf(instruments);
    }

    /**
     * A refusal naming one instrument, or none (T-0087's fields).
     *
     * @param deliveredAtArg simulated time the event was enqueued
     * @param requestArg     the requester's id of the request
     * @param instrumentArg  the instrument named, or null if none
     * @param reasonArg      {@code QuoteRequestRejectReason} (658), 0 if absent
     * @param textArg        tag 58, if sent
     */
    public QuoteRequestRejectEvent(final long deliveredAtArg, final QuoteReqId requestArg,
                                   final @Nullable String instrumentArg, final int reasonArg,
                                   final @Nullable String textArg) {
        this(deliveredAtArg, requestArg, instrumentArg == null ? List.of() : List.of(instrumentArg), reasonArg,
                textArg);
    }

    /**
     * The first instrument named, if any.
     *
     * @return the first of {@link #instruments()}, or null if it is empty
     */
    public @Nullable String instrument() {
        return instruments.isEmpty() ? null : instruments.get(0);
    }
}

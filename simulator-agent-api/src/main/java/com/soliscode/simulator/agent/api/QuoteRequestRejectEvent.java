package com.soliscode.simulator.agent.api;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * The market's refusal of a request for quotes, a FIX {@code
 * QuoteRequestReject} (35=AG) (T-0087).
 *
 * @param deliveredAt simulated time the event was enqueued
 * @param request     the requester's id of the request
 * @param instrument  the instrument's symbol, if sent
 * @param reason      {@code QuoteRequestRejectReason} (658), 0 if absent
 * @param text        tag 58, if sent
 */
public record QuoteRequestRejectEvent(
        long deliveredAt,
        QuoteReqId request,
        @Nullable String instrument,
        int reason,
        @Nullable String text
) implements RfqEvent {

    public QuoteRequestRejectEvent {
        Objects.requireNonNull(request, "request");
    }
}

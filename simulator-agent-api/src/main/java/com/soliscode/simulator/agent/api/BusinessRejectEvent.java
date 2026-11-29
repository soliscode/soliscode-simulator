/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * The market's refusal of one of the agent's messages at the business
 * level, a FIX {@code BusinessMessageReject} (35=j) (T-0087). The market
 * project's venue sends one for an RFQ message the session's role does
 * not allow, or that names an id it does not know. Must-deliver.
 *
 * @param deliveredAt simulated time the event was enqueued
 * @param refMsgType  {@code RefMsgType} (372), the type of the message refused
 * @param refId       {@code BusinessRejectRefID} (379), the refused message's id, if sent
 * @param reason      {@code BusinessRejectReason} (380)
 * @param text        tag 58, if sent
 */
public record BusinessRejectEvent(
        long deliveredAt,
        String refMsgType,
        @Nullable String refId,
        int reason,
        @Nullable String text
) implements Event {

    /**
     * Checks the refused message's type is present.
     *
     * @param deliveredAt simulated time the event was enqueued
     * @param refMsgType  {@code RefMsgType} (372), the type of the message refused
     * @param refId       {@code BusinessRejectRefID} (379), the refused message's id, if sent
     * @param reason      {@code BusinessRejectReason} (380)
     * @param text        tag 58, if sent
     */
    public BusinessRejectEvent {
        Objects.requireNonNull(refMsgType, "refMsgType");
    }

    @Override
    public boolean isMustDeliver() {
        return true;
    }
}

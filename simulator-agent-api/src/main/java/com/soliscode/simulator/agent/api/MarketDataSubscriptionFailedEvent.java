/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * A market-data subscription the agent asked for is not in effect, and
 * the connector has stopped trying to establish it. Must-deliver — an
 * agent that misses this believes it is subscribed and waits for market
 * data that will never come.
 *
 * <p>The connector treats a subscription as established only once
 * market data has arrived for its instruments. This event is delivered
 * when the market rejects the request, or when no market data has
 * arrived after the connector's configured number of requests. The
 * connector forgets the subscription; the agent may {@link
 * MarketConnector#subscribe subscribe} again.
 *
 * @param deliveredAt simulated time the event was enqueued
 * @param request     the subscription that failed, as the agent
 *                    submitted it
 * @param reason      why the connector gave up
 * @param text        the market's explanation for a reject, if it gave
 *                    one; otherwise a description from the connector
 */
public record MarketDataSubscriptionFailedEvent(
        long deliveredAt,
        MarketDataSubscriptionRequest request,
        Reason reason,
        @Nullable String text
) implements Event {

    /**
     * Checks the request and the reason are present.
     *
     * @param deliveredAt simulated time the event was enqueued
     * @param request     the subscription that failed, as the agent submitted it
     * @param reason      why the connector gave up
     * @param text        the market's explanation for a reject, if it gave one; otherwise a description from the
     *   connector
     */
    public MarketDataSubscriptionFailedEvent {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(reason, "reason");
    }

    @Override
    public boolean isMustDeliver() {
        return true;
    }

    /** Why a subscription was abandoned. */
    public enum Reason {
        /** The market answered with a {@code MarketDataRequestReject} (35=Y). */
        REJECTED,
        /** No market data arrived for the subscription after every request the connector is allowed. */
        NO_MARKET_DATA
    }
}

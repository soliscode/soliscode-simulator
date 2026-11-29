/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.Objects;

import com.soliscode.simulator.agent.api.OrderType;

/**
 * How an agent acts on the market's trading phases (T-0088), which it
 * learns from {@code TradingStatusEvent}s for the instruments it trades.
 * An agent that is not aware acts as if every instrument always traded
 * continuously, as agents did before.
 *
 * <p>An aware agent:
 * <ul>
 *   <li>trades as before while an instrument trades continuously in the
 *       regular session; in extended hours, pre-market or after-hours, a
 *       taker acts at an arrival only with probability {@code
 *       extendedHoursActivity}, and a maker quotes as before;</li>
 *   <li>in a call, takes no liquidity: a value or momentum trader
 *       sends, at an arrival on which it would have traded and with
 *       probability {@code callOrderProbability}, an order for the
 *       auction instead, on the open or on the close, of {@code
 *       callOrderType}, and none in a call that reopens the instrument
 *       after a halt; a noise trader sends nothing; a maker keeps
 *       quoting, around the last trade, so that its quotes rest for the
 *       auction without drifting;</li>
 *   <li>while an instrument is halted, sends nothing for it but a
 *       maker's cancels of its quotes; while it is closed, nothing at
 *       all, since a closed instrument takes no order or cancel and the
 *       venue ends day orders at its close.</li>
 * </ul>
 * A call is the closing call if the market says so ({@code
 * TradingSessionSubID} 4) or, if it does not say, if the instrument has
 * traded continuously in the regular session since it was last closed;
 * otherwise it is the opening call.
 *
 * @param aware                whether the agent acts on the phases
 * @param callOrderProbability for a taker, the chance at an arrival in a
 *                             call of sending an auction order, from 0 to 1
 * @param callOrderType        {@code LIMIT}, priced at the best opposite
 *                             quote or the last trade, or {@code MARKET}
 * @param extendedHoursActivity for a taker, the chance at an arrival in
 *                             extended hours of acting at all, from 0 to 1
 */
public record PhaseBehaviour(boolean aware, double callOrderProbability, OrderType callOrderType,
                             double extendedHoursActivity) {

    /** Not aware: every instrument is taken to trade continuously, always. */
    public static final PhaseBehaviour UNAWARE = new PhaseBehaviour(false, 0.0, OrderType.LIMIT, 1.0);

    /**
     * Checks the behaviour's settings.
     *
     * @param aware                 whether the agent acts on the phases
     * @param callOrderProbability  the chance of an auction order at an arrival in a call, from 0 to 1
     * @param callOrderType         {@code LIMIT} or {@code MARKET}
     * @param extendedHoursActivity the chance of acting at an arrival in extended hours, from 0 to 1
     * @throws IllegalArgumentException if a chance is outside 0 to 1 or the order type is neither
     */
    public PhaseBehaviour {
        Objects.requireNonNull(callOrderType, "callOrderType");
        if (!(callOrderProbability >= 0.0 && callOrderProbability <= 1.0)) {
            throw new IllegalArgumentException("callOrderProbability must be from 0 to 1, was: "
                    + callOrderProbability);
        }
        if (!(extendedHoursActivity >= 0.0 && extendedHoursActivity <= 1.0)) {
            throw new IllegalArgumentException("extendedHoursActivity must be from 0 to 1, was: "
                    + extendedHoursActivity);
        }
        if (callOrderType != OrderType.LIMIT && callOrderType != OrderType.MARKET) {
            throw new IllegalArgumentException("callOrderType must be LIMIT or MARKET, was: " + callOrderType);
        }
    }
}

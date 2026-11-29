/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.List;
import java.util.Objects;
import java.util.Random;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.agent.api.TradingStatusEvent.Phase;

/**
 * Behavioural base for agents that act at moments of their own
 * choosing and trade against liquidity others have posted (ADR-005).
 * It adds these helpers to {@link TradingAgent} and no required state:
 *
 * <ul>
 *   <li>an arrival process — the agent wakes at exponentially
 *       distributed intervals, a Poisson process at a configured rate;
 *       and</li>
 *   <li>one-sided order construction — an order priced to trade at
 *       once against the best opposite quote; and</li>
 *   <li>a position-limit check that counts orders still in flight.</li>
 * </ul>
 *
 * <p>One arrival process drives all of an agent's instruments: on each
 * wakeup the agent considers every instrument it trades.
 */
public abstract class LiquidityTakerAgent extends TradingAgent {

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;
    private static final String ARRIVAL_TAG = "arrival";

    private final Random rng;
    private final double arrivalRateHz;

    /**
     * Creates the agent; its first arrival is for the kind to schedule.
     *
     * @param idArg            the agent's identity
     * @param connectorArg     the agent's connection to the market
     * @param instrumentsArg   the instruments the agent trades, by index
     * @param rngArg           source of randomness for the arrival
     *                         process and any random choices the kind makes
     * @param arrivalRateHzArg mean wakeups per simulated second; must
     *                         be positive
     * @throws IllegalArgumentException if {@code arrivalRateHzArg} is not positive
     */
    protected LiquidityTakerAgent(final AgentId idArg,
                                  final MarketConnector connectorArg,
                                  final List<String> instrumentsArg,
                                  final Random rngArg,
                                  final double arrivalRateHzArg) {
        super(idArg, connectorArg, instrumentsArg);
        this.rng = Objects.requireNonNull(rngArg, "rng");
        if (arrivalRateHzArg <= 0.0) {
            throw new IllegalArgumentException("arrivalRateHz must be positive, was: " + arrivalRateHzArg);
        }
        this.arrivalRateHz = arrivalRateHzArg;
    }

    /**
     * The agent's own source of randomness, for the kind's random choices.
     *
     * @return the random source the agent was built with
     */
    protected final Random rng() {
        return rng;
    }

    /** Schedule the agent's next wakeup after an exponentially distributed delay. */
    protected final void scheduleNextArrival() {
        final double seconds = -Math.log(1.0 - rng.nextDouble()) / arrivalRateHz;
        final long delayNanos = Math.max(1L, (long) (seconds * NANOS_PER_SECOND));
        kernel().scheduleWakeup(delayNanos, ARRIVAL_TAG);
    }

    /**
     * Whether one more order of {@code quantity} on {@code side} keeps
     * the agent inside a position limit. Orders already sent that have
     * not reported yet count: several arrivals can pass before the
     * first fill comes back. An order that leaves the agent no further
     * out than it is now is always allowed, so a position over the
     * limit can be worked back.
     *
     * @param instrument  the instrument's index
     * @param side        the order's side
     * @param quantity    the order's quantity
     * @param maxPosition the limit on the size of the position
     * @return whether the order may be sent
     */
    protected final boolean withinPositionLimit(final int instrument,
                                                final Side side,
                                                final long quantity,
                                                final long maxPosition) {
        final long direction = PositionBook.isBuy(side) ? 1L : -1L;
        final long position = position(instrument);
        final long projected = position + direction * (workingQuantity(instrument, side) + quantity);
        return Math.abs(projected) <= maxPosition || Math.abs(projected) < Math.abs(position);
    }

    /**
     * Trade at once against the best opposite quote: an
     * immediate-or-cancel limit order at the best ask for a buy, the
     * best bid for a sell. Whatever does not trade at that price is
     * cancelled by the market, so nothing is left resting.
     *
     * <p>An agent aware of the trading phases (T-0088) does so only
     * while the instrument trades continuously, and in extended hours
     * only at some arrivals ({@link #actsInContinuousTrading}). In a call
     * it may send an order for the auction instead, on the open or the
     * close; halted or closed, it sends nothing.
     *
     * @param instrument the instrument's index
     * @param side       the side to take on
     * @param quantity   the quantity to take
     * @return the order, or {@code null} if there is no opposite quote,
     *         the phase takes none, or the connector did not send
     */
    protected final @Nullable OpenOrder take(final int instrument, final Side side, final long quantity) {
        final Phase phase = phase(instrument);
        if (phase == Phase.CALL) {
            return auctionOrder(instrument, side, quantity);
        }
        if (!actsInContinuousTrading(instrument)) {
            return null;
        }
        final long price = PositionBook.isBuy(side) ? bestAsk(instrument) : bestBid(instrument);
        if (price == NO_PRICE) {
            return null;
        }
        return submit(instrument, side, OrderType.LIMIT, TimeInForce.IMMEDIATE_OR_CANCEL, quantity, price);
    }

    /**
     * Whether a taker acts at this arrival in the instrument's phase: in
     * the regular session always, in extended hours with the probability
     * {@link PhaseBehaviour#extendedHoursActivity()} gives, and otherwise
     * not. Draws from the agent's random source only in extended hours.
     *
     * @param instrument the instrument's index
     * @return whether the taker acts at this arrival
     */
    protected final boolean actsInContinuousTrading(final int instrument) {
        if (!phaseKnown(instrument)) {
            return false;
        }
        return switch (phase(instrument)) {
            case TRADING -> true;
            case EXTENDED -> rng.nextDouble() < phaseBehaviour().extendedHoursActivity();
            default -> false;
        };
    }

    /**
     * In a call, with the probability {@link PhaseBehaviour} gives, an
     * order for the auction: on the open in the opening call, on the
     * close in the closing call (FIX 4.4's TimeInForce 2 and 7); a limit
     * order at the best opposite quote, or the last trade, or a market
     * order. One at a time for an instrument: none while one is working.
     * None in a call that reopens the instrument after a halt.
     */
    private @Nullable OpenOrder auctionOrder(final int instrument, final Side side, final long quantity) {
        final PhaseBehaviour behaviour = phaseBehaviour();
        // FIX 4.4 has no TimeInForce for a cross that reopens an instrument after a halt: wait for trading.
        if (inReopeningCall(instrument)) {
            return null;
        }
        if (workingQuantity(instrument, Side.BUY) > 0L || workingQuantity(instrument, Side.SELL) > 0L
                || rng.nextDouble() >= behaviour.callOrderProbability()) {
            return null;
        }
        final TimeInForce tif = inClosingCall(instrument) ? TimeInForce.AT_THE_CLOSE : TimeInForce.AT_THE_OPENING;
        if (behaviour.callOrderType() == OrderType.MARKET) {
            return submit(instrument, side, OrderType.MARKET, tif, quantity, 0L);
        }
        long price = PositionBook.isBuy(side) ? bestAsk(instrument) : bestBid(instrument);
        if (price == NO_PRICE) {
            price = lastTradePrice(instrument);
        }
        return price == NO_PRICE ? null : submit(instrument, side, OrderType.LIMIT, tif, quantity, price);
    }
}

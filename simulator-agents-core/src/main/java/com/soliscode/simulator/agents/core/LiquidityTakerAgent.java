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
     * @param rngArg           source of randomness for the arrival
     *                         process and any random choices the kind makes
     * @param arrivalRateHzArg mean wakeups per simulated second; must
     *                         be positive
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

    protected final Random rng() {
        return rng;
    }

    /** Schedule the agent's next wakeup after an exponentially distributed delay. */
    protected final void scheduleNextArrival() {
        final double seconds = -Math.log(1.0 - rng.nextDouble()) / arrivalRateHz;
        final long delayNanos = Math.max(1L, (long) (seconds * NANOS_PER_SECOND));
        kernel().scheduleWakeup(id(), delayNanos, ARRIVAL_TAG);
    }

    /**
     * Whether one more order of {@code quantity} on {@code side} keeps
     * the agent inside a position limit. Orders already sent that have
     * not reported yet count: several arrivals can pass before the
     * first fill comes back. An order that leaves the agent no further
     * out than it is now is always allowed, so a position over the
     * limit can be worked back.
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
     * @return the order, or {@code null} if there is no opposite quote
     *         or the connector did not send
     */
    protected final @Nullable OpenOrder take(final int instrument, final Side side, final long quantity) {
        final long price = PositionBook.isBuy(side) ? bestAsk(instrument) : bestBid(instrument);
        if (price == NO_PRICE) {
            return null;
        }
        return submit(instrument, side, OrderType.LIMIT, TimeInForce.IMMEDIATE_OR_CANCEL, quantity, price);
    }
}

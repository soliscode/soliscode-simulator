package com.soliscode.simulator.agents.core;

import java.util.List;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;

/**
 * Behavioural base for agents that post resting liquidity on both
 * sides of the market (ADR-005). It adds to {@link TradingAgent}:
 *
 * <ul>
 *   <li>two-sided quote management — one bid and one ask order per
 *       instrument, moved to a target price and size with the fewest
 *       messages: a new order when there is none, a replace when the
 *       target changed, a cancel when a side should not be quoted; a
 *       quote the market has stranded is given up and replaced with a
 *       fresh one;</li>
 *   <li>a view of the market without the agent's own quotes in it;
 *       and</li>
 *   <li>an inventory skew helper.</li>
 * </ul>
 *
 * <p>Each instrument is quoted independently.
 */
public abstract class LiquidityProviderAgent extends TradingAgent {

    private final @Nullable OpenOrder[] bidQuotes;
    private final @Nullable OpenOrder[] askQuotes;

    protected LiquidityProviderAgent(final AgentId idArg,
                                     final MarketConnector connectorArg,
                                     final List<String> instrumentsArg) {
        super(idArg, connectorArg, instrumentsArg);
        this.bidQuotes = new OpenOrder[instrumentsArg.size()];
        this.askQuotes = new OpenOrder[instrumentsArg.size()];
    }

    /** The bid the agent is managing in the instrument, or {@code null}. */
    public final @Nullable OpenOrder bidQuote(final int instrument) {
        return managed(bidQuotes[instrument]);
    }

    /** The ask the agent is managing in the instrument, or {@code null}. */
    public final @Nullable OpenOrder askQuote(final int instrument) {
        return managed(askQuotes[instrument]);
    }

    private @Nullable OpenOrder managed(final @Nullable OpenOrder held) {
        final OpenOrder order = working(held);
        return order == null || isStranded(order) ? null : order;
    }

    /**
     * Move the agent's quote in one instrument to the given prices and
     * sizes. A side with a size of zero is withdrawn. A side whose
     * order has a cancel or replace in flight is left alone until the
     * market answers; call again then.
     */
    protected final void quote(final int instrument,
                               final long bidPriceTicks,
                               final long bidQuantity,
                               final long askPriceTicks,
                               final long askQuantity) {
        bidQuotes[instrument] = work(instrument, Side.BUY, bidQuotes[instrument], bidPriceTicks, bidQuantity);
        askQuotes[instrument] = work(instrument, Side.SELL, askQuotes[instrument], askPriceTicks, askQuantity);
    }

    /**
     * Best bid in the market that is not entirely the agent's own, or
     * {@link #NO_PRICE}. Every order of the agent's counts as its own,
     * including one it no longer manages because the market stranded it.
     */
    protected final long externalBestBid(final int instrument) {
        for (int level = 0; level < bidLevelCount(instrument); level++) {
            final long price = bidPrice(instrument, level);
            if (bidSize(instrument, level) > workingQuantityAt(instrument, Side.BUY, price)) {
                return price;
            }
        }
        return NO_PRICE;
    }

    /** Best ask in the market that is not entirely the agent's own, or {@link #NO_PRICE}. */
    protected final long externalBestAsk(final int instrument) {
        for (int level = 0; level < askLevelCount(instrument); level++) {
            final long price = askPrice(instrument, level);
            if (askSize(instrument, level) > workingQuantityAt(instrument, Side.SELL, price)) {
                return price;
            }
        }
        return NO_PRICE;
    }

    /**
     * How far to shift quotes against a position, in ticks: positive
     * for a long position, meaning quote lower to sell it down;
     * negative for a short one.
     *
     * @param lotSize      position size that earns one step of skew
     * @param ticksPerLot  ticks of skew per {@code lotSize} of position
     * @param maxSkewTicks cap on the size of the skew
     */
    protected static long inventorySkewTicks(final long position,
                                             final long lotSize,
                                             final long ticksPerLot,
                                             final long maxSkewTicks) {
        final long skew = position * ticksPerLot / lotSize;
        return Math.max(-maxSkewTicks, Math.min(maxSkewTicks, skew));
    }

    /** Forgets a quote that has finished. A subclass that overrides this must call {@code super}. */
    @Override
    protected void onOrderClosed(final OpenOrder order) {
        for (int i = 0; i < bidQuotes.length; i++) {
            if (bidQuotes[i] == order) {
                bidQuotes[i] = null;
            }
            if (askQuotes[i] == order) {
                askQuotes[i] = null;
            }
        }
    }

    private @Nullable OpenOrder work(final int instrument,
                                     final Side side,
                                     final @Nullable OpenOrder held,
                                     final long priceTicks,
                                     final long quantity) {
        // An order that has filled completely is still held until its close is processed.
        // A stranded order cannot be steered at all: leave it be and quote afresh.
        final OpenOrder current = working(held) == null || isStranded(held) ? null : held;
        if (quantity <= 0L || priceTicks == NO_PRICE) {
            if (current != null) {
                cancel(current);
            }
            return current;
        }
        if (current == null) {
            return submit(instrument, side, OrderType.LIMIT, TimeInForce.DAY, quantity, priceTicks);
        }
        if (!current.hasPendingRequest()
                && (current.priceTicks() != priceTicks || current.leavesQty() != quantity)) {
            // A replace restates the total quantity, so add back what has filled.
            replace(current, current.cumQty() + quantity, priceTicks);
        }
        return current;
    }

    private static @Nullable OpenOrder working(final @Nullable OpenOrder order) {
        return order != null && order.leavesQty() > 0L ? order : null;
    }
}

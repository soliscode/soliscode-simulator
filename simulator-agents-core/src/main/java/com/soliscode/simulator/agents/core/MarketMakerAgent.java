package com.soliscode.simulator.agents.core;

import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.WakeupContext;

/**
 * Posts a two-sided quote in each of its instruments and keeps it
 * around the market (ADR-005). The principal liquidity provider.
 *
 * <p>For each instrument, independently:
 *
 * <ol>
 *   <li><b>Fair value</b> is the mid of the best bid and ask that are
 *       not the agent's own; failing that, the last trade; failing
 *       that, the configured reference price. Leaving its own quotes
 *       out matters: a maker that marked to its own skewed quotes
 *       would chase itself.</li>
 *   <li><b>Skew</b> shifts both quotes against the position — lower
 *       when long, to sell it down; higher when short.</li>
 *   <li><b>Quotes</b> go at fair value minus and plus the half spread,
 *       less the skew, kept from crossing anyone else's quote. A side
 *       that would take the position past its limit is withdrawn.</li>
 * </ol>
 *
 * <p>It requotes on every market-data update, on every fill, and on a
 * periodic wakeup, and sends a message only when a quote's target has
 * actually moved.
 */
public class MarketMakerAgent extends LiquidityProviderAgent {

    private static final String REQUOTE_TAG = "requote";

    private final Parameters parameters;
    private long requotes;

    public MarketMakerAgent(final AgentId idArg,
                            final MarketConnector connectorArg,
                            final List<String> instrumentsArg,
                            final Parameters parametersArg) {
        super(idArg, connectorArg, instrumentsArg);
        this.parameters = Objects.requireNonNull(parametersArg, "parameters");
    }

    /** Number of times the agent has recomputed a quote. */
    public final long requotes() {
        return requotes;
    }

    /** The price the agent currently takes as fair for the instrument. */
    public final long fairValue(final int instrument) {
        final long bid = externalBestBid(instrument);
        final long ask = externalBestAsk(instrument);
        if (bid != NO_PRICE && ask != NO_PRICE) {
            return (bid + ask) / 2L;
        }
        final long last = lastTradePrice(instrument);
        return last != NO_PRICE ? last : parameters.referencePriceTicks();
    }

    @Override
    public void onStart(final StartContext ctx) {
        subscribeToInstruments(parameters.marketDataDepth(), true, false);
        requoteAll();
        scheduleRequote();
    }

    @Override
    public void onWakeup(final WakeupContext ctx) {
        requoteAll();
        scheduleRequote();
    }

    @Override
    protected void afterMarketData(final MarketDataEvent e) {
        final int instrument = indexOf(e.instrument());
        if (instrument >= 0) {
            requote(instrument);
        }
    }

    @Override
    protected void onFill(final int instrument,
                          final Side side,
                          final long quantity,
                          final long priceTicks,
                          final @Nullable OpenOrder order) {
        requote(instrument);
    }

    @Override
    protected void afterSessionState(final @Nullable MarketConnectorState state) {
        if (state == MarketConnectorState.READY) {
            requoteAll();
        }
    }

    private void requoteAll() {
        for (int i = 0; i < instrumentCount(); i++) {
            requote(i);
        }
    }

    private void requote(final int instrument) {
        if (connector().state() != MarketConnectorState.READY) {
            return;
        }
        requotes++;
        final long position = position(instrument);
        final long skew = inventorySkewTicks(position, parameters.skewLotSize(),
                parameters.skewTicksPerLot(), parameters.maxSkewTicks());
        final long fair = fairValue(instrument);
        long bid = fair - parameters.halfSpreadTicks() - skew;
        long ask = fair + parameters.halfSpreadTicks() - skew;

        // Provide liquidity, never take it: stay inside everyone else's quotes.
        final long othersAsk = externalBestAsk(instrument);
        if (othersAsk != NO_PRICE) {
            bid = Math.min(bid, othersAsk - 1L);
        }
        final long othersBid = externalBestBid(instrument);
        if (othersBid != NO_PRICE) {
            ask = Math.max(ask, othersBid + 1L);
        }
        ask = Math.max(ask, bid + 1L);

        final long bidQuantity = bid < 1L || position >= parameters.maxPosition() ? 0L : parameters.quoteSize();
        final long askQuantity = position <= -parameters.maxPosition() ? 0L : parameters.quoteSize();
        quote(instrument, bid, bidQuantity, ask, askQuantity);
    }

    private void scheduleRequote() {
        kernel().scheduleWakeup(id(), parameters.requoteIntervalNanos(), REQUOTE_TAG);
    }

    /**
     * A market maker's configuration.
     *
     * @param referencePriceTicks  fair value to assume before the market
     *                             offers any price to go on
     * @param halfSpreadTicks      distance from fair value to each quote
     * @param quoteSize            size shown on each side
     * @param skewLotSize          position that earns one step of skew
     * @param skewTicksPerLot      ticks of skew per {@code skewLotSize}
     * @param maxSkewTicks         cap on the skew
     * @param maxPosition          position, long or short, beyond which
     *                             the side that would add to it is withdrawn
     * @param requoteIntervalNanos simulated time between periodic requotes
     * @param marketDataDepth      book depth to subscribe to
     */
    public record Parameters(
            long referencePriceTicks,
            long halfSpreadTicks,
            long quoteSize,
            long skewLotSize,
            long skewTicksPerLot,
            long maxSkewTicks,
            long maxPosition,
            long requoteIntervalNanos,
            int marketDataDepth) {

        public Parameters {
            requirePositive(referencePriceTicks, "referencePriceTicks");
            requirePositive(halfSpreadTicks, "halfSpreadTicks");
            requirePositive(quoteSize, "quoteSize");
            requirePositive(skewLotSize, "skewLotSize");
            requirePositive(maxPosition, "maxPosition");
            requirePositive(requoteIntervalNanos, "requoteIntervalNanos");
            if (skewTicksPerLot < 0L || maxSkewTicks < 0L) {
                throw new IllegalArgumentException("skew settings must not be negative");
            }
            if (marketDataDepth < 1 || marketDataDepth > MAX_DEPTH) {
                throw new IllegalArgumentException(
                        "marketDataDepth must be between 1 and " + MAX_DEPTH + ", was: " + marketDataDepth);
            }
        }

        private static void requirePositive(final long value, final String name) {
            if (value <= 0L) {
                throw new IllegalArgumentException(name + " must be positive, was: " + value);
            }
        }
    }
}

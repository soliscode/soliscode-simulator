/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.TradingStatusEvent.Phase;
import com.soliscode.simulator.agent.api.WakeupContext;

/**
 * Posts a two-sided quote in each of its instruments and keeps it
 * around the market (ADR-005). The principal liquidity provider.
 *
 * <p>For each instrument, independently and on that instrument's own
 * {@link Parameters}:
 *
 * <ol>
 *   <li><b>Fair value</b> is the mid of the best bid and ask that are
 *       not the agent's own; failing that, the last trade; failing
 *       that, the configured reference price. Leaving its own quotes
 *       out matters: a maker that marked to its own skewed quotes
 *       would chase itself. For the same reason a last trade at one of
 *       its own quotes is read with the skew taken back out.</li>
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

    private final Parameters[] parameters;
    private final long requoteIntervalNanos;
    private final int marketDataDepth;
    /** The inventory skew built into each instrument's current quotes. */
    private final long[] quotedSkew;
    /** The price of the agent's latest fill in each instrument, and that price with the skew taken back out. */
    private final long[] ownFillPrice;
    private final long[] ownFillUnshaded;
    private final AtomicLong requotes = new AtomicLong();

    /**
     * A market maker in one instrument.
     *
     * @param idArg         the agent's identity
     * @param connectorArg  the agent's connection to the market
     * @param instrumentArg the instrument it quotes
     * @param parametersArg its settings for that instrument
     */
    public MarketMakerAgent(final AgentId idArg,
                            final MarketConnector connectorArg,
                            final String instrumentArg,
                            final Parameters parametersArg) {
        this(idArg, connectorArg, List.of(Objects.requireNonNull(instrumentArg, "instrument")),
                Map.of(instrumentArg, Objects.requireNonNull(parametersArg, "parameters")));
    }

    /**
     * A market maker in several instruments, each quoted on its own
     * settings — at the least its own reference price, since
     * instruments trade at different levels. {@link
     * Parameters#withReferencePriceTicks} derives one instrument's
     * settings from another's.
     *
     * <p>The agent has one requote timer and one market-data
     * subscription for all its instruments: it requotes at the shortest
     * interval any of them asks for and subscribes at the greatest
     * depth.
     *
     * @param idArg                  the agent's identity
     * @param connectorArg           the agent's connection to the market
     * @param instrumentsArg         the instruments it quotes, by index
     * @param parametersByInstrument settings for each instrument, by
     *                               symbol; exactly the instruments in
     *                               {@code instrumentsArg}
     * @throws IllegalArgumentException if an instrument has no settings,
     *                                  naming it
     */
    public MarketMakerAgent(final AgentId idArg,
                            final MarketConnector connectorArg,
                            final List<String> instrumentsArg,
                            final Map<String, Parameters> parametersByInstrument) {
        super(idArg, connectorArg, instrumentsArg);
        this.parameters = perInstrument("MarketMakerAgent", instrumentsArg, parametersByInstrument)
                .toArray(Parameters[]::new);
        long interval = Long.MAX_VALUE;
        int depth = 0;
        for (final Parameters p : parameters) {
            interval = Math.min(interval, p.requoteIntervalNanos());
            depth = Math.max(depth, p.marketDataDepth());
        }
        this.requoteIntervalNanos = interval;
        this.marketDataDepth = depth;
        this.quotedSkew = new long[parameters.length];
        this.ownFillPrice = new long[parameters.length];
        this.ownFillUnshaded = new long[parameters.length];
        Arrays.fill(ownFillPrice, NO_PRICE);
    }

    /**
     * Number of times the agent has recomputed a quote.
     *
     * @return the count, safe to read from any thread
     */
    public final long requotes() {
        return requotes.get();
    }

    /**
     * The price the agent currently takes as fair for the instrument.
     *
     * <p>When the last trade is all there is to go on, a trade at one of
     * the agent's own quotes is read with the inventory skew taken back
     * out. The quote was shaded away from fair value by that skew, so
     * its price says where the agent was willing to trade, not what the
     * instrument is worth. Without the correction a long maker, whose
     * ask is shaded below fair value, would lower its fair value every
     * time a buyer lifted that ask, and so chase its own quotes down
     * while being bought from.
     *
     * <p>It reads the agent's working orders, so it is for the agent's
     * handlers, or for another thread once the agent has stopped (T-0155).
     *
     * @param instrument the instrument's index
     * @return the fair value, in ticks
     */
    public final long fairValue(final int instrument) {
        final long bid = externalBestBid(instrument);
        final long ask = externalBestAsk(instrument);
        // In a call nothing trades, so the other makers' quotes, which follow one another, would drift
        // with nothing to hold them (T-0081): an agent aware of phases holds to the last trade (T-0088).
        if (bid != NO_PRICE && ask != NO_PRICE && phase(instrument) != Phase.CALL) {
            return (bid + ask) / 2L;
        }
        final long last = lastTradePrice(instrument);
        if (last == NO_PRICE) {
            return parameters[instrument].referencePriceTicks();
        }
        if (last == ownFillPrice[instrument]) {
            return ownFillUnshaded[instrument];
        }
        if (phase(instrument) == Phase.CALL) {
            // Nothing prints in a call: an order of the agent's at the last price is its own quote, not a fill
            // still to be reported, and reading it as one would flip the quotes on each requote (T-0088).
            return last;
        }
        if (workingQuantityAt(instrument, Side.BUY, last) > 0L
                || workingQuantityAt(instrument, Side.SELL, last) > 0L) {
            // The print is at a price the agent is quoting, and the fill report has not come yet.
            return last + quotedSkew[instrument];
        }
        return last;
    }

    @Override
    public void onStart(final StartContext ctx) {
        subscribeToInstruments(marketDataDepth, true, false);
        requoteAll();
        scheduleRequote();
    }

    @Override
    public void onWakeup(final WakeupContext ctx) {
        // The timer is renewed whatever requoting does: an agent that lost its timer to one
        // error would go quiet for the rest of the run without the kernel ever failing it.
        try {
            requoteAll();
        } finally {
            scheduleRequote();
        }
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
        // Before requoting: the skew still held is the one the filled quote was priced with.
        ownFillPrice[instrument] = priceTicks;
        ownFillUnshaded[instrument] = priceTicks + quotedSkew[instrument];
        requote(instrument);
    }

    @Override
    protected void afterTradingPhase(final int instrument, final Phase phase) {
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
        if (connector().state() != MarketConnectorState.READY || !phaseKnown(instrument)) {
            // Not yet told the phase: quoting a closed instrument would only be refused (T-0088).
            return;
        }
        final Phase phase = phase(instrument);
        if (phase == Phase.HALTED) {
            // Nothing trades: the quotes are withdrawn until trading resumes (T-0088).
            quote(instrument, NO_PRICE, 0L, NO_PRICE, 0L);
            return;
        }
        if (phase == Phase.CLOSED) {
            // A closed instrument takes no order and no cancel; the venue ends day orders at its close.
            return;
        }
        requotes.incrementAndGet();
        final Parameters p = parameters[instrument];
        final long position = position(instrument);
        final long skew = inventorySkewTicks(position, p.skewLotSize(),
                p.skewTicksPerLot(), p.maxSkewTicks());
        final long fair = fairValue(instrument);
        long bid = fair - p.halfSpreadTicks() - skew;
        long ask = fair + p.halfSpreadTicks() - skew;

        // Provide liquidity, never take it: stay inside everyone else's quotes. Not in a call (T-0088), where
        // nothing matches until the cross and orders gather to meet in it: a taker's order for the cross is priced
        // at this maker's quote, and moving away from it would leave the cross nothing to trade.
        if (phase != Phase.CALL) {
            final long othersAsk = externalBestAsk(instrument);
            if (othersAsk != NO_PRICE) {
                bid = Math.min(bid, othersAsk - 1L);
            }
            final long othersBid = externalBestBid(instrument);
            if (othersBid != NO_PRICE) {
                ask = Math.max(ask, othersBid + 1L);
            }
        }
        ask = Math.max(ask, bid + 1L);

        final long bidQuantity = bid < 1L || position >= p.maxPosition() ? 0L : p.quoteSize();
        final long askQuantity = position <= -p.maxPosition() ? 0L : p.quoteSize();
        quote(instrument, bid, bidQuantity, ask, askQuantity);
        quotedSkew[instrument] = skew;
    }

    private void scheduleRequote() {
        kernel().scheduleWakeup(requoteIntervalNanos, REQUOTE_TAG);
    }

    /**
     * A market maker's settings for one instrument.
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

        /**
         * Checks the settings.
         *
         * @param referencePriceTicks  fair value to assume before the market offers a price, positive
         * @param halfSpreadTicks      distance from fair value to each quote, positive
         * @param quoteSize            size shown on each side, positive
         * @param skewLotSize          position that earns one step of skew, positive
         * @param skewTicksPerLot      ticks of skew per {@code skewLotSize}, not negative
         * @param maxSkewTicks         cap on the skew, not negative
         * @param maxPosition          position beyond which the side that would add to it is withdrawn, positive
         * @param requoteIntervalNanos simulated time between periodic requotes, positive
         * @param marketDataDepth      book depth to subscribe to, from 1 to {@link TradingAgent#MAX_DEPTH}
         * @throws IllegalArgumentException if a setting is out of range
         */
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

        /**
         * These settings around a different reference price, for another instrument.
         *
         * @param referencePriceTicksArg the other instrument's reference price, in ticks
         * @return the same settings at that reference price
         */
        public Parameters withReferencePriceTicks(final long referencePriceTicksArg) {
            return new Parameters(referencePriceTicksArg, halfSpreadTicks, quoteSize, skewLotSize,
                    skewTicksPerLot, maxSkewTicks, maxPosition, requoteIntervalNanos, marketDataDepth);
        }

        private static void requirePositive(final long value, final String name) {
            if (value <= 0L) {
                throw new IllegalArgumentException(name + " must be positive, was: " + value);
            }
        }
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.WakeupContext;

/**
 * Trades in the direction the price has been moving (ADR-005); the
 * chartist archetype.
 *
 * <p>On each arrival the agent samples the market price of each of its
 * instruments — the mid, or the last trade if only one side is quoted
 * — into a short and a long simple moving average. Once the long
 * window is full, it buys when the short average is above the long,
 * sells when it is below, and does nothing when they are equal. Each
 * trade is one order of a fixed size, sent to trade at once against
 * the best opposite quote, and the position — counting orders sent
 * and not yet reported — is kept within a limit in each direction.
 *
 * <p>Each instrument has its own windows and its own position limit;
 * the windows are ring buffers sized at construction.
 */
public class MomentumAgent extends LiquidityTakerAgent {

    private final Parameters[] parameters;
    private final int marketDataDepth;
    private final long[][] window;
    /** Each instrument's samples taken and latest signal: written with release, read with acquire (T-0155). */
    private final AtomicIntegerArray samples;
    private final long[] shortSum;
    private final long[] longSum;
    private final AtomicIntegerArray signal;
    private final AtomicLong ordersSent = new AtomicLong();

    /**
     * A momentum trader on the same settings in every instrument. None
     * of the settings is a price, so one set can serve instruments at
     * any level; give each its own where order size or position limit
     * should differ.
     *
     * @param idArg            the agent's identity
     * @param connectorArg     the agent's connection to the market
     * @param instrumentsArg   the instruments it trades, by index
     * @param rngArg           its source of randomness
     * @param arrivalRateHzArg mean arrivals per simulated second, positive
     * @param parametersArg    its settings, for every instrument
     */
    public MomentumAgent(final AgentId idArg,
                         final MarketConnector connectorArg,
                         final List<String> instrumentsArg,
                         final Random rngArg,
                         final double arrivalRateHzArg,
                         final Parameters parametersArg) {
        this(idArg, connectorArg, instrumentsArg, rngArg, arrivalRateHzArg,
                sameForAll(instrumentsArg, parametersArg));
    }

    /**
     * A momentum trader with its own settings for each instrument. The
     * market-data subscription is shared, at the greatest depth any
     * instrument asks for.
     *
     * @param idArg                  the agent's identity
     * @param connectorArg           the agent's connection to the market
     * @param instrumentsArg         the instruments it trades, by index
     * @param rngArg                 its source of randomness
     * @param arrivalRateHzArg       mean arrivals per simulated second, positive
     * @param parametersByInstrument settings for each instrument, by
     *                               symbol; exactly the instruments in
     *                               {@code instrumentsArg}
     * @throws IllegalArgumentException if an instrument has no settings,
     *                                  naming it
     */
    public MomentumAgent(final AgentId idArg,
                         final MarketConnector connectorArg,
                         final List<String> instrumentsArg,
                         final Random rngArg,
                         final double arrivalRateHzArg,
                         final Map<String, Parameters> parametersByInstrument) {
        super(idArg, connectorArg, instrumentsArg, rngArg, arrivalRateHzArg);
        this.parameters = perInstrument("MomentumAgent", instrumentsArg, parametersByInstrument)
                .toArray(Parameters[]::new);
        final int n = parameters.length;
        this.window = new long[n][];
        int depth = 0;
        for (int i = 0; i < n; i++) {
            window[i] = new long[parameters[i].longWindow()];
            depth = Math.max(depth, parameters[i].marketDataDepth());
        }
        this.marketDataDepth = depth;
        this.samples = new AtomicIntegerArray(n);
        this.shortSum = new long[n];
        this.longSum = new long[n];
        this.signal = new AtomicIntegerArray(n);
    }

    private static Map<String, Parameters> sameForAll(final List<String> instruments, final Parameters parameters) {
        Objects.requireNonNull(instruments, "instruments");
        Objects.requireNonNull(parameters, "parameters");
        final Map<String, Parameters> byInstrument = new HashMap<>();
        for (final String instrument : instruments) {
            byInstrument.put(instrument, parameters);
        }
        return byInstrument;
    }

    /**
     * Number of price samples taken for the instrument.
     *
     * @param instrument the instrument's index
     * @return the number of samples taken
     */
    public final int samples(final int instrument) {
        return samples.getAcquire(instrument);
    }

    /**
     * The latest signal: {@code 1} to buy, {@code -1} to sell, {@code 0} for none or not enough samples yet.
     *
     * @param instrument the instrument's index
     * @return the signal, from {@code -1} to {@code 1}
     */
    public final int signal(final int instrument) {
        return signal.getAcquire(instrument);
    }

    /**
     * Number of orders the agent has sent.
     *
     * @return the count, safe to read from any thread
     */
    public final long ordersSent() {
        return ordersSent.get();
    }

    @Override
    public void onStart(final StartContext ctx) {
        subscribeToInstruments(marketDataDepth, true, false);
        scheduleNextArrival();
    }

    @Override
    public void onWakeup(final WakeupContext ctx) {
        // The next arrival is scheduled whatever this one does; see MarketMakerAgent.onWakeup.
        try {
            for (int i = 0; i < instrumentCount(); i++) {
                final long price = markTimesTwo(i);
                if (price != NO_PRICE) {
                    sample(i, price);
                    act(i);
                }
            }
        } finally {
            scheduleNextArrival();
        }
    }

    /** Add a price to both moving averages. The price is the doubled mark, which leaves comparisons unchanged. */
    private void sample(final int instrument, final long price) {
        final int longWindow = parameters[instrument].longWindow();
        final int shortWindow = parameters[instrument].shortWindow();
        final long[] ring = window[instrument];
        final int taken = samples.getAcquire(instrument);
        final int slot = taken % longWindow;
        if (taken >= longWindow) {
            longSum[instrument] -= ring[slot];
        }
        if (taken >= shortWindow) {
            // The sample leaving the short window is the one taken shortWindow arrivals ago.
            shortSum[instrument] -= ring[Math.floorMod(taken - shortWindow, longWindow)];
        }
        ring[slot] = price;
        longSum[instrument] += price;
        shortSum[instrument] += price;
        samples.setRelease(instrument, taken + 1);
    }

    private void act(final int instrument) {
        final Parameters p = parameters[instrument];
        if (samples.getAcquire(instrument) < p.longWindow()) {
            signal.setRelease(instrument, 0);
            return;
        }
        // shortSum / shortWindow versus longSum / longWindow, without dividing.
        final long shortScaled = shortSum[instrument] * p.longWindow();
        final long longScaled = longSum[instrument] * p.shortWindow();
        final int direction = Long.compare(shortScaled, longScaled);
        signal.setRelease(instrument, direction);
        if (direction == 0 || connector().state() != MarketConnectorState.READY) {
            return;
        }
        final Side side = direction > 0 ? Side.BUY : Side.SELL;
        final long size = p.orderSize();
        if (withinPositionLimit(instrument, side, size, p.maxPosition())
                && take(instrument, side, size) != null) {
            ordersSent.incrementAndGet();
        }
    }

    /**
     * A momentum trader's settings for one instrument.
     *
     * @param shortWindow     samples in the short moving average
     * @param longWindow      samples in the long moving average; more
     *                        than {@code shortWindow}
     * @param orderSize       size of each order
     * @param maxPosition     largest position, long or short, the agent
     *                        will build
     * @param marketDataDepth book depth to subscribe to
     */
    public record Parameters(int shortWindow, int longWindow, long orderSize, long maxPosition, int marketDataDepth) {

        /**
         * Checks the settings.
         *
         * @param shortWindow     samples in the short moving average, at least 1
         * @param longWindow      samples in the long moving average, more than {@code shortWindow}
         * @param orderSize       size of each order, positive
         * @param maxPosition     largest position the agent will build, at least {@code orderSize}
         * @param marketDataDepth book depth to subscribe to, from 1 to {@link TradingAgent#MAX_DEPTH}
         * @throws IllegalArgumentException if a setting is out of range
         */
        public Parameters {
            if (shortWindow < 1) {
                throw new IllegalArgumentException("shortWindow must be at least 1, was: " + shortWindow);
            }
            if (longWindow <= shortWindow) {
                throw new IllegalArgumentException("longWindow must exceed shortWindow");
            }
            if (orderSize <= 0L || maxPosition < orderSize) {
                throw new IllegalArgumentException("orderSize must be positive and no larger than maxPosition");
            }
            if (marketDataDepth < 1 || marketDataDepth > MAX_DEPTH) {
                throw new IllegalArgumentException(
                        "marketDataDepth must be between 1 and " + MAX_DEPTH + ", was: " + marketDataDepth);
            }
        }
    }
}

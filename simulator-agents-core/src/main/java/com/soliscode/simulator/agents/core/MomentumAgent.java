package com.soliscode.simulator.agents.core;

import java.util.List;
import java.util.Objects;
import java.util.Random;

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

    private final Parameters parameters;
    private final long[][] window;
    private final int[] samples;
    private final long[] shortSum;
    private final long[] longSum;
    private final int[] signal;
    private long ordersSent;

    public MomentumAgent(final AgentId idArg,
                         final MarketConnector connectorArg,
                         final List<String> instrumentsArg,
                         final Random rngArg,
                         final double arrivalRateHzArg,
                         final Parameters parametersArg) {
        super(idArg, connectorArg, instrumentsArg, rngArg, arrivalRateHzArg);
        this.parameters = Objects.requireNonNull(parametersArg, "parameters");
        final int n = instrumentsArg.size();
        this.window = new long[n][parametersArg.longWindow()];
        this.samples = new int[n];
        this.shortSum = new long[n];
        this.longSum = new long[n];
        this.signal = new int[n];
    }

    /** Number of price samples taken for the instrument. */
    public final int samples(final int instrument) {
        return samples[instrument];
    }

    /** The latest signal: {@code 1} to buy, {@code -1} to sell, {@code 0} for none or not enough samples yet. */
    public final int signal(final int instrument) {
        return signal[instrument];
    }

    /** Number of orders the agent has sent. */
    public final long ordersSent() {
        return ordersSent;
    }

    @Override
    public void onStart(final StartContext ctx) {
        subscribeToInstruments(parameters.marketDataDepth(), true, false);
        scheduleNextArrival();
    }

    @Override
    public void onWakeup(final WakeupContext ctx) {
        for (int i = 0; i < instrumentCount(); i++) {
            final long price = markTimesTwo(i);
            if (price != NO_PRICE) {
                sample(i, price);
                act(i);
            }
        }
        scheduleNextArrival();
    }

    /** Add a price to both moving averages. The price is the doubled mark, which leaves comparisons unchanged. */
    private void sample(final int instrument, final long price) {
        final int longWindow = parameters.longWindow();
        final int shortWindow = parameters.shortWindow();
        final long[] ring = window[instrument];
        final int taken = samples[instrument];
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
        samples[instrument] = taken + 1;
    }

    private void act(final int instrument) {
        if (samples[instrument] < parameters.longWindow()) {
            signal[instrument] = 0;
            return;
        }
        // shortSum / shortWindow versus longSum / longWindow, without dividing.
        final long shortScaled = shortSum[instrument] * parameters.longWindow();
        final long longScaled = longSum[instrument] * parameters.shortWindow();
        final int direction = Long.compare(shortScaled, longScaled);
        signal[instrument] = direction;
        if (direction == 0 || connector().state() != MarketConnectorState.READY) {
            return;
        }
        final Side side = direction > 0 ? Side.BUY : Side.SELL;
        final long size = parameters.orderSize();
        // Count orders already sent that have not reported yet: several
        // arrivals can pass before the first fill comes back.
        final long position = position(instrument);
        final long projected = position + direction * (workingQuantity(instrument, side) + size);
        // Allowed if it ends within the limit, or at least no further out than now.
        final boolean withinLimit = Math.abs(projected) <= parameters.maxPosition()
                || Math.abs(projected) < Math.abs(position);
        if (withinLimit && take(instrument, side, size) != null) {
            ordersSent++;
        }
    }

    /**
     * A momentum trader's configuration.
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

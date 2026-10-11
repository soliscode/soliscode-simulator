package com.soliscode.simulator.agents.core;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.PrivateSignal;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.WakeupContext;

/**
 * Trades the market towards what it believes the instrument is worth
 * (ADR-005, ADR-006); the fundamentalist archetype.
 *
 * <p><b>Belief.</b> The agent never sees fundamental value. It receives
 * private observations of it — the value plus the agent's own noise —
 * and knows the kind of process the value follows. From these it keeps
 * an estimate and a measure of how uncertain that estimate is, with a
 * Kalman filter: between observations the estimate drifts toward the
 * process mean and the uncertainty grows, as the process itself would;
 * each observation pulls the estimate toward what was seen, by more
 * when the estimate is uncertain and the observation precise. An agent
 * with no observation noise simply believes each observation.
 *
 * <p><b>Trading.</b> On each arrival the agent compares the market with
 * its estimate. If the best ask is below the estimate by more than a
 * threshold it buys; if the best bid is above by more than the
 * threshold it sells; otherwise it does nothing. Each trade is one
 * order of a fixed size against the best opposite quote, within a
 * position limit in each direction.
 *
 * <p>Each instrument has its own belief and its own limit. An agent
 * trades an instrument only once it has had an observation of it.
 */
public class ValueAgent extends LiquidityTakerAgent {

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final Parameters[] parameters;
    private final int marketDataDepth;
    private final double[] estimate;
    private final double[] variance;
    private final long[] observedAt;
    private final long[] observations;
    private long ordersSent;

    /** A value trader in one instrument. */
    public ValueAgent(final AgentId idArg,
                      final MarketConnector connectorArg,
                      final String instrumentArg,
                      final Random rngArg,
                      final double arrivalRateHzArg,
                      final Parameters parametersArg) {
        this(idArg, connectorArg, List.of(Objects.requireNonNull(instrumentArg, "instrument")),
                rngArg, arrivalRateHzArg,
                Map.of(instrumentArg, Objects.requireNonNull(parametersArg, "parameters")));
    }

    /**
     * A value trader in several instruments. Each instrument's value
     * follows its own process around its own level, and the agent may
     * see one more clearly than another, so each has its own {@link
     * Parameters}. The market-data subscription is shared, at the
     * greatest depth any instrument asks for.
     *
     * @param parametersByInstrument settings for each instrument, by
     *                               symbol; exactly the instruments in
     *                               {@code instrumentsArg}
     * @throws IllegalArgumentException if an instrument has no settings,
     *                                  naming it
     */
    public ValueAgent(final AgentId idArg,
                      final MarketConnector connectorArg,
                      final List<String> instrumentsArg,
                      final Random rngArg,
                      final double arrivalRateHzArg,
                      final Map<String, Parameters> parametersByInstrument) {
        super(idArg, connectorArg, instrumentsArg, rngArg, arrivalRateHzArg);
        this.parameters = perInstrument("ValueAgent", instrumentsArg, parametersByInstrument)
                .toArray(Parameters[]::new);
        final int n = parameters.length;
        this.estimate = new double[n];
        this.variance = new double[n];
        this.observedAt = new long[n];
        this.observations = new long[n];
        int depth = 0;
        for (int i = 0; i < n; i++) {
            // Before any observation the agent knows only the process: its mean, and its long-run spread.
            estimate[i] = parameters[i].mean();
            variance[i] = parameters[i].stationaryVariance();
            depth = Math.max(depth, parameters[i].marketDataDepth());
        }
        this.marketDataDepth = depth;
    }

    /** The agent's current estimate of the instrument's fundamental value, in ticks. */
    public final double estimate(final int instrument) {
        return estimate[instrument];
    }

    /** Standard deviation of the agent's uncertainty about its estimate, in ticks. */
    public final double uncertainty(final int instrument) {
        return Math.sqrt(variance[instrument]);
    }

    /** Number of observations of the instrument the agent has received. */
    public final long observations(final int instrument) {
        return observations[instrument];
    }

    /** Number of orders the agent has sent. */
    public final long ordersSent() {
        return ordersSent;
    }

    @Override
    public void onStart(final StartContext ctx) {
        subscribeToInstruments(marketDataDepth, true, false);
        scheduleNextArrival();
    }

    @Override
    public void onPrivateSignal(final PrivateSignal signal) {
        if (!PrivateSignal.FUNDAMENTAL_OBSERVATION.equals(signal.category())) {
            return;
        }
        final int instrument = indexOf(signal.instrument());
        if (instrument >= 0) {
            observe(instrument, signal.value(), signal.deliveredAt());
        }
    }

    @Override
    public void onWakeup(final WakeupContext ctx) {
        // The next arrival is scheduled whatever this one does; see MarketMakerAgent.onWakeup.
        try {
            for (int i = 0; i < instrumentCount(); i++) {
                if (observations[i] > 0L) {
                    act(i);
                }
            }
        } finally {
            scheduleNextArrival();
        }
    }

    /** One Kalman step: carry the belief forward to the observation's time, then take the observation in. */
    private void observe(final int instrument, final double observed, final long atNanos) {
        if (observations[instrument] > 0L) {
            predict(instrument, (atNanos - observedAt[instrument]) / NANOS_PER_SECOND);
        }
        final double noise = parameters[instrument].observationNoise();
        final double noiseVariance = noise * noise;
        final double prior = variance[instrument];
        if (prior + noiseVariance == 0.0) {
            // Certain already and observing exactly: the two agree, or the observation wins.
            estimate[instrument] = observed;
        } else {
            final double gain = prior / (prior + noiseVariance);
            estimate[instrument] += gain * (observed - estimate[instrument]);
            variance[instrument] = (1.0 - gain) * prior;
        }
        observedAt[instrument] = atNanos;
        observations[instrument]++;
    }

    /** What the process does to a belief left alone for {@code seconds}: reversion to the mean, growing doubt. */
    private void predict(final int instrument, final double seconds) {
        if (seconds <= 0.0) {
            return;
        }
        final Parameters p = parameters[instrument];
        final double k = p.reversionPerSecond();
        final double sigmaSquared = p.volatility() * p.volatility();
        if (k == 0.0) {
            variance[instrument] += sigmaSquared * seconds;
            return;
        }
        final double decay = Math.exp(-k * seconds);
        estimate[instrument] = p.mean() + (estimate[instrument] - p.mean()) * decay;
        variance[instrument] = variance[instrument] * decay * decay
                + sigmaSquared * (1.0 - decay * decay) / (2.0 * k);
    }

    private void act(final int instrument) {
        if (connector().state() != MarketConnectorState.READY) {
            return;
        }
        final Parameters p = parameters[instrument];
        final double value = estimate[instrument];
        final long ask = bestAsk(instrument);
        final long bid = bestBid(instrument);
        final Side side;
        if (ask != NO_PRICE && ask < value - p.thresholdTicks()) {
            side = Side.BUY;
        } else if (bid != NO_PRICE && bid > value + p.thresholdTicks()) {
            side = Side.SELL;
        } else {
            return;
        }
        final long size = p.orderSize();
        if (withinPositionLimit(instrument, side, size, p.maxPosition())
                && take(instrument, side, size) != null) {
            ordersSent++;
        }
    }

    /**
     * A value trader's settings for one instrument. The first three describe the
     * fundamental process as the agent understands it, in the units of
     * the controller's own parameters: ticks, and seconds of simulated
     * time.
     *
     * @param mean               long-term mean of fundamental value
     * @param reversionPerSecond its mean-reversion rate
     * @param volatility         its volatility
     * @param observationNoise   standard deviation of the noise on this
     *                           agent's observations; zero for an agent
     *                           that observes the value itself
     * @param thresholdTicks     how far the market must be from the
     *                           estimate before the agent trades
     * @param orderSize          size of each order
     * @param maxPosition        largest position, long or short, the
     *                           agent will build
     * @param marketDataDepth    book depth to subscribe to
     */
    public record Parameters(
            double mean,
            double reversionPerSecond,
            double volatility,
            double observationNoise,
            double thresholdTicks,
            long orderSize,
            long maxPosition,
            int marketDataDepth) {

        /** Prior variance standing in for "no idea" when the process has no stationary spread. */
        private static final double DIFFUSE_VARIANCE = 1.0e12;

        public Parameters {
            if (!(reversionPerSecond >= 0.0) || !(volatility >= 0.0) || !(observationNoise >= 0.0)
                    || !(thresholdTicks >= 0.0)) {
                throw new IllegalArgumentException(
                        "reversion, volatility, observation noise and threshold must be zero or positive");
            }
            if (Double.isNaN(mean) || Double.isInfinite(mean)) {
                throw new IllegalArgumentException("mean must be finite, was: " + mean);
            }
            if (orderSize <= 0L || maxPosition < orderSize) {
                throw new IllegalArgumentException("orderSize must be positive and no larger than maxPosition");
            }
            if (marketDataDepth < 1 || marketDataDepth > MAX_DEPTH) {
                throw new IllegalArgumentException(
                        "marketDataDepth must be between 1 and " + MAX_DEPTH + ", was: " + marketDataDepth);
            }
        }

        /** Long-run variance of the process: what the agent assumes before it has observed anything. */
        double stationaryVariance() {
            return reversionPerSecond == 0.0
                    ? DIFFUSE_VARIANCE
                    : volatility * volatility / (2.0 * reversionPerSecond);
        }
    }
}

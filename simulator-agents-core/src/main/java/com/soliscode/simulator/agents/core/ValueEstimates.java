package com.soliscode.simulator.agents.core;

/**
 * An agent's estimate of each of its instruments' fundamental value,
 * from its private observations (ADR-006): a Kalman filter on each
 * instrument's {@link ValueModel}. Between observations the estimate
 * drifts toward the process mean and the uncertainty grows, as the
 * process itself would; each observation pulls the estimate toward what
 * was seen, by more when the estimate is uncertain and the observation
 * precise. Taken out of {@link ValueAgent} by T-0087, for the RFQ kinds
 * too. Not thread-safe: an agent's handlers run one at a time.
 */
final class ValueEstimates {

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final ValueModel[] models;
    private final double[] estimate;
    private final double[] variance;
    private final long[] observedAt;
    private final long[] observations;

    ValueEstimates(final ValueModel[] modelsArg) {
        this.models = modelsArg.clone();
        final int n = models.length;
        this.estimate = new double[n];
        this.variance = new double[n];
        this.observedAt = new long[n];
        this.observations = new long[n];
        for (int i = 0; i < n; i++) {
            // Before any observation the agent knows only the process: its mean, and its long-run spread.
            estimate[i] = models[i].mean();
            variance[i] = models[i].stationaryVariance();
        }
    }

    /** The current estimate, in ticks: the process mean until the first observation. */
    double estimate(final int instrument) {
        return estimate[instrument];
    }

    /** Standard deviation of the uncertainty about the estimate, in ticks. */
    double uncertainty(final int instrument) {
        return Math.sqrt(variance[instrument]);
    }

    /** Observations taken in. */
    long observations(final int instrument) {
        return observations[instrument];
    }

    /** One Kalman step: carry the belief forward to the observation's time, then take the observation in. */
    void observe(final int instrument, final double observed, final long atNanos) {
        if (observations[instrument] > 0L) {
            predict(instrument, (atNanos - observedAt[instrument]) / NANOS_PER_SECOND);
        }
        final double noise = models[instrument].observationNoise();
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
        final ValueModel m = models[instrument];
        final double k = m.reversionPerSecond();
        final double sigmaSquared = m.volatility() * m.volatility();
        if (k == 0.0) {
            variance[instrument] += sigmaSquared * seconds;
            return;
        }
        final double decay = Math.exp(-k * seconds);
        estimate[instrument] = m.mean() + (estimate[instrument] - m.mean()) * decay;
        variance[instrument] = variance[instrument] * decay * decay
                + sigmaSquared * (1.0 - decay * decay) / (2.0 * k);
    }
}

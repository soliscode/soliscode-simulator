package com.soliscode.simulator.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * A scenario as loaded from a {@code scenario.yaml} (ADR-009): what
 * runs, with every default applied and every price converted to ticks.
 * Built only by {@link ScenarioLoader}, so an instance is always valid:
 * every instrument a population names exists, and every setting a kind
 * needs is present.
 *
 * @param id            run identifier prefix
 * @param description   free text, if given
 * @param seed          seed for every random stream in the run, or
 *                      {@code null} for an unseeded run
 * @param durationNanos simulated duration, or {@code null} for a run
 *                      that goes on until stopped
 * @param timeMode      how simulated time advances
 * @param instruments   the instrument catalogue, in file order
 * @param populations   the agent populations, in file order
 */
public record Scenario(
        String id,
        @Nullable String description,
        @Nullable Long seed,
        @Nullable Long durationNanos,
        TimeMode timeMode,
        List<InstrumentSpec> instruments,
        List<PopulationSpec> populations) {

    public Scenario {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(timeMode, "timeMode");
        instruments = List.copyOf(instruments);
        populations = List.copyOf(populations);
    }

    /** The named instrument. */
    public InstrumentSpec instrument(final String instrumentId) {
        for (final InstrumentSpec instrument : instruments) {
            if (instrument.id().equals(instrumentId)) {
                return instrument;
            }
        }
        throw new IllegalArgumentException("scenario " + id + " has no instrument " + instrumentId);
    }

    /** The named population. */
    public PopulationSpec population(final String name) {
        for (final PopulationSpec population : populations) {
            if (population.name().equals(name)) {
                return population;
            }
        }
        throw new IllegalArgumentException("scenario " + id + " has no population " + name);
    }

    /** The source of every random stream in a run of this scenario. */
    public SeedSource seeds() {
        return SeedSource.of(seed);
    }

    /** How simulated time advances (ADR-001). Recorded by this slice; nothing acts on it yet. */
    public enum TimeMode {
        WALL_CLOCK,
        ACCELERATED
    }

    /**
     * One instrument.
     *
     * @param id                 symbol
     * @param assetClass         asset class, if given; recorded only
     * @param tickSize           price of one tick; prices in the file are
     *                           divided by it
     * @param lotSize            the smallest number of shares a size given
     *                           as a notional amount is rounded to
     * @param startingPriceTicks where the instrument starts: the price a
     *                           market maker quotes around before the
     *                           market gives it one, and where fundamental
     *                           value starts unless the process says
     *                           otherwise
     * @param fundamental        the instrument's fundamental value
     *                           process, or {@code null} if it has none
     */
    public record InstrumentSpec(
            String id,
            @Nullable String assetClass,
            double tickSize,
            long lotSize,
            long startingPriceTicks,
            @Nullable FundamentalSpec fundamental) {

        public InstrumentSpec {
            Objects.requireNonNull(id, "id");
            if (lotSize < 1L) {
                throw new IllegalArgumentException("lotSize must be at least 1, was: " + lotSize);
            }
        }
    }

    /**
     * An instrument's fundamental value process (ADR-006), in ticks and
     * seconds of simulated time.
     *
     * @param meanTicks          long-term mean
     * @param reversionPerSecond mean-reversion rate
     * @param volatilityTicks    volatility
     * @param initialValueTicks  value at the start of the run
     * @param floorAtZero        whether the value is reflected at zero
     * @param jumps              jumps at random times, or {@code null}
     *                           for none (T-0073)
     * @param stochasticVolatility how the volatility varies over time,
     *                           or {@code null} for a constant one (T-0073)
     */
    public record FundamentalSpec(
            double meanTicks,
            double reversionPerSecond,
            double volatilityTicks,
            double initialValueTicks,
            boolean floorAtZero,
            @Nullable JumpSpec jumps,
            @Nullable VolatilitySpec stochasticVolatility) {

        /** A process with neither jumps nor a varying volatility. */
        public FundamentalSpec(final double meanTicksArg,
                               final double reversionPerSecondArg,
                               final double volatilityTicksArg,
                               final double initialValueTicksArg,
                               final boolean floorAtZeroArg) {
            this(meanTicksArg, reversionPerSecondArg, volatilityTicksArg, initialValueTicksArg, floorAtZeroArg,
                    null, null);
        }
    }

    /** The distribution of a jump's size, centred on zero. */
    public enum JumpDistribution {
        /** Normal. */
        NORMAL,
        /** Laplace (double exponential): fatter tails than normal for the same spread. */
        LAPLACE
    }

    /**
     * Jumps in an instrument's fundamental value, arriving at random
     * (T-0073). Their variance is part of the process's volatility, not
     * added to it.
     *
     * @param ratePerHour  how many arrive an hour of simulated time, on
     *                     average
     * @param sizeTicks    the standard deviation of a jump, in ticks
     * @param distribution the distribution of the sizes
     */
    public record JumpSpec(double ratePerHour, double sizeTicks, JumpDistribution distribution) {

        public JumpSpec {
            Objects.requireNonNull(distribution, "distribution");
        }
    }

    /**
     * A volatility that varies over time (T-0073): its logarithm reverts
     * to a level at which the variance averages the process's
     * volatility squared.
     *
     * @param halfLifeNanos          how long a departure from the level
     *                               takes to halve
     * @param volatilityOfVolatility the long-run standard deviation of the
     *                               logarithm of the volatility
     */
    public record VolatilitySpec(long halfLifeNanos, double volatilityOfVolatility) { }

    /**
     * One population: {@code count} agents of one kind on the same
     * settings.
     *
     * @param name            the population's key in the file
     * @param kind            the agent kind
     * @param count           number of agents
     * @param instruments         the instruments the population trades, in
     *                            catalogue order for {@code ALL}, else as
     *                            listed
     * @param instrumentsPerAgent how many of them each agent trades, or
     *                            {@code 0} for all of them; see {@link
     *                            #instrumentsOf(int)}
     * @param parameters          the kind's settings
     * @param marketDataDepth     book depth each agent subscribes to
     */
    public record PopulationSpec(
            String name,
            AgentKind kind,
            int count,
            List<String> instruments,
            int instrumentsPerAgent,
            KindParameters parameters,
            int marketDataDepth) {

        public PopulationSpec {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(parameters, "parameters");
            instruments = List.copyOf(instruments);
            if (instrumentsPerAgent < 0 || instrumentsPerAgent > instruments.size()) {
                throw new IllegalArgumentException("instrumentsPerAgent must be from 0 to " + instruments.size()
                        + ", was: " + instrumentsPerAgent);
            }
        }

        /**
         * The instruments one agent of the population trades. Without
         * {@code instrumentsPerAgent}, all of the population's. With it,
         * agent {@code i} of {@code count} takes that many consecutive
         * instruments of the population's list, starting at {@code
         * floor(i × n / count)} of the {@code n}, and wrapping round to
         * the start: so the windows are spread evenly, and each
         * instrument is traded by as nearly the same number of agents as
         * the numbers allow (F-010).
         *
         * @param index the agent's index in the population, from zero
         */
        public List<String> instrumentsOf(final int index) {
            if (index < 0 || index >= count) {
                throw new IndexOutOfBoundsException("population " + name + " has " + count
                        + " agent(s), no index " + index);
            }
            if (instrumentsPerAgent == 0) {
                return instruments;
            }
            final int n = instruments.size();
            final int start = (int) ((long) index * n / count);
            final List<String> window = new ArrayList<>(instrumentsPerAgent);
            for (int j = 0; j < instrumentsPerAgent; j++) {
                window.add(instruments.get((start + j) % n));
            }
            return List.copyOf(window);
        }
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * @param timeRate      simulated seconds a wall-clock second: 1 for
 *                      {@code WALL_CLOCK}, the scenario's {@code
 *                      time_rate} for {@code ACCELERATED} (T-0081)
 * @param sessionNanos  the trading day, from the {@code session_length}
 *                      the fundamental blocks give, which a daily
 *                      volatility is spread over and the report scales
 *                      the volatility it measures to; {@code null} if
 *                      none gives one, for the default of 6h30m (T-0088)
 * @param instruments   the instrument catalogue, in file order
 * @param populations   the agent populations, in file order
 */
public record Scenario(
        String id,
        @Nullable String description,
        @Nullable Long seed,
        @Nullable Long durationNanos,
        TimeMode timeMode,
        double timeRate,
        @Nullable Long sessionNanos,
        List<InstrumentSpec> instruments,
        List<PopulationSpec> populations) {

    /**
     * Checks the scenario's time settings, and copies its lists.
     *
     * @param id            run identifier prefix
     * @param description   free text, or {@code null}
     * @param seed          seed for every random stream, or {@code null}
     * @param durationNanos simulated duration, or {@code null} for none
     * @param timeMode      how simulated time advances
     * @param timeRate      simulated seconds a wall-clock second; positive and finite
     * @param sessionNanos  the trading day, positive, or {@code null} for the default
     * @param instruments   the instrument catalogue
     * @param populations   the agent populations
     * @throws IllegalArgumentException if the rate or the trading day is not positive
     */
    public Scenario {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(timeMode, "timeMode");
        if (!(timeRate > 0.0) || Double.isInfinite(timeRate)) {
            throw new IllegalArgumentException("timeRate must be positive, was: " + timeRate);
        }
        if (sessionNanos != null && sessionNanos <= 0L) {
            throw new IllegalArgumentException("sessionNanos must be positive, was: " + sessionNanos);
        }
        instruments = List.copyOf(instruments);
        populations = List.copyOf(populations);
    }

    /**
     * The named instrument.
     *
     * @param instrumentId the instrument's symbol
     * @return the instrument
     * @throws IllegalArgumentException if the scenario has no such instrument
     */
    public InstrumentSpec instrument(final String instrumentId) {
        for (final InstrumentSpec instrument : instruments) {
            if (instrument.id().equals(instrumentId)) {
                return instrument;
            }
        }
        throw new IllegalArgumentException("scenario " + id + " has no instrument " + instrumentId);
    }

    /**
     * The named population.
     *
     * @param name the population's key in the file
     * @return the population
     * @throws IllegalArgumentException if the scenario has no such population
     */
    public PopulationSpec population(final String name) {
        for (final PopulationSpec population : populations) {
            if (population.name().equals(name)) {
                return population;
            }
        }
        throw new IllegalArgumentException("scenario " + id + " has no population " + name);
    }

    /**
     * Whether a requester population chooses the dealers it asks (T-0122, F-007 R-14): one with a panel.
     *
     * @return whether any population has a panel
     */
    public boolean choosesDealers() {
        for (final PopulationSpec population : populations) {
            if (population.parameters() instanceof KindParameters.RfqRequester r && r.choosesDealers()) {
                return true;
            }
        }
        return false;
    }

    /**
     * The source of every random stream in a run of this scenario.
     *
     * @return a source seeded with the scenario's seed, or unseeded
     */
    public SeedSource seeds() {
        return SeedSource.of(seed);
    }

    /**
     * How simulated time advances (ADR-001): in step with the wall clock,
     * or at a fixed multiple of it, the scenario's {@code timeRate} (T-0081).
     */
    public enum TimeMode {
        /** One simulated second a wall-clock second. */
        WALL_CLOCK,
        /** {@code timeRate} simulated seconds a wall-clock second. */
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
     * @param priceBasis         what a price is of: one unit, or a
     *                           hundred of face value (T-0081)
     */
    public record InstrumentSpec(
            String id,
            @Nullable String assetClass,
            double tickSize,
            long lotSize,
            long startingPriceTicks,
            @Nullable FundamentalSpec fundamental,
            PriceBasis priceBasis) {

        /**
         * Checks the instrument is complete and its lot at least one.
         *
         * @param id                 symbol
         * @param assetClass         asset class, or {@code null}
         * @param tickSize           price of one tick
         * @param lotSize            the smallest size a notional is rounded to; at least 1
         * @param startingPriceTicks where the instrument starts, in ticks
         * @param fundamental        the fundamental value process, or {@code null}
         * @param priceBasis         what a price is of
         * @throws IllegalArgumentException if the lot size is below 1
         */
        public InstrumentSpec {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(priceBasis, "priceBasis");
            if (lotSize < 1L) {
                throw new IllegalArgumentException("lotSize must be at least 1, was: " + lotSize);
            }
        }

        /**
         * An instrument whose price is of one unit, as a share's is.
         *
         * @param idArg                 symbol
         * @param assetClassArg         asset class, or {@code null}
         * @param tickSizeArg           price of one tick
         * @param lotSizeArg            the smallest size a notional is rounded to; at least 1
         * @param startingPriceTicksArg where the instrument starts, in ticks
         * @param fundamentalArg        the fundamental value process, or {@code null}
         */
        public InstrumentSpec(final String idArg, final @Nullable String assetClassArg, final double tickSizeArg,
                              final long lotSizeArg, final long startingPriceTicksArg,
                              final @Nullable FundamentalSpec fundamentalArg) {
            this(idArg, assetClassArg, tickSizeArg, lotSizeArg, startingPriceTicksArg, fundamentalArg,
                    PriceBasis.PER_UNIT);
        }

        /**
         * What a quantity of one is worth at a price, in money: the price, or a hundredth of it.
         *
         * @param price a price of the instrument, in money
         * @return the money a quantity of one is worth at it
         */
        public double notional(final double price) {
            return price * priceBasis.perUnit();
        }
    }

    /**
     * What an instrument's price is of (T-0081), as FIX's {@code
     * PriceType} (423) says: a unit, as for a share, or a percentage of
     * face value, as for a bond, whose quantity is then face value. It
     * sets what a notional amount in a scenario comes to in quantity.
     */
    public enum PriceBasis {
        /** The price of one unit: notional is quantity × price. */
        PER_UNIT(1.0),
        /** A percentage of face value: notional is quantity × price / 100. */
        PERCENT_OF_PAR(0.01);

        private final double perUnit;

        PriceBasis(final double perUnitArg) {
            this.perUnit = perUnitArg;
        }

        /**
         * The money a quantity of one is worth at a price of one.
         *
         * @return 1, or 0.01 for a percentage of par
         */
        public double perUnit() {
            return perUnit;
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
     * @param factors            the instrument's loading on each common
     *                           factor, by the factor's name: the
     *                           volatility, in ticks per square root of a
     *                           second, signed, that the factor gives it
     *                           (T-0081). Part of {@code volatilityTicks},
     *                           which stays the whole
     */
    public record FundamentalSpec(
            double meanTicks,
            double reversionPerSecond,
            double volatilityTicks,
            double initialValueTicks,
            boolean floorAtZero,
            @Nullable JumpSpec jumps,
            @Nullable VolatilitySpec stochasticVolatility,
            Map<String, Double> factors) {

        /**
         * Copies the factor loadings, keeping their order.
         *
         * @param meanTicks            long-term mean
         * @param reversionPerSecond   mean-reversion rate
         * @param volatilityTicks      volatility
         * @param initialValueTicks    value at the start of the run
         * @param floorAtZero          whether the value is reflected at zero
         * @param jumps                jumps at random times, or {@code null}
         * @param stochasticVolatility how the volatility varies, or {@code null}
         * @param factors              the loading on each common factor, by name
         */
        public FundamentalSpec {
            factors = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(factors, "factors")));
        }

        /**
         * A process with neither jumps nor a varying volatility.
         *
         * @param meanTicksArg          long-term mean
         * @param reversionPerSecondArg mean-reversion rate
         * @param volatilityTicksArg    volatility
         * @param initialValueTicksArg  value at the start of the run
         * @param floorAtZeroArg        whether the value is reflected at zero
         */
        public FundamentalSpec(final double meanTicksArg,
                               final double reversionPerSecondArg,
                               final double volatilityTicksArg,
                               final double initialValueTicksArg,
                               final boolean floorAtZeroArg) {
            this(meanTicksArg, reversionPerSecondArg, volatilityTicksArg, initialValueTicksArg, floorAtZeroArg,
                    null, null, Map.of());
        }

        /**
         * A process loading on no common factor.
         *
         * @param meanTicksArg               long-term mean
         * @param reversionPerSecondArg      mean-reversion rate
         * @param volatilityTicksArg         volatility
         * @param initialValueTicksArg       value at the start of the run
         * @param floorAtZeroArg             whether the value is reflected at zero
         * @param jumpsArg                   jumps at random times, or {@code null}
         * @param stochasticVolatilityArg    how the volatility varies, or {@code null}
         */
        public FundamentalSpec(final double meanTicksArg,
                               final double reversionPerSecondArg,
                               final double volatilityTicksArg,
                               final double initialValueTicksArg,
                               final boolean floorAtZeroArg,
                               final @Nullable JumpSpec jumpsArg,
                               final @Nullable VolatilitySpec stochasticVolatilityArg) {
            this(meanTicksArg, reversionPerSecondArg, volatilityTicksArg, initialValueTicksArg, floorAtZeroArg,
                    jumpsArg, stochasticVolatilityArg, Map.of());
        }

        /**
         * The variance a second the common factors carry: the sum of their loadings squared.
         *
         * @return the variance, in ticks squared a second
         */
        public double factorVariance() {
            double total = 0.0;
            for (final double loading : factors.values()) {
                total += loading * loading;
            }
            return total;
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

        /**
         * Checks the jumps have a distribution.
         *
         * @param ratePerHour  how many arrive an hour, on average
         * @param sizeTicks    the standard deviation of a jump, in ticks
         * @param distribution the distribution of the sizes
         */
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
     * How a population's agents act on the market's trading phases
     * (T-0088): not at all, or as the agents' {@code PhaseBehaviour}
     * says.
     *
     * @param aware                 whether they act on the phases
     * @param callOrderProbability  for a taker, the chance at an arrival
     *                              in a call of an order for the auction
     * @param callOrderType         {@code LIMIT} or {@code MARKET}
     * @param extendedHoursActivity for a taker, the chance at an arrival
     *                              in extended hours of acting at all
     */
    public record PhaseSpec(boolean aware, double callOrderProbability, String callOrderType,
                            double extendedHoursActivity) {

        /** Not aware of the phases. */
        public static final PhaseSpec UNAWARE = new PhaseSpec(false, 0.0, "LIMIT", 1.0);

        /**
         * Checks the call order type is given.
         *
         * @param aware                 whether they act on the phases
         * @param callOrderProbability  the chance of an order for the auction
         * @param callOrderType         {@code LIMIT} or {@code MARKET}
         * @param extendedHoursActivity the chance of acting at all in extended hours
         */
        public PhaseSpec {
            Objects.requireNonNull(callOrderType, "callOrderType");
        }
    }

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
     * @param phases              how its agents act on the market's
     *                            trading phases (T-0088)
     * @param sessionDropsPerHour mean drops of each agent's connection
     *                            per hour of simulated time, at the
     *                            arrivals of a Poisson process; {@code 0}
     *                            for none (T-0131, F-008 R-15)
     */
    public record PopulationSpec(
            String name,
            AgentKind kind,
            int count,
            List<String> instruments,
            int instrumentsPerAgent,
            KindParameters parameters,
            int marketDataDepth,
            PhaseSpec phases,
            double sessionDropsPerHour) {

        /**
         * Checks the population is complete, and copies its instruments.
         *
         * @param name                the population's key in the file
         * @param kind                the agent kind
         * @param count               number of agents
         * @param instruments         the instruments the population trades
         * @param instrumentsPerAgent how many each agent trades, or 0 for all of them
         * @param parameters          the kind's settings
         * @param marketDataDepth     book depth each agent subscribes to
         * @param phases              how its agents act on the trading phases
         * @param sessionDropsPerHour mean drops of each agent's connection an hour; finite, at least 0
         * @throws IllegalArgumentException if {@code instrumentsPerAgent} or the drop rate is out of range
         */
        public PopulationSpec {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(parameters, "parameters");
            Objects.requireNonNull(phases, "phases");
            instruments = List.copyOf(instruments);
            if (instrumentsPerAgent < 0 || instrumentsPerAgent > instruments.size()) {
                throw new IllegalArgumentException("instrumentsPerAgent must be from 0 to " + instruments.size()
                        + ", was: " + instrumentsPerAgent);
            }
            if (!Double.isFinite(sessionDropsPerHour) || sessionDropsPerHour < 0.0) {
                throw new IllegalArgumentException("sessionDropsPerHour must be a finite number of at least 0, was: "
                        + sessionDropsPerHour);
            }
        }

        /**
         * A population whose sessions are never dropped on purpose.
         *
         * @param nameArg                the population's key in the file
         * @param kindArg                the agent kind
         * @param countArg               number of agents
         * @param instrumentsArg         the instruments the population trades
         * @param instrumentsPerAgentArg how many each agent trades, or 0 for all
         * @param parametersArg          the kind's settings
         * @param marketDataDepthArg     book depth each agent subscribes to
         * @param phasesArg              how its agents act on the trading phases
         */
        public PopulationSpec(final String nameArg, final AgentKind kindArg, final int countArg,
                              final List<String> instrumentsArg, final int instrumentsPerAgentArg,
                              final KindParameters parametersArg, final int marketDataDepthArg,
                              final PhaseSpec phasesArg) {
            this(nameArg, kindArg, countArg, instrumentsArg, instrumentsPerAgentArg, parametersArg,
                    marketDataDepthArg, phasesArg, 0.0);
        }

        /**
         * A population unaware of the trading phases.
         *
         * @param nameArg                the population's key in the file
         * @param kindArg                the agent kind
         * @param countArg               number of agents
         * @param instrumentsArg         the instruments the population trades
         * @param instrumentsPerAgentArg how many each agent trades, or 0 for all
         * @param parametersArg          the kind's settings
         * @param marketDataDepthArg     book depth each agent subscribes to
         */
        public PopulationSpec(final String nameArg, final AgentKind kindArg, final int countArg,
                              final List<String> instrumentsArg, final int instrumentsPerAgentArg,
                              final KindParameters parametersArg, final int marketDataDepthArg) {
            this(nameArg, kindArg, countArg, instrumentsArg, instrumentsPerAgentArg, parametersArg,
                    marketDataDepthArg, PhaseSpec.UNAWARE);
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
         * @return the agent's instruments, in the population's order from its first
         * @throws IndexOutOfBoundsException if the population has no such agent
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

package com.soliscode.simulator.config;

import java.util.Map;

/**
 * The settings of one agent kind, as a scenario gives them for a
 * population, with defaults applied. Anything that is a price is
 * already in ticks and resolved for each instrument the population
 * trades.
 */
public sealed interface KindParameters
        permits KindParameters.MarketMaker, KindParameters.Momentum, KindParameters.Noise, KindParameters.Value {

    /**
     * {@code MarketMakerAgent} settings.
     *
     * @param referencePriceTicks  price to quote around before the market
     *                             offers one, for each instrument: the
     *                             instrument's starting price unless the
     *                             population overrides it
     * @param halfSpreadTicks      distance from fair value to each quote
     * @param quoteSize            size shown on each side
     * @param skewLotSize          position that earns one step of skew
     * @param skewTicksPerLot      ticks of skew per lot
     * @param maxSkewTicks         cap on the skew
     * @param inventoryLimit       position beyond which the side that adds
     *                             to it is withdrawn
     * @param requoteIntervalNanos simulated time between periodic requotes
     */
    record MarketMaker(
            Map<String, Long> referencePriceTicks,
            long halfSpreadTicks,
            long quoteSize,
            long skewLotSize,
            long skewTicksPerLot,
            long maxSkewTicks,
            long inventoryLimit,
            long requoteIntervalNanos) implements KindParameters {

        public MarketMaker {
            referencePriceTicks = Map.copyOf(referencePriceTicks);
        }
    }

    /**
     * {@code MomentumAgent} settings.
     *
     * @param shortWindow  samples in the short moving average
     * @param longWindow   samples in the long moving average
     * @param orderSize    size of each order
     * @param maxPosition  largest position to build
     * @param wakeupRateHz mean arrivals per simulated second
     */
    record Momentum(
            int shortWindow,
            int longWindow,
            long orderSize,
            long maxPosition,
            double wakeupRateHz) implements KindParameters { }

    /**
     * {@code NoiseAgent} settings. A noise agent trades one instrument;
     * a population naming several deals them out in turn.
     *
     * @param wakeupRateHz     mean arrivals per simulated second
     * @param orderSize        size of each order
     * @param marketOrders     whether it sends market orders; otherwise
     *                         limit orders at {@code limitPriceTicks}
     * @param limitPriceTicks  the limit price for each instrument: the
     *                         instrument's starting price unless the
     *                         population sets one
     * @param stopAfterWakeups arrivals after which the agent stops, or
     *                         zero for none
     */
    record Noise(
            double wakeupRateHz,
            long orderSize,
            boolean marketOrders,
            Map<String, Long> limitPriceTicks,
            long stopAfterWakeups) implements KindParameters {

        public Noise {
            limitPriceTicks = Map.copyOf(limitPriceTicks);
        }
    }

    /**
     * {@code ValueAgent} settings. What the agent believes about each
     * instrument's process is that instrument's own {@link
     * Scenario.FundamentalSpec}.
     *
     * @param thresholdTicks        how far the market must be from the
     *                              estimate before the agent trades
     * @param orderSize             size of each order
     * @param maxPosition           largest position to build
     * @param wakeupRateHz          mean arrivals per simulated second
     * @param observationNoiseTicks standard deviation of the noise on the
     *                              agent's observations, for each instrument
     * @param observationRateHz     observations per simulated second
     */
    record Value(
            double thresholdTicks,
            long orderSize,
            long maxPosition,
            double wakeupRateHz,
            Map<String, Double> observationNoiseTicks,
            double observationRateHz) implements KindParameters {

        public Value {
            observationNoiseTicks = Map.copyOf(observationNoiseTicks);
        }
    }
}

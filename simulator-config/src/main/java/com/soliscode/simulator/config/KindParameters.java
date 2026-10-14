package com.soliscode.simulator.config;

import java.util.Map;

/**
 * The settings of one agent kind, as a scenario gives them for a
 * population, with defaults applied and every relative or table form
 * expanded (F-010 R-04). A setting that may differ between instruments
 * is held for each instrument the population trades, in ticks and
 * shares; a setting of the agent as a whole, such as how often it
 * wakes, is held once.
 */
public sealed interface KindParameters
        permits KindParameters.MarketMaker, KindParameters.Momentum, KindParameters.Noise, KindParameters.Value {

    /**
     * {@code MarketMakerAgent} settings.
     *
     * @param requoteIntervalNanos simulated time between periodic requotes
     * @param byInstrument         the quoting settings of each instrument
     *                             the population trades, by symbol
     */
    record MarketMaker(
            long requoteIntervalNanos,
            Map<String, Quoting> byInstrument) implements KindParameters {

        public MarketMaker {
            byInstrument = Map.copyOf(byInstrument);
        }

        /** The settings for one instrument the population trades. */
        public Quoting instrument(final String symbol) {
            return KindParameters.of(byInstrument, symbol);
        }

        /**
         * How a market maker quotes one instrument.
         *
         * @param referencePriceTicks price to quote around before the market
         *                            offers one: the instrument's starting
         *                            price unless the population overrides it
         * @param halfSpreadTicks     distance from fair value to each quote
         * @param quoteSize           size shown on each side
         * @param skewLotSize         position that earns one step of skew
         * @param skewTicksPerLot     ticks of skew per lot
         * @param maxSkewTicks        cap on the skew
         * @param inventoryLimit      position beyond which the side that adds
         *                            to it is withdrawn
         */
        public record Quoting(
                long referencePriceTicks,
                long halfSpreadTicks,
                long quoteSize,
                long skewLotSize,
                long skewTicksPerLot,
                long maxSkewTicks,
                long inventoryLimit) { }
    }

    /**
     * {@code MomentumAgent} settings.
     *
     * @param shortWindow  samples in the short moving average
     * @param longWindow   samples in the long moving average
     * @param wakeupRateHz mean arrivals per simulated second
     * @param byInstrument the trading settings of each instrument the
     *                     population trades, by symbol
     */
    record Momentum(
            int shortWindow,
            int longWindow,
            double wakeupRateHz,
            Map<String, Sizing> byInstrument) implements KindParameters {

        public Momentum {
            byInstrument = Map.copyOf(byInstrument);
        }

        /** The settings for one instrument the population trades. */
        public Sizing instrument(final String symbol) {
            return KindParameters.of(byInstrument, symbol);
        }
    }

    /**
     * {@code NoiseAgent} settings. A noise agent trades one instrument;
     * a population naming several deals them out in turn.
     *
     * @param wakeupRateHz     mean arrivals per simulated second
     * @param marketOrders     whether it sends market orders; otherwise
     *                         limit orders at each instrument's limit price
     * @param stopAfterWakeups arrivals after which the agent stops, or
     *                         zero for none
     * @param byInstrument     the order settings of each instrument the
     *                         population trades, by symbol
     */
    record Noise(
            double wakeupRateHz,
            boolean marketOrders,
            long stopAfterWakeups,
            Map<String, Orders> byInstrument) implements KindParameters {

        public Noise {
            byInstrument = Map.copyOf(byInstrument);
        }

        /** The settings for one instrument the population trades. */
        public Orders instrument(final String symbol) {
            return KindParameters.of(byInstrument, symbol);
        }

        /**
         * A noise trader's orders in one instrument.
         *
         * @param orderSize       size of each order
         * @param limitPriceTicks the limit price: the instrument's starting
         *                        price unless the population sets one
         */
        public record Orders(long orderSize, long limitPriceTicks) { }
    }

    /**
     * {@code ValueAgent} settings. What the agent believes about each
     * instrument's process is that instrument's own {@link
     * Scenario.FundamentalSpec}.
     *
     * @param wakeupRateHz      mean arrivals per simulated second
     * @param observationRateHz observations per simulated second
     * @param byInstrument      the trading settings of each instrument the
     *                          population trades, by symbol
     */
    record Value(
            double wakeupRateHz,
            double observationRateHz,
            Map<String, Trading> byInstrument) implements KindParameters {

        public Value {
            byInstrument = Map.copyOf(byInstrument);
        }

        /** The settings for one instrument the population trades. */
        public Trading instrument(final String symbol) {
            return KindParameters.of(byInstrument, symbol);
        }

        /**
         * How a value trader trades one instrument.
         *
         * @param thresholdTicks        how far the market must be from the
         *                              estimate before the agent trades
         * @param orderSize             size of each order
         * @param maxPosition           largest position to build
         * @param observationNoiseTicks standard deviation of the noise on the
         *                              agent's observations
         */
        public record Trading(
                double thresholdTicks,
                long orderSize,
                long maxPosition,
                double observationNoiseTicks) { }
    }

    /**
     * An order size and a position limit in one instrument.
     *
     * @param orderSize   size of each order
     * @param maxPosition largest position to build
     */
    record Sizing(long orderSize, long maxPosition) { }

    private static <T> T of(final Map<String, T> byInstrument, final String symbol) {
        final T settings = byInstrument.get(symbol);
        if (settings == null) {
            throw new IllegalArgumentException("the population does not trade " + symbol);
        }
        return settings;
    }
}

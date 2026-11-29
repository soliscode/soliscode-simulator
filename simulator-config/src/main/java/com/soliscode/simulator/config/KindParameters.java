/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.util.Map;
import java.util.Objects;

/**
 * The settings of one agent kind, as a scenario gives them for a
 * population, with defaults applied and every relative or table form
 * expanded (F-010 R-04). A setting that may differ between instruments
 * is held for each instrument the population trades, in ticks and
 * shares; a setting of the agent as a whole, such as how often it
 * wakes, is held once.
 */
public sealed interface KindParameters
        permits KindParameters.MarketMaker, KindParameters.Momentum, KindParameters.Noise, KindParameters.Value,
                KindParameters.RfqRequester, KindParameters.RfqDealer {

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

        /**
         * Copies the settings by instrument.
         *
         * @param requoteIntervalNanos simulated time between periodic requotes
         * @param byInstrument         the quoting settings of each instrument, by symbol
         */
        public MarketMaker {
            byInstrument = Map.copyOf(byInstrument);
        }

        /**
         * The settings for one instrument the population trades.
         *
         * @param symbol the instrument
         * @return its settings
         * @throws IllegalArgumentException if the population does not trade it
         */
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

        /**
         * Copies the settings by instrument.
         *
         * @param shortWindow  samples in the short moving average
         * @param longWindow   samples in the long moving average
         * @param wakeupRateHz mean arrivals per simulated second
         * @param byInstrument the trading settings of each instrument, by symbol
         */
        public Momentum {
            byInstrument = Map.copyOf(byInstrument);
        }

        /**
         * The settings for one instrument the population trades.
         *
         * @param symbol the instrument
         * @return its settings
         * @throws IllegalArgumentException if the population does not trade it
         */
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

        /**
         * Copies the settings by instrument.
         *
         * @param wakeupRateHz     mean arrivals per simulated second
         * @param marketOrders     whether it sends market orders
         * @param stopAfterWakeups arrivals after which the agent stops, or zero for none
         * @param byInstrument     the order settings of each instrument, by symbol
         */
        public Noise {
            byInstrument = Map.copyOf(byInstrument);
        }

        /**
         * The settings for one instrument the population trades.
         *
         * @param symbol the instrument
         * @return its settings
         * @throws IllegalArgumentException if the population does not trade it
         */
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

        /**
         * Copies the settings by instrument.
         *
         * @param wakeupRateHz      mean arrivals per simulated second
         * @param observationRateHz observations per simulated second
         * @param byInstrument      the trading settings of each instrument, by symbol
         */
        public Value {
            byInstrument = Map.copyOf(byInstrument);
        }

        /**
         * The settings for one instrument the population trades.
         *
         * @param symbol the instrument
         * @return its settings
         * @throws IllegalArgumentException if the population does not trade it
         */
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
     * {@code RfqRequesterAgent} settings (T-0087, F-005 R-16). What the
     * agent believes about each instrument's process is that instrument's
     * own {@link Scenario.FundamentalSpec}.
     *
     * @param requestRateHz       mean requests per simulated second
     * @param quoteWaitNanos      how long after a request it chooses
     * @param quoteGatherNanos    with no quote by then, how long after the first it chooses
     * @param requestTimeoutNanos after how long a request the market has not ended is forgotten
     * @param statusWaitNanos     after a reconnect of order entry, how long it listens to the answers to its
     *                            status requests (T-0131, F-005 R-18)
     * @param listShare           chance an arrival sends a list (T-0119, F-005 R-19); 0 sends none
     * @param listLinesMin        fewest lines a list is drawn with
     * @param listLinesMax        most lines a list is drawn with
     * @param listQuoteWaitNanos  how long after a list it chooses on each line
     * @param observationRateHz   observations of the value per simulated second
     * @param panelSize           the dealers in each client's panel (T-0122, F-005 R-20); 0 for no panel, naming
     *                            no dealer
     * @param panelConcentration  the panel dealer of rank r weighs 1 / r to this power
     * @param recordWeight        the power of a dealer's record in its weight
     * @param twoWay              how often it asks two-way (T-0124, F-005 R-21); {@link TwoWay#NONE} for never
     * @param counters            how often it counters (T-0121, F-005 R-22); {@link Counters#NONE} for never
     * @param byInstrument        the settings of each instrument the population trades, by symbol
     * @param windows             the windows it gives dealers (T-0129, F-005 R-24); {@link Windows#NONE} for none
     */
    record RfqRequester(
            double requestRateHz,
            long quoteWaitNanos,
            long quoteGatherNanos,
            long requestTimeoutNanos,
            long statusWaitNanos,
            double listShare,
            int listLinesMin,
            int listLinesMax,
            long listQuoteWaitNanos,
            double observationRateHz,
            int panelSize,
            double panelConcentration,
            double recordWeight,
            TwoWay twoWay,
            Counters counters,
            Map<String, Requesting> byInstrument,
            Windows windows) implements KindParameters {

        /** Without a panel (T-0122): the population names no dealer. */
        public static final int NO_PANEL = 0;
        /** {@code panel_concentration} when none is given: an even panel. */
        public static final double DEFAULT_PANEL_CONCENTRATION = 0.0;
        /** {@code record_weight} when none is given. */
        public static final double DEFAULT_RECORD_WEIGHT = 1.0;
        /** {@code dealers_per_request_min} when none is given (F-005 R-20's figures). */
        public static final int DEFAULT_DEALERS_MIN = 3;
        /** {@code dealers_per_request_max} when none is given. */
        public static final int DEFAULT_DEALERS_MAX = 5;

        /**
         * Copies the settings by instrument, and checks the windows are given.
         *
         * @param requestRateHz       mean requests per simulated second
         * @param quoteWaitNanos      how long after a request it chooses
         * @param quoteGatherNanos    with no quote by then, how long after the first it chooses
         * @param requestTimeoutNanos after how long a request the market has not ended is forgotten
         * @param statusWaitNanos     after a reconnect of order entry, how long it hears its status answers
         * @param listShare           chance an arrival sends a list; 0 sends none
         * @param listLinesMin        fewest lines a list is drawn with
         * @param listLinesMax        most lines a list is drawn with
         * @param listQuoteWaitNanos  how long after a list it chooses on each line
         * @param observationRateHz   observations of the value per simulated second
         * @param panelSize           the dealers in each client's panel; 0 for no panel
         * @param panelConcentration  the power of 1 / rank in a panel dealer's weight
         * @param recordWeight        the power of a dealer's record in its weight
         * @param twoWay              how often it asks two-way
         * @param counters            how often it counters
         * @param byInstrument        the settings of each instrument, by symbol
         * @param windows             the windows it gives dealers
         */
        public RfqRequester {
            byInstrument = Map.copyOf(byInstrument);
            Objects.requireNonNull(windows, "windows");
        }

        /**
         * Settings without windows (T-0123's fields).
         *
         * @param requestRateHzArg       mean requests per simulated second
         * @param quoteWaitNanosArg      how long after a request it chooses
         * @param quoteGatherNanosArg    with no quote by then, how long after the first it chooses
         * @param requestTimeoutNanosArg after how long a request the market has not ended is forgotten
         * @param statusWaitNanosArg     after a reconnect of order entry, how long it hears its status answers
         * @param listShareArg           chance an arrival sends a list; 0 sends none
         * @param listLinesMinArg        fewest lines a list is drawn with
         * @param listLinesMaxArg        most lines a list is drawn with
         * @param listQuoteWaitNanosArg  how long after a list it chooses on each line
         * @param observationRateHzArg   observations of the value per simulated second
         * @param panelSizeArg           the dealers in each client's panel; 0 for no panel
         * @param panelConcentrationArg  the power of 1 / rank in a panel dealer's weight
         * @param recordWeightArg        the power of a dealer's record in its weight
         * @param twoWayArg              how often it asks two-way
         * @param countersArg            how often it counters
         * @param byInstrumentArg        the settings of each instrument, by symbol
         */
        public RfqRequester(final double requestRateHzArg, final long quoteWaitNanosArg,
                            final long quoteGatherNanosArg, final long requestTimeoutNanosArg,
                            final long statusWaitNanosArg, final double listShareArg, final int listLinesMinArg,
                            final int listLinesMaxArg, final long listQuoteWaitNanosArg,
                            final double observationRateHzArg, final int panelSizeArg,
                            final double panelConcentrationArg, final double recordWeightArg,
                            final TwoWay twoWayArg, final Counters countersArg,
                            final Map<String, Requesting> byInstrumentArg) {
            this(requestRateHzArg, quoteWaitNanosArg, quoteGatherNanosArg, requestTimeoutNanosArg, statusWaitNanosArg,
                    listShareArg, listLinesMinArg, listLinesMaxArg, listQuoteWaitNanosArg, observationRateHzArg,
                    panelSizeArg, panelConcentrationArg, recordWeightArg, twoWayArg, countersArg, byInstrumentArg,
                    Windows.NONE);
        }

        /**
         * Whether its agents choose the dealers they ask (T-0122).
         *
         * @return whether it has a panel
         */
        public boolean choosesDealers() {
            return panelSize > NO_PANEL;
        }

        /**
         * The settings for one instrument the population trades.
         *
         * @param symbol the instrument
         * @return its settings
         * @throws IllegalArgumentException if the population does not trade it
         */
        public Requesting instrument(final String symbol) {
            return KindParameters.of(byInstrument, symbol);
        }

        /**
         * How a requester asks in one instrument.
         *
         * @param orderSize             size of each request
         * @param maxPosition           largest position to build
         * @param maxCostTicks          how far past its estimate it accepts a price
         * @param observationNoiseTicks standard deviation of the noise on its observations
         * @param listOrderSize         size of each line of a list (T-0119); {@code orderSize} without lists
         * @param dealersMin            fewest dealers a request asks (T-0122); read only with a panel
         * @param dealersMax            most dealers a request asks
         * @param bidOfferBps           the instrument's typical bid-offer to a client, bp of price (T-0124); 0
         *                              without two-way or counters
         * @param counterMarginTicks    how far past its limit a best quote may be for it to counter (T-0121); 0
         *                              without counters
         */
        public record Requesting(long orderSize, long maxPosition, double maxCostTicks,
                                 double observationNoiseTicks, long listOrderSize, int dealersMin,
                                 int dealersMax, double bidOfferBps, double counterMarginTicks) {

            /**
             * Settings without counters' margin (T-0124's fields).
             *
             * @param orderSizeArg             size of each request
             * @param maxPositionArg           largest position to build
             * @param maxCostTicksArg          how far past its estimate it accepts a price
             * @param observationNoiseTicksArg standard deviation of the noise on its observations
             * @param listOrderSizeArg         size of each line of a list
             * @param dealersMinArg            fewest dealers a request asks
             * @param dealersMaxArg            most dealers a request asks
             * @param bidOfferBpsArg           the instrument's typical bid-offer, bp of price
             */
            public Requesting(final long orderSizeArg, final long maxPositionArg, final double maxCostTicksArg,
                              final double observationNoiseTicksArg, final long listOrderSizeArg,
                              final int dealersMinArg, final int dealersMaxArg, final double bidOfferBpsArg) {
                this(orderSizeArg, maxPositionArg, maxCostTicksArg, observationNoiseTicksArg, listOrderSizeArg,
                        dealersMinArg, dealersMaxArg, bidOfferBpsArg, 0.0);
            }

            /**
             * Settings without two-way's bid-offer (T-0122's fields).
             *
             * @param orderSizeArg             size of each request
             * @param maxPositionArg           largest position to build
             * @param maxCostTicksArg          how far past its estimate it accepts a price
             * @param observationNoiseTicksArg standard deviation of the noise on its observations
             * @param listOrderSizeArg         size of each line of a list
             * @param dealersMinArg            fewest dealers a request asks
             * @param dealersMaxArg            most dealers a request asks
             */
            public Requesting(final long orderSizeArg, final long maxPositionArg, final double maxCostTicksArg,
                              final double observationNoiseTicksArg, final long listOrderSizeArg,
                              final int dealersMinArg, final int dealersMaxArg) {
                this(orderSizeArg, maxPositionArg, maxCostTicksArg, observationNoiseTicksArg, listOrderSizeArg,
                        dealersMinArg, dealersMaxArg, 0.0);
            }

            /**
             * Settings without dealer selection's bounds: the defaults.
             *
             * @param orderSizeArg             size of each request
             * @param maxPositionArg           largest position to build
             * @param maxCostTicksArg          how far past its estimate it accepts a price
             * @param observationNoiseTicksArg standard deviation of the noise on its observations
             * @param listOrderSizeArg         size of each line of a list
             */
            public Requesting(final long orderSizeArg, final long maxPositionArg, final double maxCostTicksArg,
                              final double observationNoiseTicksArg, final long listOrderSizeArg) {
                this(orderSizeArg, maxPositionArg, maxCostTicksArg, observationNoiseTicksArg, listOrderSizeArg,
                        DEFAULT_DEALERS_MIN, DEFAULT_DEALERS_MAX);
            }
        }

        /**
         * How often a requester asks two-way (T-0124, F-005 R-21, F-007 R-15).
         *
         * @param share                chance a single request is two-way at the references; 0 for none
         * @param referenceSize        the size the share is for; 0 without two-way
         * @param referenceBidOfferBps the bid-offer, bp of price, the share is for; 0 without two-way
         * @param sizePower            how steeply the chance rises with size
         * @param bidOfferPower        how steeply it rises with the bid-offer
         */
        public record TwoWay(double share, long referenceSize, double referenceBidOfferBps, double sizePower,
                             double bidOfferPower) {

            /** {@code two_way_size_power} and {@code two_way_bid_offer_power} when none is given. */
            public static final double DEFAULT_POWER = 1.0;
            /** No two-way request. */
            public static final TwoWay NONE = new TwoWay(0.0, 0L, 0.0, DEFAULT_POWER, DEFAULT_POWER);

            /**
             * Whether it asks any.
             *
             * @return whether its share is above 0
             */
            public boolean asks() {
                return share > 0.0;
            }
        }

        /**
         * The windows a requester gives dealers to answer in (T-0129, F-005
         * R-24, F-007 R-18), sent as {@code ExpireTime}. The formula is here,
         * once: the loader refuses a timeout by it, and the agent is given
         * each instrument's window from it.
         *
         * @param responseWindowNanos  the window on a single request at the references; 0 for none
         * @param referenceSize        the size the window is for; 0 where the size power is 0
         * @param referenceBidOfferBps the bid-offer, bp of price, the window is for; 0 where its power is 0
         * @param sizePower            how steeply the window grows with size; 0 for not at all
         * @param bidOfferPower        how steeply it grows with the bid-offer
         * @param listResponseWindowNanos the window on every line of a list; 0 for none
         */
        public record Windows(long responseWindowNanos, long referenceSize, double referenceBidOfferBps,
                              double sizePower, double bidOfferPower, long listResponseWindowNanos) {

            /** {@code response_window_size_power} and {@code response_window_bid_offer_power} when none is given. */
            public static final double DEFAULT_POWER = 0.0;
            /** No window: the market's own. */
            public static final Windows NONE = new Windows(0L, 0L, 0.0, DEFAULT_POWER, DEFAULT_POWER, 0L);

            private static final long NANOS_PER_MILLI = 1_000_000L;

            /**
             * The window on a single request of {@code size} in an instrument
             * of bid-offer {@code bidOfferBps}: {@code responseWindowNanos} ×
             * (size / reference)^sizePower × (bid-offer / reference)^bidOfferPower,
             * to the millisecond, at least one; 0 without a window. A power of
             * 0 leaves out its term, and its reference is not read.
             *
             * @param size        the request's size
             * @param bidOfferBps the instrument's bid-offer, bp of price
             * @return the window in nanoseconds, a whole number of milliseconds, or 0
             */
            public long windowNanos(final long size, final double bidOfferBps) {
                if (responseWindowNanos <= 0L) {
                    return 0L;
                }
                double factor = 1.0;
                if (sizePower > 0.0) {
                    factor *= Math.pow((double) size / referenceSize, sizePower);
                }
                if (bidOfferPower > 0.0) {
                    factor *= Math.pow(bidOfferBps / referenceBidOfferBps, bidOfferPower);
                }
                final long millis = Math.round(responseWindowNanos * factor / NANOS_PER_MILLI);
                return Math.max(1L, millis) * NANOS_PER_MILLI;
            }
        }

        /**
         * How often a requester counters (T-0121, F-005 R-22, F-007 R-16).
         *
         * @param share                chance a best quote within the margin is countered at the references; 0 for none
         * @param referenceSize        the size the share is for; 0 without counters
         * @param referenceBidOfferBps the bid-offer, bp of price, the share is for; 0 without counters
         * @param sizePower            how steeply the chance rises with size
         * @param bidOfferPower        how steeply it rises with the bid-offer
         * @param fraction             where its counter's price lies, from its limit towards the quote
         */
        public record Counters(double share, long referenceSize, double referenceBidOfferBps, double sizePower,
                               double bidOfferPower, double fraction) {

            /** {@code counter_fraction} when none is given: halfway. */
            public static final double DEFAULT_FRACTION = 0.5;
            /** No counter. */
            public static final Counters NONE = new Counters(0.0, 0L, 0.0, TwoWay.DEFAULT_POWER,
                    TwoWay.DEFAULT_POWER, DEFAULT_FRACTION);

            /**
             * Whether it counters at all.
             *
             * @return whether its share is above 0
             */
            public boolean counters() {
                return share > 0.0;
            }
        }
    }

    /**
     * {@code RfqDealerAgent} settings (T-0087, F-005 R-17).
     *
     * @param sizePremium         share of the half spread added per reference size beyond the first
     * @param passProbability     chance it passes on an invitation it could answer
     * @param responseTimeNanos   mean delay before it quotes
     * @param learningRate        share by which a win widens, and a loss narrows, its spread
     * @param spreadMultiplierMin the narrowest its spread multiplier goes
     * @param spreadMultiplierMax the widest
     * @param requestTimeoutNanos after how long an invitation the market has not ended is forgotten
     * @param statusWaitNanos     after a reconnect of order entry, how long it listens to the answers to its
     *                            status requests (T-0131, F-005 R-18)
     * @param listPassProbability chance it passes on a list's line it could answer (T-0119, F-005 R-19)
     * @param listResponseTimeNanos mean delay before it quotes a list's line
     * @param observationRateHz   observations of the value per simulated second
     * @param twoWayPremium       how much wider each side of a two-way quote is (T-0124, F-005 R-21); {@code NaN}
     *                            when not given, and its dealers then decline two-way invitations
     * @param counterRequoteProbability chance it re-quotes a counter it does not accept (T-0121, F-005 R-22)
     * @param coverWeight         share of the learning rate by which being the cover narrows its spread (T-0123,
     *                            F-005 R-23); 1 when not given
     * @param priceWeight         share of the way a loss with the price traded moves its multiplier (T-0123); 0
     *                            when not given
     * @param byInstrument        the settings of each instrument the population trades, by symbol
     * @param quoteLifeNanos      how long its quotes are good after the window (T-0129, F-005 R-24); 0 for none
     * @param listQuoteLifeNanos  the same on a list's line; {@code quoteLifeNanos} when not given
     */
    record RfqDealer(
            double sizePremium,
            double passProbability,
            long responseTimeNanos,
            double learningRate,
            double spreadMultiplierMin,
            double spreadMultiplierMax,
            long requestTimeoutNanos,
            long statusWaitNanos,
            double listPassProbability,
            long listResponseTimeNanos,
            double observationRateHz,
            double twoWayPremium,
            double counterRequoteProbability,
            double coverWeight,
            double priceWeight,
            Map<String, Dealing> byInstrument,
            long quoteLifeNanos,
            long listQuoteLifeNanos) implements KindParameters {

        /** {@code cover_weight} when none is given: a cover is a loss as any other (T-0123). */
        public static final double DEFAULT_COVER_WEIGHT = 1.0;
        /** {@code price_weight} when none is given: a price is not used (T-0123). */
        public static final double DEFAULT_PRICE_WEIGHT = 0.0;

        /** {@code counter_requote_probability} when none is given (T-0121). */
        public static final double DEFAULT_COUNTER_REQUOTE_PROBABILITY = 0.5;

        /**
         * Copies the settings by instrument.
         *
         * @param sizePremium               share of the half spread added per reference size beyond the first
         * @param passProbability           chance it passes on an invitation it could answer
         * @param responseTimeNanos         mean delay before it quotes
         * @param learningRate              share by which a win widens, and a loss narrows, its spread
         * @param spreadMultiplierMin       the narrowest its spread multiplier goes
         * @param spreadMultiplierMax       the widest
         * @param requestTimeoutNanos       after how long an invitation the market has not ended is forgotten
         * @param statusWaitNanos           after a reconnect of order entry, how long it hears its status answers
         * @param listPassProbability       chance it passes on a list's line it could answer
         * @param listResponseTimeNanos     mean delay before it quotes a list's line
         * @param observationRateHz         observations of the value per simulated second
         * @param twoWayPremium             how much wider each side of a two-way quote is; {@code NaN} for none
         * @param counterRequoteProbability chance it re-quotes a counter it does not accept
         * @param coverWeight               share of the learning rate by which being the cover narrows its spread
         * @param priceWeight               share of the way a loss with the price traded moves its multiplier
         * @param byInstrument              the settings of each instrument, by symbol
         * @param quoteLifeNanos            how long its quotes are good after the window; 0 for none
         * @param listQuoteLifeNanos        the same on a list's line
         */
        public RfqDealer {
            byInstrument = Map.copyOf(byInstrument);
        }

        /**
         * Settings without a quote life (T-0123's fields).
         *
         * @param sizePremiumArg               share of the half spread added per reference size beyond the first
         * @param passProbabilityArg           chance it passes on an invitation it could answer
         * @param responseTimeNanosArg         mean delay before it quotes
         * @param learningRateArg              share by which a win widens, and a loss narrows, its spread
         * @param spreadMultiplierMinArg       the narrowest its spread multiplier goes
         * @param spreadMultiplierMaxArg       the widest
         * @param requestTimeoutNanosArg       after how long an invitation the market has not ended is forgotten
         * @param statusWaitNanosArg           after a reconnect of order entry, how long it hears its status answers
         * @param listPassProbabilityArg       chance it passes on a list's line it could answer
         * @param listResponseTimeNanosArg     mean delay before it quotes a list's line
         * @param observationRateHzArg         observations of the value per simulated second
         * @param twoWayPremiumArg             how much wider each side of a two-way quote is; {@code NaN} for none
         * @param counterRequoteProbabilityArg chance it re-quotes a counter it does not accept
         * @param coverWeightArg               share of the learning rate by which being the cover narrows its spread
         * @param priceWeightArg               share of the way a loss with the price traded moves its multiplier
         * @param byInstrumentArg              the settings of each instrument, by symbol
         */
        public RfqDealer(final double sizePremiumArg, final double passProbabilityArg, final long responseTimeNanosArg,
                         final double learningRateArg, final double spreadMultiplierMinArg,
                         final double spreadMultiplierMaxArg, final long requestTimeoutNanosArg,
                         final long statusWaitNanosArg, final double listPassProbabilityArg,
                         final long listResponseTimeNanosArg, final double observationRateHzArg,
                         final double twoWayPremiumArg, final double counterRequoteProbabilityArg,
                         final double coverWeightArg, final double priceWeightArg,
                         final Map<String, Dealing> byInstrumentArg) {
            this(sizePremiumArg, passProbabilityArg, responseTimeNanosArg, learningRateArg, spreadMultiplierMinArg,
                    spreadMultiplierMaxArg, requestTimeoutNanosArg, statusWaitNanosArg, listPassProbabilityArg,
                    listResponseTimeNanosArg, observationRateHzArg, twoWayPremiumArg, counterRequoteProbabilityArg,
                    coverWeightArg, priceWeightArg, byInstrumentArg, 0L, 0L);
        }

        /**
         * Whether its dealers quote two-way invitations (T-0124): {@code two_way_premium} was given.
         *
         * @return whether the premium is a number
         */
        public boolean quotesTwoWay() {
            return !Double.isNaN(twoWayPremium);
        }

        /**
         * The settings for one instrument the population trades.
         *
         * @param symbol the instrument
         * @return its settings
         * @throws IllegalArgumentException if the population does not trade it
         */
        public Dealing instrument(final String symbol) {
            return KindParameters.of(byInstrument, symbol);
        }

        /**
         * Whether its dealers answer counters (T-0121): a least edge was given, for every instrument alike.
         *
         * @return whether any instrument has a least edge
         */
        public boolean answersCounters() {
            return byInstrument.values().stream().anyMatch(d -> !Double.isNaN(d.counterMinEdgeTicks()));
        }

        /**
         * How a dealer quotes one instrument, in ticks.
         *
         * @param halfSpreadTicks       distance from its estimate to its quote at the reference size
         * @param referenceSize         the size the half spread is for
         * @param inventoryLimit        position past which it does not trade
         * @param skewLotSize           position that earns skewTicksPerLot of skew
         * @param skewTicksPerLot       skew per lot
         * @param maxSkewTicks          cap on the skew
         * @param requoteThresholdTicks how far its price must move before it revises a live quote
         * @param observationNoiseTicks standard deviation of the noise on its observations
         * @param counterMinEdgeTicks   its least edge from its estimate to accept a counter (T-0121); {@code NaN}
         *                              when not given, when it declines every counter
         */
        public record Dealing(double halfSpreadTicks, long referenceSize, long inventoryLimit, long skewLotSize,
                              double skewTicksPerLot, double maxSkewTicks, double requoteThresholdTicks,
                              double observationNoiseTicks, double counterMinEdgeTicks) {

            /**
             * Settings that answer no counter (T-0124's fields).
             *
             * @param halfSpreadTicksArg       distance from its estimate to its quote at the reference size
             * @param referenceSizeArg         the size the half spread is for
             * @param inventoryLimitArg        position past which it does not trade
             * @param skewLotSizeArg           position that earns skewTicksPerLot of skew
             * @param skewTicksPerLotArg       skew per lot
             * @param maxSkewTicksArg          cap on the skew
             * @param requoteThresholdTicksArg how far its price must move before it revises a live quote
             * @param observationNoiseTicksArg standard deviation of the noise on its observations
             */
            public Dealing(final double halfSpreadTicksArg, final long referenceSizeArg, final long inventoryLimitArg,
                           final long skewLotSizeArg, final double skewTicksPerLotArg, final double maxSkewTicksArg,
                           final double requoteThresholdTicksArg, final double observationNoiseTicksArg) {
                this(halfSpreadTicksArg, referenceSizeArg, inventoryLimitArg, skewLotSizeArg, skewTicksPerLotArg,
                        maxSkewTicksArg, requoteThresholdTicksArg, observationNoiseTicksArg, Double.NaN);
            }
        }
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

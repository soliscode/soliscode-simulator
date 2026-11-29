/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamWriteFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.soliscode.simulator.config.KindParameters.MarketMaker.Quoting;
import com.soliscode.simulator.config.Scenario.FundamentalSpec;
import com.soliscode.simulator.config.Scenario.InstrumentSpec;
import com.soliscode.simulator.config.Scenario.JumpSpec;
import com.soliscode.simulator.config.Scenario.PopulationSpec;
import com.soliscode.simulator.config.Scenario.PriceBasis;
import com.soliscode.simulator.config.Scenario.VolatilitySpec;

/**
 * Writes a loaded scenario out in full (F-010 R-04): every instrument
 * listed, and every parameter as a number, or as {@code per_instrument}
 * where instruments differ, with nothing left relative to a price or
 * read from a table. It is what {@code validate} prints, so that what
 * will run can be read without running it, and loading what it writes
 * gives a {@link Scenario} equal to the one written.
 */
public final class ScenarioWriter {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final ObjectMapper YAML = new ObjectMapper(YAMLFactory.builder()
            .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
            .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
            .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
            .build());

    private ScenarioWriter() { }

    /**
     * The scenario as {@code scenario.yaml} text, written out in full.
     *
     * @param scenario the scenario, as loaded
     * @return the YAML, which loads back as an equal scenario
     */
    public static String write(final Scenario scenario) {
        Objects.requireNonNull(scenario, "scenario");
        final ObjectNode root = NODES.objectNode();
        root.put("schema_version", ScenarioLoader.SCHEMA_VERSION);
        final ObjectNode header = root.putObject("scenario");
        header.put("id", scenario.id());
        if (scenario.description() != null) {
            header.put("description", scenario.description());
        }
        final Long duration = scenario.durationNanos();
        header.put("duration", duration == null ? "ongoing" : Durations.format(duration));
        header.put("time_mode", scenario.timeMode().name());
        if (scenario.timeMode() == Scenario.TimeMode.ACCELERATED) {
            header.put("time_rate", scenario.timeRate());
        }
        if (scenario.seed() != null) {
            header.put("seed", scenario.seed());
        }
        final ArrayNode instruments = root.putArray("instruments");
        for (final InstrumentSpec instrument : scenario.instruments()) {
            instruments.add(instrument(instrument, scenario.sessionNanos()));
        }
        final ObjectNode populations = root.putObject("populations");
        for (final PopulationSpec population : scenario.populations()) {
            populations.set(population.name(), population(scenario, population));
        }
        try {
            return YAML.writeValueAsString(root);
        } catch (final JsonProcessingException e) {
            throw new IllegalStateException("cannot write scenario " + scenario.id(), e);
        }
    }

    /** One instrument; its fundamental block, if it has one, carries the scenario's trading day if it sets one. */
    private static ObjectNode instrument(final InstrumentSpec instrument, final @Nullable Long sessionNanos) {
        final double tick = instrument.tickSize();
        final ObjectNode node = NODES.objectNode();
        node.put("id", instrument.id());
        if (instrument.assetClass() != null) {
            node.put("asset_class", instrument.assetClass());
        }
        node.put("tick_size", BigDecimal.valueOf(tick));
        node.put("lot_size", instrument.lotSize());
        if (instrument.priceBasis() != PriceBasis.PER_UNIT) {
            node.put("price_basis", instrument.priceBasis().name());
        }
        node.put("starting_price", Forms.toPrice((double) instrument.startingPriceTicks(), tick));
        final FundamentalSpec process = instrument.fundamental();
        if (process != null) {
            final ObjectNode fundamental = node.putObject("fundamental");
            fundamental.put("r_bar", Forms.toPrice(process.meanTicks(), tick));
            fundamental.put("kappa", process.reversionPerSecond());
            fundamental.put("sigma_s", Forms.toPrice(process.volatilityTicks(), tick));
            fundamental.put("initial_value", Forms.toPrice(process.initialValueTicks(), tick));
            fundamental.put("reflection", process.floorAtZero() ? "NON_NEGATIVE" : "NONE");
            if (sessionNanos != null) {
                fundamental.put("session_length", Durations.format(sessionNanos));
            }
            final JumpSpec jumps = process.jumps();
            if (jumps != null) {
                final ObjectNode j = fundamental.putObject("jumps");
                j.put("rate_per_hour", jumps.ratePerHour());
                j.put("size", Forms.toPrice(jumps.sizeTicks(), tick));
                j.put("distribution", jumps.distribution().name());
            }
            final VolatilitySpec varying = process.stochasticVolatility();
            if (varying != null) {
                final ObjectNode v = fundamental.putObject("stochastic_volatility");
                v.put("half_life", Durations.format(varying.halfLifeNanos()));
                v.put("volatility_of_volatility", varying.volatilityOfVolatility());
            }
            if (!process.factors().isEmpty()) {
                final ObjectNode factors = fundamental.putObject("factors");
                process.factors().forEach((name, loading) ->
                        factors.putObject(name).put("sigma_s", Forms.toPrice(loading, tick)));
            }
        }
        return node;
    }

    private static ObjectNode population(final Scenario scenario, final PopulationSpec population) {
        final ObjectNode node = NODES.objectNode();
        node.put("kind", population.kind().scenarioName());
        node.put("count", population.count());
        final ArrayNode instruments = node.putArray("instruments");
        population.instruments().forEach(instruments::add);
        if (population.instrumentsPerAgent() > 0) {
            node.put("instruments_per_agent", population.instrumentsPerAgent());
        }
        final boolean rfq = population.kind() == AgentKind.RFQ_REQUESTER || population.kind() == AgentKind.RFQ_DEALER;
        if (!rfq) {
            // The RFQ kinds read no market data, and the loader refuses the block for them (T-0087).
            node.putObject("market_data").put("depth", population.marketDataDepth());
        }
        phases(node, population);
        if (population.sessionDropsPerHour() > 0.0) {
            // Left out at 0, the default (T-0131).
            node.put("session_drops_per_hour", population.sessionDropsPerHour());
        }
        final ObjectNode p = node.putObject("parameters");
        final List<String> symbols = population.instruments();
        switch (population.parameters()) {
            case KindParameters.MarketMaker m -> marketMaker(p, scenario, symbols, m);
            case KindParameters.Momentum m -> momentum(p, symbols, m);
            case KindParameters.Noise n -> noise(p, scenario, symbols, n);
            case KindParameters.Value v -> value(node, p, scenario, symbols, v);
            case KindParameters.RfqRequester r -> rfqRequester(node, p, scenario, symbols, r);
            case KindParameters.RfqDealer d -> rfqDealer(node, p, scenario, symbols, d);
        }
        return node;
    }

    /** A population's {@code phases}, if it is aware of them. */
    private static void phases(final ObjectNode node, final PopulationSpec population) {
        if (!population.phases().aware()) {
            return;
        }
        // Only the keys the kind acts on, as the loader takes only those (T-0088).
        final ObjectNode phases = node.putObject("phases");
        phases.put("aware", true);
        final AgentKind kind = population.kind();
        if (kind != AgentKind.MARKET_MAKER && kind != AgentKind.NOISE) {
            phases.put("call_order_probability", population.phases().callOrderProbability());
            phases.put("call_order_type", population.phases().callOrderType());
        }
        if (kind != AgentKind.MARKET_MAKER) {
            phases.put("extended_hours_activity", population.phases().extendedHoursActivity());
        }
    }

    private static void marketMaker(final ObjectNode p, final Scenario scenario, final List<String> symbols,
                                    final KindParameters.MarketMaker m) {
        final Function<String, Quoting> q = m::instrument;
        put(p, "half_spread_ticks", symbols, s -> q.apply(s).halfSpreadTicks());
        put(p, "quote_size", symbols, s -> q.apply(s).quoteSize());
        put(p, "inventory_limit", symbols, s -> q.apply(s).inventoryLimit());
        put(p, "skew_lot_size", symbols, s -> q.apply(s).skewLotSize());
        put(p, "skew_ticks_per_lot", symbols, s -> q.apply(s).skewTicksPerLot());
        put(p, "max_skew_ticks", symbols, s -> q.apply(s).maxSkewTicks());
        p.put("requote_interval", Durations.format(m.requoteIntervalNanos()));
        final ObjectNode reference = NODES.objectNode();
        for (final String symbol : symbols) {
            final InstrumentSpec instrument = scenario.instrument(symbol);
            final long ticks = q.apply(symbol).referencePriceTicks();
            if (ticks != instrument.startingPriceTicks()) {
                reference.put(symbol, Forms.toPrice((double) ticks, instrument.tickSize()));
            }
        }
        if (!reference.isEmpty()) {
            p.set("reference_prices", reference);
        }
    }

    private static void momentum(final ObjectNode p, final List<String> symbols, final KindParameters.Momentum m) {
        p.put("short_window", m.shortWindow());
        p.put("long_window", m.longWindow());
        put(p, "order_size", symbols, s -> m.instrument(s).orderSize());
        put(p, "max_position", symbols, s -> m.instrument(s).maxPosition());
        p.put("wakeup_rate_hz", m.wakeupRateHz());
    }

    private static void noise(final ObjectNode p, final Scenario scenario, final List<String> symbols,
                              final KindParameters.Noise n) {
        p.put("wakeup_rate_hz", n.wakeupRateHz());
        put(p, "order_size", symbols, s -> n.instrument(s).orderSize());
        p.put("order_type", n.marketOrders() ? "MARKET" : "LIMIT");
        if (!n.marketOrders()) {
            put(p, "limit_price", symbols, s -> Forms.toPrice((double) n.instrument(s).limitPriceTicks(),
                    scenario.instrument(s).tickSize()));
        }
        if (n.stopAfterWakeups() > 0L) {
            p.put("stop_after_wakeups", n.stopAfterWakeups());
        }
    }

    private static void value(final ObjectNode node, final ObjectNode p, final Scenario scenario,
                              final List<String> symbols, final KindParameters.Value v) {
        put(p, "threshold_ticks", symbols, s -> v.instrument(s).thresholdTicks());
        put(p, "order_size", symbols, s -> v.instrument(s).orderSize());
        put(p, "max_position", symbols, s -> v.instrument(s).maxPosition());
        p.put("wakeup_rate_hz", v.wakeupRateHz());
        final ObjectNode signal = node.putObject("private_signal");
        put(signal, "sigma_n", symbols, s -> Forms.toPrice(v.instrument(s).observationNoiseTicks(),
                scenario.instrument(s).tickSize()));
        signal.put("observation_rate_hz", v.observationRateHz());
    }

    private static void rfqRequester(final ObjectNode node, final ObjectNode p, final Scenario scenario,
                                     final List<String> symbols, final KindParameters.RfqRequester r) {
        p.put("request_rate_hz", r.requestRateHz());
        put(p, "order_size", symbols, s -> r.instrument(s).orderSize());
        put(p, "max_position", symbols, s -> r.instrument(s).maxPosition());
        put(p, "max_cost_ticks", symbols, s -> r.instrument(s).maxCostTicks());
        final KindParameters.RfqRequester.Windows windows = r.windows();
        // quote_wait is not read beside a window (T-0129, F-007 R-18), and is refused there.
        if (windows.responseWindowNanos() == 0L) {
            p.put("quote_wait", Durations.format(r.quoteWaitNanos()));
        }
        p.put("quote_gather", Durations.format(r.quoteGatherNanos()));
        p.put("request_timeout", Durations.format(r.requestTimeoutNanos()));
        p.put("status_wait", Durations.format(r.statusWaitNanos()));
        // Lists only where the scenario sends them, so one without loads back as before (F-007 R-13).
        if (r.listShare() > 0.0) {
            p.put("list_share", r.listShare());
            p.put("list_lines_min", r.listLinesMin());
            p.put("list_lines_max", r.listLinesMax());
            if (windows.listResponseWindowNanos() == 0L) {
                p.put("list_quote_wait", Durations.format(r.listQuoteWaitNanos()));
            } else {
                p.put("list_response_window", Durations.format(windows.listResponseWindowNanos()));
            }
            put(p, "list_order_size", symbols, s -> r.instrument(s).listOrderSize());
        }
        responseWindow(p, windows);
        // Dealer selection only where the population chooses, so one without loads back as before (R-14).
        if (r.choosesDealers()) {
            p.put("panel_size", r.panelSize());
            p.put("panel_concentration", r.panelConcentration());
            p.put("record_weight", r.recordWeight());
            put(p, "dealers_per_request_min", symbols, s -> (long) r.instrument(s).dealersMin());
            put(p, "dealers_per_request_max", symbols, s -> (long) r.instrument(s).dealersMax());
        }
        // Two-way only where the population asks it, so one without loads back as before (R-15).
        if (r.twoWay().asks()) {
            p.put("two_way_share", r.twoWay().share());
            p.put("two_way_reference_size", r.twoWay().referenceSize());
            p.put("two_way_reference_bid_offer_bps", r.twoWay().referenceBidOfferBps());
            p.put("two_way_size_power", r.twoWay().sizePower());
            p.put("two_way_bid_offer_power", r.twoWay().bidOfferPower());
        }
        // Counters only where the population counters (T-0121, F-007 R-16).
        if (r.counters().counters()) {
            p.put("counter_share", r.counters().share());
            p.put("counter_reference_size", r.counters().referenceSize());
            p.put("counter_reference_bid_offer_bps", r.counters().referenceBidOfferBps());
            p.put("counter_size_power", r.counters().sizePower());
            p.put("counter_bid_offer_power", r.counters().bidOfferPower());
            p.put("counter_fraction", r.counters().fraction());
            put(p, "counter_margin_ticks", symbols, s -> r.instrument(s).counterMarginTicks());
        }
        if (r.twoWay().asks() || r.counters().counters() || windows.bidOfferPower() > 0.0) {
            put(p, "bid_offer_bps", symbols, s -> r.instrument(s).bidOfferBps());
        }
        signal(node, scenario, symbols, s -> r.instrument(s).observationNoiseTicks(), r.observationRateHz());
    }

    /** A requester's {@code response_window} and the references its powers read. */
    private static void responseWindow(final ObjectNode p, final KindParameters.RfqRequester.Windows windows) {
        // Windows only where given (T-0129, F-007 R-18), the references only where their power reads them.
        if (windows.responseWindowNanos() > 0L) {
            p.put("response_window", Durations.format(windows.responseWindowNanos()));
            if (windows.sizePower() > 0.0) {
                p.put("response_window_size_power", windows.sizePower());
                p.put("response_window_reference_size", windows.referenceSize());
            }
            if (windows.bidOfferPower() > 0.0) {
                p.put("response_window_bid_offer_power", windows.bidOfferPower());
                p.put("response_window_reference_bid_offer_bps", windows.referenceBidOfferBps());
            }
        }
    }

    private static void rfqDealer(final ObjectNode node, final ObjectNode p, final Scenario scenario,
                                  final List<String> symbols, final KindParameters.RfqDealer d) {
        put(p, "half_spread_ticks", symbols, s -> d.instrument(s).halfSpreadTicks());
        put(p, "reference_size", symbols, s -> d.instrument(s).referenceSize());
        put(p, "inventory_limit", symbols, s -> d.instrument(s).inventoryLimit());
        put(p, "skew_lot_size", symbols, s -> d.instrument(s).skewLotSize());
        put(p, "skew_ticks_per_lot", symbols, s -> d.instrument(s).skewTicksPerLot());
        put(p, "max_skew_ticks", symbols, s -> d.instrument(s).maxSkewTicks());
        put(p, "requote_threshold_ticks", symbols, s -> d.instrument(s).requoteThresholdTicks());
        p.put("size_premium", d.sizePremium());
        p.put("pass_probability", d.passProbability());
        p.put("response_time", Durations.format(d.responseTimeNanos()));
        p.put("learning_rate", d.learningRate());
        // What a dealer learns (T-0123, F-007 R-17), only where it differs from the default.
        if (d.coverWeight() != KindParameters.RfqDealer.DEFAULT_COVER_WEIGHT) {
            p.put("cover_weight", d.coverWeight());
        }
        if (d.priceWeight() != KindParameters.RfqDealer.DEFAULT_PRICE_WEIGHT) {
            p.put("price_weight", d.priceWeight());
        }
        p.put("spread_multiplier_min", d.spreadMultiplierMin());
        p.put("spread_multiplier_max", d.spreadMultiplierMax());
        p.put("request_timeout", Durations.format(d.requestTimeoutNanos()));
        p.put("status_wait", Durations.format(d.statusWaitNanos()));
        // A list's lines only where they are answered otherwise than single requests (F-007 R-13).
        if (d.listPassProbability() != d.passProbability()) {
            p.put("list_pass_probability", d.listPassProbability());
        }
        if (d.listResponseTimeNanos() != d.responseTimeNanos()) {
            p.put("list_response_time", Durations.format(d.listResponseTimeNanos()));
        }
        if (d.quotesTwoWay()) {
            p.put("two_way_premium", d.twoWayPremium());
        }
        // Its quotes' life only where given (T-0129), a line's only where it differs.
        if (d.quoteLifeNanos() > 0L) {
            p.put("quote_life", Durations.format(d.quoteLifeNanos()));
        }
        if (d.listQuoteLifeNanos() != d.quoteLifeNanos()) {
            p.put("list_quote_life", Durations.format(d.listQuoteLifeNanos()));
        }
        if (d.answersCounters()) {
            put(p, "counter_min_edge_ticks", symbols, s -> d.instrument(s).counterMinEdgeTicks());
            p.put("counter_requote_probability", d.counterRequoteProbability());
        }
        signal(node, scenario, symbols, s -> d.instrument(s).observationNoiseTicks(), d.observationRateHz());
    }

    /** A population's {@code private_signal}: its noise as a price, by instrument, and its rate. */
    private static void signal(final ObjectNode node, final Scenario scenario, final List<String> symbols,
                               final Function<String, Double> noiseTicks, final double rateHz) {
        final ObjectNode signal = node.putObject("private_signal");
        put(signal, "sigma_n", symbols, s -> Forms.toPrice(noiseTicks.apply(s), scenario.instrument(s).tickSize()));
        signal.put("observation_rate_hz", rateHz);
    }

    /** One number if every instrument has the same value, else {@code per_instrument}. */
    private static void put(final ObjectNode parent, final String key, final List<String> symbols,
                            final Function<String, Object> value) {
        if (symbols.isEmpty()) {
            return;
        }
        final Object first = value.apply(symbols.get(0));
        boolean same = true;
        for (final String symbol : symbols) {
            same &= value.apply(symbol).equals(first);
        }
        if (same) {
            parent.set(key, number(first));
            return;
        }
        final ObjectNode each = parent.putObject(key).putObject(Forms.PER_INSTRUMENT);
        for (final String symbol : symbols) {
            each.set(symbol, number(value.apply(symbol)));
        }
    }

    private static JsonNode number(final Object value) {
        return switch (value) {
            case Long l -> NODES.numberNode(l);
            case Double d -> NODES.numberNode(d);
            case BigDecimal b -> NODES.numberNode(b);
            default -> throw new IllegalArgumentException("not a number: " + value);
        };
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.config.ScenarioException.Problem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.within;

/**
 * F-007 R-16, AC-20 (T-0121): the RFQ populations' counter settings,
 * read, refused and written back.
 */
final class RfqCountersScenarioTest {

    /** Ticks in one basis point of a price of 100 at 1/256: 0.01 / 0.00390625. */
    private static final double TICKS_PER_BP = 2.56;
    private static final double CLOSE = 1e-9;

    private static final String BOND = """
            schema_version: 1
            scenario: { id: rfq }
            instruments:
              - id: UST10Y
                tick_size: 0.00390625
                starting_price: 100
                lot_size: 1000000
                price_basis: PERCENT_OF_PAR
                asset_class: GOVERNMENT_BOND
                fundamental: { kappa: 0.0001, sigma_s: 0.01 }
              - id: UST2Y
                tick_size: 0.00390625
                starting_price: 100
                lot_size: 1000000
                price_basis: PERCENT_OF_PAR
                asset_class: GOVERNMENT_BOND
                fundamental: { kappa: 0.0001, sigma_s: 0.01 }
            populations:
            """;
    private static final String SIGNAL = "    private_signal: { sigma_n_bps: 0.5, observation_rate_hz: 2 }\n";
    private static final String DEALERS = """
              dealers:
                kind: RfqDealerAgent
                count: 2
                instruments: ALL
                parameters: { half_spread_ticks: 2, reference_size: 1000000, inventory_limit: 10000000%s }
            """ + SIGNAL;
    private static final String CLIENTS = """
              clients:
                kind: RfqRequesterAgent
                count: 1
                instruments: ALL
                parameters: { request_rate_hz: 1, order_size: 1000000, max_position: 5000000, max_cost_ticks: 3,
                              %s }
            """ + SIGNAL;
    private static final String COUNTERS = "counter_share: 0.4, counter_reference_size: 5000000, "
            + "counter_reference_bid_offer_bps: 2.72, ";
    private static final String EDGE = ", counter_min_edge_ticks: 1";
    private static final String AT = "populations.clients.parameters";

    @TempDir
    private Path directory;

    @Test
    void theCounterSettingsFromTheTableAreReadAndWrittenBackEqual() throws IOException {
        Files.writeString(directory.resolve("instruments.csv"), """
                symbol,price,rfq_spread_bps
                UST2Y,100,1.2
                UST10Y,100,4
                """);
        final Scenario scenario = ScenarioLoader.load(Files.writeString(directory.resolve("scenario.yaml"), """
                schema_version: 1
                scenario: { id: rfq-counters }
                instruments:
                  table: instruments.csv
                  tick_size: 0.00390625
                  lot_size: 1000000
                  price_basis: PERCENT_OF_PAR
                  asset_class: GOVERNMENT_BOND
                  fundamental: { kappa: 0.0001, sigma_s: 0.01 }
                populations:
                """ + CLIENTS.formatted(COUNTERS + "counter_size_power: 0.5, counter_bid_offer_power: 1, "
                + "counter_fraction: 0.25, counter_margin_bps: { column: rfq_spread_bps, times: 0.5 }, "
                + "bid_offer_bps: { column: rfq_spread_bps }")
                + DEALERS.formatted(", counter_min_edge_bps: { column: rfq_spread_bps, times: 0.25 }, "
                + "counter_requote_probability: 0.3")));

        final KindParameters.RfqRequester p = (KindParameters.RfqRequester) scenario.population("clients").parameters();
        assertThat(p.counters()).isEqualTo(new KindParameters.RfqRequester.Counters(0.4, 5_000_000L, 2.72, 0.5, 1.0,
                0.25));
        assertThat(p.counters().counters()).isTrue();
        assertThat(p.instrument("UST2Y").counterMarginTicks()).isCloseTo(0.6 * TICKS_PER_BP, within(CLOSE));
        assertThat(p.instrument("UST10Y").counterMarginTicks()).isCloseTo(2.0 * TICKS_PER_BP, within(CLOSE));
        assertThat(p.instrument("UST2Y").bidOfferBps()).isEqualTo(1.2);
        assertThat(p.twoWay().asks()).as("bid_offer_bps is read for counters without two-way").isFalse();
        final KindParameters.RfqDealer d = (KindParameters.RfqDealer) scenario.population("dealers").parameters();
        assertThat(d.answersCounters()).isTrue();
        assertThat(d.counterRequoteProbability()).isEqualTo(0.3);
        assertThat(d.instrument("UST2Y").counterMinEdgeTicks()).isCloseTo(0.3 * TICKS_PER_BP, within(CLOSE));
        assertThat(d.instrument("UST10Y").counterMinEdgeTicks()).isCloseTo(1.0 * TICKS_PER_BP, within(CLOSE));

        final String written = ScenarioWriter.write(scenario);
        assertThat(written).contains("counter_share", "counter_margin_ticks", "bid_offer_bps",
                "counter_min_edge_ticks", "counter_requote_probability");
        final Scenario back = ScenarioLoader.parse("rfq-counters", written);
        assertThat(back.population("clients").parameters()).isEqualTo(p);
        assertThat(back.population("dealers").parameters()).isEqualTo(d);
    }

    @Test
    void theDefaultsAreOneForThePowersAHalfForTheFractionAndAHalfForTheReQuoteChance() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND + CLIENTS.formatted(COUNTERS
                + "counter_margin_ticks: 1, bid_offer_bps: 2") + DEALERS.formatted(EDGE));

        final KindParameters.RfqRequester p = (KindParameters.RfqRequester) scenario.population("clients").parameters();
        assertThat(p.counters().sizePower()).isEqualTo(1.0);
        assertThat(p.counters().bidOfferPower()).isEqualTo(1.0);
        assertThat(p.counters().fraction()).isEqualTo(0.5);
        assertThat(p.instrument("UST2Y").counterMarginTicks()).isEqualTo(1.0);
        final KindParameters.RfqDealer d = (KindParameters.RfqDealer) scenario.population("dealers").parameters();
        assertThat(d.counterRequoteProbability()).isEqualTo(0.5);
        assertThat(d.instrument("UST10Y").counterMinEdgeTicks()).isEqualTo(1.0);
    }

    @Test
    void withoutThemNothingIsCounteredOrAnsweredAndNoKeyIsWritten() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND + CLIENTS.formatted("quote_wait: 2s")
                + DEALERS.formatted(""));

        final KindParameters.RfqRequester p = (KindParameters.RfqRequester) scenario.population("clients").parameters();
        assertThat(p.counters().counters()).isFalse();
        assertThat(p.instrument("UST2Y").counterMarginTicks()).isZero();
        final KindParameters.RfqDealer d = (KindParameters.RfqDealer) scenario.population("dealers").parameters();
        assertThat(d.answersCounters()).isFalse();
        assertThat(d.instrument("UST2Y").counterMinEdgeTicks()).isNaN();
        assertThat(ScenarioWriter.write(scenario)).doesNotContain("counter_", "bid_offer_bps");
    }

    @Test
    void aShareOfZeroCountersNoneAndNeedsNothingElse() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND + CLIENTS.formatted("counter_share: 0")
                + DEALERS.formatted(""));

        assertThat(((KindParameters.RfqRequester) scenario.population("clients").parameters()).counters().counters())
                .isFalse();
    }

    @Test
    void eachBadSettingIsRefusedAtItsPlace() {
        final String at = AT + ".";
        assertThat(locations(BOND + CLIENTS.formatted("counter_share: 1.5, counter_reference_size: 1, "
                + "counter_reference_bid_offer_bps: 1, counter_margin_ticks: 1, bid_offer_bps: 1")
                + DEALERS.formatted(EDGE))).contains(at + "counter_share");
        assertThat(locations(BOND + CLIENTS.formatted("counter_share: 0.1, counter_reference_bid_offer_bps: 1, "
                + "counter_margin_ticks: 1, bid_offer_bps: 1") + DEALERS.formatted(EDGE))).as("no reference size")
                .contains(at + "counter_reference_size");
        assertThat(locations(BOND + CLIENTS.formatted("counter_share: 0.1, counter_reference_size: 1, "
                + "counter_margin_ticks: 1, bid_offer_bps: 1") + DEALERS.formatted(EDGE)))
                .as("no reference bid-offer").contains(at + "counter_reference_bid_offer_bps");
        assertThat(problems(BOND + CLIENTS.formatted(COUNTERS + "bid_offer_bps: 1") + DEALERS.formatted(EDGE)))
                .as("no margin").anySatisfy(p -> {
                    assertThat(p.location()).isEqualTo(AT);
                    assertThat(p.message()).contains("counter_margin_ticks", "counter_margin_bps");
                });
        assertThat(locations(BOND + CLIENTS.formatted(COUNTERS + "counter_margin_ticks: 1")
                + DEALERS.formatted(EDGE))).as("no bid_offer_bps").contains(at + "bid_offer_bps");
        assertThat(locations(BOND + CLIENTS.formatted(COUNTERS + "counter_margin_ticks: 1, bid_offer_bps: 1, "
                + "counter_fraction: 1") + DEALERS.formatted(EDGE)))
                .anyMatch(l -> l.startsWith(at + "counter_fraction"));
        assertThat(locations(BOND + CLIENTS.formatted(COUNTERS + "counter_margin_ticks: 1, bid_offer_bps: 1, "
                + "counter_size_power: 5") + DEALERS.formatted(EDGE)))
                .anyMatch(l -> l.startsWith(at + "counter_size_power"));
        assertThat(locations(BOND + CLIENTS.formatted("counter_reference_size: 1, counter_margin_ticks: 1, "
                + "counter_fraction: 0.5") + DEALERS.formatted(EDGE))).as("read only with counter_share")
                .contains(at + "counter_reference_size", at + "counter_margin_ticks", at + "counter_fraction");
        assertThat(locations(BOND + CLIENTS.formatted("bid_offer_bps: 1") + DEALERS.formatted("")))
                .as("bid_offer_bps with neither two-way nor counters").contains(at + "bid_offer_bps");
        assertThat(locations(BOND + CLIENTS.formatted("quote_wait: 2s")
                + DEALERS.formatted(", counter_requote_probability: 0.5")))
                .as("a re-quote chance without a least edge")
                .contains("populations.dealers.parameters.counter_requote_probability");
        assertThat(locations(BOND + CLIENTS.formatted("quote_wait: 2s")
                + DEALERS.formatted(EDGE + ", counter_requote_probability: 1.5")))
                .contains("populations.dealers.parameters.counter_requote_probability");
    }

    @Test
    void counteringWhereNoSimulatedDealerAnswersIsRefusedButNotWithoutDealers() {
        final String countering = COUNTERS + "counter_margin_ticks: 1, bid_offer_bps: 2";
        assertThat(locations(BOND + CLIENTS.formatted(countering) + DEALERS.formatted("")))
                .contains(AT + ".counter_share");
        // No dealer population: the dealers are the market's.
        final Scenario alone = ScenarioLoader.parse("rfq", BOND + CLIENTS.formatted(countering));
        assertThat(((KindParameters.RfqRequester) alone.population("clients").parameters()).counters().counters())
                .isTrue();
    }

    @Test
    void theKeysAreRefusedOnAnotherKind() {
        assertThat(problems(BOND + DEALERS.formatted(", counter_share: 0.1")))
                .anySatisfy(p -> assertThat(p.location() + " " + p.message()).contains("counter_share"));
        assertThat(problems(BOND + CLIENTS.formatted("counter_min_edge_ticks: 1") + DEALERS.formatted(EDGE)))
                .anySatisfy(p -> assertThat(p.location() + " " + p.message()).contains("counter_min_edge_ticks"));
    }

    private static List<String> locations(final String yaml) {
        return problems(yaml).stream().map(Problem::location).toList();
    }

    private static List<Problem> problems(final String yaml) {
        final ScenarioException refused =
                catchThrowableOfType(ScenarioException.class, () -> ScenarioLoader.parse("test", yaml));
        assertThat(refused).as("the scenario should have been refused").isNotNull();
        return refused.problems();
    }
}

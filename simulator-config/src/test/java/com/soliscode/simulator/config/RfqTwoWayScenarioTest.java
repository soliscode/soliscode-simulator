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

/**
 * F-007 R-15, AC-19 (T-0124): the RFQ populations' two-way settings,
 * read, refused and written back.
 */
final class RfqTwoWayScenarioTest {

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
    private static final String TWO_WAY = "two_way_share: 0.15, two_way_reference_size: 5000000, "
            + "two_way_reference_bid_offer_bps: 2.72, ";
    private static final String PREMIUM = ", two_way_premium: 0.25";

    @TempDir
    private Path directory;

    @Test
    void theTwoWaySettingsFromTheTableAreReadAndWrittenBackEqual() throws IOException {
        Files.writeString(directory.resolve("instruments.csv"), """
                symbol,price,rfq_spread_bps
                UST2Y,100,1.2
                UST10Y,100,4
                """);
        final Scenario scenario = ScenarioLoader.load(Files.writeString(directory.resolve("scenario.yaml"), """
                schema_version: 1
                scenario: { id: rfq-two-way }
                instruments:
                  table: instruments.csv
                  tick_size: 0.00390625
                  lot_size: 1000000
                  price_basis: PERCENT_OF_PAR
                  asset_class: GOVERNMENT_BOND
                  fundamental: { kappa: 0.0001, sigma_s: 0.01 }
                populations:
                """ + CLIENTS.formatted(TWO_WAY + "two_way_size_power: 0.5, two_way_bid_offer_power: 0.75, "
                + "bid_offer_bps: { column: rfq_spread_bps, times: 2 }") + DEALERS.formatted(PREMIUM)));

        final KindParameters.RfqRequester p = (KindParameters.RfqRequester) scenario.population("clients").parameters();
        assertThat(p.twoWay()).isEqualTo(new KindParameters.RfqRequester.TwoWay(0.15, 5_000_000L, 2.72, 0.5, 0.75));
        assertThat(p.instrument("UST2Y").bidOfferBps()).isEqualTo(2.4);
        assertThat(p.instrument("UST10Y").bidOfferBps()).isEqualTo(8.0);
        final KindParameters.RfqDealer d = (KindParameters.RfqDealer) scenario.population("dealers").parameters();
        assertThat(d.quotesTwoWay()).isTrue();
        assertThat(d.twoWayPremium()).isEqualTo(0.25);

        final String written = ScenarioWriter.write(scenario);
        assertThat(written).contains("two_way_share", "bid_offer_bps", "two_way_premium");
        final Scenario back = ScenarioLoader.parse("rfq-two-way", written);
        assertThat(back.population("clients").parameters()).isEqualTo(p);
        assertThat(back.population("dealers").parameters()).isEqualTo(d);
    }

    @Test
    void theDefaultPowersAreOne() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND + CLIENTS.formatted(TWO_WAY + "bid_offer_bps: 2")
                + DEALERS.formatted(PREMIUM));

        final KindParameters.RfqRequester p = (KindParameters.RfqRequester) scenario.population("clients").parameters();
        assertThat(p.twoWay().sizePower()).isEqualTo(1.0);
        assertThat(p.twoWay().bidOfferPower()).isEqualTo(1.0);
    }

    @Test
    void withoutThemNothingIsAskedOrQuotedTwoWayAndNoKeyIsWritten() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND + CLIENTS.formatted("quote_wait: 2s")
                + DEALERS.formatted(""));

        final KindParameters.RfqRequester p = (KindParameters.RfqRequester) scenario.population("clients").parameters();
        assertThat(p.twoWay().asks()).isFalse();
        assertThat(p.instrument("UST2Y").bidOfferBps()).isZero();
        assertThat(((KindParameters.RfqDealer) scenario.population("dealers").parameters()).quotesTwoWay()).isFalse();
        assertThat(ScenarioWriter.write(scenario)).doesNotContain("two_way", "bid_offer_bps");
    }

    @Test
    void aShareOfZeroAsksNoneAndNeedsNothingElse() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND + CLIENTS.formatted("two_way_share: 0")
                + DEALERS.formatted(""));

        assertThat(((KindParameters.RfqRequester) scenario.population("clients").parameters()).twoWay().asks())
                .isFalse();
    }

    @Test
    void eachBadSettingIsRefusedAtItsPlace() {
        final String at = "populations.clients.parameters.";
        assertThat(locations(BOND + CLIENTS.formatted("two_way_share: 1.5, two_way_reference_size: 1, "
                + "two_way_reference_bid_offer_bps: 1, bid_offer_bps: 1") + DEALERS.formatted(PREMIUM)))
                .contains(at + "two_way_share");
        assertThat(locations(BOND + CLIENTS.formatted("two_way_share: 0.1, two_way_reference_bid_offer_bps: 1, "
                + "bid_offer_bps: 1") + DEALERS.formatted(PREMIUM))).as("no reference size")
                .contains(at + "two_way_reference_size");
        assertThat(locations(BOND + CLIENTS.formatted("two_way_share: 0.1, two_way_reference_size: 0.5, "
                + "two_way_reference_bid_offer_bps: 1, bid_offer_bps: 1") + DEALERS.formatted(PREMIUM)))
                .as("not whole").anyMatch(l -> l.startsWith(at + "two_way_reference_size"));
        assertThat(locations(BOND + CLIENTS.formatted("two_way_share: 0.1, two_way_reference_size: 1, "
                + "bid_offer_bps: 1") + DEALERS.formatted(PREMIUM))).as("no reference bid-offer")
                .contains(at + "two_way_reference_bid_offer_bps");
        assertThat(locations(BOND + CLIENTS.formatted(TWO_WAY + "two_way_size_power: 5, bid_offer_bps: 1")
                + DEALERS.formatted(PREMIUM))).anyMatch(l -> l.startsWith(at + "two_way_size_power"));
        assertThat(locations(BOND + CLIENTS.formatted(TWO_WAY + "two_way_bid_offer_power: -1, bid_offer_bps: 1")
                + DEALERS.formatted(PREMIUM))).anyMatch(l -> l.startsWith(at + "two_way_bid_offer_power"));
        assertThat(locations(BOND + CLIENTS.formatted(TWO_WAY.substring(0, TWO_WAY.length() - 2))
                + DEALERS.formatted(PREMIUM))).as("no bid_offer_bps").contains(at + "bid_offer_bps");
        final List<Problem> zero = problems(BOND + CLIENTS.formatted(TWO_WAY + "bid_offer_bps: { per_instrument: "
                + "{ UST2Y: 1, UST10Y: 0 } }") + DEALERS.formatted(PREMIUM));
        assertThat(zero).as("0 for one instrument, named").anySatisfy(p -> {
            assertThat(p.location()).startsWith(at + "bid_offer_bps");
            assertThat(p.message()).contains("UST10Y").doesNotContain("UST2Y");
        });
        assertThat(locations(BOND + CLIENTS.formatted("two_way_reference_size: 1, bid_offer_bps: 1")
                + DEALERS.formatted(PREMIUM))).as("read only with two_way_share")
                .contains(at + "two_way_reference_size", at + "bid_offer_bps");
        assertThat(locations(BOND + CLIENTS.formatted("quote_wait: 2s")
                + DEALERS.formatted(", two_way_premium: -0.1")))
                .anyMatch(l -> l.startsWith("populations.dealers.parameters.two_way_premium"));
    }

    @Test
    void askingTwoWayWhereNoSimulatedDealerQuotesItIsRefusedButNotWithoutDealers() {
        assertThat(locations(BOND + CLIENTS.formatted(TWO_WAY + "bid_offer_bps: 2") + DEALERS.formatted("")))
                .contains("populations.clients.parameters.two_way_share");
        // No dealer population: the dealers are the market's.
        final Scenario alone = ScenarioLoader.parse("rfq", BOND + CLIENTS.formatted(TWO_WAY + "bid_offer_bps: 2"));
        assertThat(((KindParameters.RfqRequester) alone.population("clients").parameters()).twoWay().asks()).isTrue();
    }

    @Test
    void theKeysAreRefusedOnAnotherKind() {
        assertThat(problems(BOND + DEALERS.formatted(", two_way_share: 0.1")))
                .anySatisfy(p -> assertThat(p.location() + " " + p.message()).contains("two_way_share"));
        assertThat(problems(BOND + CLIENTS.formatted("two_way_premium: 0.25") + DEALERS.formatted(PREMIUM)))
                .anySatisfy(p -> assertThat(p.location() + " " + p.message()).contains("two_way_premium"));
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

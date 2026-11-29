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
 * F-007 R-18, AC-22 (T-0129): the RFQ populations' timers, the window
 * each instrument's formula gives, the refusals, and the scenario written
 * back.
 */
final class RfqTimersScenarioTest {

    private static final long SECOND = 1_000_000_000L;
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
    private static final String REFERENCE = "response_window_reference_bid_offer_bps";
    private static final String LISTS ="list_share: 0.1, list_lines_min: 2, list_lines_max: 2, ";

    @TempDir
    private Path directory;

    @Test
    void theWindowsFromTheTableAndTheLivesAreReadEachInstrumentsByTheFormulaAndWrittenBackEqual()
            throws IOException {
        Files.writeString(directory.resolve("instruments.csv"), """
                symbol,price,rfq_spread_bps,rfq_size
                UST2Y,100,1.36,4000000
                UST10Y,100,5.44,1000000
                """);
        final Scenario scenario = ScenarioLoader.load(Files.writeString(directory.resolve("scenario.yaml"), """
                schema_version: 1
                scenario: { id: rfq-timers }
                instruments:
                  table: instruments.csv
                  tick_size: 0.00390625
                  lot_size: 1000000
                  price_basis: PERCENT_OF_PAR
                  asset_class: GOVERNMENT_BOND
                  fundamental: { kappa: 0.0001, sigma_s: 0.01 }
                populations:
                  clients:
                    kind: RfqRequesterAgent
                    count: 1
                    instruments: ALL
                    parameters: { request_rate_hz: 1, order_size: { column: rfq_size }, max_position: 50000000,
                                  max_cost_ticks: 3, list_share: 0.1, list_response_window: 30s,
                                  response_window: 5s, response_window_reference_size: 1000000,
                                  response_window_reference_bid_offer_bps: 2.72, response_window_size_power: 0.5,
                                  response_window_bid_offer_power: 1, bid_offer_bps: { column: rfq_spread_bps } }
                """ + SIGNAL + DEALERS.formatted(", quote_life: 3s, list_quote_life: 15s")));

        final KindParameters.RfqRequester p = (KindParameters.RfqRequester) scenario.population("clients").parameters();
        assertThat(p.windows()).isEqualTo(new KindParameters.RfqRequester.Windows(5 * SECOND, 1_000_000L, 2.72, 0.5,
                1.0, 30 * SECOND));
        // UST2Y: 5 s x sqrt(4) x (1.36 / 2.72) = 5 s; UST10Y: 5 s x 1 x 2 = 10 s.
        final KindParameters.RfqRequester.Requesting two = p.instrument("UST2Y");
        final KindParameters.RfqRequester.Requesting ten = p.instrument("UST10Y");
        assertThat(p.windows().windowNanos(two.orderSize(), two.bidOfferBps())).isEqualTo(5 * SECOND);
        assertThat(p.windows().windowNanos(ten.orderSize(), ten.bidOfferBps())).isEqualTo(10 * SECOND);
        final KindParameters.RfqDealer d = (KindParameters.RfqDealer) scenario.population("dealers").parameters();
        assertThat(d.quoteLifeNanos()).isEqualTo(3 * SECOND);
        assertThat(d.listQuoteLifeNanos()).isEqualTo(15 * SECOND);

        final String written = ScenarioWriter.write(scenario);
        assertThat(written).contains("response_window", "list_response_window", "quote_life", "list_quote_life")
                .doesNotContain("quote_wait");
        final Scenario back = ScenarioLoader.parse("rfq-timers", written);
        assertThat(back.population("clients").parameters()).isEqualTo(p);
        assertThat(back.population("dealers").parameters()).isEqualTo(d);
    }

    @Test
    void withPowersOfZeroTheWindowIsTheSameEverywhereToTheMillisecondAndAtLeastOne() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND + CLIENTS.formatted("response_window: 2500ms")
                + DEALERS.formatted(", quote_life: 3s"));

        final KindParameters.RfqRequester p = (KindParameters.RfqRequester) scenario.population("clients").parameters();
        assertThat(p.windows().windowNanos(1_000_000L, 0.0)).isEqualTo(2_500_000_000L);
        assertThat(p.windows().windowNanos(9_000_000L, 0.0)).isEqualTo(2_500_000_000L);
        final KindParameters.RfqRequester.Windows tiny = new KindParameters.RfqRequester.Windows(1_400L, 1L, 1.0,
                1.0, 0.0, 0L);
        assertThat(tiny.windowNanos(1L, 0.0)).as("at least a millisecond").isEqualTo(1_000_000L);
        assertThat(new KindParameters.RfqRequester.Windows(1_000_000_000L, 2L, 1.0, 1.0, 0.0, 0L)
                .windowNanos(3L, 0.0)).as("to the millisecond").isEqualTo(1_500_000_000L);
        final KindParameters.RfqDealer d = (KindParameters.RfqDealer) scenario.population("dealers").parameters();
        assertThat(d.listQuoteLifeNanos()).as("a line's life defaults to a single request's")
                .isEqualTo(3 * SECOND);
        assertThat(ScenarioWriter.write(scenario)).doesNotContain("list_quote_life", "response_window_");
    }

    @Test
    void withoutThemThereIsNoWindowNoLifeAndNoKeyIsWritten() {
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND + CLIENTS.formatted(LISTS + "quote_wait: 2s")
                + DEALERS.formatted(""));

        final KindParameters.RfqRequester p = (KindParameters.RfqRequester) scenario.population("clients").parameters();
        assertThat(p.windows()).isEqualTo(KindParameters.RfqRequester.Windows.NONE);
        assertThat(((KindParameters.RfqDealer) scenario.population("dealers").parameters()).quoteLifeNanos())
                .isZero();
        assertThat(ScenarioWriter.write(scenario)).doesNotContain("window", "quote_life").contains("quote_wait");
    }

    @Test
    void eachBadSettingIsRefusedAtItsPlace() {
        final String at = "populations.clients.parameters.";
        assertThat(locations(BOND + CLIENTS.formatted("response_window_size_power: 1, "
                + "response_window_reference_size: 1") + DEALERS.formatted(""))).as("read only with a window")
                .contains(at + "response_window_size_power", at + "response_window_reference_size");
        assertThat(locations(BOND + CLIENTS.formatted("response_window: 5s, response_window_size_power: 0.5")
                + DEALERS.formatted(""))).as("a power without its reference")
                .contains(at + "response_window_reference_size");
        assertThat(locations(BOND + CLIENTS.formatted("response_window: 5s, response_window_bid_offer_power: 1, "
                + "response_window_reference_bid_offer_bps: 2.72") + DEALERS.formatted("")))
                .as("the bid-offer power without bid_offer_bps").contains(at + "bid_offer_bps");
        assertThat(locations(BOND + CLIENTS.formatted("response_window: 5s, quote_wait: 2s")
                + DEALERS.formatted(""))).contains(at + "quote_wait");
        assertThat(locations(BOND + CLIENTS.formatted(LISTS + "list_response_window: 30s, list_quote_wait: 20s")
                + DEALERS.formatted(""))).contains(at + "list_quote_wait");
        assertThat(locations(BOND + CLIENTS.formatted("list_response_window: 30s") + DEALERS.formatted("")))
                .as("without lists").contains(at + "list_response_window");
        assertThat(locations(BOND + CLIENTS.formatted("response_window: 0s") + DEALERS.formatted("")))
                .contains(at + "response_window");
        assertThat(locations(BOND + CLIENTS.formatted("response_window: 5s, response_window_size_power: 5, "
                + "response_window_reference_size: 1") + DEALERS.formatted("")))
                .anyMatch(l -> l.startsWith(at + "response_window_size_power"));
        assertThat(locations(BOND + CLIENTS.formatted("quote_gather: 200ms") + DEALERS.formatted(", quote_life: x")))
                .contains("populations.dealers.parameters.quote_life");
        assertThat(locations(BOND + CLIENTS.formatted("response_window: 5s, response_window_reference_size: 1, "
                + "response_window_reference_bid_offer_bps: 2") + DEALERS.formatted(""))).as("a reference alone")
                .contains(at + "response_window_reference_size", at + "response_window_reference_bid_offer_bps");
        assertThat(locations(BOND + CLIENTS.formatted(LISTS + "list_response_window: 500us")
                + DEALERS.formatted(", quote_life: 500us, list_quote_life: 900us"))).as("under a millisecond")
                .contains(at + "list_response_window", "populations.dealers.parameters.quote_life",
                        "populations.dealers.parameters.list_quote_life");
    }

    @Test
    void theBidOfferReferenceIsNeededWithItsPowerAsAFiniteNumberAbove0() {
        final String at = "populations.clients.parameters.response_window_reference_bid_offer_bps";
        final String needed = at + ": is needed with a response_window_bid_offer_power above 0, a number above 0; was ";
        for (final List<String> given : List.of(List.of("", "absent"), List.of(", " + REFERENCE + ": 0", "0"),
                List.of(", " + REFERENCE + ": x", "\"x\""), List.of(", " + REFERENCE + ": 1e400", "1E+400"))) {
            assertThat(problems(BOND + CLIENTS.formatted("bid_offer_bps: 2, response_window: 5s, "
                    + "response_window_bid_offer_power: 1" + given.get(0)) + DEALERS.formatted("")))
                    .as("given %s", given.get(0)).extracting(Problem::toString).contains(needed + given.get(1));
        }
    }

    @Test
    void aWindowReplacesQuoteWaitInTheTimeoutsCheck() {
        // quote_wait's default, 3 s, is not read beside a window: a 2 s timeout longer than every window is taken.
        final Scenario scenario = ScenarioLoader.parse("rfq", BOND + CLIENTS.formatted(LISTS
                + "response_window: 800ms, list_response_window: 1s, request_timeout: 2s, status_wait: 1s")
                + DEALERS.formatted(""));

        final KindParameters.RfqRequester p = (KindParameters.RfqRequester) scenario.population("clients").parameters();
        assertThat(p.requestTimeoutNanos()).isEqualTo(2 * SECOND);
        assertThat(ScenarioLoader.parse("rfq", ScenarioWriter.write(scenario)).population("clients").parameters())
                .isEqualTo(p);
    }

    @Test
    void aTimeoutNotLongerThanAWindowIsRefusedNamingTheInstrument() {
        final List<Problem> single = problems(BOND + CLIENTS.formatted("response_window: 30s, request_timeout: 60s, "
                + "response_window_size_power: 1, response_window_reference_size: 500000") + DEALERS.formatted(""));
        assertThat(single).anySatisfy(p -> {
            assertThat(p.location()).isEqualTo("populations.clients.parameters.request_timeout");
            assertThat(p.message()).contains("UST10Y", "UST2Y");
        });
        assertThat(locations(BOND + CLIENTS.formatted(LISTS + "list_response_window: 60s, request_timeout: 60s")
                + DEALERS.formatted(""))).contains("populations.clients.parameters.list_response_window");
    }

    @Test
    void theKeysAreRefusedOnAnotherKind() {
        assertThat(problems(BOND + DEALERS.formatted(", response_window: 5s")))
                .anySatisfy(p -> assertThat(p.location() + " " + p.message()).contains("response_window"));
        assertThat(problems(BOND + CLIENTS.formatted("quote_life: 3s") + DEALERS.formatted("")))
                .anySatisfy(p -> assertThat(p.location() + " " + p.message()).contains("quote_life"));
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

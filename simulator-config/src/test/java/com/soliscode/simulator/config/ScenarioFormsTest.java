/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.config.KindParameters.MarketMaker.Quoting;
import com.soliscode.simulator.config.Scenario.FundamentalSpec;
import com.soliscode.simulator.config.Scenario.InstrumentSpec;
import com.soliscode.simulator.config.Scenario.PhaseSpec;
import com.soliscode.simulator.config.Scenario.PopulationSpec;
import com.soliscode.simulator.config.ScenarioException.Problem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.within;

/**
 * Unit tests for the instrument table, the parameter forms, and the
 * division of a population's instruments between its agents (F-010
 * R-03 and R-04, AC-02 to AC-04).
 */
final class ScenarioFormsTest {

    private static final String HEADER = """
            schema_version: 1
            scenario: { id: forms }
            """;
    private static final String TABLE = """
            symbol,price,spread_bps,vol_pct,name
            AAA,230.00,4,1.5,Alpha
            BBB,20.05,20,3.0,Beta
            CCC,900.50,2,0.9,Gamma
            """;
    private static final String FROM_TABLE = HEADER + """
            instruments: { table: instruments.csv, tick_size: 0.01 }
            populations:
            """;

    @TempDir
    private Path directory;

    // ---- the instrument table (R-03, AC-02) --------------------------------

    @Test
    void everyRowOfTheTableShouldBeAnInstrumentInTableOrder() throws IOException {
        final Scenario scenario = load(TABLE, FROM_TABLE + maker("half_spread_ticks: 1, quote_size: 1"));

        assertThat(scenario.instruments()).extracting(InstrumentSpec::id).containsExactly("AAA", "BBB", "CCC");
        assertThat(scenario.instruments()).extracting(InstrumentSpec::startingPriceTicks)
                .containsExactly(23_000L, 2_005L, 90_050L);
        assertThat(scenario.instrument("AAA").tickSize()).isEqualTo(0.01);
        assertThat(scenario.instrument("AAA").lotSize()).as("the default lot").isEqualTo(1L);
        assertThat(scenario.instrument("AAA").fundamental()).as("no fundamental block given").isNull();
    }

    @Test
    void commentsBlankLinesQuotedFieldsAndTextColumnsShouldBeAllowed() throws IOException {
        final Scenario scenario = load("""
                # Where the figures came from, and when.

                symbol,name,price
                AAA,"Alpha, \"\"the first\"\"",230.00
                # a comment between rows
                BBB,Beta,20.05
                """, FROM_TABLE + maker("half_spread_ticks: 1, quote_size: 1"));

        assertThat(scenario.instruments()).extracting(InstrumentSpec::id).containsExactly("AAA", "BBB");
    }

    @Test
    void aBadRowShouldBeRefusedNamingIt() throws IOException {
        final List<Problem> problems = problems("""
                symbol,price,spread_bps
                AAA,230.00,4
                BBB,20.05
                AAA,231.00,4
                CCC,900.505,2
                DDD,lots,2
                ,10.00,2
                """, FROM_TABLE + maker("half_spread_ticks: 1, quote_size: 1"));

        assertThat(problems).extracting(Problem::toString).containsExactlyInAnyOrder(
                "instruments.table: instruments.csv line 3: 2 field(s) where the header has 3",
                "instruments.table: instruments.csv line 4: symbol AAA is repeated; first given on line 2",
                "instruments.table: instruments.csv line 5 (CCC): the price 900.505 is not a positive whole number "
                        + "of ticks of 0.01",
                "instruments.table: instruments.csv line 6 (DDD): price is not a number: 'lots'",
                "instruments.table: instruments.csv line 7: no symbol");
    }

    @Test
    void aMissingColumnShouldBeRefused() throws IOException {
        final List<Problem> problems = problems("symbol,last\nAAA,230.00\n",
                FROM_TABLE + maker("half_spread_ticks: 1, quote_size: 1"));

        assertThat(problems).extracting(Problem::message).anySatisfy(m -> assertThat(m)
                .isEqualTo("instruments.csv header: the required column price is missing; the columns are "
                        + "[symbol, last]"));
    }

    @Test
    void aMissingTableShouldBeRefused() {
        assertThatThrownBy(() -> ScenarioLoader.load(write(null, FROM_TABLE + maker("half_spread_ticks: 1, "
                + "quote_size: 1")))).isInstanceOf(ScenarioException.class)
                .hasMessageContaining("instruments.table: instruments.csv cannot be read");
    }

    @Test
    void aScenarioGivenAsTextShouldNotTakeATable() {
        final ScenarioException refused = catchThrowableOfType(ScenarioException.class, () ->
                ScenarioLoader.parse("text", FROM_TABLE + maker("half_spread_ticks: 1, quote_size: 1")));

        assertThat(refused.problems()).extracting(Problem::toString)
                .contains("instruments.table: a scenario given as text cannot read a table; load it from a file");
    }

    // ---- parameter forms (R-04, AC-03) -------------------------------------

    @Test
    void eachFormOfAWholeTickParameterShouldExpandPerInstrument() throws IOException {
        assertThat(halfSpreads("half_spread_ticks: 3")).containsExactly(3L, 3L, 3L);
        assertThat(halfSpreads("half_spread_ticks: { per_instrument: { AAA: 3, BBB: 1, CCC: 7 } }"))
                .containsExactly(3L, 1L, 7L);
        assertThat(halfSpreads("half_spread_bps: 1.5"))
                .as("23000, 2005, 90050 ticks x 1.5 bp = 3.45, 0.30, 13.51: rounded, and at least one tick")
                .containsExactly(3L, 1L, 14L);
        assertThat(halfSpreads("half_spread_bps: { column: spread_bps, times: 0.5 }"))
                .as("2, 10, 1 bp: 4.6, 2.005, 9.005 ticks").containsExactly(5L, 2L, 9L);
        assertThat(halfSpreads("half_spread_ticks: { column: spread_bps }")).containsExactly(4L, 20L, 2L);
    }

    @Test
    void aNotionalSizeShouldRoundToTheLotAndBeAtLeastOneLot() throws IOException {
        final Scenario scenario = load(TABLE, HEADER + """
                instruments: { table: instruments.csv, tick_size: 0.01, lot_size: 100 }
                populations:
                """ + maker("half_spread_ticks: 1, quote_notional: 25000, inventory_limit_notional: 1000000"));
        final KindParameters.MarketMaker p = (KindParameters.MarketMaker) scenario.population("makers").parameters();

        assertThat(p.instrument("AAA").quoteSize()).as("108.7 shares: one lot").isEqualTo(100L);
        assertThat(p.instrument("BBB").quoteSize()).as("1246.9 shares: twelve lots").isEqualTo(1_200L);
        assertThat(p.instrument("CCC").quoteSize()).as("27.8 shares: rounds to none, so one lot").isEqualTo(100L);
        assertThat(p.instrument("BBB").inventoryLimit()).as("49875.3 shares").isEqualTo(49_900L);
        assertThat(p.instrument("BBB").skewLotSize()).as("defaults to the quote size").isEqualTo(1_200L);
        assertThat(p.instrument("CCC").maxSkewTicks()).as("defaults to the half spread").isEqualTo(1L);
    }

    @Test
    void everyKindShouldTakeItsRelativeForms() throws IOException {
        final Scenario scenario = load(TABLE, HEADER + """
                instruments:
                  table: instruments.csv
                  tick_size: 0.01
                  fundamental: { kappa: 0.001, sigma_s: 0.05 }
                populations:
                  makers:
                    kind: MarketMakerAgent
                    count: 1
                    instruments: ALL
                    parameters:
                      half_spread_bps: 1
                      quote_notional: 23000
                      inventory_limit_notional: 230000
                      skew_lot_notional: 4600
                      skew_bps_per_lot: 0.5
                      max_skew_bps: 2
                  momentum:
                    kind: MomentumAgent
                    count: 1
                    instruments: [AAA]
                    parameters: { short_window: 2, long_window: 4, order_notional: 2300,
                                  max_position_notional: 23000, wakeup_rate_hz: 1 }
                  noise:
                    kind: NoiseAgent
                    count: 1
                    instruments: [AAA]
                    parameters: { wakeup_rate_hz: 1, order_notional: 4600, order_type: LIMIT,
                                  limit_price: { column: price, times: 0.99 } }
                  value:
                    kind: ValueAgent
                    count: 1
                    instruments: [AAA]
                    parameters: { threshold_bps: 3, order_notional: 2300, max_position_notional: 46000,
                                  wakeup_rate_hz: 1 }
                    private_signal: { sigma_n_bps: 10, observation_rate_hz: 1 }
                """);

        final Quoting maker = ((KindParameters.MarketMaker) scenario.population("makers").parameters())
                .instrument("AAA");
        assertThat(maker).isEqualTo(new Quoting(23_000L, 2L, 100L, 20L, 1L, 5L, 1_000L));
        assertThat(((KindParameters.Momentum) scenario.population("momentum").parameters()).instrument("AAA"))
                .isEqualTo(new KindParameters.Sizing(10L, 100L));
        assertThat(((KindParameters.Noise) scenario.population("noise").parameters()).instrument("AAA"))
                .as("227.70 a share").isEqualTo(new KindParameters.Noise.Orders(20L, 22_770L));
        assertThat(((KindParameters.Value) scenario.population("value").parameters()).instrument("AAA"))
                .isEqualTo(new KindParameters.Value.Trading(6.9, 10L, 200L, 23.0));
    }

    @Test
    void twoFormsOfOneParameterShouldBeRefused() throws IOException {
        final List<Problem> problems = problems(TABLE,
                FROM_TABLE + maker("half_spread_ticks: 2, half_spread_bps: 1, quote_size: 1, quote_notional: 100"));

        assertThat(problems).extracting(Problem::toString).containsExactlyInAnyOrder(
                "populations.makers.parameters.half_spread_bps: give half_spread_ticks or half_spread_bps, not both: "
                        + "they are two forms of one parameter",
                "populations.makers.parameters.quote_notional: give quote_size or quote_notional, not both: "
                        + "they are two forms of one parameter");
    }

    @Test
    void aFormAParameterDoesNotTakeShouldBeRefused() throws IOException {
        final List<Problem> problems = problems(TABLE, FROM_TABLE + maker(
                "half_spread_ticks: 1, quote_size: 1, requote_interval_bps: 4") + """
                  momentum:
                    kind: MomentumAgent
                    count: 1
                    instruments: ALL
                    parameters: { short_window: { column: spread_bps }, long_window: 4, order_size: 1,
                                  max_position: 1, wakeup_rate_hz: 1 }
                """);

        assertThat(problems).extracting(Problem::location).containsExactlyInAnyOrder(
                "populations.makers.parameters", "populations.momentum.parameters.short_window");
        assertThat(problems).extracting(Problem::toString).contains(
                "populations.momentum.parameters.short_window: takes one value for the whole population; "
                        + "it has no per_instrument or column form");
    }

    @Test
    void aRequiredParameterInNoFormShouldBeRefused() throws IOException {
        final List<Problem> problems = problems(TABLE, FROM_TABLE + """
                  makers:
                    kind: MarketMakerAgent
                    count: 1
                    instruments: ALL
                    parameters: { quote_size: 1 }
                """);

        assertThat(problems).extracting(Problem::toString)
                .containsExactly("populations.makers.parameters: needs half_spread_ticks or half_spread_bps",
                        "populations.makers.parameters: needs inventory_limit or inventory_limit_notional");
    }

    @Test
    void aPerInstrumentValueShouldBeGivenForEachInstrumentAndNoOther() throws IOException {
        final List<Problem> problems = problems(TABLE, FROM_TABLE + maker(
                "half_spread_ticks: { per_instrument: { AAA: 1, BBB: 2, ZZZ: 3 } }, quote_size: { per_instrument: "
                        + "{ AAA: 1, BBB: 1.5, CCC: 1 } }"));

        assertThat(problems).extracting(Problem::toString).containsExactlyInAnyOrder(
                "populations.makers.parameters.half_spread_ticks.per_instrument: no value for CCC; give one for "
                        + "each instrument the population trades: [AAA, BBB, CCC]",
                "populations.makers.parameters.half_spread_ticks.per_instrument.ZZZ: the population does not "
                        + "trade ZZZ",
                "populations.makers.parameters.quote_size: the value 1.5 for BBB is not a whole number of shares "
                        + "of at least 1");
    }

    @Test
    void aColumnShouldExistAndHoldANumberInEveryRowItIsReadFrom() throws IOException {
        final List<Problem> problems = problems("""
                symbol,price,spread_bps
                AAA,230.00,4
                BBB,20.05,n/a
                """, FROM_TABLE + maker("half_spread_bps: { column: spread_bps }, quote_size: { column: depth }"));

        assertThat(problems).extracting(Problem::toString).containsExactlyInAnyOrder(
                "populations.makers.parameters.half_spread_bps.column: instruments.csv line 3 (BBB): column "
                        + "spread_bps is not a number: 'n/a'",
                "populations.makers.parameters.quote_size.column: instruments.csv has no column depth; its columns "
                        + "are [symbol, price, spread_bps]");
    }

    @Test
    void aColumnWithoutATableShouldBeRefused() {
        final ScenarioException refused = catchThrowableOfType(ScenarioException.class, () ->
                ScenarioLoader.parse("t", HEADER + """
                        instruments: [ { id: AAA, starting_price: 10 } ]
                        populations:
                        """ + maker("half_spread_bps: { column: spread_bps }, quote_size: 1")));

        assertThat(refused.problems()).extracting(Problem::toString).containsExactly(
                "populations.makers.parameters.half_spread_bps.column: a column can be read only when the "
                        + "scenario's instruments come from a table (instruments: { table: ... })");
    }

    // ---- fundamental value -------------------------------------------------

    @Test
    void dailyVolatilityShouldBeSpreadOverTheSession() throws IOException {
        final Scenario regular = load(TABLE, HEADER + """
                instruments:
                  table: instruments.csv
                  tick_size: 0.01
                  fundamental: { kappa: { column: vol_pct, times: 0.001 }, daily_volatility_pct: { column: vol_pct } }
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"));
        final FundamentalSpec aaa = regular.instrument("AAA").fundamental();

        assertThat(aaa).isNotNull();
        assertThat(aaa.volatilityTicks()).as("23000 x 1.5%% / sqrt(23400)")
                .isCloseTo(23_000 * 0.015 / Math.sqrt(23_400), within(1e-9));
        assertThat(aaa.reversionPerSecond()).isCloseTo(0.0015, within(1e-15));
        assertThat(aaa.meanTicks()).as("r_bar defaults to the table price").isEqualTo(23_000.0);
        assertThat(aaa.initialValueTicks()).isEqualTo(23_000.0);

        final Scenario day = load(TABLE, HEADER + """
                instruments:
                  table: instruments.csv
                  tick_size: 0.01
                  fundamental: { kappa: 0, daily_volatility_pct: 2, session_length: 24h }
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"));
        assertThat(day.instrument("BBB").fundamental().volatilityTicks())
                .isCloseTo(2_005 * 0.02 / Math.sqrt(86_400), within(1e-12));
    }

    @Test
    void anInstrumentInAListShouldTakeTheRelativeVolatilityFormsToo() {
        final Scenario scenario = ScenarioLoader.parse("t", HEADER + """
                instruments:
                  - { id: AAA, tick_size: 0.01, starting_price: 230, fundamental: { kappa: 0, sigma_s_bps: 2 } }
                  - { id: BBB, tick_size: 0.01, starting_price: 20, fundamental: { kappa: 0, daily_volatility_pct: 1 } }
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"));

        assertThat(scenario.instrument("AAA").fundamental().volatilityTicks()).isEqualTo(4.6);
        assertThat(scenario.instrument("BBB").fundamental().volatilityTicks())
                .isCloseTo(2_000 * 0.01 / Math.sqrt(23_400), within(1e-12));
    }

    @Test
    void volatilityShouldBeGivenInExactlyOneForm() throws IOException {
        final List<Problem> problems = problems(TABLE, HEADER + """
                instruments:
                  table: instruments.csv
                  tick_size: 0.01
                  fundamental: { kappa: 0, sigma_s: 1, sigma_s_bps: 1, session_length: 6h30m }
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"));

        assertThat(problems).extracting(Problem::toString).containsExactly(
                "instruments.fundamental.sigma_s_bps: give sigma_s or sigma_s_bps, not both: they are two forms "
                        + "of one parameter");
    }

    @Test
    void theScenarioShouldKeepItsTradingDayForTheReportWithAnyFormOfVolatility() throws IOException {
        final Scenario daily = load(TABLE, HEADER + """
                instruments:
                  table: instruments.csv
                  tick_size: 0.01
                  fundamental: { kappa: 0, daily_volatility_pct: 2, session_length: 16h }
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"));
        final Scenario sigma = ScenarioLoader.parse("t", HEADER + """
                instruments:
                  - { id: AAA, tick_size: 0.01, starting_price: 230, fundamental: { kappa: 0, sigma_s: 0.01 } }
                  - { id: BBB, tick_size: 0.01, starting_price: 20,
                      fundamental: { kappa: 0, sigma_s: 0.01, session_length: 24h } }
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"));
        final Scenario none = ScenarioLoader.parse("t", HEADER + """
                instruments:
                  - { id: AAA, tick_size: 0.01, starting_price: 230,
                      fundamental: { kappa: 0, daily_volatility_pct: 1 } }
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"));

        assertThat(daily.sessionNanos()).isEqualTo(16L * 3_600_000_000_000L);
        assertThat(sigma.sessionNanos()).as("the report's day, with a volatility not given daily")
                .isEqualTo(24L * 3_600_000_000_000L);
        assertThat(none.sessionNanos()).as("none given: the default, 6h30m").isNull();
        assertThat(ScenarioLoader.parse("written", ScenarioWriter.write(daily))).isEqualTo(daily);
    }

    @Test
    void blocksThatDisagreeOnTheTradingDayShouldBeRefused() {
        final ScenarioException refused = catchThrowableOfType(ScenarioException.class,
                () -> ScenarioLoader.parse("t", HEADER + """
                        instruments:
                          - { id: AAA, tick_size: 0.01, starting_price: 230,
                              fundamental: { kappa: 0, daily_volatility_pct: 1, session_length: 16h } }
                          - { id: BBB, tick_size: 0.01, starting_price: 20,
                              fundamental: { kappa: 0, daily_volatility_pct: 1 } }
                        populations:
                        """ + maker("half_spread_ticks: 1, quote_size: 1")));

        assertThat(refused).isNotNull();
        assertThat(refused.problems()).extracting(Problem::toString).singleElement()
                .as("at the block, which has no session_length, and the default day as it is written")
                .satisfies(p -> assertThat(p).startsWith("instruments[1].fundamental: the trading day "
                        + "here is 6h30m, and at instruments[0].fundamental 16h"));

        final ScenarioException reversed = catchThrowableOfType(ScenarioException.class,
                () -> ScenarioLoader.parse("t", HEADER + """
                        instruments:
                          - { id: AAA, tick_size: 0.01, starting_price: 230,
                              fundamental: { kappa: 0, daily_volatility_pct: 1 } }
                          - { id: BBB, tick_size: 0.01, starting_price: 20,
                              fundamental: { kappa: 0, daily_volatility_pct: 1, session_length: 16h } }
                        populations:
                        """ + maker("half_spread_ticks: 1, quote_size: 1")));

        assertThat(reversed).isNotNull();
        assertThat(reversed.problems()).extracting(Problem::toString).singleElement()
                .as("at the key the block gives")
                .satisfies(p -> assertThat(p).startsWith("instruments[1].fundamental.session_length: the trading "
                        + "day here is 16h, and at instruments[0].fundamental 6h30m"));
    }

    // ---- jumps and a varying volatility (T-0073) ----------------------------

    @Test
    void jumpsAndAVaryingVolatilityShouldTakeTheTablesFiguresAndStayInsideTheVolatility() throws IOException {
        final Scenario scenario = load(TABLE, HEADER + """
                instruments:
                  table: instruments.csv
                  tick_size: 0.01
                  fundamental:
                    kappa: 0
                    daily_volatility_pct: { column: vol_pct }
                    jumps: { rate_per_hour: { column: vol_pct, times: 2 }, variance_share: 0.3, distribution: LAPLACE }
                    stochastic_volatility: { half_life: 2h, volatility_of_volatility: { column: vol_pct, times: 0.2 } }
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"));
        final FundamentalSpec bbb = scenario.instrument("BBB").fundamental();

        assertThat(bbb.jumps()).isNotNull();
        assertThat(bbb.jumps().ratePerHour()).isCloseTo(6.0, within(1e-12));
        assertThat(bbb.jumps().distribution()).isEqualTo(Scenario.JumpDistribution.LAPLACE);
        assertThat(bbb.jumps().ratePerHour() / 3_600.0 * Math.pow(bbb.jumps().sizeTicks(), 2))
                .as("the jumps carry 30%% of the variance a second")
                .isCloseTo(0.3 * bbb.volatilityTicks() * bbb.volatilityTicks(), within(1e-9));
        assertThat(bbb.stochasticVolatility()).isNotNull();
        assertThat(bbb.stochasticVolatility().halfLifeNanos()).isEqualTo(7_200_000_000_000L);
        assertThat(bbb.stochasticVolatility().volatilityOfVolatility()).isCloseTo(0.6, within(1e-12));
        assertThat(bbb.volatilityTicks()).as("the volatility is the table's, as without them")
                .isCloseTo(2_005 * 0.03 / Math.sqrt(23_400), within(1e-12));
    }

    @Test
    void aJumpSizeShouldTakeThePriceAndBasisPointForms() {
        final Scenario scenario = ScenarioLoader.parse("t", HEADER + """
                instruments:
                  - id: AAA
                    tick_size: 0.01
                    starting_price: 230
                    fundamental: { kappa: 0, sigma_s: 0.1, jumps: { rate_per_hour: 3, size: 0.5 } }
                  - id: BBB
                    tick_size: 0.01
                    starting_price: 200
                    fundamental: { kappa: 0, sigma_s: 0.1, jumps: { rate_per_hour: 3, size_bps: 25 } }
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"));

        assertThat(scenario.instrument("AAA").fundamental().jumps())
                .isEqualTo(new Scenario.JumpSpec(3.0, 50.0, Scenario.JumpDistribution.NORMAL));
        assertThat(scenario.instrument("BBB").fundamental().jumps().sizeTicks()).isEqualTo(50.0);
        assertThat(scenario.instrument("AAA").fundamental().stochasticVolatility()).isNull();
    }

    @Test
    void jumpsThatDoNotFitTheVolatilityAndAVaryingVolatilityWithoutAHalfLifeShouldBeRefused() throws IOException {
        final List<Problem> problems = problems(TABLE, HEADER + """
                instruments:
                  table: instruments.csv
                  tick_size: 0.01
                  fundamental:
                    kappa: 0
                    sigma_s: 0.1
                    jumps:
                      rate_per_hour: { per_instrument: { AAA: 3600, BBB: 0, CCC: 1 } }
                      variance_share: { per_instrument: { AAA: 1.5, BBB: 0.5, CCC: 1.5 } }
                    stochastic_volatility: { half_life: soon, volatility_of_volatility: 0.5 }
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"));

        assertThat(problems).extracting(Problem::toString).containsExactlyInAnyOrder(
                "instruments.fundamental.jumps.variance_share: the value 1.5 for AAA is not a fraction from 0 to 1",
                "instruments.fundamental.jumps.variance_share: jumps that never arrive carry no variance; give BBB "
                        + "a rate_per_hour above zero",
                "instruments.fundamental.jumps.variance_share: the value 1.5 for CCC is not a fraction from 0 to 1",
                "instruments.fundamental.stochastic_volatility.half_life: 'soon' is not a duration; write e.g. 2h");

        final List<Problem> tooBig = problems(TABLE, HEADER + """
                instruments:
                  table: instruments.csv
                  tick_size: 0.01
                  fundamental: { kappa: 0, sigma_s: 0.1, jumps: { rate_per_hour: 3600, size: 1 } }
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"));
        assertThat(tooBig).hasSize(3).allSatisfy(p -> assertThat(p.toString())
                .contains("carry more variance than its volatility (10000.0 against 100.0"));
    }

    @Test
    void aKeyOfTheNewBlocksThatTheCodeDoesNotKnowShouldBeRefused() throws IOException {
        final List<Problem> problems = problems(TABLE, HEADER + """
                instruments:
                  table: instruments.csv
                  tick_size: 0.01
                  fundamental:
                    kappa: 0
                    sigma_s: 0.1
                    jumps: { rate_per_hour: 1, size: 0.01, skew: 0.5 }
                    stochastic_volatility: { half_life: 1h, volatility_of_volatility: 0.5, leverage: -0.7 }
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"));

        assertThat(problems).extracting(Problem::toString)
                .anySatisfy(p -> assertThat(p).contains("jumps").contains("skew"))
                .anySatisfy(p -> assertThat(p).contains("stochastic_volatility").contains("leverage"));
    }

    @Test
    void jumpsAndAVaryingVolatilityShouldBeWrittenOutInFullAndLoadBackEqual() throws IOException {
        final Scenario loaded = load(TABLE, HEADER + """
                instruments:
                  table: instruments.csv
                  tick_size: 0.01
                  fundamental:
                    kappa: 0.0001
                    daily_volatility_pct: { column: vol_pct }
                    jumps: { rate_per_hour: 0.5, variance_share: 0.25 }
                    stochastic_volatility: { half_life: 90m, volatility_of_volatility: 0.4 }
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"));

        final String written = ScenarioWriter.write(loaded);

        assertThat(written).contains("rate_per_hour: 0.5").contains("distribution: NORMAL")
                .contains("half_life: 90m").doesNotContain("variance_share");
        assertThat(ScenarioLoader.parse("written", written)).as("written out:%n%s", written).isEqualTo(loaded);
    }

    // ---- common factors and the price basis (T-0081) -------------------------

    @Test
    void factorsShouldTakeTheTablesFiguresSignedAndBePartOfTheVolatility() throws IOException {
        final Scenario scenario = load(TABLE, HEADER + """
                instruments:
                  table: instruments.csv
                  tick_size: 0.01
                  fundamental:
                    kappa: 0
                    daily_volatility_pct: { column: vol_pct }
                    factors:
                      level: { daily_volatility_pct: { column: vol_pct, times: 0.8 } }
                      slope: { daily_volatility_pct: { per_instrument: { AAA: -0.3, BBB: 0.6, CCC: 0 } } }
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"));
        final double rootDay = Math.sqrt(23_400);
        final FundamentalSpec aaa = scenario.instrument("AAA").fundamental();
        final FundamentalSpec ccc = scenario.instrument("CCC").fundamental();

        assertThat(aaa.factors()).containsOnlyKeys("level", "slope");
        assertThat(aaa.factors().get("level")).isCloseTo(23_000 * 0.012 / rootDay, within(1e-12));
        assertThat(aaa.factors().get("slope")).as("signed").isCloseTo(-23_000 * 0.003 / rootDay, within(1e-12));
        assertThat(ccc.factors()).as("a loading of zero is no loading").containsOnlyKeys("level");
        assertThat(aaa.volatilityTicks()).as("the volatility is still the whole")
                .isCloseTo(23_000 * 0.015 / rootDay, within(1e-12));
        assertThat(aaa.factorVariance()).isLessThan(aaa.volatilityTicks() * aaa.volatilityTicks());
    }

    @Test
    void factorsCarryingMoreThanTheVolatilityOrWithoutALoadingShouldBeRefused() throws IOException {
        final List<Problem> problems = problems(TABLE, HEADER + """
                instruments:
                  table: instruments.csv
                  tick_size: 0.01
                  fundamental:
                    kappa: 0
                    daily_volatility_pct: { column: vol_pct }
                    factors:
                      level: { daily_volatility_pct: { column: vol_pct, times: 0.9 } }
                      slope: { daily_volatility_pct: { per_instrument: { AAA: 1.0, BBB: 0, CCC: 0 } } }
                      empty: {}
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"));

        assertThat(problems).extracting(Problem::toString).containsExactlyInAnyOrder(
                "instruments.fundamental.factors.empty: needs sigma_s or daily_volatility_pct: the loading of each "
                        + "instrument on it",
                problems.stream().map(Problem::toString)
                        .filter(p -> p.startsWith("instruments.fundamental.factors: the factors of AAA carry more "
                                + "variance than its volatility"))
                        .findFirst().orElse("no refusal for AAA"));
        assertThat(problems(TABLE, HEADER + """
                instruments:
                  table: instruments.csv
                  tick_size: 0.01
                  fundamental: { kappa: 0, sigma_s: 0.1, factors: { Level: { sigma_s: 0.05 } } }
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"))).as("a factor's name is lower case")
                .isNotEmpty();
    }

    @Test
    void anInstrumentPricedAsAPercentOfParShouldSizeANotionalInFaceValue() {
        final Scenario scenario = ScenarioLoader.parse("t", HEADER + """
                instruments:
                  - { id: NOTE, tick_size: 0.00390625, lot_size: 1000000, starting_price: 99.5,
                      price_basis: PERCENT_OF_PAR }
                  - { id: SHARE, tick_size: 0.01, starting_price: 99.5 }
                populations:
                  makers:
                    kind: MarketMakerAgent
                    count: 1
                    instruments: ALL
                    parameters: { half_spread_ticks: 1, quote_notional: 49750000, inventory_limit: 1000000000 }
                """);
        final KindParameters.MarketMaker maker =
                (KindParameters.MarketMaker) scenario.populations().get(0).parameters();

        assertThat(scenario.instrument("NOTE").priceBasis()).isEqualTo(Scenario.PriceBasis.PERCENT_OF_PAR);
        assertThat(maker.instrument("NOTE").quoteSize()).as("$49.75m at 99.5 is $50m of face, in lots of $1m")
                .isEqualTo(50_000_000L);
        assertThat(maker.instrument("SHARE").quoteSize()).as("a share is priced per unit")
                .isEqualTo(500_000L);
    }

    @Test
    void factorsAndThePriceBasisShouldBeWrittenOutInFullAndLoadBackEqual() throws IOException {
        final Scenario loaded = load(TABLE, HEADER + """
                instruments:
                  table: instruments.csv
                  tick_size: 0.01
                  price_basis: PERCENT_OF_PAR
                  fundamental:
                    kappa: 0.0001
                    daily_volatility_pct: { column: vol_pct }
                    factors:
                      level: { daily_volatility_pct: { column: vol_pct, times: 0.7 } }
                      slope: { sigma_s: { per_instrument: { AAA: -0.005, BBB: 0.001, CCC: 0.002 } } }
                populations:
                """ + maker("half_spread_ticks: 1, quote_size: 1"));

        final String written = ScenarioWriter.write(loaded);

        assertThat(written).contains("price_basis: PERCENT_OF_PAR").contains("factors:").contains("level:");
        assertThat(ScenarioLoader.parse("written", written)).as("written out:%n%s", written).isEqualTo(loaded);
    }

    // ---- instruments per agent ---------------------------------------------

    @Test
    void eachAgentShouldTakeAnEvenlySpacedWindowOfThePopulationsInstruments() throws IOException {
        final StringBuilder table = new StringBuilder("symbol,price\n");
        for (int i = 0; i < 100; i++) {
            table.append("S").append(i).append(",10.00\n");
        }
        final Scenario scenario = load(table.toString(), FROM_TABLE + maker("half_spread_ticks: 1, quote_size: 1")
                + """
                  value:
                    kind: MomentumAgent
                    count: 40
                    instruments: ALL
                    instruments_per_agent: 10
                    parameters: { short_window: 2, long_window: 4, order_size: 1, max_position: 1, wakeup_rate_hz: 1 }
                """);
        final PopulationSpec value = scenario.population("value");

        assertThat(value.instrumentsOf(0)).containsExactly("S0", "S1", "S2", "S3", "S4", "S5", "S6", "S7", "S8",
                "S9");
        assertThat(value.instrumentsOf(1)).as("starts at floor(1 x 100 / 40)").startsWith("S2").hasSize(10);
        assertThat(value.instrumentsOf(39)).as("starts at 97 and wraps").startsWith("S97", "S98", "S99", "S0");
        final int[] traders = new int[100];
        for (int agent = 0; agent < 40; agent++) {
            for (final String symbol : value.instrumentsOf(agent)) {
                traders[Integer.parseInt(symbol.substring(1))]++;
            }
        }
        assertThat(traders).as("40 x 10 over 100: four on every symbol").containsOnly(4);
        assertThat(scenario.population("makers").instrumentsOf(0)).as("without it, all").hasSize(100);
    }

    @Test
    void windowsThatLeaveAnInstrumentUntradedOrDoNotFitShouldBeRefused() throws IOException {
        final List<Problem> problems = problems(TABLE, FROM_TABLE + """
                  thin:
                    kind: MomentumAgent
                    count: 1
                    instruments: ALL
                    instruments_per_agent: 2
                    parameters: { short_window: 2, long_window: 4, order_size: 1, max_position: 1, wakeup_rate_hz: 1 }
                  wide:
                    kind: MomentumAgent
                    count: 2
                    instruments: [AAA, BBB]
                    instruments_per_agent: 3
                    parameters: { short_window: 2, long_window: 4, order_size: 1, max_position: 1, wakeup_rate_hz: 1 }
                  noise:
                    kind: NoiseAgent
                    count: 3
                    instruments: ALL
                    instruments_per_agent: 1
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                """);

        assertThat(problems).extracting(Problem::toString).containsExactlyInAnyOrder(
                "populations.thin.instruments_per_agent: 1 agent(s) trading 2 each cover only 2 of the population's "
                        + "3 instruments; raise either, or list fewer instruments",
                "populations.wide.instruments_per_agent: 3 is more than the population's 2 instrument(s)",
                "populations.noise.instruments_per_agent: a NoiseAgent trades one instrument, and a population's "
                        + "instruments are already dealt out one to each agent");
    }

    // ---- written out in full (AC-04) ---------------------------------------

    @Test
    void aRelativeScenarioAndTheSameWrittenOutInFullShouldBeEqual() {
        final Scenario relative = ScenarioLoader.load(resource("bundles/relative/scenario.yaml"));
        final Scenario full = ScenarioLoader.load(resource("scenarios/relative-written-out.yaml"));

        assertThat(relative).isEqualTo(full);
        assertThat(relative.population("value_traders").instrumentsOf(2)).containsExactly("CCC", "AAA");
    }

    @Test
    void whatTheWriterWritesShouldLoadBackEqual() {
        for (final String file : List.of("bundles/relative/scenario.yaml", "scenarios/two-instruments.yaml",
                "scenarios/adr-009-smoke-test.yaml", "scenarios/relative-written-out.yaml")) {
            final Scenario loaded = ScenarioLoader.load(resource(file));

            final String written = ScenarioWriter.write(loaded);

            assertThat(ScenarioLoader.parse("written", written)).as(file + " written out:%n%s", written)
                    .isEqualTo(loaded);
        }
    }

    @Test
    void writingShouldGiveOneNumberWhereEveryInstrumentAgrees() {
        final String written = ScenarioWriter.write(ScenarioLoader.load(resource("bundles/relative/scenario.yaml")));

        assertThat(written).contains("skew_ticks_per_lot: 1\n").contains("per_instrument:")
                .doesNotContain("column").doesNotContain("_bps").doesNotContain("notional").doesNotContain("table:");
    }

    // ---- selecting by a column, and the trading phases (T-0088) -------------

    @Test
    void whereShouldSelectTheRowsWhoseColumnHoldsOneOfTheValuesInTableOrder() throws IOException {
        final Scenario scenario = load(TABLE, FROM_TABLE + """
                  some:
                    kind: MomentumAgent
                    count: 1
                    instruments: WHERE(name=Gamma|Alpha)
                    parameters: { short_window: 2, long_window: 4, order_size: 1, max_position: 1, wakeup_rate_hz: 1 }
                  one:
                    kind: MomentumAgent
                    count: 1
                    instruments: WHERE( name = Beta )
                    parameters: { short_window: 2, long_window: 4, order_size: 1, max_position: 1, wakeup_rate_hz: 1 }
                """);

        assertThat(scenario.population("some").instruments()).containsExactly("AAA", "CCC");
        assertThat(scenario.population("one").instruments()).containsExactly("BBB");
    }

    @Test
    void whereShouldBeRefusedForAColumnTheTableLacksOrWhenItSelectsNothing() throws IOException {
        final List<Problem> problems = problems(TABLE, FROM_TABLE + """
                  missing:
                    kind: MomentumAgent
                    count: 1
                    instruments: WHERE(tier=Q)
                    parameters: { short_window: 2, long_window: 4, order_size: 1, max_position: 1, wakeup_rate_hz: 1 }
                  none:
                    kind: MomentumAgent
                    count: 1
                    instruments: WHERE(name=Delta)
                    parameters: { short_window: 2, long_window: 4, order_size: 1, max_position: 1, wakeup_rate_hz: 1 }
                """);

        assertThat(problems).extracting(Problem::toString)
                .anySatisfy(p -> assertThat(p).startsWith("populations.missing.instruments")
                        .contains("names the column tier"))
                .anySatisfy(p -> assertThat(p).startsWith("populations.none.instruments")
                        .contains("WHERE(name=Delta) selects no instrument"));
    }

    @Test
    void whereShouldBeRefusedInAScenarioThatListsItsInstruments() {
        final ScenarioException refused = catchThrowableOfType(ScenarioException.class,
                () -> ScenarioLoader.parse("t", HEADER + """
                        instruments:
                          - { id: AAA, starting_price: 100, tick_size: 0.01 }
                        populations:
                          some:
                            kind: MomentumAgent
                            count: 1
                            instruments: WHERE(name=Alpha)
                            parameters: { short_window: 2, long_window: 4, order_size: 1, max_position: 1,
                                          wakeup_rate_hz: 1 }
                        """));

        assertThat(refused).isNotNull();
        assertThat(refused.problems()).extracting(Problem::toString).as("the only refusal")
                .hasSize(1).allSatisfy(p -> assertThat(p).contains("WHERE(...) selects from an instrument table"));
    }

    @Test
    void aMalformedWhereOrExplicitShouldBeRefusedAsMalformedWithTheRightForm() throws IOException {
        final List<Problem> problems = problems(TABLE, FROM_TABLE + """
                  bare:
                    kind: MomentumAgent
                    count: 1
                    instruments: WHERE(tier)
                    parameters: { short_window: 2, long_window: 4, order_size: 1, max_position: 1, wakeup_rate_hz: 1 }
                  unbracketed:
                    kind: MomentumAgent
                    count: 1
                    instruments: EXPLICIT(AAA, BBB)
                    parameters: { short_window: 2, long_window: 4, order_size: 1, max_position: 1, wakeup_rate_hz: 1 }
                """);

        assertThat(problems).extracting(Problem::toString).containsExactlyInAnyOrder(
                "populations.bare.instruments: 'WHERE(tier)' is a malformed WHERE: write WHERE(column=value), or "
                        + "WHERE(column=value1|value2) for any of several values, naming a column of the "
                        + "instrument table",
                "populations.unbracketed.instruments: 'EXPLICIT(AAA, BBB)' is a malformed EXPLICIT: write "
                        + "EXPLICIT([A, B]), the instrument ids in square brackets");
    }

    @Test
    void aPopulationShouldBeUnawareOfPhasesWithoutAPhasesBlockAndTakeTheDefaultsWithAnEmptyOne()
            throws IOException {
        final Scenario scenario = load(TABLE, FROM_TABLE + maker("half_spread_ticks: 1, quote_size: 1") + """
                  aware:
                    kind: MomentumAgent
                    count: 1
                    instruments: ALL
                    phases: {}
                    parameters: { short_window: 2, long_window: 4, order_size: 1, max_position: 1, wakeup_rate_hz: 1 }
                  set:
                    kind: MomentumAgent
                    count: 1
                    instruments: ALL
                    phases: { call_order_probability: 0.25, call_order_type: MARKET, extended_hours_activity: 0.1 }
                    parameters: { short_window: 2, long_window: 4, order_size: 1, max_position: 1, wakeup_rate_hz: 1 }
                """);

        assertThat(scenario.population("makers").phases()).isEqualTo(PhaseSpec.UNAWARE);
        assertThat(scenario.population("aware").phases()).isEqualTo(new PhaseSpec(true, 0.0, "LIMIT", 1.0));
        assertThat(scenario.population("set").phases()).isEqualTo(new PhaseSpec(true, 0.25, "MARKET", 0.1));
    }

    @Test
    void phaseSettingsOutOfRangeOrWithoutAwarenessShouldBeRefused() throws IOException {
        final List<Problem> problems = problems(TABLE, FROM_TABLE + """
                  high:
                    kind: MomentumAgent
                    count: 1
                    instruments: ALL
                    phases: { call_order_probability: 1.5, extended_hours_activity: -0.5 }
                    parameters: { short_window: 2, long_window: 4, order_size: 1, max_position: 1, wakeup_rate_hz: 1 }
                  unaware:
                    kind: MomentumAgent
                    count: 1
                    instruments: ALL
                    phases: { aware: false, call_order_type: MARKET }
                    parameters: { short_window: 2, long_window: 4, order_size: 1, max_position: 1, wakeup_rate_hz: 1 }
                  stop:
                    kind: MomentumAgent
                    count: 1
                    instruments: ALL
                    phases: { call_order_type: STOP, auction: true }
                    parameters: { short_window: 2, long_window: 4, order_size: 1, max_position: 1, wakeup_rate_hz: 1 }
                """);

        assertThat(problems).extracting(Problem::toString)
                .anySatisfy(p -> assertThat(p).contains("populations.high.phases").contains("call_order_probability"))
                .anySatisfy(p -> assertThat(p).contains("populations.high.phases").contains("extended_hours_activity"))
                .anySatisfy(p -> assertThat(p).startsWith("populations.unaware.phases").contains("aware: true"))
                .anySatisfy(p -> assertThat(p).contains("populations.stop.phases").contains("call_order_type"))
                .anySatisfy(p -> assertThat(p).contains("populations.stop.phases").contains("auction"));
    }

    @Test
    void phaseSettingsAKindDoesNotActOnShouldBeRefused() throws IOException {
        final List<Problem> problems = problems(TABLE, FROM_TABLE + maker("half_spread_ticks: 1, quote_size: 1")
                .replace("    instruments: ALL\n", "    instruments: ALL\n    phases: { call_order_type: MARKET, "
                        + "extended_hours_activity: 0.5 }\n") + """
                  noise:
                    kind: NoiseAgent
                    count: 3
                    instruments: ALL
                    phases: { call_order_probability: 0.5, extended_hours_activity: 0.5 }
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                """);

        assertThat(problems).extracting(Problem::toString).containsExactlyInAnyOrder(
                "populations.makers.phases.call_order_type: MarketMakerAgent does not act on it",
                "populations.makers.phases.extended_hours_activity: MarketMakerAgent does not act on it",
                "populations.noise.phases.call_order_probability: NoiseAgent does not act on it");
    }

    @Test
    void anAwareMakerAndNoiseTraderShouldBeWrittenWithOnlyTheKeysTheyActOnAndLoadBackEqual() throws IOException {
        final Scenario loaded = load(TABLE, FROM_TABLE + maker("half_spread_ticks: 1, quote_size: 1")
                .replace("    instruments: ALL\n", "    instruments: ALL\n    phases: { aware: true }\n") + """
                  noise:
                    kind: NoiseAgent
                    count: 3
                    instruments: ALL
                    phases: { extended_hours_activity: 0.25 }
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                """);

        final String written = ScenarioWriter.write(loaded);

        assertThat(written).doesNotContain("call_order").contains("extended_hours_activity: 0.25")
                .containsOnlyOnce("extended_hours_activity");
        assertThat(ScenarioLoader.parse("written", written)).as("written out:%n%s", written).isEqualTo(loaded);
    }

    @Test
    void everyBundleWrittenOutInFullShouldLoadBackEqual() throws IOException {
        final List<Path> bundles;
        try (Stream<Path> entries = Files.list(repositoryRoot().resolve("scenarios"))) {
            bundles = entries.filter(BundleLoader::isBundle).sorted().toList();
        }
        assertThat(bundles).isNotEmpty();
        for (final Path bundle : bundles) {
            final Scenario loaded = TestProtocols.loadBundle(bundle).scenario();

            final String written = ScenarioWriter.write(loaded);

            assertThat(ScenarioLoader.parse("written", written)).as("%s written out", bundle.getFileName())
                    .isEqualTo(loaded);
        }
    }

    @Test
    void phasesAndWhereShouldBeWrittenOutAndLoadBackEqual() throws IOException {
        final Scenario loaded = load(TABLE, FROM_TABLE + """
                  momentum:
                    kind: MomentumAgent
                    count: 1
                    instruments: WHERE(name=Alpha|Beta)
                    phases: { call_order_probability: 0.2, call_order_type: MARKET, extended_hours_activity: 0.1 }
                    parameters: { short_window: 2, long_window: 4, order_size: 1, max_position: 1, wakeup_rate_hz: 1 }
                """);

        final String written = ScenarioWriter.write(loaded);

        assertThat(written).contains("call_order_type: MARKET").contains("extended_hours_activity: 0.1")
                .doesNotContain("WHERE");
        assertThat(ScenarioLoader.parse("written", written)).as("written out:%n%s", written).isEqualTo(loaded);
    }

    // ---- helpers -----------------------------------------------------------

    private List<Long> halfSpreads(final String parameters) throws IOException {
        final Scenario scenario = load(TABLE, FROM_TABLE + maker(parameters + ", quote_size: 1"));
        final KindParameters.MarketMaker p = (KindParameters.MarketMaker) scenario.population("makers").parameters();
        return List.of("AAA", "BBB", "CCC").stream().map(s -> p.instrument(s).halfSpreadTicks()).toList();
    }

    private static String maker(final String parameters) {
        return """
                  makers:
                    kind: MarketMakerAgent
                    count: 1
                    instruments: ALL
                    parameters: { %s%s }
                """.formatted(parameters, parameters.contains("inventory_limit") ? "" : ", inventory_limit: 1000");
    }

    private Scenario load(final String table, final String yaml) throws IOException {
        return ScenarioLoader.load(write(table, yaml));
    }

    private List<Problem> problems(final String table, final String yaml) throws IOException {
        final Path file = write(table, yaml);
        final ScenarioException refused = catchThrowableOfType(ScenarioException.class,
                () -> ScenarioLoader.load(file));
        assertThat(refused).as("refused").isNotNull();
        return refused.problems();
    }

    private static Path repositoryRoot() {
        for (@Nullable Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            if (Files.isDirectory(dir.resolve("scenarios"))) {
                return dir;
            }
        }
        throw new IllegalStateException("no directory above " + Path.of("").toAbsolutePath() + " holds scenarios/");
    }

    private Path write(final @Nullable String table, final String yaml) throws IOException {
        if (table != null) {
            Files.writeString(directory.resolve("instruments.csv"), table);
        }
        return Files.writeString(directory.resolve("scenario.yaml"), yaml);
    }

    private static Path resource(final String name) {
        try {
            return Path.of(Objects.requireNonNull(ScenarioFormsTest.class.getResource("/" + name), name).toURI());
        } catch (final URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }
}

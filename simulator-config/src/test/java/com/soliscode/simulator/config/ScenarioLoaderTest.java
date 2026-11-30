/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.config.Scenario.FundamentalSpec;
import com.soliscode.simulator.config.Scenario.InstrumentSpec;
import com.soliscode.simulator.config.Scenario.PopulationSpec;
import com.soliscode.simulator.config.ScenarioException.Problem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.within;

/**
 * Unit tests for {@link ScenarioLoader} (F-007): parsing, the defaults
 * it applies, and each way a scenario can be refused.
 */
final class ScenarioLoaderTest {

    private static final String HEADER = """
            schema_version: 1
            scenario: { id: test }
            """;
    private static final String ONE_INSTRUMENT = HEADER + """
            instruments:
              - id: AAPL
                starting_price: 100
                fundamental: { kappa: 0.5, sigma_s: 1.0 }
            """;
    private static final String NOISE = """
              noise:
                kind: NoiseAgent
                count: 1
                instruments: ALL
                parameters: { wakeup_rate_hz: 1, order_size: 1 }
            """;

    // ---- parsing -----------------------------------------------------------

    @Test
    void shouldLoadTheMinimalScenarioOfAdr009() {
        final Scenario scenario = ScenarioLoader.parse("adr-009", resource("scenarios/adr-009-smoke-test.yaml"));

        assertThat(scenario.id()).isEqualTo("smoke-test");
        assertThat(scenario.durationNanos()).isEqualTo(60_000_000_000L);
        assertThat(scenario.timeMode()).isEqualTo(Scenario.TimeMode.WALL_CLOCK);
        assertThat(scenario.seed()).isNull();
        final InstrumentSpec test = scenario.instrument("TEST");
        assertThat(test.assetClass()).isEqualTo("EQUITY");
        assertThat(test.tickSize()).isEqualTo(0.01);
        assertThat(test.startingPriceTicks()).as("starting price taken from r_bar: 100 / 0.01").isEqualTo(10_000L);
        final FundamentalSpec process = test.fundamental();
        assertThat(process).isNotNull();
        assertThat(process.meanTicks()).isEqualTo(10_000.0);
        assertThat(process.initialValueTicks()).isEqualTo(10_000.0);
        assertThat(process.reversionPerSecond()).isEqualTo(0.0001);
        assertThat(process.volatilityTicks()).isCloseTo(0.05, within(1e-12));
        assertThat(process.floorAtZero()).isTrue();
        final PopulationSpec noise = scenario.population("noise");
        assertThat(noise.kind()).isEqualTo(AgentKind.NOISE);
        assertThat(noise.count()).isEqualTo(10);
        assertThat(noise.instruments()).containsExactly("TEST");
        assertThat(noise.parameters()).isEqualTo(new KindParameters.Noise(
                1.0, true, 0L, Map.of("TEST", new KindParameters.Noise.Orders(1L, 10_000L))));
    }

    @Test
    void shouldLoadEveryKindAndConvertPricesToTicks() {
        final Scenario scenario = ScenarioLoader.parse("two", resource("scenarios/two-instruments.yaml"));

        assertThat(scenario.seed()).isEqualTo(42L);
        assertThat(scenario.durationNanos()).isEqualTo((6 * 3600 + 30 * 60) * 1_000_000_000L);
        assertThat(scenario.instruments()).extracting(InstrumentSpec::id).containsExactly("AAPL", "MSFT");
        assertThat(scenario.instrument("AAPL").startingPriceTicks()).isEqualTo(100L);
        assertThat(scenario.instrument("MSFT").startingPriceTicks()).as("20.00 / 0.05").isEqualTo(400L);
        final FundamentalSpec msft = scenario.instrument("MSFT").fundamental();
        assertThat(msft).isNotNull();
        assertThat(msft.meanTicks()).isCloseTo(370.0, within(1e-9));
        assertThat(msft.initialValueTicks()).isCloseTo(380.0, within(1e-9));
        assertThat(msft.volatilityTicks()).isCloseTo(2.0, within(1e-9));
        assertThat(msft.floorAtZero()).isFalse();

        assertThat(scenario.populations()).extracting(PopulationSpec::name)
                .containsExactly("makers", "value_traders", "momentum", "noise");
        final PopulationSpec makers = scenario.population("makers");
        assertThat(makers.instruments()).as("ALL, in catalogue order").containsExactly("AAPL", "MSFT");
        assertThat(makers.marketDataDepth()).isEqualTo(5);
        assertThat(makers.parameters()).isEqualTo(new KindParameters.MarketMaker(100_000_000L, Map.of(
                "AAPL", new KindParameters.MarketMaker.Quoting(100L, 2L, 100L, 100L, 1L, 2L, 5_000L),
                "MSFT", new KindParameters.MarketMaker.Quoting(400L, 2L, 100L, 100L, 1L, 2L, 5_000L))));

        final PopulationSpec value = scenario.population("value_traders");
        assertThat(value.instruments()).as("as listed").containsExactly("MSFT", "AAPL");
        assertThat(value.marketDataDepth()).as("depth 0 is best bid and offer: one level").isEqualTo(1);
        final KindParameters.Value valueParameters = (KindParameters.Value) value.parameters();
        assertThat(valueParameters.instrument("AAPL").observationNoiseTicks()).isEqualTo(2.0);
        assertThat(valueParameters.instrument("MSFT").observationNoiseTicks()).as("2.0 / 0.05").isEqualTo(40.0);
        assertThat(valueParameters.observationRateHz()).isEqualTo(5.0);

        assertThat(scenario.population("momentum").parameters())
                .isEqualTo(new KindParameters.Momentum(3, 8, 10.0,
                        Map.of("AAPL", new KindParameters.Sizing(30L, 300L))));
        assertThat(scenario.population("noise").parameters()).isEqualTo(new KindParameters.Noise(0.5, false, 20L,
                Map.of("AAPL", new KindParameters.Noise.Orders(10L, 100L),
                        "MSFT", new KindParameters.Noise.Orders(10L, 400L))));
    }

    @Test
    void shouldLoadFromAFile(@TempDir final Path directory) throws IOException {
        final Path file = directory.resolve("scenario.yaml");
        Files.writeString(file, resource("scenarios/two-instruments.yaml"));

        assertThat(ScenarioLoader.load(file).id()).isEqualTo("two-instruments");
        assertThatThrownBy(() -> ScenarioLoader.load(directory.resolve("missing.yaml")))
                .isInstanceOf(ScenarioException.class)
                .hasMessageContaining("missing.yaml")
                .hasMessageContaining("cannot be read");
    }

    // ---- starting price ----------------------------------------------------

    @Test
    void startingPriceShouldBeWhereTheFundamentalStartsAndWhatAMakerQuotesAround() {
        final Scenario scenario = ScenarioLoader.parse("t", ONE_INSTRUMENT + "populations:\n" + maker(""));

        final InstrumentSpec aapl = scenario.instrument("AAPL");
        assertThat(aapl.startingPriceTicks()).isEqualTo(100L);
        final FundamentalSpec process = aapl.fundamental();
        assertThat(process).isNotNull();
        assertThat(process.initialValueTicks()).isEqualTo(100.0);
        assertThat(process.meanTicks()).as("with no r_bar the value reverts to where it started").isEqualTo(100.0);
        assertThat(((KindParameters.MarketMaker) scenario.population("makers").parameters())
                .instrument("AAPL").referencePriceTicks()).isEqualTo(100L);
    }

    @Test
    void fundamentalStartAndMakerReferenceShouldEachBeOverridable() {
        final String yaml = HEADER + """
                instruments:
                  - id: AAPL
                    starting_price: 100
                    fundamental: { r_bar: 130, kappa: 0.5, sigma_s: 1.0, initial_value: 125 }
                populations:
                """ + maker("      reference_prices: { AAPL: 90 }\n");

        final Scenario scenario = ScenarioLoader.parse("t", yaml);

        final FundamentalSpec process = scenario.instrument("AAPL").fundamental();
        assertThat(process).isNotNull();
        assertThat(process.initialValueTicks()).isEqualTo(125.0);
        assertThat(process.meanTicks()).isEqualTo(130.0);
        assertThat(scenario.instrument("AAPL").startingPriceTicks()).isEqualTo(100L);
        assertThat(((KindParameters.MarketMaker) scenario.population("makers").parameters())
                .instrument("AAPL").referencePriceTicks()).isEqualTo(90L);
    }

    @Test
    void anInstrumentNeedNotHaveAFundamentalProcess() {
        final Scenario scenario = ScenarioLoader.parse("t", HEADER + """
                instruments:
                  - { id: AAPL, starting_price: 100 }
                populations:
                """ + NOISE);

        assertThat(scenario.instrument("AAPL").fundamental()).isNull();
        assertThat(scenario.durationNanos()).as("no duration: runs until stopped").isNull();
    }

    // ---- refusals ----------------------------------------------------------

    @Test
    void shouldRefuseAnUnsupportedSchemaVersion() {
        final List<Problem> problems = problemsOf(
                (ONE_INSTRUMENT + "populations:\n" + NOISE).replace("schema_version: 1", "schema_version: 2"));

        assertThat(problems).singleElement().satisfies(p -> {
            assertThat(p.location()).isEqualTo("schema_version");
            assertThat(p.message()).contains("unsupported schema_version 2").contains("reads schema_version 1");
        });
    }

    @Test
    void shouldRefuseAnUnknownAgentKind() {
        final List<Problem> problems = problemsOf(
                ONE_INSTRUMENT + "populations:\n" + NOISE.replace("NoiseAgent", "NoisyAgent"));

        assertThat(problems).anySatisfy(p -> {
            assertThat(p.location()).isEqualTo("populations.noise.kind");
            assertThat(p.message()).contains("unknown agent kind").contains("NoiseAgent").contains("ValueAgent");
        });
    }

    @Test
    void aPopulationCalledKindThatIsNotAPopulationShouldBeRefusedInTheValidatorsWords() {
        assertThat(problemsOf(ONE_INSTRUMENT + "populations:\n  kind: 5\n")).extracting(Problem::toString)
                .containsExactly("populations.kind: integer found, object expected");
    }

    @Test
    void aMappingForAOneValueParameterShouldBeRefusedInTheValidatorsWordsUnlessItIsAForm() {
        final String momentum = """
                  momentum:
                    kind: MomentumAgent
                    count: 1
                    instruments: ALL
                    parameters: { short_window: %s, long_window: 4, order_size: 1, max_position: 1,
                                  wakeup_rate_hz: 1 }
                """;

        assertThat(problemsOf(ONE_INSTRUMENT + "populations:\n" + momentum.formatted("{ other: 1 }")))
                .extracting(Problem::toString)
                .containsExactly("populations.momentum.parameters.short_window: object found, integer expected");
        assertThat(problemsOf(ONE_INSTRUMENT + "populations:\n" + momentum.formatted("{ column: vol_pct }")))
                .extracting(Problem::toString)
                .containsExactly("populations.momentum.parameters.short_window: takes one value for the whole "
                        + "population; it has no per_instrument or column form");
    }

    @Test
    void shouldRefuseAnUnknownInstrument() {
        final List<Problem> problems = problemsOf(
                ONE_INSTRUMENT + "populations:\n" + NOISE.replace("ALL", "EXPLICIT([AAPL, MFST])"));

        assertThat(problems).singleElement().satisfies(p -> {
            assertThat(p.location()).isEqualTo("populations.noise.instruments");
            assertThat(p.message()).contains("unknown instrument MFST").contains("AAPL");
        });
    }

    @Test
    void shouldRefuseADuplicateInstrument() {
        final List<Problem> problems = problemsOf(HEADER + """
                instruments:
                  - { id: AAPL, starting_price: 100 }
                  - { id: MSFT, starting_price: 400 }
                  - { id: AAPL, starting_price: 101 }
                populations:
                """ + NOISE);

        assertThat(problems).singleElement().satisfies(p -> {
            assertThat(p.location()).isEqualTo("instruments[2].id");
            assertThat(p.message()).contains("duplicate instrument AAPL").contains("instruments[0]");
        });
    }

    @Test
    void shouldRefuseAMissingParameter() {
        final List<Problem> problems = problemsOf(ONE_INSTRUMENT + "populations:\n"
                + NOISE.replace("{ wakeup_rate_hz: 1, order_size: 1 }", "{ wakeup_rate_hz: 1 }"));

        assertThat(problems).singleElement().satisfies(p -> {
            assertThat(p.location()).isEqualTo("populations.noise.parameters");
            assertThat(p.message()).contains("order_size");
        });
    }

    @Test
    void shouldRefuseAnOutOfRangeParameter() {
        final List<Problem> problems = problemsOf(ONE_INSTRUMENT + "populations:\n"
                + NOISE.replace("order_size: 1", "order_size: 0").replace("count: 1", "count: 0"));

        assertThat(problems).extracting(Problem::location)
                .containsExactlyInAnyOrder("populations.noise.parameters.order_size", "populations.noise.count");
    }

    @Test
    void shouldRefuseAMisspeltParameter() {
        final List<Problem> problems = problemsOf(ONE_INSTRUMENT + "populations:\n"
                + NOISE.replace("order_size: 1 }", "order_size: 1, wakeup_rate: 2 }"));

        assertThat(problems).singleElement().satisfies(p -> assertThat(p.toString()).contains("wakeup_rate"));
    }

    @Test
    void shouldReportEveryProblemAtOnce() {
        final ScenarioException refused = catchThrowableOfType(ScenarioException.class,
                () -> ScenarioLoader.parse("broken.yaml", """
                        schema_version: 3
                        scenario: { id: broken, duration: soon }
                        instruments:
                          - { id: AAPL, starting_price: 100 }
                          - { id: AAPL, starting_price: 100 }
                          - { id: MSFT, tick_size: 0.05, starting_price: 20.01 }
                          - { id: IBM }
                        populations:
                          makers:
                            kind: MarketMakerAgent
                            count: 1
                            instruments: [AAPL, GOOG]
                            parameters: { half_spread_ticks: 0, quote_size: 100 }
                          values:
                            kind: ValueAgent
                            count: 1
                            instruments: [AAPL]
                            parameters: { threshold_ticks: 2, order_size: 50, max_position: 10, wakeup_rate_hz: 1 }
                          momentum:
                            kind: MomentumAgent
                            count: 1
                            instruments: MATCH(A*)
                            parameters: { short_window: 8, long_window: 3, order_size: 1, max_position: 1,
                                          wakeup_rate_hz: 1 }
                          robots:
                            kind: RobotAgent
                            count: 1
                            instruments: ALL
                            parameters: {}
                        """));

        assertThat(refused).isNotNull();
        assertThat(refused.getMessage()).startsWith("broken.yaml: ");
        final List<String> found = refused.problems().stream().map(Problem::toString).toList();
        assertThat(found).anySatisfy(p -> assertThat(p).startsWith("schema_version: unsupported schema_version 3"));
        assertThat(found).anySatisfy(p -> assertThat(p).startsWith("scenario.duration: 'soon' is not a duration"));
        assertThat(found).anySatisfy(p -> assertThat(p).startsWith("instruments[1].id: duplicate instrument AAPL"));
        assertThat(found).anySatisfy(p -> assertThat(p)
                .startsWith("instruments[2].starting_price: the price 20.01 is not a positive whole number of ticks"));
        assertThat(found).anySatisfy(p -> assertThat(p).startsWith("instruments[3]: instrument IBM needs"));
        assertThat(found).anySatisfy(p -> assertThat(p)
                .startsWith("populations.makers.instruments: unknown instrument GOOG"));
        assertThat(found).anySatisfy(p -> assertThat(p).startsWith("populations.makers.parameters.half_spread_ticks"));
        assertThat(found).anySatisfy(p -> assertThat(p)
                .startsWith("populations.makers.parameters").contains("inventory_limit"));
        assertThat(found).anySatisfy(p -> assertThat(p).startsWith("populations.values").contains("private_signal"));
        assertThat(found).anySatisfy(p -> assertThat(p)
                .startsWith("populations.values.instruments: a ValueAgent trades on fundamental value"));
        assertThat(found).anySatisfy(p -> assertThat(p)
                .startsWith("populations.values.parameters.max_position: max_position must be at least order_size"));
        assertThat(found).anySatisfy(p -> assertThat(p)
                .startsWith("populations.momentum.instruments: the selector MATCH(A*) is not supported"));
        assertThat(found).anySatisfy(p -> assertThat(p)
                .startsWith("populations.momentum.parameters.long_window: long_window must be greater"));
        assertThat(found).anySatisfy(p -> assertThat(p).startsWith("populations.robots.kind: unknown agent kind"));
    }

    @Test
    void shouldRefuseBlocksThisVersionDoesNotImplement() {
        final String base = ONE_INSTRUMENT + "populations:\n" + NOISE;

        assertThat(problemsOf(base + "events:\n  - { at: \"+1h\", category: NEWS }\n"))
                .singleElement().satisfies(p -> assertThat(p.location()).isEqualTo("events"));
        assertThat(problemsOf(base + "observability: { metrics_sample_rate_hz: 1 }\n"))
                .singleElement().satisfies(p -> assertThat(p.toString()).contains("observability"));
        assertThat(problemsOf(base.replace("    count: 1\n", "    count: 1\n    latency: { base_ns: 0 }\n")))
                .singleElement().satisfies(p -> assertThat(p.toString()).contains("latency"));
        assertThat(problemsOf(base.replace("    count: 1\n",
                "    count: 1\n    private_signal: { sigma_n: 1, observation_rate_hz: 1 }\n")))
                .singleElement().satisfies(p -> assertThat(p.message()).contains("only a ValueAgent"));
    }

    @Test
    void shouldRefuseSettingsThatContradictEachOther() {
        final String base = ONE_INSTRUMENT + "populations:\n";

        assertThat(problemsOf(base + NOISE.replace("order_size: 1 }", "order_size: 1, limit_price: 99 }")))
                .singleElement().satisfies(p -> assertThat(p.message()).contains("only with order_type: LIMIT"));
        assertThat(problemsOf(base + maker("      reference_prices: { MSFT: 90 }\n")))
                .singleElement().satisfies(p -> {
                    assertThat(p.location()).isEqualTo("populations.makers.parameters.reference_prices.MSFT");
                    assertThat(p.message()).contains("does not trade instrument MSFT");
                });
        assertThat(problemsOf(base.replace("scenario: { id: test }",
                "scenario: { id: test, time_mode: ACCELERATED, time_rate: 10, duration: ongoing }") + NOISE))
                .singleElement().satisfies(p -> assertThat(p.location()).isEqualTo("scenario.duration"));
        assertThat(problemsOf(base.replace("scenario: { id: test }",
                "scenario: { id: test, time_mode: ACCELERATED, duration: 1h }") + NOISE))
                .as("an ACCELERATED scenario's rate").singleElement()
                .satisfies(p -> assertThat(p.location()).isEqualTo("scenario.time_rate"));
        assertThat(problemsOf(base.replace("scenario: { id: test }",
                "scenario: { id: test, time_rate: 10 }") + NOISE))
                .as("a rate without ACCELERATED").singleElement()
                .satisfies(p -> assertThat(p.message()).contains("only an ACCELERATED scenario"));
        assertThat(problemsOf(base.replace("kappa: 0.5, sigma_s: 1.0", "r_bar: -5, kappa: 0.5, sigma_s: 1.0") + NOISE))
                .singleElement().satisfies(p -> assertThat(p.message()).contains("reflection"));
    }

    // ---- session drops (T-0131, F-008 R-15) --------------------------------

    @Test
    void aPopulationShouldHaveNoSessionDropsUnlessItSaysSo() {
        final Scenario scenario = ScenarioLoader.parse("test", ONE_INSTRUMENT + "populations:\n" + NOISE);

        assertThat(scenario.population("noise").sessionDropsPerHour()).isZero();
        assertThat(ScenarioWriter.write(scenario)).doesNotContain("session_drops_per_hour");
    }

    @Test
    void aPopulationShouldTakeItsSessionDropRateAndWriteItBack() {
        final Scenario scenario = ScenarioLoader.parse("test", ONE_INSTRUMENT + "populations:\n"
                + NOISE.replace("count: 1", "count: 1\n    session_drops_per_hour: 0.002"));

        assertThat(scenario.population("noise").sessionDropsPerHour()).isEqualTo(0.002);
        final String written = ScenarioWriter.write(scenario);
        assertThat(written).contains("session_drops_per_hour: 0.002");
        assertThat(ScenarioLoader.parse("written", written)).as("written out:%n%s", written).isEqualTo(scenario);
    }

    @Test
    void shouldRefuseASessionDropRateThatIsNegativeOrNotANumber() {
        // YAML's .inf does not get this far: the reader refuses it with the line it is on.
        for (final String rate : List.of("-0.5", "often", "[1]", "{ per_instrument: { AAPL: 1 } }")) {
            assertThat(problemsOf(ONE_INSTRUMENT + "populations:\n"
                    + NOISE.replace("count: 1", "count: 1\n    session_drops_per_hour: " + rate)))
                    .as("rate %s", rate).extracting(Problem::location)
                    .containsExactly("populations.noise.session_drops_per_hour");
        }
    }

    @Test
    void shouldRefuseTextThatIsNotAScenarioAtAll() {
        assertThat(problemsOf("")).singleElement()
                .satisfies(p -> assertThat(p.message()).contains("empty"));
        assertThat(problemsOf("- just\n- a list\n")).singleElement()
                .satisfies(p -> assertThat(p.message()).contains("a scenario is a mapping"));
        assertThat(problemsOf("scenario: { id: [unclosed\n")).singleElement().satisfies(p -> {
            assertThat(p.location()).startsWith("line ");
            assertThat(p.message()).startsWith("not valid YAML");
        });
        assertThat(problemsOf(ONE_INSTRUMENT + "populations:\n" + NOISE + NOISE)).singleElement()
                .satisfies(p -> assertThat(p.message()).contains("not valid YAML").containsIgnoringCase("duplicate"));
    }

    @Test
    void shouldRefuseInstrumentsThatAreNotAListOfMappingsAtTheirPlace() {
        assertThat(problemsOf(HEADER + "instruments: AAPL\npopulations:\n" + NOISE))
                .extracting(Problem::location).contains("instruments");
        assertThat(problemsOf(HEADER + "instruments: [ AAPL ]\npopulations:\n" + NOISE))
                .extracting(Problem::location).contains("instruments[0]");
    }

    // ---- helpers -----------------------------------------------------------

    private static String maker(final String extraParameterLines) {
        return """
                  makers:
                    kind: MarketMakerAgent
                    count: 1
                    instruments: ALL
                    parameters:
                      half_spread_ticks: 2
                      quote_size: 100
                      inventory_limit: 1000
                """ + extraParameterLines;
    }

    private static List<Problem> problemsOf(final String yaml) {
        final ScenarioException refused =
                catchThrowableOfType(ScenarioException.class, () -> ScenarioLoader.parse("test", yaml));
        assertThat(refused).as("the scenario should have been refused").isNotNull();
        return refused.problems();
    }

    private static String resource(final String name) {
        try (InputStream in = ScenarioLoaderTest.class.getClassLoader().getResourceAsStream(name)) {
            assertThat(in).as("test resource %s", name).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }
    }
}

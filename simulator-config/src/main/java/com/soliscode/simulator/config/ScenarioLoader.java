/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.ValidationMessage;
import com.soliscode.simulator.config.Scenario.FundamentalSpec;
import com.soliscode.simulator.config.Scenario.InstrumentSpec;
import com.soliscode.simulator.config.Scenario.JumpDistribution;
import com.soliscode.simulator.config.Scenario.JumpSpec;
import com.soliscode.simulator.config.Scenario.PhaseSpec;
import com.soliscode.simulator.config.Scenario.PopulationSpec;
import com.soliscode.simulator.config.Scenario.PriceBasis;
import com.soliscode.simulator.config.Scenario.TimeMode;
import com.soliscode.simulator.config.Scenario.VolatilitySpec;
import com.soliscode.simulator.config.ScenarioException.Problem;

/**
 * Reads a {@code scenario.yaml} (ADR-009). Loading is three steps, and
 * a file that fails any of them is rejected with every problem found:
 *
 * <ol>
 *   <li>parse the YAML with Jackson,</li>
 *   <li>validate its shape against the JSON Schema shipped in this
 *       module, and</li>
 *   <li>check what a schema cannot — that the instruments a population
 *       names exist, that prices are whole numbers of ticks — while
 *       applying defaults, reading the instrument table if the scenario
 *       takes its instruments from one, and expanding every parameter
 *       to a value in ticks or shares for each instrument (F-010).</li>
 * </ol>
 *
 * <p>The second and third steps both run even when the second finds
 * problems, so that one attempt reports everything.
 */
public final class ScenarioLoader {

    /** The {@code schema_version} this loader reads. */
    public static final int SCHEMA_VERSION = 1;

    /** The session length a daily volatility is spread over unless the scenario says otherwise: 6h30m. */
    static final String DEFAULT_SESSION_LENGTH = "6h30m";

    private static final int DEFAULT_MARKET_DATA_DEPTH = 5;
    private static final String DEFAULT_REQUOTE_INTERVAL = "100ms";
    /** RFQ defaults (T-0087, api-contracts 4.4). */
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final String DEFAULT_QUOTE_WAIT = "3s";
    private static final String DEFAULT_QUOTE_GATHER = "200ms";
    private static final String DEFAULT_RFQ_TIMEOUT = "10m";
    private static final String DEFAULT_STATUS_WAIT = "5s";
    private static final String DEFAULT_RESPONSE_TIME = "500ms";
    private static final int DEFAULT_LIST_LINES_MIN = 5;
    private static final int DEFAULT_LIST_LINES_MAX = 15;
    /** The most lines a scenario may ask a list to have (F-007 R-13; F-003 R-26, "How long a list"). */
    private static final int MOST_LIST_LINES = 100;
    /** A list's line as the connector writes it, without dealers, at most (F-003 R-26, R-27). */
    private static final long LIST_LINE_BYTES = 86L;
    /** A dealer named on a line, with a party id of at most 16 characters: {@code 448=..|447=D|452=35|}. */
    private static final long NAMED_DEALER_BYTES = 34L;
    /** The most a list may take: a session's 16 KB buffer less 2 KB for the header and trailer. */
    private static final long MOST_LIST_BYTES = 14_336L;
    /** The largest {@code panel_concentration} and {@code record_weight}. */
    private static final double MOST_POWER = 10.0;
    /** The largest {@code two_way_size_power} and {@code two_way_bid_offer_power} (T-0124). */
    private static final double MOST_TWO_WAY_POWER = 4.0;
    /** A requester's window keys read only with {@code response_window} (T-0129, F-007 R-18). */
    private static final List<String> WINDOW_REQUESTER_KEYS = List.of("response_window_reference_size",
            "response_window_reference_bid_offer_bps", "response_window_size_power",
            "response_window_bid_offer_power");
    /** A requester's two-way keys read only with {@code two_way_share} (T-0124, F-007 R-15). */
    private static final List<String> TWO_WAY_REQUESTER_KEYS = List.of("two_way_reference_size",
            "two_way_reference_bid_offer_bps", "two_way_size_power", "two_way_bid_offer_power");
    /** A requester's counter keys read only with {@code counter_share} (T-0121, F-007 R-16). */
    private static final List<String> COUNTER_REQUESTER_KEYS = List.of("counter_reference_size",
            "counter_reference_bid_offer_bps", "counter_size_power", "counter_bid_offer_power", "counter_fraction",
            "counter_margin_ticks", "counter_margin_bps");
    private static final double NANOS_PER_SECOND = 1e9;
    private static final double SECONDS_PER_HOUR = 3_600.0;
    private static final double PERCENT = 100.0;
    private static final Pattern EXPLICIT_SELECTOR = Pattern.compile("EXPLICIT\\(\\[(.*)]\\)");
    /** {@code WHERE(column=value)}, or several values: {@code WHERE(tier=G|S)} (T-0088). */
    private static final Pattern WHERE_SELECTOR =
            Pattern.compile("WHERE\\(\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*([^)]*)\\)");
    private static final Pattern FUNCTION_SELECTOR = Pattern.compile("([A-Z_]+)\\(.*\\)");

    private static final JsonSchema SCHEMA = Documents.schema("scenario.schema.json");

    private ScenarioLoader() { }

    /**
     * Load a scenario from a file. An instrument table it names is read
     * from beside it.
     *
     * @param file the {@code scenario.yaml}
     * @return the scenario, expanded
     * @throws ScenarioException if the file cannot be read or is not a
     *                           valid scenario
     */
    public static Scenario load(final Path file) {
        final Result result = read(file);
        final Scenario scenario = result.scenario();
        if (scenario == null) {
            throw new ScenarioException(file.toString(), result.problems());
        }
        return scenario;
    }

    /**
     * Load a scenario from YAML text. A scenario read this way cannot
     * take its instruments from a table, which has no place to be read
     * from.
     *
     * @param source what to call the text in error messages, e.g. a
     *               file or resource name
     * @param yaml   the text
     * @return the scenario, expanded
     * @throws ScenarioException if the text is not a valid scenario
     */
    public static Scenario parse(final String source, final String yaml) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(yaml, "yaml");
        final Result result = resolve(yaml, null);
        final Scenario scenario = result.scenario();
        if (scenario == null) {
            throw new ScenarioException(source, result.problems());
        }
        return scenario;
    }

    /**
     * The instrument table a scenario file takes its instruments from
     * ({@code instruments: { table: ... }}), resolved against the file's
     * directory; {@code null} if it lists its instruments itself or cannot
     * be read.
     *
     * @param file the {@code scenario.yaml}
     * @return the table's path, or {@code null}
     */
    public static @Nullable Path tableOf(final Path file) {
        return read(file).tableFile();
    }

    /** Read a scenario file, keeping the problems rather than throwing them. */
    static Result read(final Path file) {
        Objects.requireNonNull(file, "file");
        final List<Problem> problems = new ArrayList<>();
        final String yaml = Documents.read(file, problems);
        if (yaml == null) {
            return new Result(null, problems, null);
        }
        final Path directory = file.toAbsolutePath().getParent();
        return resolve(yaml, directory);
    }

    private static Result resolve(final String yaml, final @Nullable Path directory) {
        final List<Problem> problems = new ArrayList<>();
        final JsonNode root = Documents.readTree(yaml, problems);
        if (root == null) {
            return new Result(null, problems, null);
        }
        if (!root.isObject()) {
            problems.add(new Problem("",
                    "a scenario is a mapping with schema_version, scenario, instruments, and populations"));
            return new Result(null, problems, null);
        }
        for (final ValidationMessage message : SCHEMA.validate(root)) {
            problems.add(describe(message, root));
        }
        final Resolver resolver = new Resolver(root, problems, directory);
        final Scenario scenario = resolver.resolve();
        return new Result(problems.isEmpty() ? scenario : null, List.copyOf(problems), resolver.tableFile);
    }

    /** A schema finding, in this loader's words where the validator's own are obscure. */
    private static Problem describe(final ValidationMessage message, final JsonNode root) {
        final String location = Documents.locationOf(message);
        final String keyword = message.getType();
        if ("schema_version".equals(location) && "const".equals(keyword)) {
            return Documents.unsupportedVersion(root, SCHEMA_VERSION);
        }
        if (location.endsWith(".kind") && "enum".equals(keyword)) {
            final List<String> known = new ArrayList<>();
            for (final AgentKind kind : AgentKind.values()) {
                known.add(kind.scenarioName());
            }
            return new Problem(location, "unknown agent kind; the kinds are " + String.join(", ", known));
        }
        final JsonNode node = message.getInstanceNode();
        if ("type".equals(keyword) && node != null && node.isObject()
                && (node.has(Forms.PER_INSTRUMENT) || node.has(Forms.COLUMN))) {
            return new Problem(location, "takes one value for the whole population; it has no "
                    + Forms.PER_INSTRUMENT + " or " + Forms.COLUMN + " form");
        }
        return Documents.problemOf(message);
    }

    /**
     * What reading a scenario file gave.
     *
     * @param scenario  the scenario, or {@code null} if there were problems
     * @param problems  every problem found
     * @param tableFile the instrument table the scenario names, resolved,
     *                  whether or not it could be read
     */
    record Result(@Nullable Scenario scenario, List<Problem> problems, @Nullable Path tableFile) { }

    /**
     * The third step. It reads the tree leniently — a node of the wrong
     * type is treated as absent, since the schema has already reported
     * it — and adds a problem for each thing only it can see.
     */
    private static final class Resolver {

        private final JsonNode root;
        private final List<Problem> problems;
        private final @Nullable Path directory;
        private final Map<String, InstrumentSpec> instruments = new LinkedHashMap<>();
        private @Nullable InstrumentTable table;
        private @Nullable Path tableFile;
        private Forms forms;
        private final DealerSettings dealerSettings;
        /** The trading day the scenario's fundamental blocks agree on, given or implied by a daily figure. */
        private @Nullable Long dayNanos;
        /** Where {@link #dayNanos} was first set, for a refusal of a block that disagrees. */
        private String dayAt = "";
        /** Whether any block gave {@code session_length}; if none did, the scenario sets no session length. */
        private boolean dayGiven;

        Resolver(final JsonNode rootArg, final List<Problem> problemsArg, final @Nullable Path directoryArg) {
            this.root = rootArg;
            this.problems = problemsArg;
            this.directory = directoryArg;
            this.forms = new Forms(null, problemsArg);
            this.dealerSettings = new DealerSettings(problemsArg);
        }

        Scenario resolve() {
            final JsonNode header = root.path("scenario");
            final Long duration = duration(header);
            final TimeMode timeMode = "ACCELERATED".equals(header.path("time_mode").asText())
                    ? TimeMode.ACCELERATED : TimeMode.WALL_CLOCK;
            if (timeMode == TimeMode.ACCELERATED && duration == null) {
                problem("scenario.duration", "an ACCELERATED scenario needs a bounded duration, not ongoing");
            }
            final double timeRate = timeRate(header, timeMode);
            final JsonNode list = root.path("instruments");
            if (list.isObject()) {
                resolveTable(list);
            } else {
                resolveInstruments(list);
            }
            final List<PopulationSpec> populations = resolvePopulations();
            checkPanels(populations);
            final JsonNode seed = header.path("seed");
            return new Scenario(
                    header.path("id").asText(""),
                    header.path("description").isTextual() ? header.path("description").asText() : null,
                    seed.isIntegralNumber() ? seed.asLong() : null,
                    duration,
                    timeMode,
                    timeRate,
                    dayGiven ? dayNanos : null,
                    List.copyOf(instruments.values()),
                    populations);
        }

        /**
         * A requester's panel is drawn from the scenario's dealer agents
         * (T-0122, F-007 R-14): there must be dealers, at least {@code
         * panel_size} of them.
         */
        private void checkPanels(final List<PopulationSpec> populations) {
            int dealers = 0;
            for (final PopulationSpec population : populations) {
                if (population.kind() == AgentKind.RFQ_DEALER) {
                    dealers += population.count();
                }
            }
            checkDealersAnswer(populations, dealers);
            for (final PopulationSpec population : populations) {
                if (population.parameters() instanceof KindParameters.RfqRequester r && r.choosesDealers()
                        && !checkPanel(population, r, populations, dealers)) {
                    return;
                }
            }
        }

        /**
         * A two-way request or a counter none of the simulated dealers
         * answers is declined by all (T-0124, F-007 R-15; T-0121, R-16);
         * with no dealer population, the dealers are the market's.
         */
        private void checkDealersAnswer(final List<PopulationSpec> populations, final int dealers) {
            boolean twoWayDealers = false;
            boolean counterDealers = false;
            for (final PopulationSpec population : populations) {
                if (population.parameters() instanceof KindParameters.RfqDealer d) {
                    counterDealers |= d.answersCounters();
                    twoWayDealers |= d.quotesTwoWay();
                }
            }
            for (final PopulationSpec population : populations) {
                if (!(population.parameters() instanceof KindParameters.RfqRequester r) || dealers <= 0) {
                    continue;
                }
                if (r.counters().counters() && !counterDealers) {
                    problem("populations." + population.name() + ".parameters.counter_share", "counters, but no"
                            + " RfqDealerAgent population gives counter_min_edge_ticks or counter_min_edge_bps, so "
                            + "every dealer declines its counters");
                }
                if (r.twoWay().asks() && !twoWayDealers) {
                    problem("populations." + population.name() + ".parameters.two_way_share", "asks two-way, but"
                            + " no RfqDealerAgent population gives two_way_premium, so every dealer declines it");
                }
            }
        }

        /**
         * One requester's panel: no larger than the dealers, every one of
         * whom trades what it asks about. False when a dealer does not,
         * which ends the checking of panels.
         */
        private boolean checkPanel(final PopulationSpec population, final KindParameters.RfqRequester r,
                                   final List<PopulationSpec> populations, final int dealers) {
            final String at = "populations." + population.name() + ".parameters.panel_size";
            if (r.panelSize() > dealers) {
                problem(at, "is " + r.panelSize() + ", but the scenario has " + dealers
                        + " RfqDealerAgent agent(s) to draw a panel from");
            }
            // A panel is drawn from every dealer, so every dealer must trade what the requester asks about.
            final List<String> asked = askedAbout(population);
            for (final PopulationSpec dealer : populations) {
                if (dealer.kind() != AgentKind.RFQ_DEALER) {
                    continue;
                }
                for (int index = 0; index < dealer.count(); index++) {
                    final List<String> missing = new ArrayList<>(asked);
                    missing.removeAll(dealer.instrumentsOf(index));
                    if (!missing.isEmpty()) {
                        problem(at, "the panel is drawn from every RfqDealerAgent, and " + dealer.name() + "["
                                + index + "] does not trade " + missing.size() + " of the instruments "
                                + population.name() + " asks about, such as " + missing.get(0));
                        return false;
                    }
                }
            }
            return true;
        }

        /** Every instrument any agent of a population trades, each once, in the order first met. */
        private static List<String> askedAbout(final PopulationSpec population) {
            final List<String> asked = new ArrayList<>(population.instrumentsOf(0));
            for (int k = 1; k < population.count(); k++) {
                for (final String s : population.instrumentsOf(k)) {
                    if (!asked.contains(s)) {
                        asked.add(s);
                    }
                }
            }
            return asked;
        }

        /**
         * Simulated seconds a wall-clock second: {@code time_rate}, which an
         * {@code ACCELERATED} scenario needs and a {@code WALL_CLOCK} one
         * may not have; 1 for the latter.
         */
        private double timeRate(final JsonNode header, final TimeMode timeMode) {
            final JsonNode rate = header.path("time_rate");
            if (timeMode == TimeMode.WALL_CLOCK) {
                if (!rate.isMissingNode()) {
                    problem("scenario.time_rate", "only an ACCELERATED scenario runs at a rate; set time_mode: "
                            + "ACCELERATED, or remove it");
                }
                return 1.0;
            }
            if (!rate.isNumber() || !(rate.asDouble() > 0.0)) {
                problem("scenario.time_rate", "an ACCELERATED scenario needs time_rate: simulated seconds a "
                        + "wall-clock second, above 0");
                return 1.0;
            }
            return rate.asDouble();
        }

        private @Nullable Long duration(final JsonNode header) {
            final JsonNode node = header.path("duration");
            if (!node.isTextual() || "ongoing".equals(node.asText())) {
                return null;
            }
            final long nanos = Durations.parseNanos(node.asText());
            if (nanos <= 0L) {
                problem("scenario.duration", "'" + node.asText()
                        + "' is not a duration; write e.g. 30s, 1m, 6h30m, or ongoing");
                return null;
            }
            return nanos;
        }

        // ---- instruments, as a list ----------------------------------------

        private void resolveInstruments(final JsonNode list) {
            final Map<String, Integer> firstSeen = new LinkedHashMap<>();
            // Anything but a list the schema has refused; only a list's entries are read.
            for (int i = 0; list.isArray() && i < list.size(); i++) {
                final JsonNode node = list.get(i);
                final String at = "instruments[" + i + "]";
                if (!node.isObject() || !node.path("id").isTextual()) {
                    continue;
                }
                final String id = node.path("id").asText();
                final Integer first = firstSeen.putIfAbsent(id, i);
                if (first != null) {
                    problem(at + ".id",
                            "duplicate instrument " + id + "; first declared at instruments[" + first + "]");
                    continue;
                }
                instruments.put(id, instrument(id, node, at));
            }
        }

        private InstrumentSpec instrument(final String id, final JsonNode node, final String at) {
            final double tick = positive(node.path("tick_size"), 1.0);
            final long lot = Math.max(1L, node.path("lot_size").asLong(1L));
            final JsonNode process = node.path("fundamental");
            final Double startingPrice = number(node.path("starting_price"));
            final Double mean = number(process.path("r_bar"));
            long startTicks = 1L;
            if (startingPrice != null) {
                startTicks = wholeTicks(startingPrice, tick, at + ".starting_price");
            } else if (mean != null) {
                startTicks = wholeTicks(mean, tick, at + ".fundamental.r_bar");
            } else {
                problem(at, "instrument " + id + " needs a starting_price, or a fundamental.r_bar to take it from");
            }
            final String assetClass = node.path("asset_class").isTextual() ? node.path("asset_class").asText() : null;
            final PriceBasis basis = priceBasis(node);
            final InstrumentSpec bare = new InstrumentSpec(id, assetClass, tick, lot, startTicks, null, basis);
            if (!process.isObject()) {
                return bare;
            }
            final FundamentalSpec fundamental = fundamentals(process, at + ".fundamental", List.of(bare))
                    .get(id);
            return new InstrumentSpec(id, assetClass, tick, lot, startTicks, fundamental, basis);
        }

        /** What the instrument's prices are of; the schema allows only the two names. */
        private static PriceBasis priceBasis(final JsonNode node) {
            final JsonNode basis = node.path("price_basis");
            return basis.isTextual() && PriceBasis.PERCENT_OF_PAR.name().equals(basis.asText())
                    ? PriceBasis.PERCENT_OF_PAR : PriceBasis.PER_UNIT;
        }

        // ---- instruments, from a table -------------------------------------

        private void resolveTable(final JsonNode spec) {
            final String at = "instruments.table";
            final JsonNode name = spec.path("table");
            if (!name.isTextual()) {
                return;
            }
            if (directory == null) {
                problem(at, "a scenario given as text cannot read a table; load it from a file");
                return;
            }
            final Path file = directory.resolve(name.asText()).normalize();
            tableFile = file;
            final List<Problem> unread = new ArrayList<>();
            final String text = Documents.read(file, unread);
            if (text == null) {
                problem(at, name.asText() + " " + unread.get(0).message());
                return;
            }
            final InstrumentTable read = InstrumentTable.parse(name.asText(), text, at, problems);
            table = read;
            forms = new Forms(read, problems);
            final double tick = positive(spec.path("tick_size"), 1.0);
            final long lot = Math.max(1L, spec.path("lot_size").asLong(1L));
            final String assetClass = spec.path("asset_class").isTextual() ? spec.path("asset_class").asText() : null;
            final PriceBasis basis = priceBasis(spec);
            final List<InstrumentSpec> bare = new ArrayList<>();
            for (final InstrumentTable.Row row : read.rows()) {
                final Double price = row.number(InstrumentTable.PRICE);
                final String where = read.name() + " line " + row.line() + " (" + row.symbol() + "): ";
                if (price == null) {
                    problem(at, where + "price is not a number: '"
                            + row.figures().getOrDefault(InstrumentTable.PRICE, "") + "'");
                    continue;
                }
                final double ticks = Forms.toTicks(price, tick);
                if (ticks < 1.0 || !Forms.isWhole(ticks)) {
                    problem(at, where + "the price " + price + " is not a positive whole number of ticks of " + tick);
                    continue;
                }
                bare.add(new InstrumentSpec(row.symbol(), assetClass, tick, lot, Math.round(ticks), null, basis));
            }
            final JsonNode process = spec.path("fundamental");
            final Map<String, FundamentalSpec> fundamentals = process.isObject()
                    ? fundamentals(process, "instruments.fundamental", bare)
                    : Map.of();
            for (final InstrumentSpec instrument : bare) {
                instruments.put(instrument.id(), new InstrumentSpec(instrument.id(), assetClass, tick, lot,
                        instrument.startingPriceTicks(), fundamentals.get(instrument.id()), basis));
            }
        }

        // ---- fundamental value ---------------------------------------------

        /**
         * The fundamental process of each instrument, from one block: an
         * instrument's own, or the table's, which applies to every row.
         */
        private Map<String, FundamentalSpec> fundamentals(final JsonNode process, final String at,
                                                          final List<InstrumentSpec> of) {
            noteSessionLength(process, at);
            final Map<String, Long> start = new LinkedHashMap<>();
            for (final InstrumentSpec instrument : of) {
                start.put(instrument.id(), instrument.startingPriceTicks());
            }
            final Map<String, Double> mean = forms.priceTicks(process, at, "r_bar", null, of,
                    s -> (double) present(start, s), true);
            final Map<String, Double> initial = forms.priceTicks(process, at, "initial_value", null, of,
                    s -> (double) present(start, s), true);
            final Map<String, Double> kappa = forms.number(process, at, "kappa", of);
            final Map<String, Double> sigma = volatility(process, at, of);
            final Map<String, JumpSpec> jumps = process.path("jumps").isObject()
                    ? jumps(process.path("jumps"), at + ".jumps", of, sigma)
                    : Map.of();
            final Map<String, VolatilitySpec> varying = process.path("stochastic_volatility").isObject()
                    ? stochasticVolatility(process.path("stochastic_volatility"), at + ".stochastic_volatility", of)
                    : Map.of();
            final Map<String, Map<String, Double>> loadings = process.path("factors").isObject()
                    ? factors(process.path("factors"), at + ".factors", of, sessionSeconds(process))
                    : Map.of();
            final boolean floor = !"NONE".equals(process.path("reflection").asText());
            final Map<String, FundamentalSpec> result = new LinkedHashMap<>();
            for (final InstrumentSpec instrument : of) {
                final String id = instrument.id();
                final double meanTicks = present(mean, id);
                final double initialTicks = present(initial, id);
                if (floor && (meanTicks < 0.0 || initialTicks < 0.0)) {
                    problem(at, "a process with reflection NON_NEGATIVE cannot have a negative "
                            + "r_bar or initial_value; set reflection: NONE for a value that may go negative");
                }
                final double reversion = reversion(kappa, at, id);
                final Map<String, Double> factors = loadings.getOrDefault(id, Map.of());
                final JumpSpec jump = jumps.get(id);
                final double volatility = present(sigma, id);
                checkVariance(at, id, factors, jump, volatility);
                result.put(id, new FundamentalSpec(meanTicks, reversion, volatility, initialTicks, floor, jump,
                        varying.get(id), factors));
            }
            return result;
        }

        /** An instrument's {@code kappa}, 0 when not given; a negative one is a problem, and taken as 0. */
        private double reversion(final @Nullable Map<String, Double> kappa, final String at, final String id) {
            final Double reversion = kappa == null ? null : kappa.get(id);
            if (reversion != null && reversion < 0.0) {
                problem(at + ".kappa", "the value " + reversion + " for " + id + " is negative");
            }
            return reversion == null ? 0.0 : Math.max(0.0, reversion);
        }

        /** The factors and jumps of an instrument are part of its volatility, so may not carry more variance. */
        private void checkVariance(final String at, final String id, final Map<String, Double> factors,
                                   final @Nullable JumpSpec jump, final double volatility) {
            double shared = 0.0;
            for (final double loading : factors.values()) {
                shared += loading * loading;
            }
            final double jumpVariance = jump == null ? 0.0
                    : jump.ratePerHour() / SECONDS_PER_HOUR * jump.sizeTicks() * jump.sizeTicks();
            final double variance = volatility * volatility;
            if (shared + jumpVariance > variance * (1.0 + 1e-9)) {
                problem(at + ".factors", "the factors" + (jump == null ? "" : " and jumps") + " of " + id
                        + " carry more variance than its volatility (" + (shared + jumpVariance) + " against "
                        + variance + " a second, in ticks squared); they are part of the volatility, so lower "
                        + "their loadings or raise the volatility");
            }
        }

        /** The session a daily volatility is spread over, in seconds: {@code session_length}, or 6h30m. */
        private static double sessionSeconds(final JsonNode process) {
            final JsonNode length = process.path("session_length");
            final long nanos = length.isTextual() ? Durations.parseNanos(length.asText()) : 0L;
            return (nanos > 0L ? nanos : Durations.parseNanos(DEFAULT_SESSION_LENGTH)) / NANOS_PER_SECOND;
        }

        /**
         * Notes the trading day a fundamental block works to: its {@code
         * session_length}, or the default if it gives a daily figure without
         * one. The report scales the volatility it measures to one day, so
         * every block that gives one or implies one must agree on it.
         */
        private void noteSessionLength(final JsonNode process, final String at) {
            final JsonNode length = process.path("session_length");
            final long given = length.isTextual() ? Durations.parseNanos(length.asText()) : 0L;
            final boolean daily = Forms.given(process, "daily_volatility_pct") || factorsUseDaily(process);
            if (given <= 0L && !daily) {
                return;
            }
            final long nanos = given > 0L ? given : Durations.parseNanos(DEFAULT_SESSION_LENGTH);
            dayGiven |= given > 0L;
            final Long day = dayNanos;
            if (day == null) {
                dayNanos = nanos;
                dayAt = at;
            } else if (day != nanos) {
                // At the key when the block gives one; at the block when it takes the default.
                problem(given > 0L ? at + ".session_length" : at, "the trading day here is "
                        + Durations.describe(nanos) + ", and at " + dayAt + " " + Durations.describe(day)
                        + "; a scenario has one, which the report scales "
                        + "volatility to, so give the same session_length in each block (a block with a "
                        + "daily_volatility_pct and no session_length works to " + DEFAULT_SESSION_LENGTH + ")");
            }
        }

        private static boolean factorsUseDaily(final JsonNode process) {
            final Iterator<JsonNode> factors = process.path("factors").elements();
            while (factors.hasNext()) {
                if (Forms.given(factors.next(), "daily_volatility_pct")) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Each instrument's loading on each common factor (T-0081), by the
         * factor's name, in ticks per square root of a second and signed:
         * {@code sigma_s} as a price, or {@code daily_volatility_pct} of the
         * price over the session, as the volatility is given. A factor is
         * one random walk shared by every instrument that loads on it, so
         * two instruments loading on it with the same sign move together.
         */
        private Map<String, Map<String, Double>> factors(final JsonNode node, final String at,
                                                         final List<InstrumentSpec> of, final double sessionSeconds) {
            final Map<String, Map<String, Double>> result = new LinkedHashMap<>();
            of.forEach(instrument -> result.put(instrument.id(), new LinkedHashMap<>()));
            final Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                final Map.Entry<String, JsonNode> factor = fields.next();
                final String name = factor.getKey();
                final String where = at + "." + name;
                final String key = forms.chosen(factor.getValue(), where, "sigma_s", "daily_volatility_pct");
                if (key == null) {
                    problem(where, "needs sigma_s or daily_volatility_pct: the loading of each instrument on it");
                    continue;
                }
                final Map<String, Double> loading = "sigma_s".equals(key)
                        ? forms.priceTicks(factor.getValue(), where, "sigma_s", null, of, s -> 0.0, true)
                        : dailyLoadings(factor.getValue(), where, of, sessionSeconds);
                loading.forEach((id, value) -> {
                    if (value != 0.0) {
                        present(result, id).put(name, value);
                    }
                });
            }
            return result;
        }

        private Map<String, Double> dailyLoadings(final JsonNode factor, final String at,
                                                  final List<InstrumentSpec> of, final double sessionSeconds) {
            final Map<String, Double> percent = forms.number(factor, at, "daily_volatility_pct", of);
            final double rootT = Math.sqrt(sessionSeconds);
            final Map<String, Double> result = new LinkedHashMap<>();
            for (final InstrumentSpec instrument : of) {
                final Double daily = percent == null ? null : percent.get(instrument.id());
                result.put(instrument.id(), daily == null ? 0.0
                        : instrument.startingPriceTicks() * (daily / PERCENT) / rootT);
            }
            return result;
        }

        /**
         * Volatility in ticks per square root of a second: {@code sigma_s}
         * as a price, {@code sigma_s_bps} of the price, or {@code
         * daily_volatility_pct} spread over {@code session_length} as the
         * F-010 design gives: {@code P × (v / 100) / sqrt(T)}.
         */
        private Map<String, Double> volatility(final JsonNode process, final String at,
                                               final List<InstrumentSpec> of) {
            final String key = forms.chosen(process, at, "sigma_s", "sigma_s_bps", "daily_volatility_pct");
            final boolean isDaily = "daily_volatility_pct".equals(key);
            final JsonNode length = process.path("session_length");
            final double sessionSeconds = sessionSeconds(process);
            // Given with any form: the report scales the volatility it measures to the scenario's trading day.
            if (length.isTextual() && Durations.parseNanos(length.asText()) <= 0L) {
                problem(at + ".session_length", "'" + length.asText() + "' is not a duration; write e.g. 6h30m");
            }
            if (key == null) {
                problem(at, "needs sigma_s, sigma_s_bps, or daily_volatility_pct");
                final Map<String, Double> none = new LinkedHashMap<>();
                of.forEach(instrument -> none.put(instrument.id(), 0.0));
                return none;
            }
            if (!isDaily) {
                return forms.priceTicks(process, at, "sigma_s", "sigma_s_bps", of, s -> 0.0, false);
            }
            final Map<String, Double> percent = forms.number(process, at, key, of);
            final double rootT = Math.sqrt(sessionSeconds);
            final Map<String, Double> result = new LinkedHashMap<>();
            for (final InstrumentSpec instrument : of) {
                final Double daily = percent == null ? null : percent.get(instrument.id());
                if (daily != null && daily < 0.0) {
                    problem(at + "." + key, "the value " + daily + " for " + instrument.id() + " is negative");
                }
                result.put(instrument.id(), daily == null || daily < 0.0
                        ? 0.0
                        : instrument.startingPriceTicks() * (daily / PERCENT) / rootT);
            }
            return result;
        }

        /**
         * The jumps of each instrument (T-0073): {@code rate_per_hour},
         * and a size as a price ({@code size}), in basis points of the
         * price ({@code size_bps}), or as the share of the volatility's
         * variance the jumps carry ({@code variance_share}). The jumps'
         * variance comes out of the volatility, so it may not exceed it.
         */
        private Map<String, JumpSpec> jumps(final JsonNode node, final String at, final List<InstrumentSpec> of,
                                            final Map<String, Double> sigma) {
            final Map<String, Double> rate = forms.number(node, at, "rate_per_hour", of);
            final JumpDistribution distribution = "LAPLACE".equals(node.path("distribution").asText())
                    ? JumpDistribution.LAPLACE : JumpDistribution.NORMAL;
            final boolean share = Forms.given(node, "variance_share");
            final Map<String, Double> size;
            if (share) {
                forms.chosen(node, at, "size", "size_bps", "variance_share");
                size = sizeFromShare(node, at, of, sigma, rate);
            } else if (Forms.given(node, "size") || Forms.given(node, "size_bps")) {
                size = forms.priceTicks(node, at, "size", "size_bps", of, s -> 0.0, false);
            } else {
                problem(at, "needs size, size_bps, or variance_share");
                return Map.of();
            }
            final Map<String, JumpSpec> result = new LinkedHashMap<>();
            for (final InstrumentSpec instrument : of) {
                final String id = instrument.id();
                final Double perHour = rate == null ? null : rate.get(id);
                if (perHour == null) {
                    continue;
                }
                if (perHour < 0.0) {
                    problem(at + ".rate_per_hour", "the value " + perHour + " for " + id + " is negative");
                    continue;
                }
                final double jumpSize = present(size, id);
                final double volatility = present(sigma, id);
                final double jumpVariance = perHour / SECONDS_PER_HOUR * jumpSize * jumpSize;
                final double variance = volatility * volatility;
                if (jumpVariance > variance * (1.0 + 1e-9)) {
                    problem(at, "the jumps of " + id + " carry more variance than its volatility ("
                            + jumpVariance + " against " + variance + " a second, in ticks squared); their "
                            + "variance is part of the volatility, so lower the rate or the size, or give "
                            + "variance_share");
                    continue;
                }
                result.put(id, new JumpSpec(perHour, jumpSize, distribution));
            }
            return result;
        }

        private Map<String, Double> sizeFromShare(final JsonNode node, final String at,
                                                  final List<InstrumentSpec> of, final Map<String, Double> sigma,
                                                  final @Nullable Map<String, Double> rate) {
            final Map<String, Double> share = forms.number(node, at, "variance_share", of);
            final Map<String, Double> size = new LinkedHashMap<>();
            for (final InstrumentSpec instrument : of) {
                final String id = instrument.id();
                final Double fraction = share == null ? null : share.get(id);
                final Double perHour = rate == null ? null : rate.get(id);
                size.put(id, 0.0);
                if (fraction == null || perHour == null) {
                    continue;
                }
                if (fraction < 0.0 || fraction > 1.0) {
                    problem(at + ".variance_share", "the value " + fraction + " for " + id
                            + " is not a fraction from 0 to 1");
                } else if (perHour <= 0.0 && fraction > 0.0) {
                    problem(at + ".variance_share", "jumps that never arrive carry no variance; give "
                            + id + " a rate_per_hour above zero");
                } else if (perHour > 0.0) {
                    final double volatility = present(sigma, id);
                    size.put(id, Math.sqrt(fraction * volatility * volatility * SECONDS_PER_HOUR / perHour));
                }
            }
            return size;
        }

        /**
         * How each instrument's volatility varies (T-0073): its {@code
         * half_life}, a duration, and its {@code
         * volatility_of_volatility}, the long-run spread of its logarithm.
         */
        private Map<String, VolatilitySpec> stochasticVolatility(final JsonNode node, final String at,
                                                                 final List<InstrumentSpec> of) {
            final JsonNode halfLife = node.path("half_life");
            final long halfLifeNanos = halfLife.isTextual() ? Durations.parseNanos(halfLife.asText()) : 0L;
            if (halfLifeNanos <= 0L) {
                problem(at + ".half_life", "'" + halfLife.asText() + "' is not a duration; write e.g. 2h");
                return Map.of();
            }
            final Map<String, Double> spread = forms.number(node, at, "volatility_of_volatility", of);
            final Map<String, VolatilitySpec> result = new LinkedHashMap<>();
            for (final InstrumentSpec instrument : of) {
                final Double s = spread == null ? null : spread.get(instrument.id());
                if (s == null) {
                    continue;
                }
                if (s < 0.0) {
                    problem(at + ".volatility_of_volatility", "the value " + s + " for " + instrument.id()
                            + " is negative");
                    continue;
                }
                result.put(instrument.id(), new VolatilitySpec(halfLifeNanos, s));
            }
            return result;
        }

        // ---- populations ---------------------------------------------------

        private List<PopulationSpec> resolvePopulations() {
            final List<PopulationSpec> populations = new ArrayList<>();
            final Iterator<Map.Entry<String, JsonNode>> fields = root.path("populations").fields();
            while (fields.hasNext()) {
                final Map.Entry<String, JsonNode> field = fields.next();
                final JsonNode node = field.getValue();
                final String at = "populations." + field.getKey();
                if (!node.isObject()) {
                    continue;
                }
                final List<String> traded = selectInstruments(node.path("instruments"), at + ".instruments");
                final AgentKind kind = AgentKind.fromScenarioName(node.path("kind").asText(""));
                if (kind == null) {
                    continue;
                }
                checkKindBlocks(node, kind, at);
                final int count = Math.max(1, node.path("count").asInt(1));
                final int perAgent = perAgent(node, kind, count, traded.size(), at);
                final List<InstrumentSpec> specs = new ArrayList<>();
                for (final String id : traded) {
                    specs.add(present(instruments, id));
                }
                final KindParameters resolved = parameters(node, kind, specs, at);
                final int depth = node.path("market_data").path("depth").asInt(DEFAULT_MARKET_DATA_DEPTH);
                populations.add(new PopulationSpec(field.getKey(), kind, count, traded, perAgent, resolved,
                        Math.max(1, depth), phases(node.path("phases"), kind, at + ".phases"),
                        sessionDrops(node.path("session_drops_per_hour"), at + ".session_drops_per_hour")));
            }
            return populations;
        }

        /** The blocks beside {@code parameters} a kind does not read: {@code private_signal}, and for RFQ the rest. */
        private void checkKindBlocks(final JsonNode node, final AgentKind kind, final String at) {
            final boolean rfq = kind == AgentKind.RFQ_REQUESTER || kind == AgentKind.RFQ_DEALER;
            if (kind != AgentKind.VALUE && !rfq && !node.path("private_signal").isMissingNode()) {
                problem(at + ".private_signal", "only a ValueAgent, RfqRequesterAgent or RfqDealerAgent "
                        + "population takes private_signal");
            }
            if (rfq && !node.path("phases").isMissingNode()) {
                // The connector asks for an instrument's status with its market data, which these do not read.
                problem(at + ".phases", kind.scenarioName() + " acts on no trading phase: it reads no market "
                        + "data, and the market refuses a request outside continuous trading (F-005 R-16)");
            }
            if (rfq && !node.path("market_data").isMissingNode()) {
                problem(at + ".market_data", kind.scenarioName() + " reads no market data");
            }
        }

        /** The population's {@code parameters}, and its {@code private_signal}, read as its kind takes them. */
        private KindParameters parameters(final JsonNode node, final AgentKind kind, final List<InstrumentSpec> specs,
                                          final String at) {
            final JsonNode parameters = node.path("parameters");
            final String in = at + ".parameters";
            return switch (kind) {
                case MARKET_MAKER -> marketMaker(parameters, specs, in);
                case MOMENTUM -> momentum(parameters, specs, in);
                case NOISE -> noise(parameters, specs, in);
                case VALUE -> value(parameters, node.path("private_signal"), specs, at);
                case RFQ_REQUESTER -> rfqRequester(parameters, node.path("private_signal"), specs, at);
                case RFQ_DEALER -> rfqDealer(parameters, node.path("private_signal"), specs, at);
            };
        }

        /**
         * The population's {@code session_drops_per_hour} (T-0131, F-008
         * R-15): 0 when absent. The schema refuses a negative or
         * non-numeric rate; one that is not finite, as YAML's {@code .inf}
         * is, is refused here. A rate refused is taken as 0.
         */
        private double sessionDrops(final JsonNode node, final String at) {
            if (!node.isNumber()) {
                return 0.0;
            }
            final double rate = node.asDouble();
            if (!Double.isFinite(rate)) {
                problem(at, "'" + node.asText() + "' is not a number of drops an hour; write e.g. 0.002");
                return 0.0;
            }
            return Math.max(0.0, rate);
        }

        /**
         * How the population's agents act on the trading phases (T-0088):
         * unaware without a {@code phases} block; with one, {@code aware}
         * (default true), {@code call_order_probability} (from 0 to 1,
         * default 0), {@code call_order_type} ({@code LIMIT}, the
         * default, or {@code MARKET}) and {@code extended_hours_activity}
         * (from 0 to 1, default 1). A key the kind does not act on is
         * refused: a market maker takes no liquidity, and a noise trader
         * sends no auction orders.
         */
        private PhaseSpec phases(final JsonNode node, final AgentKind kind, final String at) {
            if (!node.isObject()) {
                return PhaseSpec.UNAWARE;
            }
            refuseUnactedPhaseKeys(node, kind, at);
            final boolean aware = node.path("aware").asBoolean(true);
            final double probability = unitFraction(node, at, "call_order_probability", 0.0);
            final String type = node.path("call_order_type").asText("LIMIT");
            final double extended = unitFraction(node, at, "extended_hours_activity", 1.0);
            if (!aware && (node.has("call_order_probability") || node.has("call_order_type")
                    || node.has("extended_hours_activity"))) {
                problem(at, "call_order_probability, call_order_type and extended_hours_activity need aware: true");
            }
            return aware
                    ? new PhaseSpec(true, clampUnit(probability), type, clampUnit(extended))
                    : PhaseSpec.UNAWARE;
        }

        /** The phase keys a kind does not act on: a market maker takes no liquidity, a noise trader no auction. */
        private void refuseUnactedPhaseKeys(final JsonNode node, final AgentKind kind, final String at) {
            final List<String> unused = switch (kind) {
                case MARKET_MAKER -> List.of("call_order_probability", "call_order_type", "extended_hours_activity");
                case NOISE -> List.of("call_order_probability", "call_order_type");
                default -> List.of();
            };
            for (final String key : unused) {
                if (node.has(key)) {
                    problem(at + "." + key, kind.scenarioName() + " does not act on it");
                }
            }
        }

        /** A phase key's value, {@code otherwise} when absent; one outside 0 to 1 is a problem, and kept as given. */
        private double unitFraction(final JsonNode node, final String at, final String key, final double otherwise) {
            final double value = node.path(key).asDouble(otherwise);
            if (!(value >= 0.0 && value <= 1.0)) {
                problem(at + "." + key, "must be from 0 to 1, was " + value);
            }
            return value;
        }

        private static double clampUnit(final double value) {
            return Double.isNaN(value) ? 0.0 : Math.max(0.0, Math.min(1.0, value));
        }

        /** {@code instruments_per_agent}, checked, or {@code 0} when every agent trades them all. */
        private int perAgent(final JsonNode node, final AgentKind kind, final int count, final int traded,
                             final String at) {
            final JsonNode given = node.path("instruments_per_agent");
            if (!given.isInt() || given.asInt() < 1) {
                return 0;
            }
            final int perAgent = given.asInt();
            final String where = at + ".instruments_per_agent";
            if (kind == AgentKind.NOISE) {
                problem(where, "a NoiseAgent trades one instrument, and a population's instruments are already "
                        + "dealt out one to each agent");
                return 0;
            }
            if (traded == 0) {
                return 0;
            }
            if (perAgent > traded) {
                problem(where, perAgent + " is more than the population's " + traded + " instrument(s)");
                return 0;
            }
            if ((long) perAgent * count < traded) {
                problem(where, count + " agent(s) trading " + perAgent + " each cover only " + perAgent * count
                        + " of the population's " + traded + " instruments; raise either, or list fewer instruments");
                return 0;
            }
            return perAgent;
        }

        /** {@code ALL}, {@code EXPLICIT([A, B])}, or a YAML list of ids; unknown and repeated ids are problems. */
        private List<String> selectInstruments(final JsonNode node, final String at) {
            final List<String> named = new ArrayList<>();
            if (node.isArray()) {
                for (final JsonNode item : node) {
                    if (item.isTextual()) {
                        named.add(item.asText());
                    }
                }
            } else if (node.isTextual()) {
                final String text = node.asText().trim();
                final Matcher where = WHERE_SELECTOR.matcher(text);
                if ("ALL".equals(text)) {
                    return List.copyOf(instruments.keySet());
                } else if (where.matches()) {
                    return selectWhere(where.group(1), where.group(2), at);
                }
                named.addAll(selectExplicit(text, at));
            }
            return known(named, at);
        }

        /** The ids {@code EXPLICIT([A, B])} names; any other selector is a problem, and names none. */
        private List<String> selectExplicit(final String text, final String at) {
            final List<String> named = new ArrayList<>();
            final Matcher explicit = EXPLICIT_SELECTOR.matcher(text);
            if (explicit.matches()) {
                // Blank ids are skipped, so trailing empty strings are kept and skipped too.
                for (final String id : explicit.group(1).split(",", -1)) {
                    if (!id.isBlank()) {
                        named.add(id.trim());
                    }
                }
                if (named.isEmpty()) {
                    problem(at, "EXPLICIT([]) names no instrument");
                }
            } else if (text.startsWith("WHERE(")) {
                problem(at, "'" + text + "' is a malformed WHERE: write WHERE(column=value), or "
                        + "WHERE(column=value1|value2) for any of several values, naming a column of the "
                        + "instrument table");
            } else if (text.startsWith("EXPLICIT(")) {
                problem(at, "'" + text + "' is a malformed EXPLICIT: write EXPLICIT([A, B]), the instrument "
                        + "ids in square brackets");
            } else if (FUNCTION_SELECTOR.matcher(text).matches()) {
                problem(at, "the selector " + text + " is not supported in this version; "
                        + "use ALL, EXPLICIT([A, B]), WHERE(column=value), or a list of instrument ids");
            } else {
                problem(at, "'" + text + "' is not an instrument selection; "
                        + "use ALL, EXPLICIT([A, B]), WHERE(column=value), or a list of instrument ids");
            }
            return named;
        }

        /** The ids named that the scenario has, each once; an unknown or repeated id is a problem. */
        private List<String> known(final List<String> named, final String at) {
            final List<String> traded = new ArrayList<>();
            for (final String id : named) {
                if (!instruments.containsKey(id)) {
                    problem(at, "unknown instrument " + id + "; the scenario's instruments are "
                            + instruments.keySet());
                } else if (traded.contains(id)) {
                    problem(at, "instrument " + id + " is listed twice");
                } else {
                    traded.add(id);
                }
            }
            return traded;
        }

        /**
         * The instruments of the table whose figure in {@code column} is one
         * of {@code values}, separated by {@code |}, in the table's order
         * (T-0088).
         */
        private List<String> selectWhere(final String column, final String values, final String at) {
            final InstrumentTable read = table;
            if (read == null) {
                problem(at, "WHERE(...) selects from an instrument table; this scenario lists its instruments");
                return List.of();
            }
            if (!read.columns().contains(column)) {
                problem(at, "WHERE(...) names the column " + column + ", which " + read.name() + " does not have");
                return List.of();
            }
            final List<String> wanted = new ArrayList<>();
            // Blank values are skipped, trailing empty strings among them.
            for (final String value : values.split("\\|", -1)) {
                if (!value.isBlank()) {
                    wanted.add(value.trim());
                }
            }
            final List<String> selected = new ArrayList<>();
            for (final InstrumentTable.Row row : read.rows()) {
                if (wanted.contains(row.figures().getOrDefault(column, "").trim())
                        && instruments.containsKey(row.symbol())) {
                    selected.add(row.symbol());
                }
            }
            if (selected.isEmpty()) {
                problem(at, "WHERE(" + column + "=" + values + ") selects no instrument");
            }
            return selected;
        }

        private KindParameters marketMaker(final JsonNode p, final List<InstrumentSpec> traded, final String at) {
            final Map<String, Long> reference = new LinkedHashMap<>();
            final List<String> symbols = new ArrayList<>();
            for (final InstrumentSpec instrument : traded) {
                reference.put(instrument.id(), instrument.startingPriceTicks());
                symbols.add(instrument.id());
            }
            final Iterator<Map.Entry<String, JsonNode>> overrides = p.path("reference_prices").fields();
            while (overrides.hasNext()) {
                final Map.Entry<String, JsonNode> override = overrides.next();
                final String where = at + ".reference_prices." + override.getKey();
                final Double price = number(override.getValue());
                if (!symbols.contains(override.getKey())) {
                    problem(where, "the population does not trade instrument " + override.getKey());
                } else if (price != null) {
                    reference.put(override.getKey(),
                            wholeTicks(price, present(instruments, override.getKey()).tickSize(), where));
                }
            }
            final Map<String, Long> halfSpread = forms.wholeTicks(p, at, "half_spread_ticks", "half_spread_bps",
                    traded, 1L, null);
            final Map<String, Long> quoteSize = forms.shares(p, at, "quote_size", "quote_notional", traded, null);
            final Map<String, Long> inventory = forms.shares(p, at, "inventory_limit", "inventory_limit_notional",
                    traded, null);
            final Map<String, Long> skewLot = forms.shares(p, at, "skew_lot_size", "skew_lot_notional", traded,
                    s -> present(quoteSize, s));
            final Map<String, Long> skewPerLot = forms.wholeTicks(p, at, "skew_ticks_per_lot", "skew_bps_per_lot",
                    traded, 0L, s -> 1L);
            final Map<String, Long> maxSkew = forms.wholeTicks(p, at, "max_skew_ticks", "max_skew_bps",
                    traded, 0L, s -> present(halfSpread, s));
            final String interval = p.path("requote_interval").asText(DEFAULT_REQUOTE_INTERVAL);
            long intervalNanos = Durations.parseNanos(interval);
            if (intervalNanos <= 0L) {
                problem(at + ".requote_interval", "'" + interval + "' is not a duration; write e.g. 100ms or 1s");
                intervalNanos = 1L;
            }
            final Map<String, KindParameters.MarketMaker.Quoting> each = new LinkedHashMap<>();
            for (final String id : symbols) {
                each.put(id, new KindParameters.MarketMaker.Quoting(present(reference, id), present(halfSpread, id),
                        present(quoteSize, id), present(skewLot, id), present(skewPerLot, id), present(maxSkew, id),
                        present(inventory, id)));
            }
            return new KindParameters.MarketMaker(intervalNanos, each);
        }

        private KindParameters momentum(final JsonNode p, final List<InstrumentSpec> traded, final String at) {
            final int shortWindow = p.path("short_window").asInt(1);
            final int longWindow = p.path("long_window").asInt(2);
            if (p.path("short_window").isInt() && p.path("long_window").isInt() && longWindow <= shortWindow) {
                problem(at + ".long_window", "long_window must be greater than short_window");
            }
            return new KindParameters.Momentum(shortWindow, longWindow, p.path("wakeup_rate_hz").asDouble(1.0),
                    sizing(p, traded, at));
        }

        private KindParameters noise(final JsonNode p, final List<InstrumentSpec> traded, final String at) {
            final boolean market = !"LIMIT".equals(p.path("order_type").asText());
            if (market && Forms.given(p, "limit_price")) {
                problem(at + ".limit_price", "limit_price applies only with order_type: LIMIT");
            }
            final Map<String, Long> size = forms.shares(p, at, "order_size", "order_notional", traded, null);
            final Map<String, Double> limit = market ? null : forms.number(p, at, "limit_price", traded);
            final Map<String, KindParameters.Noise.Orders> each = new LinkedHashMap<>();
            for (final InstrumentSpec instrument : traded) {
                final Double price = limit == null ? null : limit.get(instrument.id());
                final long limitTicks = price == null
                        ? instrument.startingPriceTicks()
                        : wholeTicks(price, instrument.tickSize(), at + ".limit_price");
                each.put(instrument.id(), new KindParameters.Noise.Orders(present(size, instrument.id()),
                        limitTicks));
            }
            return new KindParameters.Noise(p.path("wakeup_rate_hz").asDouble(1.0), market,
                    p.path("stop_after_wakeups").asLong(0L), each);
        }

        private KindParameters value(final JsonNode p, final JsonNode signal, final List<InstrumentSpec> traded,
                                     final String at) {
            for (final InstrumentSpec instrument : traded) {
                if (instrument.fundamental() == null) {
                    problem(at + ".instruments", "a ValueAgent trades on fundamental value, and instrument "
                            + instrument.id() + " has no fundamental block");
                }
            }
            final String in = at + ".parameters";
            final Map<String, Double> threshold = forms.fractionalTicks(p, in, "threshold_ticks", "threshold_bps",
                    traded, s -> 0.0);
            if (!Forms.given(p, "threshold_ticks") && !Forms.given(p, "threshold_bps")) {
                problem(in, "needs threshold_ticks or threshold_bps");
            }
            final String signalAt = at + ".private_signal";
            final Map<String, Double> noise = forms.priceTicks(signal, signalAt, "sigma_n", "sigma_n_bps", traded,
                    s -> 0.0, false);
            if (signal.isObject() && !Forms.given(signal, "sigma_n") && !Forms.given(signal, "sigma_n_bps")) {
                problem(signalAt, "needs sigma_n or sigma_n_bps");
            }
            final Map<String, KindParameters.Sizing> sizing = sizing(p, traded, in);
            final Map<String, KindParameters.Value.Trading> each = new LinkedHashMap<>();
            for (final InstrumentSpec instrument : traded) {
                final String id = instrument.id();
                final KindParameters.Sizing sized = present(sizing, id);
                each.put(id, new KindParameters.Value.Trading(present(threshold, id), sized.orderSize(),
                        sized.maxPosition(), present(noise, id)));
            }
            return new KindParameters.Value(p.path("wakeup_rate_hz").asDouble(1.0),
                    signal.path("observation_rate_hz").asDouble(1.0), each);
        }

        /** {@code RfqRequesterAgent}'s settings (T-0087, F-005 R-16). */
        private KindParameters rfqRequester(final JsonNode p, final JsonNode signal,
                                            final List<InstrumentSpec> traded, final String at) {
            requireFundamentals(traded, "an RfqRequesterAgent", at);
            final String in = at + ".parameters";
            final Map<String, Double> cost = maxCost(p, in, traded);
            final Map<String, Double> noise = signalNoise(signal, traded, at);
            final Map<String, KindParameters.Sizing> sizing = sizing(p, traded, in);
            final long wait = duration(p, in, "quote_wait", DEFAULT_QUOTE_WAIT);
            final long gather = duration(p, in, "quote_gather", DEFAULT_QUOTE_GATHER);
            final long timeout = duration(p, in, "request_timeout", DEFAULT_RFQ_TIMEOUT);
            checkWaits(p, in, wait, timeout);
            final long statusWait = statusWait(p, in, timeout);
            // Lists (T-0119, F-007 R-13): only with list_share, which nothing else reads without.
            final double share = p.path("list_share").asDouble(0.0);
            if (share <= 0.0) {
                refuseUnread(p, in, List.of("list_lines_min", "list_lines_max", "list_quote_wait", "list_order_size",
                        "list_order_notional", "list_response_window"),
                        "is read only with list_share, which is 0 or absent");
            }
            final int linesMin = p.path("list_lines_min").asInt(DEFAULT_LIST_LINES_MIN);
            final int linesMax = p.path("list_lines_max").asInt(DEFAULT_LIST_LINES_MAX);
            checkListLines(in, share, linesMin, linesMax);
            final long listWait = listWait(p, in, share, wait, timeout);
            final Map<String, Long> lineSize = forms.shares(p, in, "list_order_size", "list_order_notional", traded,
                    s -> present(sizing, s).orderSize());
            // Dealer selection (T-0122, F-007 R-14): only with panel_size, which nothing else reads without.
            final int panel = panelSize(p, in);
            if (panel == KindParameters.RfqRequester.NO_PANEL) {
                refuseUnread(p, in, List.of("panel_concentration", "record_weight", "dealers_per_request_min",
                        "dealers_per_request_max"), "is read only with panel_size, which is absent");
            }
            final double concentration = power(p, in, "panel_concentration",
                    KindParameters.RfqRequester.DEFAULT_PANEL_CONCENTRATION);
            final double recordWeight = power(p, in, "record_weight",
                    KindParameters.RfqRequester.DEFAULT_RECORD_WEIGHT);
            final Map<String, Integer> dealersMin = count(p, in, "dealers_per_request_min", traded,
                    KindParameters.RfqRequester.DEFAULT_DEALERS_MIN);
            final Map<String, Integer> dealersMax = count(p, in, "dealers_per_request_max", traded,
                    KindParameters.RfqRequester.DEFAULT_DEALERS_MAX);
            if (panel > KindParameters.RfqRequester.NO_PANEL) {
                checkDealerCounts(in, traded, panel, dealersMin, dealersMax);
                // A list names its dealers on every line (F-003 R-27): its longest must fit a session's buffer.
                if (share > 0.0) {
                    checkListBytes(in, traded, linesMax, dealersMax);
                }
            }
            final KindParameters.RfqRequester.TwoWay twoWay = twoWay(p, in);
            final KindParameters.RfqRequester.Counters counters = counters(p, in);
            final KindParameters.RfqRequester.Windows windows = windows(p, in, share);
            final boolean readsBidOffer = readsBidOffer(p, in, twoWay, counters, windows);
            final Map<String, Double> bidOffer = bidOffer(p, in, traded, readsBidOffer);
            final Map<String, Double> margin = counterMargin(p, in, traded, counters.counters());
            final Map<String, KindParameters.RfqRequester.Requesting> each = new LinkedHashMap<>();
            final List<String> overLimit = new ArrayList<>();
            for (final InstrumentSpec instrument : traded) {
                final String id = instrument.id();
                final KindParameters.Sizing sized = present(sizing, id);
                final long line = present(lineSize, id);
                if (line > sized.maxPosition()) {
                    overLimit.add(id + " (" + line + " > " + sized.maxPosition() + ")");
                }
                each.put(id, new KindParameters.RfqRequester.Requesting(sized.orderSize(), sized.maxPosition(),
                        present(cost, id), present(noise, id), line, present(dealersMin, id),
                        present(dealersMax, id), present(bidOffer, id), present(margin, id)));
            }
            if (!overLimit.isEmpty()) {
                problem(in + ".list_order_size", "must be at most max_position; it is not for "
                        + String.join(", ", overLimit));
            }
            checkWindowsEnd(in, traded, each, windows, timeout);
            if (share > 0.0 && windows.listResponseWindowNanos() >= timeout) {
                problem(in + ".list_response_window", "must be shorter than request_timeout");
            }
            return new KindParameters.RfqRequester(positive(p.path("request_rate_hz"), 1.0), wait, gather, timeout,
                    statusWait, share, linesMin, linesMax, listWait,
                    positive(signal.path("observation_rate_hz"), 1.0), panel, concentration, recordWeight, twoWay,
                    counters, each, windows);
        }

        /** A requester's {@code max_cost_ticks} or {@code max_cost_bps}, by instrument; one is needed. */
        private Map<String, Double> maxCost(final JsonNode p, final String in, final List<InstrumentSpec> traded) {
            final Map<String, Double> cost = forms.fractionalTicks(p, in, "max_cost_ticks", "max_cost_bps", traded,
                    s -> 0.0);
            if (!Forms.given(p, "max_cost_ticks") && !Forms.given(p, "max_cost_bps")) {
                problem(in, "needs max_cost_ticks or max_cost_bps");
            }
            return cost;
        }

        /** A requester's waits: {@code request_timeout} outlasts {@code quote_wait}, which no window stands beside. */
        private void checkWaits(final JsonNode p, final String in, final long wait, final long timeout) {
            // With a window it chooses at the window's end (T-0129): quote_wait is unread, and the window is checked.
            if (timeout <= wait && !Forms.given(p, "response_window")) {
                problem(in + ".request_timeout", "must be longer than quote_wait");
            }
            // Windows (T-0129, F-007 R-18): with one it chooses at its end, so quote_wait would go unread.
            if (Forms.given(p, "response_window") && Forms.given(p, "quote_wait")) {
                problem(in + ".quote_wait", "is not read beside response_window: a request is chosen on at its "
                        + "window's end");
            }
            if (Forms.given(p, "list_response_window") && Forms.given(p, "list_quote_wait")) {
                problem(in + ".list_quote_wait", "is not read beside list_response_window: a list is chosen on at "
                        + "its window's end");
            }
        }

        /** Each key given of those read only with another setting is a problem, saying {@code why}. */
        private void refuseUnread(final JsonNode p, final String in, final List<String> keys, final String why) {
            for (final String key : keys) {
                if (Forms.given(p, key)) {
                    problem(in + "." + key, why);
                }
            }
        }

        /** A list's lines, with lists: from 2 to {@link #MOST_LIST_LINES}, the minimum at most the maximum. */
        private void checkListLines(final String in, final double share, final int linesMin, final int linesMax) {
            if (share > 0.0 && (linesMin < 2 || linesMax > MOST_LIST_LINES || linesMin > linesMax)) {
                problem(in + ".list_lines_min", "list_lines_min and list_lines_max must be from 2 to "
                        + MOST_LIST_LINES + ", the minimum at most the maximum; were " + linesMin + " and "
                        + linesMax);
            }
        }

        /** {@code list_quote_wait}, {@code quote_wait} when absent; with lists, shorter than the timeout. */
        private long listWait(final JsonNode p, final String in, final double share, final long wait,
                              final long timeout) {
            final long listWait = Forms.given(p, "list_quote_wait") ? duration(p, in, "list_quote_wait", "1s") : wait;
            if (share > 0.0 && listWait >= timeout && !Forms.given(p, "list_response_window")) {
                problem(in + ".list_quote_wait", "must be shorter than request_timeout");
            }
            return listWait;
        }

        /** With a panel, each instrument's dealers per request: the least at most the most, the most in the panel. */
        private void checkDealerCounts(final String in, final List<InstrumentSpec> traded, final int panel,
                                       final Map<String, Integer> dealersMin, final Map<String, Integer> dealersMax) {
            final List<String> outOfOrder = new ArrayList<>();
            final List<String> overPanel = new ArrayList<>();
            for (final InstrumentSpec instrument : traded) {
                final String id = instrument.id();
                final int least = present(dealersMin, id);
                final int most = present(dealersMax, id);
                if (least > most) {
                    outOfOrder.add(id + " (" + least + " > " + most + ")");
                }
                if (most > panel) {
                    overPanel.add(id + " (" + most + ")");
                }
            }
            if (!outOfOrder.isEmpty()) {
                problem(in + ".dealers_per_request_min", "must be at most dealers_per_request_max; it is not for "
                        + String.join(", ", outOfOrder));
            }
            if (!overPanel.isEmpty()) {
                problem(in + ".panel_size", "must be at least dealers_per_request_max; it is " + panel
                        + ", below that for " + String.join(", ", overPanel));
            }
        }

        /** The longest list, naming the most dealers on each line, must fit a session's buffer. */
        private void checkListBytes(final String in, final List<InstrumentSpec> traded, final int linesMax,
                                    final Map<String, Integer> dealersMax) {
            int most = 0;
            for (final InstrumentSpec instrument : traded) {
                most = Math.max(most, present(dealersMax, instrument.id()));
            }
            final long bytes = (long) linesMax * (LIST_LINE_BYTES + (long) most * NAMED_DEALER_BYTES);
            if (bytes > MOST_LIST_BYTES) {
                problem(in + ".list_lines_max", "a list of " + linesMax + " lines naming " + most
                        + " dealers on each could be about " + bytes + " bytes, more than the "
                        + MOST_LIST_BYTES + " a session's 16 KB buffer takes; ask fewer dealers or send "
                        + "shorter lists");
            }
        }

        /** Whether anything reads {@code bid_offer_bps}; given when nothing does, it is a problem. */
        private boolean readsBidOffer(final JsonNode p, final String in,
                                      final KindParameters.RfqRequester.TwoWay twoWay,
                                      final KindParameters.RfqRequester.Counters counters,
                                      final KindParameters.RfqRequester.Windows windows) {
            final boolean reads = twoWay.asks() || counters.counters() || windows.bidOfferPower() > 0.0;
            if (!reads && Forms.given(p, "bid_offer_bps")) {
                problem(in + ".bid_offer_bps", "is read only with two_way_share, counter_share or a "
                        + "response_window_bid_offer_power above 0, which are 0 or absent");
            }
            return reads;
        }

        /** Every window must end before the request is forgotten (T-0129), by the agent's own formula. */
        private void checkWindowsEnd(final String in, final List<InstrumentSpec> traded,
                                     final Map<String, KindParameters.RfqRequester.Requesting> each,
                                     final KindParameters.RfqRequester.Windows windows, final long timeout) {
            if (windows.responseWindowNanos() <= 0L) {
                return;
            }
            final List<String> tooLong = new ArrayList<>();
            for (final InstrumentSpec instrument : traded) {
                final KindParameters.RfqRequester.Requesting r = present(each, instrument.id());
                final long window = windows.windowNanos(r.orderSize(), r.bidOfferBps());
                if (window >= timeout) {
                    tooLong.add(instrument.id() + " (" + window / 1_000_000L + " ms)");
                }
            }
            if (!tooLong.isEmpty()) {
                problem(in + ".request_timeout", "must be longer than every response window; it is not for "
                        + String.join(", ", tooLong));
            }
        }

        /**
         * A requester's windows (T-0129, F-007 R-18): {@code response_window}
         * and its references and powers, the references needed only where
         * their power is above 0; {@code list_response_window} with lists
         * alone (refused without by the caller).
         */
        private KindParameters.RfqRequester.Windows windows(final JsonNode p, final String in, final double share) {
            final long list = share > 0.0 && Forms.given(p, "list_response_window")
                    ? timer(p, in, "list_response_window") : 0L;
            if (!Forms.given(p, "response_window")) {
                refuseUnread(p, in, WINDOW_REQUESTER_KEYS, "is read only with response_window, which is absent");
                return list == 0L ? KindParameters.RfqRequester.Windows.NONE
                        : new KindParameters.RfqRequester.Windows(0L, 0L, 0.0,
                                KindParameters.RfqRequester.Windows.DEFAULT_POWER,
                                KindParameters.RfqRequester.Windows.DEFAULT_POWER, list);
            }
            final long window = timer(p, in, "response_window");
            final double sizePower = windowPower(p, in, "response_window_size_power");
            final double bidOfferPower = windowPower(p, in, "response_window_bid_offer_power");
            final long size = windowReferenceSize(p, in, sizePower);
            final double bidOffer = windowReferenceBidOffer(p, in, bidOfferPower);
            return new KindParameters.RfqRequester.Windows(window, size, bidOffer, sizePower, bidOfferPower, list);
        }

        /** {@code response_window_reference_size}: needed with a size power above 0, refused without; 0 without. */
        private long windowReferenceSize(final JsonNode p, final String in, final double sizePower) {
            final JsonNode sizeNode = p.path("response_window_reference_size");
            if (!(sizePower > 0.0)) {
                if (!sizeNode.isMissingNode()) {
                    problem(in + ".response_window_reference_size", "is read only with a "
                            + "response_window_size_power above 0, which is 0 or absent");
                }
                return 0L;
            }
            if (!sizeNode.isIntegralNumber() || sizeNode.asLong() < 1L) {
                problem(in + ".response_window_reference_size", "is needed with a response_window_size_power "
                        + "above 0, a whole number of at least 1; was "
                        + (sizeNode.isMissingNode() ? "absent" : sizeNode.toString()));
                return 0L;
            }
            return sizeNode.asLong();
        }

        /**
         * {@code response_window_reference_bid_offer_bps}: needed with a bid-offer power above 0, refused
         * without; 0 without.
         */
        private double windowReferenceBidOffer(final JsonNode p, final String in, final double bidOfferPower) {
            final JsonNode bidOfferNode = p.path("response_window_reference_bid_offer_bps");
            if (!(bidOfferPower > 0.0)) {
                if (!bidOfferNode.isMissingNode()) {
                    problem(in + ".response_window_reference_bid_offer_bps", "is read only with a "
                            + "response_window_bid_offer_power above 0, which is 0 or absent");
                }
                return 0.0;
            }
            if (!bidOfferNode.isNumber() || !(bidOfferNode.asDouble() > 0.0)
                    || Double.isInfinite(bidOfferNode.asDouble())) {
                problem(in + ".response_window_reference_bid_offer_bps", "is needed with a "
                        + "response_window_bid_offer_power above 0, a number above 0; was "
                        + (bidOfferNode.isMissingNode() ? "absent" : bidOfferNode.toString()));
                return 0.0;
            }
            return bidOfferNode.asDouble();
        }

        /**
         * A timer's duration (T-0129): at least a millisecond, as the
         * connector writes {@code ExpireTime} and {@code ValidUntilTime} to
         * the millisecond, so that a shorter one would be sent already past.
         */
        private long timer(final JsonNode p, final String in, final String key) {
            final long nanos = duration(p, in, key, "1s");
            if (nanos > 0L && nanos < NANOS_PER_MILLI) {
                problem(in + "." + key, "must be at least 1ms, was " + p.path(key).asText());
            }
            return nanos;
        }

        /** A window's power from 0 to {@link #MOST_TWO_WAY_POWER}, 0 when absent. */
        private double windowPower(final JsonNode p, final String in, final String key) {
            final JsonNode node = p.path(key);
            if (node.isMissingNode()) {
                return KindParameters.RfqRequester.Windows.DEFAULT_POWER;
            }
            if (!node.isNumber() || !(node.asDouble() >= 0.0 && node.asDouble() <= MOST_TWO_WAY_POWER)) {
                problem(in + "." + key, "must be a number from 0 to " + MOST_TWO_WAY_POWER + ", was " + node);
                return KindParameters.RfqRequester.Windows.DEFAULT_POWER;
            }
            return node.asDouble();
        }

        /**
         * A requester's counter settings (T-0121, F-007 R-16): only with
         * {@code counter_share}, which nothing else reads without.
         */
        private KindParameters.RfqRequester.Counters counters(final JsonNode p, final String in) {
            final JsonNode shareNode = p.path("counter_share");
            final double share = shareNode.asDouble(0.0);
            if (!shareNode.isMissingNode() && !(shareNode.isNumber() && share >= 0.0 && share <= 1.0)) {
                problem(in + ".counter_share", "must be a number from 0 to 1, was " + shareNode);
                return KindParameters.RfqRequester.Counters.NONE;
            }
            if (!(share > 0.0)) {
                refuseUnread(p, in, COUNTER_REQUESTER_KEYS, "is read only with counter_share, which is 0 or absent");
                return KindParameters.RfqRequester.Counters.NONE;
            }
            final long size = referenceSize(p, in, "counter_reference_size", "counter_share");
            final double bidOffer = referenceBidOffer(p, in, "counter_reference_bid_offer_bps", "counter_share");
            final double sizePower = twoWayPower(p, in, "counter_size_power");
            final double bidOfferPower = twoWayPower(p, in, "counter_bid_offer_power");
            return new KindParameters.RfqRequester.Counters(share, size, bidOffer, sizePower, bidOfferPower,
                    counterFraction(p, in));
        }

        /** {@code counter_fraction}: from 0, below 1; the default when absent or refused. */
        private double counterFraction(final JsonNode p, final String in) {
            final JsonNode fractionNode = p.path("counter_fraction");
            if (fractionNode.isMissingNode()) {
                return KindParameters.RfqRequester.Counters.DEFAULT_FRACTION;
            }
            if (fractionNode.isNumber() && fractionNode.asDouble() >= 0.0 && fractionNode.asDouble() < 1.0) {
                return fractionNode.asDouble();
            }
            problem(in + ".counter_fraction", "must be a number from 0, below 1, was " + fractionNode);
            return KindParameters.RfqRequester.Counters.DEFAULT_FRACTION;
        }

        /** A reference size needed with {@code with}: a whole number of at least 1; 0 when it is not. */
        private long referenceSize(final JsonNode p, final String in, final String key, final String with) {
            final JsonNode sizeNode = p.path(key);
            if (!sizeNode.isIntegralNumber() || sizeNode.asLong() < 1L) {
                problem(in + "." + key, "is needed with " + with + ", a whole number of at least 1; was "
                        + (sizeNode.isMissingNode() ? "absent" : sizeNode.toString()));
                return 0L;
            }
            return sizeNode.asLong();
        }

        /** A reference bid-offer needed with {@code with}: a finite number above 0; 0 when it is not. */
        private double referenceBidOffer(final JsonNode p, final String in, final String key, final String with) {
            final JsonNode bidOfferNode = p.path(key);
            if (!bidOfferNode.isNumber() || !(bidOfferNode.asDouble() > 0.0)
                    || Double.isInfinite(bidOfferNode.asDouble())) {
                problem(in + "." + key, "is needed with " + with + ", a number above 0; was "
                        + (bidOfferNode.isMissingNode() ? "absent" : bidOfferNode.toString()));
                return 0.0;
            }
            return bidOfferNode.asDouble();
        }

        /**
         * Each instrument's {@code counter_margin} in ticks (T-0121): above 0,
         * needed with counters and refused without (by {@link #counters}); 0
         * without.
         */
        private Map<String, Double> counterMargin(final JsonNode p, final String in,
                                                  final List<InstrumentSpec> traded, final boolean counters) {
            if (!counters) {
                final Map<String, Double> none = new LinkedHashMap<>();
                traded.forEach(instrument -> none.put(instrument.id(), 0.0));
                return none;
            }
            if (!Forms.given(p, "counter_margin_ticks") && !Forms.given(p, "counter_margin_bps")) {
                problem(in, "needs counter_margin_ticks or counter_margin_bps with counter_share");
            }
            final Map<String, Double> margin = forms.fractionalTicks(p, in, "counter_margin_ticks",
                    "counter_margin_bps", traded, s -> 0.0);
            final List<String> notPositive = new ArrayList<>();
            for (final InstrumentSpec instrument : traded) {
                if (!(present(margin, instrument.id()) > 0.0)) {
                    notPositive.add(instrument.id());
                }
            }
            if (!notPositive.isEmpty() && (Forms.given(p, "counter_margin_ticks")
                    || Forms.given(p, "counter_margin_bps"))) {
                problem(in + ".counter_margin_ticks", "the margin must be above 0; it is not for "
                        + String.join(", ", notPositive));
            }
            return margin;
        }

        /**
         * A requester's two-way settings (T-0124, F-007 R-15): only with
         * {@code two_way_share}, which nothing else reads without.
         */
        private KindParameters.RfqRequester.TwoWay twoWay(final JsonNode p, final String in) {
            final JsonNode shareNode = p.path("two_way_share");
            final double share = shareNode.asDouble(0.0);
            if (!shareNode.isMissingNode() && !(shareNode.isNumber() && share >= 0.0 && share <= 1.0)) {
                problem(in + ".two_way_share", "must be a number from 0 to 1, was " + shareNode);
                return KindParameters.RfqRequester.TwoWay.NONE;
            }
            if (!(share > 0.0)) {
                refuseUnread(p, in, TWO_WAY_REQUESTER_KEYS, "is read only with two_way_share, which is 0 or absent");
                return KindParameters.RfqRequester.TwoWay.NONE;
            }
            final long size = referenceSize(p, in, "two_way_reference_size", "two_way_share");
            final double bidOffer = referenceBidOffer(p, in, "two_way_reference_bid_offer_bps", "two_way_share");
            final double sizePower = twoWayPower(p, in, "two_way_size_power");
            final double bidOfferPower = twoWayPower(p, in, "two_way_bid_offer_power");
            return new KindParameters.RfqRequester.TwoWay(share, size, bidOffer, sizePower, bidOfferPower);
        }

        /** A two-way power from 0 to {@link #MOST_TWO_WAY_POWER}, 1 when absent. */
        private double twoWayPower(final JsonNode p, final String in, final String key) {
            final JsonNode node = p.path(key);
            if (node.isMissingNode()) {
                return KindParameters.RfqRequester.TwoWay.DEFAULT_POWER;
            }
            if (!node.isNumber() || !(node.asDouble() >= 0.0 && node.asDouble() <= MOST_TWO_WAY_POWER)) {
                problem(in + "." + key, "must be a number from 0 to " + MOST_TWO_WAY_POWER + ", was " + node);
                return KindParameters.RfqRequester.TwoWay.DEFAULT_POWER;
            }
            return node.asDouble();
        }

        /**
         * Each instrument's {@code bid_offer_bps} (T-0124): above 0, needed
         * with two-way and refused without (by {@link #twoWay}); 0 without.
         */
        private Map<String, Double> bidOffer(final JsonNode p, final String in, final List<InstrumentSpec> traded,
                                             final boolean asks) {
            final Map<String, Double> out = new LinkedHashMap<>();
            final Map<String, Double> given = asks ? forms.number(p, in, "bid_offer_bps", traded) : null;
            if (asks && given == null) {
                problem(in + ".bid_offer_bps", "is needed with two_way_share, counter_share or a "
                        + "response_window_bid_offer_power above 0");
            }
            final List<String> notPositive = new ArrayList<>();
            for (final InstrumentSpec instrument : traded) {
                final Double value = given == null ? null : given.get(instrument.id());
                if (given != null && (value == null || !(value > 0.0) || Double.isInfinite(value))) {
                    notPositive.add(instrument.id() + " (" + value + ")");
                }
                out.put(instrument.id(), value == null || !(value > 0.0) ? 0.0 : value);
            }
            if (!notPositive.isEmpty()) {
                problem(in + ".bid_offer_bps", "must be above 0; it is not for " + String.join(", ", notPositive));
            }
            return out;
        }

        /** {@code RfqDealerAgent}'s settings (T-0087, F-005 R-17). */
        private KindParameters rfqDealer(final JsonNode p, final JsonNode signal, final List<InstrumentSpec> traded,
                                         final String at) {
            requireFundamentals(traded, "an RfqDealerAgent", at);
            final String in = at + ".parameters";
            final Map<String, Double> halfSpread = dealerHalfSpread(p, in, traded);
            final Map<String, Long> reference = forms.shares(p, in, "reference_size", "reference_notional", traded,
                    null);
            final Map<String, Long> inventory = forms.shares(p, in, "inventory_limit", "inventory_limit_notional",
                    traded, null);
            checkInventory(in, traded, reference, inventory);
            final Map<String, Long> skewLot = forms.shares(p, in, "skew_lot_size", "skew_lot_notional", traded,
                    s -> present(reference, s));
            final Map<String, Double> skewPerLot = forms.fractionalTicks(p, in, "skew_ticks_per_lot",
                    "skew_bps_per_lot", traded, s -> 0.0);
            final Map<String, Double> maxSkew = forms.fractionalTicks(p, in, "max_skew_ticks", "max_skew_bps",
                    traded, s -> present(halfSpread, s));
            final Map<String, Double> threshold = requoteThreshold(p, in, traded, halfSpread);
            final Map<String, Double> noise = signalNoise(signal, traded, at);
            final double min = dealerSettings.spreadMultiplierMin(p, in);
            final double max = dealerSettings.spreadMultiplierMax(p, in);
            final long timeout = duration(p, in, "request_timeout", DEFAULT_RFQ_TIMEOUT);
            final long statusWait = statusWait(p, in, timeout);
            // Counters (T-0121, F-007 R-16): a least edge answers them; without one the dealer declines each.
            final boolean answers = Forms.given(p, "counter_min_edge_ticks") || Forms.given(p, "counter_min_edge_bps");
            final Map<String, Double> edge = counterEdge(p, in, traded, answers);
            final Map<String, KindParameters.RfqDealer.Dealing> each = new LinkedHashMap<>();
            for (final InstrumentSpec instrument : traded) {
                final String id = instrument.id();
                final double requoteAt = present(threshold, id);
                each.put(id, new KindParameters.RfqDealer.Dealing(present(halfSpread, id), present(reference, id),
                        present(inventory, id), present(skewLot, id), present(skewPerLot, id), present(maxSkew, id),
                        requoteAt > 0.0 ? requoteAt : 1.0, present(noise, id),
                        edge == null ? Double.NaN : present(edge, id)));
            }
            final double requote = dealerSettings.counterRequote(p, in, answers);
            // What a dealer learns (T-0123, F-007 R-17): read only where it learns.
            final double learning = p.path("learning_rate").asDouble(0.0);
            final double coverWeight = dealerSettings.learningWeight(p, in, "cover_weight",
                    KindParameters.RfqDealer.DEFAULT_COVER_WEIGHT, learning);
            final double priceWeight = dealerSettings.learningWeight(p, in, "price_weight",
                    KindParameters.RfqDealer.DEFAULT_PRICE_WEIGHT, learning);
            final double pass = p.path("pass_probability").asDouble(0.0);
            final long response = duration(p, in, "response_time", DEFAULT_RESPONSE_TIME);
            // A list's lines (T-0119, F-007 R-13), as single requests unless set.
            final long listResponse = Forms.given(p, "list_response_time")
                    ? duration(p, in, "list_response_time", DEFAULT_RESPONSE_TIME) : response;
            // Its quotes' life (T-0129, F-007 R-18): none unless given; a list's line's as a single request's.
            final long life = Forms.given(p, "quote_life") ? timer(p, in, "quote_life") : 0L;
            final long listLife = Forms.given(p, "list_quote_life") ? timer(p, in, "list_quote_life") : life;
            return new KindParameters.RfqDealer(p.path("size_premium").asDouble(0.0), pass, response,
                    learning, min, max, timeout, statusWait, p.path("list_pass_probability").asDouble(pass),
                    listResponse, positive(signal.path("observation_rate_hz"), 1.0),
                    dealerSettings.twoWayPremium(p, in), requote, coverWeight, priceWeight, each, life, listLife);
        }

        /** A dealer's least edge to accept a counter, by instrument; {@code null} when it answers none. */
        private @Nullable Map<String, Double> counterEdge(final JsonNode p, final String in,
                                                          final List<InstrumentSpec> traded, final boolean answers) {
            return answers ? forms.fractionalTicks(p, in, "counter_min_edge_ticks", "counter_min_edge_bps", traded,
                    s -> 0.0) : null;
        }

        /** A dealer's half spread, {@code half_spread_ticks} or {@code half_spread_bps}: needed, and positive. */
        private Map<String, Double> dealerHalfSpread(final JsonNode p, final String in,
                                                     final List<InstrumentSpec> traded) {
            final Map<String, Double> halfSpread = forms.fractionalTicks(p, in, "half_spread_ticks",
                    "half_spread_bps", traded, s -> 1.0);
            if (!Forms.given(p, "half_spread_ticks") && !Forms.given(p, "half_spread_bps")) {
                problem(in, "needs half_spread_ticks or half_spread_bps");
            }
            final List<String> notPositive = new ArrayList<>();
            for (final InstrumentSpec instrument : traded) {
                if (!(present(halfSpread, instrument.id()) > 0.0)) {
                    notPositive.add(instrument.id());
                }
            }
            if (!notPositive.isEmpty()) {
                problem(in + ".half_spread_ticks", "the half spread must be positive; it is not for "
                        + String.join(", ", notPositive));
            }
            return halfSpread;
        }

        /** A dealer's {@code inventory_limit} must be at least its {@code reference_size} in every instrument. */
        private void checkInventory(final String in, final List<InstrumentSpec> traded,
                                    final Map<String, Long> reference, final Map<String, Long> inventory) {
            final List<String> shortOf = new ArrayList<>();
            for (final InstrumentSpec instrument : traded) {
                if (present(inventory, instrument.id()) < present(reference, instrument.id())) {
                    shortOf.add(instrument.id());
                }
            }
            if (!shortOf.isEmpty()) {
                problem(in + ".inventory_limit", "inventory_limit must be at least reference_size; it is not for "
                        + String.join(", ", shortOf));
            }
        }

        /** A dealer's requote threshold, the half spread when absent; one not positive is a problem. */
        private Map<String, Double> requoteThreshold(final JsonNode p, final String in,
                                                     final List<InstrumentSpec> traded,
                                                     final Map<String, Double> halfSpread) {
            final Map<String, Double> threshold = forms.fractionalTicks(p, in, "requote_threshold_ticks",
                    "requote_threshold_bps", traded, s -> present(halfSpread, s));
            final List<String> noThreshold = new ArrayList<>();
            for (final InstrumentSpec instrument : traded) {
                if (!(present(threshold, instrument.id()) > 0.0)) {
                    noThreshold.add(instrument.id());
                }
            }
            if (!noThreshold.isEmpty()) {
                problem(in + ".requote_threshold_ticks", "the requote threshold must be positive; it is not for "
                        + String.join(", ", noThreshold));
            }
            return threshold;
        }

        private void requireFundamentals(final List<InstrumentSpec> traded, final String who, final String at) {
            for (final InstrumentSpec instrument : traded) {
                if (instrument.fundamental() == null) {
                    problem(at + ".instruments", who + " acts on fundamental value, and instrument "
                            + instrument.id() + " has no fundamental block");
                }
            }
        }

        /** {@code private_signal}'s noise, {@code sigma_n} or {@code sigma_n_bps}, by instrument. */
        private Map<String, Double> signalNoise(final JsonNode signal, final List<InstrumentSpec> traded,
                                                final String at) {
            final String signalAt = at + ".private_signal";
            final Map<String, Double> noise = forms.priceTicks(signal, signalAt, "sigma_n", "sigma_n_bps", traded,
                    s -> 0.0, false);
            if (signal.isObject() && !Forms.given(signal, "sigma_n") && !Forms.given(signal, "sigma_n_bps")) {
                problem(signalAt, "needs sigma_n or sigma_n_bps");
            }
            return noise;
        }

        /** {@code status_wait} (T-0131, F-005 R-18): shorter than {@code request_timeout}. */
        private long statusWait(final JsonNode p, final String in, final long requestTimeout) {
            final long statusWait = duration(p, in, "status_wait", DEFAULT_STATUS_WAIT);
            if (statusWait >= requestTimeout) {
                problem(in + ".status_wait", "must be shorter than request_timeout");
            }
            return statusWait;
        }

        /** A duration parameter, its default when absent; one that is not a duration is a problem. */
        private long duration(final JsonNode p, final String at, final String key, final String otherwise) {
            final String text = p.path(key).asText(otherwise);
            final long nanos = Durations.parseNanos(text);
            if (nanos <= 0L) {
                problem(at + "." + key, "'" + text + "' is not a duration; write e.g. 500ms or 3s");
                return Durations.parseNanos(otherwise);
            }
            return nanos;
        }

        /** {@code order_size} and {@code max_position}, the second at least the first in every instrument. */
        private Map<String, KindParameters.Sizing> sizing(final JsonNode p, final List<InstrumentSpec> traded,
                                                          final String at) {
            final Map<String, Long> size = forms.shares(p, at, "order_size", "order_notional", traded, null);
            final Map<String, Long> limit = forms.shares(p, at, "max_position", "max_position_notional", traded,
                    null);
            final Map<String, KindParameters.Sizing> each = new LinkedHashMap<>();
            final List<String> shortOf = new ArrayList<>();
            for (final InstrumentSpec instrument : traded) {
                final String id = instrument.id();
                final long orderSize = present(size, id);
                final long maxPosition = present(limit, id);
                if (maxPosition < orderSize) {
                    shortOf.add(id + " (" + maxPosition + " < " + orderSize + ")");
                }
                each.put(id, new KindParameters.Sizing(orderSize, maxPosition));
            }
            if (!shortOf.isEmpty()) {
                problem(at + ".max_position", "max_position must be at least order_size; it is not for "
                        + String.join(", ", shortOf));
            }
            return each;
        }

        // ---- values --------------------------------------------------------

        /** {@code panel_size}: a whole number of at least 1, or {@link KindParameters.RfqRequester#NO_PANEL} absent. */
        private int panelSize(final JsonNode p, final String in) {
            final JsonNode node = p.path("panel_size");
            if (node.isMissingNode()) {
                return KindParameters.RfqRequester.NO_PANEL;
            }
            if (!node.isIntegralNumber() || node.asLong() < 1L || node.asLong() > Integer.MAX_VALUE) {
                problem(in + ".panel_size", "must be a whole number of at least 1, was " + node);
                return KindParameters.RfqRequester.NO_PANEL;
            }
            return node.asInt();
        }

        /** A power from 0 to {@link #MOST_POWER}, {@code otherwise} when absent. */
        private double power(final JsonNode p, final String in, final String key, final double otherwise) {
            final JsonNode node = p.path(key);
            if (node.isMissingNode()) {
                return otherwise;
            }
            if (!node.isNumber() || !(node.asDouble() >= 0.0 && node.asDouble() <= MOST_POWER)) {
                problem(in + "." + key, "must be a number from 0 to " + MOST_POWER + ", was " + node);
                return otherwise;
            }
            return node.asDouble();
        }

        /**
         * A whole number of at least 1 for each instrument, from a literal,
         * {@code per_instrument} or a table column with {@code times},
         * rounded half up; {@code otherwise} for every instrument when absent.
         */
        private Map<String, Integer> count(final JsonNode p, final String in, final String key,
                                           final List<InstrumentSpec> traded, final int otherwise) {
            final Map<String, Double> given = forms.number(p, in, key, traded);
            final Map<String, Integer> counts = new LinkedHashMap<>();
            final List<String> low = new ArrayList<>();
            for (final InstrumentSpec instrument : traded) {
                final String id = instrument.id();
                final Double value = given == null ? null : given.get(id);
                if (value == null) {
                    counts.put(id, otherwise);
                    continue;
                }
                final long rounded = Math.round(value);
                if (rounded < 1L || rounded > Integer.MAX_VALUE) {
                    low.add(id + " (" + value + ")");
                    counts.put(id, otherwise);
                } else {
                    counts.put(id, (int) rounded);
                }
            }
            if (!low.isEmpty()) {
                problem(in + "." + key, "must be at least 1 once rounded; it is not for " + String.join(", ", low));
            }
            return counts;
        }

        /** The value resolved for an instrument, which every map built per instrument while parsing holds. */
        private static <V> V present(final Map<String, V> values, final String id) {
            final V value = values.get(id);
            if (value == null) {
                throw new IllegalStateException("no value resolved for instrument " + id);
            }
            return value;
        }

        private static @Nullable Double number(final JsonNode node) {
            return node.isNumber() ? node.asDouble() : null;
        }

        private static double positive(final JsonNode node, final double otherwise) {
            return node.isNumber() && node.asDouble() > 0.0 ? node.asDouble() : otherwise;
        }

        /** A price as a whole, positive number of ticks; anything else is a problem and counts as one tick. */
        private long wholeTicks(final double price, final double tick, final String at) {
            final double ticks = Forms.toTicks(price, tick);
            if (ticks < 1.0 || !Forms.isWhole(ticks)) {
                problem(at, "the price " + price + " is not a positive whole number of ticks of " + tick);
                return 1L;
            }
            return Math.round(ticks);
        }

        private void problem(final String location, final String message) {
            problems.add(new Problem(location, message));
        }
    }
}

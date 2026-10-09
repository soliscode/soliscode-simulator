package com.soliscode.simulator.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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

import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.soliscode.simulator.config.Scenario.FundamentalSpec;
import com.soliscode.simulator.config.Scenario.InstrumentSpec;
import com.soliscode.simulator.config.Scenario.PopulationSpec;
import com.soliscode.simulator.config.Scenario.TimeMode;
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
 *       applying defaults and converting prices to ticks.</li>
 * </ol>
 *
 * <p>The second and third steps both run even when the second finds
 * problems, so that one attempt reports everything.
 */
public final class ScenarioLoader {

    /** The {@code schema_version} this loader reads. */
    public static final int SCHEMA_VERSION = 1;

    private static final String SCHEMA_RESOURCE = "classpath:schemas/scenario.schema.json";
    private static final int DEFAULT_MARKET_DATA_DEPTH = 5;
    private static final String DEFAULT_REQUOTE_INTERVAL = "100ms";
    private static final double WHOLE_TICK_TOLERANCE = 1e-9;
    private static final Pattern EXPLICIT_SELECTOR = Pattern.compile("EXPLICIT\\(\\[(.*)]\\)");
    private static final Pattern FUNCTION_SELECTOR = Pattern.compile("([A-Z_]+)\\(.*\\)");

    private static final ObjectMapper YAML = new ObjectMapper(
            YAMLFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build());
    private static final JsonSchema SCHEMA = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
            .getSchema(SchemaLocation.of(SCHEMA_RESOURCE));

    private ScenarioLoader() { }

    /**
     * Load a scenario from a file.
     *
     * @throws ScenarioException if the file cannot be read or is not a
     *                           valid scenario
     */
    public static Scenario load(final Path file) {
        Objects.requireNonNull(file, "file");
        final String yaml;
        try {
            yaml = Files.readString(file, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new ScenarioException(file.toString(),
                    List.of(new Problem("", "cannot be read: " + e.getMessage())));
        }
        return parse(file.toString(), yaml);
    }

    /**
     * Load a scenario from YAML text.
     *
     * @param source what to call the text in error messages, e.g. a
     *               file or resource name
     * @throws ScenarioException if the text is not a valid scenario
     */
    public static Scenario parse(final String source, final String yaml) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(yaml, "yaml");
        final List<Problem> problems = new ArrayList<>();
        final JsonNode root = readTree(yaml, problems);
        if (root == null) {
            throw new ScenarioException(source, problems);
        }
        if (!root.isObject()) {
            throw new ScenarioException(source, List.of(new Problem("",
                    "a scenario is a mapping with schema_version, scenario, instruments, and populations")));
        }
        for (final ValidationMessage message : SCHEMA.validate(root)) {
            problems.add(describe(message, root));
        }
        final Scenario scenario = new Resolver(root, problems).resolve();
        if (!problems.isEmpty()) {
            throw new ScenarioException(source, problems);
        }
        return scenario;
    }

    private static @Nullable JsonNode readTree(final String yaml, final List<Problem> problems) {
        try {
            final JsonNode root = YAML.readTree(yaml);
            if (root == null || root.isMissingNode()) {
                problems.add(new Problem("", "the document is empty"));
                return null;
            }
            return root;
        } catch (final JsonProcessingException e) {
            final JsonLocation at = e.getLocation();
            final String where = at == null ? "" : "line " + at.getLineNr() + ", column " + at.getColumnNr();
            problems.add(new Problem(where, "not valid YAML: " + e.getOriginalMessage()));
            return null;
        }
    }

    /** A schema finding, in this loader's words where the validator's own are obscure. */
    private static Problem describe(final ValidationMessage message, final JsonNode root) {
        final String location = pathOf(message.getInstanceLocation().toString());
        final String keyword = message.getType();
        if ("schema_version".equals(location) && "const".equals(keyword)) {
            return new Problem(location, "unsupported schema_version " + root.path("schema_version").asText()
                    + "; this version reads schema_version " + SCHEMA_VERSION);
        }
        if (location.endsWith(".kind") && "enum".equals(keyword)) {
            final List<String> known = new ArrayList<>();
            for (final AgentKind kind : AgentKind.values()) {
                known.add(kind.scenarioName());
            }
            return new Problem(location, "unknown agent kind; the kinds are " + String.join(", ", known));
        }
        String text = message.getMessage();
        final int colon = text.indexOf(": ");
        if (text.startsWith("$") && colon >= 0) {
            text = text.substring(colon + 2);
        }
        return new Problem(location, text);
    }

    /** {@code $.a.b[0]} as {@code a.b[0]}. */
    private static String pathOf(final String jsonPath) {
        if (jsonPath.startsWith("$.")) {
            return jsonPath.substring(2);
        }
        return jsonPath.startsWith("$") ? jsonPath.substring(1) : jsonPath;
    }

    /**
     * The third step. It reads the tree leniently — a node of the wrong
     * type is treated as absent, since the schema has already reported
     * it — and adds a problem for each thing only it can see.
     */
    private static final class Resolver {

        private final JsonNode root;
        private final List<Problem> problems;
        private final Map<String, InstrumentSpec> instruments = new LinkedHashMap<>();

        Resolver(final JsonNode rootArg, final List<Problem> problemsArg) {
            this.root = rootArg;
            this.problems = problemsArg;
        }

        Scenario resolve() {
            final JsonNode header = root.path("scenario");
            final Long duration = duration(header);
            final TimeMode timeMode = "ACCELERATED".equals(header.path("time_mode").asText())
                    ? TimeMode.ACCELERATED : TimeMode.WALL_CLOCK;
            if (timeMode == TimeMode.ACCELERATED && duration == null) {
                problem("scenario.duration", "an ACCELERATED scenario needs a bounded duration, not ongoing");
            }
            resolveInstruments();
            final List<PopulationSpec> populations = resolvePopulations();
            final JsonNode seed = header.path("seed");
            return new Scenario(
                    header.path("id").asText(""),
                    header.path("description").isTextual() ? header.path("description").asText() : null,
                    seed.isIntegralNumber() ? seed.asLong() : null,
                    duration,
                    timeMode,
                    List.copyOf(instruments.values()),
                    populations);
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

        // ---- instruments ---------------------------------------------------

        private void resolveInstruments() {
            final JsonNode list = root.path("instruments");
            final Map<String, Integer> firstSeen = new LinkedHashMap<>();
            for (int i = 0; i < list.size(); i++) {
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
            FundamentalSpec fundamental = null;
            if (process.isObject()) {
                final double meanTicks = mean != null ? mean / tick : startTicks;
                final Double initial = number(process.path("initial_value"));
                final double initialTicks = initial != null ? initial / tick : startTicks;
                final boolean floor = !"NONE".equals(process.path("reflection").asText());
                if (floor && (meanTicks < 0.0 || initialTicks < 0.0)) {
                    problem(at + ".fundamental", "a process with reflection NON_NEGATIVE cannot have a negative "
                            + "r_bar or initial_value; set reflection: NONE for a value that may go negative");
                }
                fundamental = new FundamentalSpec(
                        meanTicks,
                        Math.max(0.0, process.path("kappa").asDouble(0.0)),
                        Math.max(0.0, process.path("sigma_s").asDouble(0.0)) / tick,
                        initialTicks,
                        floor);
            }
            final JsonNode assetClass = node.path("asset_class");
            return new InstrumentSpec(id, assetClass.isTextual() ? assetClass.asText() : null,
                    tick, startTicks, fundamental);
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
                if (kind != AgentKind.VALUE && !node.path("private_signal").isMissingNode()) {
                    problem(at + ".private_signal", "only a ValueAgent population takes private_signal");
                }
                final JsonNode parameters = node.path("parameters");
                final KindParameters resolved = switch (kind) {
                    case MARKET_MAKER -> marketMaker(parameters, traded, at + ".parameters");
                    case MOMENTUM -> momentum(parameters, at + ".parameters");
                    case NOISE -> noise(parameters, traded, at + ".parameters");
                    case VALUE -> value(parameters, node.path("private_signal"), traded, at);
                };
                final int depth = node.path("market_data").path("depth").asInt(DEFAULT_MARKET_DATA_DEPTH);
                populations.add(new PopulationSpec(field.getKey(), kind, Math.max(1, node.path("count").asInt(1)),
                        traded, resolved, Math.max(1, depth)));
            }
            return populations;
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
                final Matcher explicit = EXPLICIT_SELECTOR.matcher(text);
                if ("ALL".equals(text)) {
                    return List.copyOf(instruments.keySet());
                } else if (explicit.matches()) {
                    for (final String id : explicit.group(1).split(",")) {
                        if (!id.isBlank()) {
                            named.add(id.trim());
                        }
                    }
                    if (named.isEmpty()) {
                        problem(at, "EXPLICIT([]) names no instrument");
                    }
                } else if (FUNCTION_SELECTOR.matcher(text).matches()) {
                    problem(at, "the selector " + text + " is not supported in this version; "
                            + "use ALL, EXPLICIT([A, B]), or a list of instrument ids");
                } else {
                    problem(at, "'" + text + "' is not an instrument selection; "
                            + "use ALL, EXPLICIT([A, B]), or a list of instrument ids");
                }
            }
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

        private KindParameters marketMaker(final JsonNode p, final List<String> traded, final String at) {
            final Map<String, Long> reference = new LinkedHashMap<>();
            for (final String id : traded) {
                reference.put(id, instruments.get(id).startingPriceTicks());
            }
            final Iterator<Map.Entry<String, JsonNode>> overrides = p.path("reference_prices").fields();
            while (overrides.hasNext()) {
                final Map.Entry<String, JsonNode> override = overrides.next();
                final String where = at + ".reference_prices." + override.getKey();
                final Double price = number(override.getValue());
                if (!traded.contains(override.getKey())) {
                    problem(where, "the population does not trade instrument " + override.getKey());
                } else if (price != null) {
                    reference.put(override.getKey(),
                            wholeTicks(price, instruments.get(override.getKey()).tickSize(), where));
                }
            }
            final long halfSpread = p.path("half_spread_ticks").asLong(1L);
            final long quoteSize = p.path("quote_size").asLong(1L);
            final String interval = p.path("requote_interval").asText(DEFAULT_REQUOTE_INTERVAL);
            long intervalNanos = Durations.parseNanos(interval);
            if (intervalNanos <= 0L) {
                problem(at + ".requote_interval", "'" + interval + "' is not a duration; write e.g. 100ms or 1s");
                intervalNanos = 1L;
            }
            return new KindParameters.MarketMaker(
                    reference,
                    halfSpread,
                    quoteSize,
                    p.path("skew_lot_size").asLong(quoteSize),
                    p.path("skew_ticks_per_lot").asLong(1L),
                    p.path("max_skew_ticks").asLong(halfSpread),
                    p.path("inventory_limit").asLong(1L),
                    intervalNanos);
        }

        private KindParameters momentum(final JsonNode p, final String at) {
            final int shortWindow = p.path("short_window").asInt(1);
            final int longWindow = p.path("long_window").asInt(2);
            if (p.path("short_window").isInt() && p.path("long_window").isInt() && longWindow <= shortWindow) {
                problem(at + ".long_window", "long_window must be greater than short_window");
            }
            return new KindParameters.Momentum(shortWindow, longWindow, orderSize(p, at),
                    p.path("max_position").asLong(1L), p.path("wakeup_rate_hz").asDouble(1.0));
        }

        private KindParameters noise(final JsonNode p, final List<String> traded, final String at) {
            final boolean market = !"LIMIT".equals(p.path("order_type").asText());
            final Double limit = number(p.path("limit_price"));
            if (market && limit != null) {
                problem(at + ".limit_price", "limit_price applies only with order_type: LIMIT");
            }
            final Map<String, Long> limits = new LinkedHashMap<>();
            for (final String id : traded) {
                final InstrumentSpec instrument = instruments.get(id);
                limits.put(id, limit == null || market
                        ? instrument.startingPriceTicks()
                        : wholeTicks(limit, instrument.tickSize(), at + ".limit_price"));
            }
            return new KindParameters.Noise(p.path("wakeup_rate_hz").asDouble(1.0), p.path("order_size").asLong(1L),
                    market, limits, p.path("stop_after_wakeups").asLong(0L));
        }

        private KindParameters value(final JsonNode p, final JsonNode signal, final List<String> traded,
                                     final String at) {
            final double noise = Math.max(0.0, signal.path("sigma_n").asDouble(0.0));
            final Map<String, Double> noiseTicks = new LinkedHashMap<>();
            for (final String id : traded) {
                final InstrumentSpec instrument = instruments.get(id);
                if (instrument.fundamental() == null) {
                    problem(at + ".instruments", "a ValueAgent trades on fundamental value, and instrument "
                            + id + " has no fundamental block");
                }
                noiseTicks.put(id, noise / instrument.tickSize());
            }
            return new KindParameters.Value(
                    Math.max(0.0, p.path("threshold_ticks").asDouble(0.0)),
                    orderSize(p, at + ".parameters"),
                    p.path("max_position").asLong(1L),
                    p.path("wakeup_rate_hz").asDouble(1.0),
                    noiseTicks,
                    signal.path("observation_rate_hz").asDouble(1.0));
        }

        /** {@code order_size}, checked against {@code max_position} where both are given. */
        private long orderSize(final JsonNode p, final String at) {
            final long size = p.path("order_size").asLong(1L);
            if (p.path("order_size").isIntegralNumber() && p.path("max_position").isIntegralNumber()
                    && p.path("max_position").asLong() < size) {
                problem(at + ".max_position", "max_position must be at least order_size");
            }
            return size;
        }

        // ---- values --------------------------------------------------------

        private static @Nullable Double number(final JsonNode node) {
            return node.isNumber() ? node.asDouble() : null;
        }

        private static double positive(final JsonNode node, final double otherwise) {
            return node.isNumber() && node.asDouble() > 0.0 ? node.asDouble() : otherwise;
        }

        /** A price as a whole, positive number of ticks; anything else is a problem and counts as one tick. */
        private long wholeTicks(final double price, final double tick, final String at) {
            final double ticks = price / tick;
            final long whole = Math.round(ticks);
            if (whole < 1L || Math.abs(ticks - whole) > WHOLE_TICK_TOLERANCE * Math.max(1.0, Math.abs(ticks))) {
                problem(at, "the price " + price + " is not a positive whole number of ticks of " + tick);
                return 1L;
            }
            return whole;
        }

        private void problem(final String location, final String message) {
            problems.add(new Problem(location, message));
        }
    }
}

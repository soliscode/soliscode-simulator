/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.nio.file.InvalidPathException;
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
import com.soliscode.simulator.agent.api.SessionMode;
import com.soliscode.simulator.config.Deployment.MarketAddress;
import com.soliscode.simulator.config.Deployment.MarketDataRequests;
import com.soliscode.simulator.config.Deployment.MarketLaunch;
import com.soliscode.simulator.config.Deployment.PopulationProtocols;
import com.soliscode.simulator.config.Deployment.Protocol;
import com.soliscode.simulator.config.Deployment.Protocols;
import com.soliscode.simulator.config.Deployment.Role;
import com.soliscode.simulator.config.Deployment.SessionName;
import com.soliscode.simulator.config.Deployment.SessionNaming;
import com.soliscode.simulator.config.Deployment.StatusRequestType;
import com.soliscode.simulator.config.Deployment.StatusRequests;
import com.soliscode.simulator.config.ScenarioException.Problem;

/**
 * Reads a {@code deployment.yaml} (ADR-009), in the same three steps as
 * {@link ScenarioLoader} and with the same reporting: parse, validate
 * against the JSON Schema in this module, then check what the schema
 * cannot. Every problem found is reported at once.
 *
 * <p>A deployment is checked against a scenario separately, by {@link
 * Deployment#sessionNames}, since one deployment serves many scenarios.
 */
public final class DeploymentLoader {

    /** The {@code schema_version} this loader reads. */
    public static final int SCHEMA_VERSION = 1;

    private static final JsonSchema SCHEMA = Documents.schema("deployment.schema.json");
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([^}]*)}");
    private static final List<String> PLACEHOLDERS = List.of("n", "population", "index");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]+");
    /** The longest party id, so that a list naming dealers on every line fits a session's buffer (T-0122). */
    private static final int MOST_PARTY_ID = 16;
    /** The values of a market-data protocol's {@code requests} (F-009 R-11). */
    private static final List<String> REQUESTS = List.of("per-instrument", "combined");

    private DeploymentLoader() { }

    /**
     * Load a deployment from a file.
     *
     * @param file    the {@code deployment.yaml}
     * @param catalog the protocols the build has, which the deployment's
     *                {@code protocols} are checked against (F-009 R-11)
     * @return the deployment, with every default applied
     * @throws DeploymentException if the file cannot be read or is not
     *                             a valid deployment
     */
    public static Deployment load(final Path file, final ProtocolCatalog catalog) {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(catalog, "catalog");
        final List<Problem> problems = new ArrayList<>();
        final String yaml = Documents.read(file, problems);
        if (yaml == null) {
            throw new DeploymentException(file.toString(), problems);
        }
        return parse(file.toString(), yaml, catalog);
    }

    /**
     * Load a deployment from YAML text.
     *
     * @param source  what to call the text in error messages
     * @param yaml    the text
     * @param catalog the protocols the build has (F-009 R-11)
     * @return the deployment, with every default applied
     * @throws DeploymentException if the text is not a valid deployment
     */
    public static Deployment parse(final String source, final String yaml, final ProtocolCatalog catalog) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(yaml, "yaml");
        Objects.requireNonNull(catalog, "catalog");
        final List<Problem> problems = new ArrayList<>();
        final JsonNode root = Documents.readTree(yaml, problems);
        if (root == null) {
            throw new DeploymentException(source, problems);
        }
        if (!root.isObject()) {
            throw new DeploymentException(source, List.of(new Problem("",
                    "a deployment is a mapping with schema_version and deployment")));
        }
        for (final ValidationMessage message : SCHEMA.validate(root)) {
            problems.add(describe(message, root));
        }
        final Deployment deployment = resolve(source, root.path("deployment"), catalog, problems);
        if (!problems.isEmpty()) {
            throw new DeploymentException(source, problems);
        }
        return deployment;
    }

    /** A schema finding, saying outright when it is a part of ADR-009 this version leaves out. */
    private static Problem describe(final ValidationMessage message, final JsonNode root) {
        final String location = Documents.locationOf(message);
        // The keyword and where it failed, together: each special message is for one such pair.
        return switch (message.getType() + " " + location) {
            case "const schema_version" -> Documents.unsupportedVersion(root, SCHEMA_VERSION);
            case "enum deployment.topology" -> new Problem(location, "topology "
                    + root.path("deployment").path("topology").asText()
                    + " is not supported in this version; only topology A, one process, can be deployed");
            case "pattern deployment.market.launch.release" ->
                    new Problem(location, "a release of the market is three numbers, like 0.1.13");
            case "pattern deployment.market.launch.heap" ->
                    new Problem(location, "a heap size is a number of megabytes or gigabytes, like 512m or 2g");
            case "additionalProperties deployment" -> unsupportedBlock(message);
            default -> Documents.problemOf(message);
        };
    }

    /** A key under {@code deployment} the schema does not allow, saying so outright for ADR-009's placement blocks. */
    private static Problem unsupportedBlock(final ValidationMessage message) {
        final String property = message.getProperty();
        if ("controller".equals(property) || "processes".equals(property)) {
            return new Problem("deployment." + property, "the " + property + " block places a run across "
                    + "processes, which is not supported in this version; a run is one process");
        }
        return Documents.problemOf(message);
    }

    private static Deployment resolve(final String source, final JsonNode deployment, final ProtocolCatalog catalog,
                                      final List<Problem> problems) {
        final JsonNode sessions = deployment.path("sessions");
        final SessionMode mode = "shared".equals(sessions.path("mode").asText())
                ? SessionMode.SHARED : SessionMode.SPLIT;
        final JsonNode market = deployment.path("market");
        final JsonNode address = market.path("connect_to");
        final JsonNode launchNode = market.path("launch");
        checkConnectOrLaunch(market, address, launchNode, problems);
        final MarketLaunch launch = launchNode.isObject() ? launch(launchNode, mode, problems) : null;
        checkPortB(address, mode, problems);
        final String pattern = sessions.path("name_pattern").asText(Deployment.DEFAULT_NAME_PATTERN);
        checkPattern(pattern, problems);
        final List<SessionName> names = sessionNames(sessions.path("names"), launchNode.isObject(), problems);
        final Protocols protocols = protocols(deployment.path("protocols"), catalog, problems);
        checkFixpPort(address, launchNode, problems);
        return new Deployment(
                source,
                mode,
                heartbeatSeconds(sessions.path("heartbeat_interval"), problems),
                timeout(market.path("unreachable_limit"), "deployment.market.unreachable_limit",
                        Deployment.DEFAULT_UNREACHABLE_LIMIT_NANOS, problems),
                address(address, launchNode, launch, mode),
                "combined".equals(market.path("market_data_requests").asText())
                        ? MarketDataRequests.COMBINED : MarketDataRequests.PER_INSTRUMENT,
                statusRequests(sessions.path("status_requests")),
                "snapshot".equals(sessions.path("status_request_type").asText())
                        ? StatusRequestType.SNAPSHOT : StatusRequestType.SUBSCRIBE,
                new SessionNaming(pattern, Math.max(0, sessions.path("first_number").asInt(1)), names),
                launch,
                protocols);
    }

    /**
     * The market's binary order-entry port (T-0138, F-009 R-02): {@code connect_to.port_fixp} and {@code
     * launch.ports.fixp} each refused equal to another of the market's ports. Whether one is needed, or
     * refused for want of a population on it, follows the populations' order entry against the scenario,
     * which the file alone does not give: {@link Deployment#sessionNames} checks it.
     */
    private static void checkFixpPort(final JsonNode address, final JsonNode launchNode,
                                      final List<Problem> problems) {
        final JsonNode portFixp = address.path("port_fixp");
        if (portFixp.isInt()
                && (portFixp.equals(address.path("port_a")) || portFixp.equals(address.path("port_b")))) {
            problems.add(new Problem("deployment.market.connect_to.port_fixp",
                    "port_fixp must differ from port_a and port_b"));
        }
        final JsonNode ports = launchNode.path("ports");
        final JsonNode fixp = ports.path("fixp");
        if (fixp.isInt() && (fixp.equals(ports.path("order_entry")) || fixp.equals(ports.path("market_data")))) {
            problems.add(new Problem("deployment.market.launch.ports.fixp",
                    "fixp must differ from order_entry and market_data"));
        }
    }

    /** A market is given one way: {@code connect_to}, for one already running, or {@code launch}. */
    private static void checkConnectOrLaunch(final JsonNode market, final JsonNode address, final JsonNode launchNode,
                                             final List<Problem> problems) {
        if (address.isObject() == launchNode.isObject() && market.isObject()) {
            problems.add(new Problem("deployment.market", address.isObject()
                    ? "give either connect_to, for a market already running, or launch, for one the simulator "
                            + "starts, not both"
                    : "give connect_to, for a market already running, or launch, for one the simulator starts"));
        }
    }

    /** {@code connect_to.port_b}, the market-data port: needed in split session mode, refused in shared. */
    private static void checkPortB(final JsonNode address, final SessionMode mode, final List<Problem> problems) {
        final boolean hasPortB = address.path("port_b").isInt();
        if (!address.isObject()) {
            return;
        }
        if (mode == SessionMode.SPLIT && !hasPortB) {
            problems.add(new Problem("deployment.market.connect_to", "split session mode needs port_b, the "
                    + "market-data port, as well as port_a"));
        } else if (mode == SessionMode.SHARED && hasPortB) {
            problems.add(new Problem("deployment.market.connect_to.port_b", "shared session mode has one "
                    + "session per agent, on port_a; remove port_b or use mode: split"));
        }
    }

    /** {@code sessions.names}: the names given to individual agents; an entry of the wrong shape is skipped. */
    private static List<SessionName> sessionNames(final JsonNode given, final boolean launched,
                                                  final List<Problem> problems) {
        final List<SessionName> names = new ArrayList<>();
        // Anything but a list of mappings the schema has refused; only a list's mapping entries are read.
        for (int i = 0; given.isArray() && i < given.size(); i++) {
            final JsonNode entry = given.get(i);
            if (entry.isObject() && entry.path("population").isTextual() && entry.path("index").isInt()
                    && entry.path("name").isTextual()) {
                final String name = entry.path("name").asText();
                checkName(name, "deployment.sessions.names[" + i + "].name", problems);
                names.add(new SessionName(entry.path("population").asText(), entry.path("index").asInt(), name,
                        partyId(entry, "deployment.sessions.names[" + i + "].party_id", launched, problems)));
            }
        }
        return names;
    }

    /** A party id (T-0122, F-009 R-10): only for a market the simulator does not launch; {@code null} for none. */
    private static @Nullable String partyId(final JsonNode entry, final String at, final boolean launched,
                                            final List<Problem> problems) {
        if (!entry.has("party_id")) {
            return null;
        }
        final String partyId = entry.path("party_id").asText();
        if (launched) {
            problems.add(new Problem(at, "the simulator gives each agent its firm id in a market it"
                    + " launches; remove party_id, or connect_to a market already running"));
        } else if (!NAME.matcher(partyId).matches() || partyId.length() > MOST_PARTY_ID) {
            problems.add(new Problem(at, "a party id has at most " + MOST_PARTY_ID
                    + " characters, each a letter, digit, '_', '-' or '.'"));
        }
        return partyId;
    }

    /**
     * The market's address: {@code connect_to}'s, or for a market the
     * simulator starts, this machine, with the ports {@code launch} fixes.
     */
    private static MarketAddress address(final JsonNode address, final JsonNode launchNode,
                                         final @Nullable MarketLaunch launch, final SessionMode mode) {
        if (launch == null) {
            return new MarketAddress(
                    address.path("host").asText(""),
                    address.path("port_a").asInt(0),
                    mode == SessionMode.SPLIT ? address.path("port_b").asInt(0) : 0,
                    address.path("port_fixp").asInt(0),
                    address.path("comp_id").asText(Deployment.DEFAULT_MARKET_COMP_ID));
        }
        return new MarketAddress(
                Deployment.LAUNCHED_MARKET_HOST,
                launchNode.path("ports").path("order_entry").asInt(0),
                launchNode.path("ports").path("market_data").asInt(0),
                launchNode.path("ports").path("fixp").asInt(0),
                launchNode.path("comp_id").asText(Deployment.DEFAULT_MARKET_COMP_ID));
    }

    /**
     * {@code deployment.protocols} (T-0136, F-009 R-11): the schema has
     * checked the shapes; each protocol is checked here against the
     * build's, for its role, and each setting against those it takes.
     */
    private static Protocols protocols(final JsonNode given, final ProtocolCatalog catalog,
                                       final List<Problem> problems) {
        // The default, fix-4.4, with the build's traits for it: among them the check's symbol, reserved (F-003 R-18).
        final Protocol fixOrderEntry = new Protocol(Protocol.FIX_4_4.name(), Map.of(),
                catalog.traits(Role.ORDER_ENTRY, Protocol.FIX_4_4.name(), Map.of()));
        if (!given.isObject()) {
            return new Protocols(fixOrderEntry, Protocol.FIX_4_4, List.of());
        }
        final String at = "deployment.protocols";
        final Protocol orderEntry = protocol(given.path("order_entry"), Role.ORDER_ENTRY, at + ".order_entry",
                catalog, problems);
        final Protocol marketData = protocol(given.path("market_data"), Role.MARKET_DATA, at + ".market_data",
                catalog, problems);
        final List<PopulationProtocols> populations = new ArrayList<>();
        final JsonNode list = given.path("populations");
        // Anything but a list the schema has refused; only a list's entries are read.
        for (int i = 0; list.isArray() && i < list.size(); i++) {
            final JsonNode entry = list.get(i);
            final String entryAt = at + ".populations[" + i + "]";
            if (!entry.isObject() || !entry.path("population").isTextual()) {
                continue;
            }
            populations.add(new PopulationProtocols(entry.path("population").asText(),
                    entry.has("order_entry") ? protocol(entry.path("order_entry"), Role.ORDER_ENTRY,
                            entryAt + ".order_entry", catalog, problems) : null,
                    entry.has("market_data") ? protocol(entry.path("market_data"), Role.MARKET_DATA,
                            entryAt + ".market_data", catalog, problems) : null));
        }
        return new Protocols(
                orderEntry != null ? orderEntry : fixOrderEntry,
                marketData != null ? marketData : Protocol.FIX_4_4,
                populations);
    }

    /** One role's protocol, or {@code null} if none is given. */
    private static @Nullable Protocol protocol(final JsonNode given, final Role role, final String at,
                                               final ProtocolCatalog catalog, final List<Problem> problems) {
        if (!given.isObject() || !given.path("protocol").isTextual()) {
            return null;
        }
        final String name = given.path("protocol").asText();
        final List<String> known = catalog.names(role);
        if (!known.contains(name)) {
            problems.add(new Problem(at + ".protocol", "this build has no " + role.description() + " protocol "
                    + name + "; it has " + String.join(", ", known)));
            return new Protocol(name, Map.of());
        }
        final Map<String, String> settings = new LinkedHashMap<>();
        final Iterator<Map.Entry<String, JsonNode>> fields = given.fields();
        while (fields.hasNext()) {
            final Map.Entry<String, JsonNode> field = fields.next();
            final String key = field.getKey();
            if (!"protocol".equals(key)) {
                final String value = field.getValue().asText();
                final String wrong = setting(role, name, key, value, catalog);
                if (wrong == null) {
                    settings.put(key, value);
                } else {
                    problems.add(new Problem(at + "." + key, wrong));
                }
            }
        }
        final Deployment.Traits traits = catalog.traits(role, name, settings);
        for (final String required : traits.requiredSettings().stream().sorted().toList()) {
            if (!given.has(required)) {
                problems.add(new Problem(at, name + " needs the setting " + required
                        + settingValues(role, name, required, catalog)));
            }
        }
        return new Protocol(name, settings, traits);
    }

    /** What is wrong with one setting of a protocol the build has; {@code null} if nothing is. */
    private static @Nullable String setting(final Role role, final String name, final String key,
                                            final String value, final ProtocolCatalog catalog) {
        if (!catalog.settings(role, name).contains(key)) {
            return name + " takes no setting " + key + " for " + role.description();
        }
        if (Protocol.REQUESTS.equals(key) && !REQUESTS.contains(value)) {
            return "'" + value + "' is not one of per-instrument, combined";
        }
        final List<String> values = catalog.values(role, name, key);
        if (!values.isEmpty() && !values.contains(value)) {
            return "this build has no " + key + " " + value + " for " + name + "; it has " + String.join(", ", values);
        }
        if (Protocol.KEEPALIVE_INTERVAL.equals(key)) {
            return keepaliveProblem(value);
        }
        return null;
    }

    /** The values a setting may take, as {@code ", one of a, b"}, or nothing if the build fixes none. */
    private static String settingValues(final Role role, final String name, final String setting,
                                        final ProtocolCatalog catalog) {
        final List<String> values = catalog.values(role, name, setting);
        return values.isEmpty() ? "" : ", one of " + String.join(", ", values);
    }

    /** What is wrong with a keepalive interval: not a duration, not whole milliseconds, or out of range. */
    private static @Nullable String keepaliveProblem(final String value) {
        final long nanos = Durations.parseNanos(value);
        final long millis = nanos / NANOS_PER_MILLI;
        if (nanos < 0L) {
            return "'" + value + "' is not a duration; write it like 10s or 500ms";
        }
        if (nanos % NANOS_PER_MILLI != 0L) {
            return "'" + value + "' is not a whole number of milliseconds, which is all a FIXP keepalive interval "
                    + "can be";
        }
        if (millis < Protocol.MIN_KEEPALIVE_MILLIS || millis > Protocol.MAX_KEEPALIVE_MILLIS) {
            return "'" + value + "' is outside " + Protocol.MIN_KEEPALIVE_MILLIS + "ms to 1h";
        }
        return null;
    }

    /** {@code sessions.status_requests}: the schema has refused any other value; absent, order entry. */
    private static StatusRequests statusRequests(final JsonNode given) {
        return switch (given.asText("order_entry")) {
            case "market_data" -> StatusRequests.MARKET_DATA;
            case "none" -> StatusRequests.NONE;
            default -> StatusRequests.ORDER_ENTRY;
        };
    }

    /** {@code market.launch}: the schema has checked the shapes; this checks what it cannot. */
    private static @Nullable MarketLaunch launch(final JsonNode launch, final SessionMode mode,
                                                 final List<Problem> problems) {
        final String at = "deployment.market.launch";
        final int before = problems.size();
        if (launch.has("jar") == launch.has("release")) {
            problems.add(new Problem(at, launch.has("jar")
                    ? "give either jar, a path to the market's executable jar, or release, a release of the "
                            + "market taken from the local Maven repository, not both"
                    : "give jar, a path to the market's executable jar, or release, a release of the market "
                            + "taken from the local Maven repository"));
        }
        if (mode == SessionMode.SHARED) {
            problems.add(new Problem(at, "a market the simulator starts has separate order-entry and market-data "
                    + "acceptors, so it needs sessions.mode: split"));
        }
        final JsonNode ports = launch.path("ports");
        if (ports.path("order_entry").isInt() && ports.path("order_entry").equals(ports.path("market_data"))) {
            problems.add(new Problem(at + ".ports", "order_entry and market_data must be different ports"));
        }
        final Path jar = path(launch.path("jar"), at + ".jar", problems);
        final Path settings = path(launch.path("settings"), at + ".settings", problems);
        final long ready = timeout(launch.path("ready_timeout"), at + ".ready_timeout",
                MarketLaunch.DEFAULT_READY_TIMEOUT_NANOS, problems);
        final long stop = timeout(launch.path("stop_timeout"), at + ".stop_timeout",
                MarketLaunch.DEFAULT_STOP_TIMEOUT_NANOS, problems);
        if (problems.size() > before || !(launch.has("jar") || launch.path("release").isTextual())) {
            return null;
        }
        return new MarketLaunch(jar, jar == null ? launch.path("release").asText() : null,
                settings == null ? Path.of(MarketLaunch.DEFAULT_SETTINGS) : settings, ready, stop,
                launch.path("heap").asText(MarketLaunch.DEFAULT_HEAP));
    }

    private static @Nullable Path path(final JsonNode given, final String at, final List<Problem> problems) {
        if (!given.isTextual()) {
            return null;
        }
        try {
            return Path.of(given.asText());
        } catch (final InvalidPathException e) {
            problems.add(new Problem(at, "'" + given.asText() + "' is not a path"));
            return null;
        }
    }

    private static long timeout(final JsonNode given, final String at, final long otherwise,
                                final List<Problem> problems) {
        if (!given.isTextual()) {
            return otherwise;
        }
        final long nanos = Durations.parseNanos(given.asText());
        if (nanos <= 0L) {
            problems.add(new Problem(at, "'" + given.asText() + "' is not a positive duration; write it like 60s "
                    + "or 2m"));
            return otherwise;
        }
        return nanos;
    }

    /**
     * The heartbeat interval in whole seconds. FIX carries it as an
     * integer number of seconds, so a duration that is not one is
     * refused, not rounded.
     */
    private static int heartbeatSeconds(final JsonNode given, final List<Problem> problems) {
        if (!given.isTextual()) {
            return Deployment.DEFAULT_HEARTBEAT_INTERVAL_SECONDS;
        }
        final String at = "deployment.sessions.heartbeat_interval";
        final long nanos = Durations.parseNanos(given.asText());
        if (nanos < 0L) {
            problems.add(new Problem(at, "'" + given.asText() + "' is not a duration; write it like 30s or 1m"));
        } else if (nanos % NANOS_PER_SECOND != 0L) {
            problems.add(new Problem(at, "'" + given.asText() + "' is not a whole number of seconds, which is all "
                    + "a FIX heartbeat interval can be"));
        } else if (nanos < NANOS_PER_SECOND
                || nanos > Deployment.MAX_HEARTBEAT_INTERVAL_SECONDS * NANOS_PER_SECOND) {
            problems.add(new Problem(at, "'" + given.asText() + "' is outside 1s to "
                    + Deployment.MAX_HEARTBEAT_INTERVAL_SECONDS + "s"));
        } else {
            return (int) (nanos / NANOS_PER_SECOND);
        }
        return Deployment.DEFAULT_HEARTBEAT_INTERVAL_SECONDS;
    }

    private static void checkPattern(final String pattern, final List<Problem> problems) {
        final String at = "deployment.sessions.name_pattern";
        final Matcher placeholder = PLACEHOLDER.matcher(pattern);
        while (placeholder.find()) {
            if (!PLACEHOLDERS.contains(placeholder.group(1))) {
                problems.add(new Problem(at, "unknown placeholder " + placeholder.group()
                        + "; the placeholders are {n}, {population}, and {index}"));
            }
        }
        checkName(placeholder.replaceAll("x"), at, problems);
    }

    /** A name becomes a FIX CompID, so it is kept to characters every FIX engine accepts. */
    private static void checkName(final String name, final String at, final List<Problem> problems) {
        if (!NAME.matcher(name).matches()) {
            problems.add(new Problem(at, "a session name may contain only letters, digits, '_', '-' and '.'"));
        }
    }
}

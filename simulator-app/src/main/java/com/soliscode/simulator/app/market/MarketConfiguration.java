/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.market;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.soliscode.simulator.app.BuiltProtocols;
import com.soliscode.simulator.config.AgentKind;
import com.soliscode.simulator.config.Bundle;
import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.connector.VenueClock;

/**
 * The configuration file a market the simulator starts is given (F-010
 * R-06), in the market's own format. This is the one class that knows
 * that format: a change of it is a change here.
 *
 * <p>The file has two parts:
 *
 * <ol>
 *   <li><b>the bundle's {@code market.yaml}</b>, passed through. It sets
 *       every setting the market reads, or names it as left out ({@link
 *       MarketSettings}, T-0079): the simulator adds no settings of its
 *       own choosing, so the market is what the bundle says;</li>
 *   <li><b>what the simulator derives</b>: the instruments, from the
 *       scenario; a firm with an order-entry session for each agent and
 *       a market-data session for each, named as the deployment names
 *       them; the acceptor's CompID; the ports; whether binary order
 *       entry (FIXP) is on, and its port, from the agents' order-entry
 *       protocols (T-0138); and the readiness file and working directory. {@code market.yaml} may not set any of
 *       these ({@link #refusals}): there would be two sources for one
 *       fact.</li>
 * </ol>
 *
 * <p>The market binds its settings with Spring Boot's relaxed binding,
 * so {@code mdFix.dialects} and {@code MD_FIX.DIALECTS} are {@code
 * md-fix.dialects} to it. Which keys of {@code market.yaml} name a setting
 * the simulator writes or reads is decided by the same rule, Spring
 * Boot's {@link ConfigurationPropertyName}, not a copy of it (T-0153).
 *
 * <p>Two parts of the file are the simulator's to complete (T-0080):
 *
 * <ul>
 *   <li><b>{@value #EACH_INSTRUMENT}:</b> settings, in the market's own
 *       keys, that go into every instrument the simulator writes: a
 *       trading schedule or a price band, say. It may not set what the
 *       simulator derives from the scenario ({@link #INSTRUMENT_OWNED});</li>
 *   <li><b>the clock:</b> a {@code market.yaml} that moves the market's
 *       clock, with {@code market.clock.start} or {@code offset}, has the
 *       simulator write {@code market.clock.anchor}, the moment the
 *       market's time counts from, as it writes the file. It knows from
 *       that how far the market's clock is from this machine's ({@link
 *       #venueClock}), and stamps its orders in the market's time.</li>
 *   <li><b>The clock's rate:</b> the scenario's time rate, 1 unless it is
 *       {@code ACCELERATED} (T-0081), so that the market's time runs as
 *       fast as the simulator's. An accelerated scenario's {@code
 *       market.yaml} must move the clock, with {@code start} or {@code
 *       offset}, so that it says where the market's time starts.</li>
 * </ul>
 *
 * <p>{@code market.yaml}'s {@value MarketSettings#LEFT_OUT} part, which
 * names the settings it leaves out, is not passed on.
 *
 * <p>Every string is written quoted. The market reads YAML 1.1, in which
 * a bare {@code YES}, {@code NO}, and a few other words are booleans,
 * and some ticker symbols are such words.
 *
 * <p>Prices: the simulator sends prices as decimals in the
 * instrument's price unit, as venues take them (T-0086), and the
 * market's instrument prices are decimal strings (release 0.1.24): each
 * instrument's {@code tick} and {@code lowest-price} are the scenario's
 * tick, as written, and its {@code highest-price} {@value
 * #MAX_PRICE_TICKS} ticks. The market holds prices to {@value
 * #PRICE_DECIMALS} decimals, so a tick with more is refused ({@link
 * #tickRefusals}).
 */
public final class MarketConfiguration {

    /** The part of {@code market.yaml} holding settings for every instrument. Not passed on as it stands. */
    public static final String EACH_INSTRUMENT = "each-instrument";
    /** The part of {@code market.yaml} holding settings for one instrument, by its symbol (T-0081). */
    public static final String BY_INSTRUMENT = "by-instrument";
    /** The most decimals the launched market holds a price to (release 0.1.24, the market's ADR 046). */
    static final int PRICE_DECIMALS = 9;
    /** The highest price an instrument may trade at, in the simulator's ticks: $1,000,000 at a cent. */
    static final long MAX_PRICE_TICKS = 100_000_000L;
    /** The largest order quantity: $1 trillion of face value, for a bond whose quantity is its face (T-0081). */
    static final long MAX_ORDER_QUANTITY = 1_000_000_000_000L;
    /** The clock setting the simulator writes when {@code market.yaml} moves the market's clock. */
    static final String CLOCK_ANCHOR = "market.clock.anchor";
    /** The fields of an instrument the simulator writes, which {@value #EACH_INSTRUMENT} may not set. */
    static final Map<String, String> INSTRUMENT_OWNED = Map.of(
            "id", "its place in the scenario",
            "symbol", "the scenario's instrument id",
            "tick", "the scenario's tick_size",
            "lowest-price", "one tick",
            "highest-price", "the simulator's highest price",
            "price-basis", "the scenario's price_basis",
            "min-qty", "the scenario's lot_size",
            "max-qty", "the simulator's largest order",
            "lot-size", "the scenario's lot_size",
            "shard", "0: the market matches on one thread");
    private static final int HEARTBEAT_SECONDS = 30;
    /** Why the simulator writes {@value #CLOCK_ANCHOR}, for its refusals. */
    private static final String ANCHOR_WRITTEN = "when market.clock.start or offset moves the market's clock, from "
            + "the moment it starts the market, to keep its orders in the market's time; remove it";
    /** Spring's short form of a duration, which the market also reads: {@code -6h}, {@code 500ms}. */
    private static final Pattern SHORT_DURATION = Pattern.compile("([-+]?\\d+)(ns|us|ms|s|m|h|d)");

    /**
     * Keys under {@code market:} that the simulator writes and {@code
     * market.yaml} may not: each with what it is derived from.
     */
    private static final Map<String, String> OWNED = Map.ofEntries(
            Map.entry("instruments", "the scenario's instruments"),
            Map.entry("firms", "the scenario's agents and the deployment's session names"),
            Map.entry("sessions.list", "the scenario's agents and the deployment's session names"),
            Map.entry("sessions.acceptor-comp-id", "the deployment's comp_id"),
            Map.entry("md-fix.dialects", "the deployment's market-data protocol for each population (T-0136)"),
            Map.entry("order-entry.port", "the deployment, or 0 for a port the market chooses"),
            Map.entry("order-entry.fixp.enabled", "the deployment's order-entry protocols: on when a population's "
                    + "is fixp-1.1 (T-0138)"),
            Map.entry("order-entry.fixp.port", "the deployment's launch.ports.fixp, or 0 for a port the market "
                    + "chooses (T-0138)"),
            Map.entry("market-data.port", "the deployment, or 0 for a port the market chooses"),
            Map.entry("drop-copy.port", "0, for a port the market chooses"),
            Map.entry("readiness-file", "the run directory"),
            Map.entry("work-dir", "the run directory"),
            Map.entry("clock.rate", "the scenario's time_rate, 1 unless it is ACCELERATED"));

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final ObjectMapper YAML = new ObjectMapper(YAMLFactory.builder()
            .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
            .disable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
            .build());

    private MarketConfiguration() { }

    /** The keys the simulator writes, in full: {@code market.instruments} and the rest. */
    static List<String> ownedKeys() {
        return OWNED.keySet().stream().map(key -> "market." + key).sorted().toList();
    }

    /**
     * What is wrong with a bundle's {@code market.yaml} as settings to
     * pass through: anything but one {@code market:} mapping and the
     * {@value MarketSettings#LEFT_OUT} mapping of names to reasons, and
     * any key the simulator derives. Empty if nothing is. Whether it
     * covers every setting of a release is {@link MarketSettings}'s
     * check.
     *
     * @param marketYaml the file's text
     * @return each thing wrong, as a line beginning with where it is
     */
    public static List<String> refusals(final String marketYaml) {
        Objects.requireNonNull(marketYaml, "marketYaml");
        final List<String> refusals = new ArrayList<>();
        final JsonNode root;
        try {
            root = YAML.readTree(marketYaml);
        } catch (final JsonProcessingException e) {
            return List.of("is not YAML: " + e.getOriginalMessage());
        }
        if (root == null || root.isMissingNode() || root.isNull()) {
            return refusals;
        }
        if (!root.isObject()) {
            return List.of("must be a mapping holding market:");
        }
        refusals.addAll(partRefusals(root));
        refusals.addAll(leftOutRefusals(root.path(MarketSettings.LEFT_OUT)));
        refusals.addAll(eachInstrumentRefusals(root.path(EACH_INSTRUMENT)));
        refusals.addAll(byInstrumentRefusals(root.path(BY_INSTRUMENT)));
        final JsonNode market = root.path("market");
        if (!market.isMissingNode() && !market.isObject()) {
            refusals.add("market: must be a mapping of the market's settings");
            return refusals;
        }
        // Each key as Spring Boot's YAML loader flattens it, which the market reads it as (T-0153).
        final List<Key> given = new ArrayList<>();
        if (market.isObject()) {
            keys(market, "market", List.of(), given);
        }
        refusals.addAll(clockRefusals(market.path("clock")));
        refusals.addAll(clockSpellingRefusals(given, market.path("clock")));
        refusals.addAll(derivedRefusals(given));
        return refusals;
    }

    /** The parts of {@code market.yaml} other than those it may have. */
    private static List<String> partRefusals(final JsonNode root) {
        final List<String> refusals = new ArrayList<>();
        for (final Iterator<String> keys = root.fieldNames(); keys.hasNext(); ) {
            final String key = keys.next();
            if (!"market".equals(key) && !MarketSettings.LEFT_OUT.equals(key) && !EACH_INSTRUMENT.equals(key)
                    && !BY_INSTRUMENT.equals(key)) {
                refusals.add(key + ": only market: settings are passed to the market");
            }
        }
        return refusals;
    }

    /** What is wrong with the {@value MarketSettings#LEFT_OUT} part: anything but names, each with a reason. */
    private static List<String> leftOutRefusals(final JsonNode leftOut) {
        final List<String> refusals = new ArrayList<>();
        if (leftOut.isMissingNode()) {
            return refusals;
        }
        if (!leftOut.isObject()) {
            refusals.add(MarketSettings.LEFT_OUT + ": must be a mapping of settings to why each is left out");
            return refusals;
        }
        for (final Iterator<Map.Entry<String, JsonNode>> names = leftOut.fields(); names.hasNext(); ) {
            final Map.Entry<String, JsonNode> name = names.next();
            if (!name.getValue().isTextual()) {
                refusals.add(MarketSettings.LEFT_OUT + ": " + name.getKey() + ": must be the reason, as text");
            }
        }
        return refusals;
    }

    /** What is wrong with the {@value #EACH_INSTRUMENT} part: not a mapping, or a field the simulator writes. */
    private static List<String> eachInstrumentRefusals(final JsonNode each) {
        if (each.isMissingNode()) {
            return List.of();
        }
        if (!each.isObject()) {
            return List.of(EACH_INSTRUMENT + ": must be a mapping of the market's settings for an instrument");
        }
        return ownedRefusals(each, EACH_INSTRUMENT);
    }

    /** What is wrong with the {@value #BY_INSTRUMENT} part: not mappings by symbol, or a field the simulator writes. */
    private static List<String> byInstrumentRefusals(final JsonNode by) {
        final List<String> refusals = new ArrayList<>();
        if (by.isMissingNode()) {
            return refusals;
        }
        if (!by.isObject()) {
            refusals.add(BY_INSTRUMENT + ": must be a mapping of instruments' symbols to the market's settings "
                    + "for each");
            return refusals;
        }
        for (final Iterator<Map.Entry<String, JsonNode>> symbols = by.fields(); symbols.hasNext(); ) {
            final Map.Entry<String, JsonNode> symbol = symbols.next();
            final String at = BY_INSTRUMENT + "." + symbol.getKey();
            if (!symbol.getValue().isObject()) {
                refusals.add(at + ": must be a mapping of the market's settings for the instrument");
            } else {
                refusals.addAll(ownedRefusals(symbol.getValue(), at));
            }
        }
        return refusals;
    }

    /**
     * The settings under {@code market:} that the simulator derives ({@link #OWNED}), in their keys' order: each
     * spelling of one that the market binds to it, once.
     */
    private static List<String> derivedRefusals(final List<Key> given) {
        final List<String> refusals = new ArrayList<>();
        // Written nested or with dots in its keys alike (md-fix: { dialects: ... } or md-fix.dialects.[A.MD]),
        // which the market binds to one setting: either is a second source for it (T-0136); and so is any other
        // spelling the market binds to it, mdFix.dialects or MD_FIX.DIALECTS (T-0153).
        for (final Map.Entry<String, String> owned : OWNED.entrySet().stream()
                .sorted(Map.Entry.comparingByKey()).toList()) {
            final String key = "market." + owned.getKey();
            for (final String written : spellings(given, key)) {
                refusals.add(written.equals(key)
                        ? key + ": the simulator writes it, from " + owned.getValue() + "; remove it"
                        : written + ": the market reads it as " + key + ", which the simulator writes, from "
                                + owned.getValue() + "; remove it");
            }
        }
        return refusals;
    }

    /**
     * What is wrong with how {@code market.yaml} spells the clock's settings: {@code start} and {@code offset},
     * which the simulator reads only nested under {@code clock:} in the market's spelling, in any other spelling
     * the market binds; and, with the clock moved, {@value #CLOCK_ANCHOR} in any spelling the market binds.
     */
    private static List<String> clockSpellingRefusals(final List<Key> given, final JsonNode clock) {
        final List<String> refusals = new ArrayList<>();
        for (final String read : List.of("start", "offset")) {
            final String setting = "market.clock." + read;
            final String rewrite = "; write it as clock: " + read + ": under market:";
            // The market's own spelling, written with a dot in one key (clock.start:) rather than nested.
            final boolean oneKey = given.stream().anyMatch(key -> !key.chain().isEmpty()
                    && key.chain().get(0).startsWith("clock." + read));
            for (final String written : spellings(given, setting, "clock", read)) {
                refusals.add(oneKey && written.equals(setting)
                        ? setting + ": written as one key, which the market reads but the simulator does not; the "
                                + "simulator reads it to anchor the market's clock" + rewrite
                        : written + ": the market reads it as " + setting + ", which the simulator reads to anchor "
                                + "the market's clock" + rewrite);
            }
        }
        if (clockMoved(clock)) {
            for (final String written : spellings(given, CLOCK_ANCHOR)) {
                refusals.add(written.equals(CLOCK_ANCHOR)
                        ? CLOCK_ANCHOR + ": the simulator writes it " + ANCHOR_WRITTEN
                        : written + ": the market reads it as " + CLOCK_ANCHOR + ", which the simulator writes "
                                + ANCHOR_WRITTEN);
            }
        }
        return refusals;
    }

    /** Each spelling of {@code setting} in {@code keys} that the market binds to it, as the file writes it, once. */
    private static Set<String> spellings(final List<Key> keys, final String setting) {
        return spellings(keys, setting, null, null);
    }

    /**
     * Each spelling of {@code setting} in {@code keys} that the market binds to it, as the file writes it, once,
     * leaving out a key nested under {@code first} and {@code second}, as the simulator reads it, if they are given.
     */
    private static Set<String> spellings(final List<Key> keys, final String setting, final @Nullable String first,
                                         final @Nullable String second) {
        final ConfigurationPropertyName name = ConfigurationPropertyName.of(setting);
        final Set<String> written = new LinkedHashSet<>();
        for (final Key key : keys) {
            if (key.binds(name) && (first == null || second == null || !key.nestedUnder(first, second))) {
                written.add(key.written(name));
            }
        }
        return written;
    }

    /**
     * Every key under {@code node}, flattened as Spring Boot's YAML loader flattens it: nested keys joined with
     * dots, a key beginning {@code [} added without one; a mapping's entries each its own, anything else one key.
     */
    private static void keys(final JsonNode node, final String flat, final List<String> chain, final List<Key> into) {
        if (!node.isObject() || node.isEmpty()) {
            if (!flat.isEmpty()) {
                into.add(new Key(flat, chain));
            }
            return;
        }
        for (final Map.Entry<String, JsonNode> entry : node.properties()) {
            final String key = entry.getKey();
            final List<String> under = new ArrayList<>(chain);
            under.add(key);
            keys(entry.getValue(), flat.isEmpty() || key.startsWith("[") ? flat + key : flat + "." + key,
                    List.copyOf(under), into);
        }
    }

    /**
     * A key of {@code market.yaml}, flattened as Spring Boot's YAML loader flattens it, and the keys of the file it
     * was written as.
     *
     * @param flat  the key flattened
     * @param chain the file's keys it was written as, outermost first, below the part it is in
     */
    private record Key(String flat, List<String> chain) {

        /** Whether the market reads it as {@code setting}, or as a setting under it: Spring Boot's rule. */
        boolean binds(final ConfigurationPropertyName setting) {
            final ConfigurationPropertyName name = ConfigurationPropertyName.adapt(flat, '.');
            return setting.equals(name) || setting.isAncestorOf(name);
        }

        /** Whether it was written nested under {@code first} and then {@code second}, spelled just so. */
        boolean nestedUnder(final String first, final String second) {
            return chain.size() >= 2 && chain.get(0).equals(first) && chain.get(1).equals(second);
        }

        /** The key as the file writes it, as far as the element the market reads as {@code setting}. */
        String written(final ConfigurationPropertyName setting) {
            for (int end = 1; end <= flat.length(); end++) {
                final boolean boundary = end == flat.length() || flat.charAt(end) == '.' || flat.charAt(end) == '['
                        || flat.charAt(end - 1) == ']';
                if (boundary && setting.equals(ConfigurationPropertyName.adapt(flat.substring(0, end), '.'))) {
                    return flat.substring(0, end);
                }
            }
            return flat;
        }
    }

    /**
     * The market's configuration file for a run.
     *
     * @param scenario      the scenario, for its instruments
     * @param sessionNames  every agent's name, in the scenario's order; an
     *                      agent's sessions are the name with {@code .OE}
     *                      and {@code .MD}
     * @param protocols     what every agent's sessions speak, in the
     *                      scenario's order (T-0136, F-009 R-11): each
     *                      market-data session is bound to the market's
     *                      dialect for its protocol, and an order-entry
     *                      session on {@code fixp-1.1} is a FIXP session,
     *                      with binary order entry switched on (T-0138)
     * @param marketCompId  the CompID the market answers to
     * @param marketYaml    the bundle's {@code market.yaml}, or {@code null}
     * @param ports         the market's ports, 0 for each it chooses
     * @param readinessFile where the market writes that it is ready
     * @param workDirectory where the market puts its working files
     * @param anchor        now: the moment the market's time counts from,
     *                      written if {@code marketYaml} moves its clock
     * @throws IllegalArgumentException if {@code marketYaml} has {@link
     *                                  #refusals}, or the scenario {@link
     *                                  #tickRefusals}
     * @return the configuration file's text, in YAML
     */
    public static String write(final Scenario scenario, final List<String> sessionNames,
                               final List<Deployment.AgentProtocols> protocols, final String marketCompId,
                               final @Nullable String marketYaml, final Ports ports, final Path readinessFile,
                               final Path workDirectory, final Instant anchor) {
        Objects.requireNonNull(scenario, "scenario");
        Objects.requireNonNull(sessionNames, "sessionNames");
        Objects.requireNonNull(protocols, "protocols");
        if (protocols.size() != sessionNames.size()) {
            throw new IllegalArgumentException("one agent's protocols for each session name");
        }
        Objects.requireNonNull(marketCompId, "marketCompId");
        Objects.requireNonNull(ports, "ports");
        Objects.requireNonNull(readinessFile, "readinessFile");
        Objects.requireNonNull(workDirectory, "workDirectory");
        Objects.requireNonNull(anchor, "anchor");
        final List<String> mismatched = scenarioRefusals(scenario, protocols, marketYaml);
        if (!mismatched.isEmpty()) {
            throw new IllegalArgumentException("the market cannot be given the scenario: " + mismatched);
        }
        final ObjectNode root = NODES.objectNode();
        final ObjectNode market = root.putObject("market");
        ObjectNode each = NODES.objectNode();
        ObjectNode by = NODES.objectNode();
        if (marketYaml != null) {
            final List<String> refusals = refusals(marketYaml);
            if (!refusals.isEmpty()) {
                throw new IllegalArgumentException("market.yaml cannot be passed to the market: " + refusals);
            }
            merge(market, settings(marketYaml));
            each = part(marketYaml, EACH_INSTRUMENT);
            by = part(marketYaml, BY_INSTRUMENT);
            if (clockMoved(market.path("clock"))) {
                market.withObjectProperty("clock").put("anchor", anchor.toString());
            }
        }
        // The market's time runs as fast as the simulator's (T-0081).
        market.withObjectProperty("clock").put("rate", scenario.timeRate());

        market.withObjectProperty("order-entry").put("port", ports.orderEntry());
        // Binary order entry on only when used: with it on, the market refuses a symbol it could not carry.
        final boolean fixp = BuiltProtocols.anyFixp(protocols);
        final ObjectNode binary = market.withObjectProperty("order-entry").withObjectProperty("fixp");
        binary.put("enabled", fixp);
        if (fixp) {
            binary.put("port", ports.fixp());
        }
        market.withObjectProperty("market-data").put("port", ports.marketData());
        market.withObjectProperty("drop-copy").put("port", ports.dropCopy());
        market.put("readiness-file", readinessFile.toString());
        market.put("work-dir", workDirectory.toString());
        market.set("instruments", instruments(scenario, each, by));
        final ArrayNode firms = market.putArray("firms");
        final ArrayNode marketData = NODES.arrayNode();
        final ObjectNode dialects = market.withObjectProperty("md-fix").putObject("dialects");
        final List<@Nullable String> roles = rfqRoles(scenario, sessionNames.size());
        for (int i = 0; i < sessionNames.size(); i++) {
            final String name = sessionNames.get(i);
            final ObjectNode firm = firms.addObject();
            firm.put("name", name);
            firm.put("id", Deployment.launchedFirmId(i));
            final ArrayNode sessionList = firm.putArray("sessions");
            if (BuiltProtocols.of(protocols.get(i).orderEntry()).isFixp()) {
                // A FIXP session takes neither heartbeat-interval nor rfq-role: its agent is never RFQ's.
                fixpSession(sessionList.addObject(), name + ".OE").put("allowed-instruments", "*");
            } else {
                final ObjectNode orderEntry = session(sessionList.addObject(), name + ".OE")
                        .put("allowed-instruments", "*");
                final String role = roles.get(i);
                if (role != null) {
                    orderEntry.put("rfq-role", role);
                }
            }
            session(marketData.addObject(), name + ".MD").put("session-type", "MARKET_DATA");
            // Every market-data session bound to its protocol's dialect, so none rests on default-dialect.
            dialects.put("[" + name + ".MD]", dialect(protocols.get(i).marketData()));
        }
        final ObjectNode sessions = market.withObjectProperty("sessions");
        sessions.put("acceptor-comp-id", marketCompId);
        sessions.set("list", marketData);
        root.putObject("server").put("port", ports.web());
        try {
            return YAML.writeValueAsString(root);
        } catch (final JsonProcessingException e) {
            throw new IllegalStateException("cannot write the market's configuration", e);
        }
    }

    /** The launched market's name for a market-data protocol's dialect (its {@code market.md-fix.dialects}). */
    static String dialect(final Deployment.Protocol marketData) {
        return switch (BuiltProtocols.of(marketData)) {
            case FIX_4_4 -> "fix.4.4.standard";
            case FIX_5_0_SP2 -> "fix.5.0sp2.standard";
            case FIXP_1_1 -> throw new IllegalArgumentException(
                    "fixp-1.1 serves order entry alone; it has no market-data dialect");
        };
    }

    private static ArrayNode instruments(final Scenario scenario, final ObjectNode each, final ObjectNode by) {
        final ArrayNode instruments = NODES.arrayNode();
        int id = 1;
        for (final Scenario.InstrumentSpec instrument : scenario.instruments()) {
            final ObjectNode entry = instruments.addObject();
            // Small, dense ids: the market sizes some of its tables by the highest id.
            entry.put("id", id++);
            entry.put("symbol", instrument.id());
            final BigDecimal tick = tick(instrument);
            entry.put("tick", tick.toPlainString());
            entry.put("lowest-price", tick.toPlainString());
            entry.put("highest-price",
                    tick.multiply(BigDecimal.valueOf(MAX_PRICE_TICKS)).stripTrailingZeros().toPlainString());
            entry.put("min-qty", instrument.lotSize());
            entry.put("max-qty", MAX_ORDER_QUANTITY);
            entry.put("lot-size", instrument.lotSize());
            entry.put("price-basis", instrument.priceBasis().name());
            // The market matches on one thread; every instrument is on its shard 0.
            entry.put("shard", 0);
            merge(entry, each);
            if (by.path(instrument.id()) instanceof ObjectNode own) {
                merge(entry, own);
            }
        }
        return instruments;
    }

    /** The fields of {@code settings}, given at {@code at}, that the simulator writes itself, in any spelling. */
    private static List<String> ownedRefusals(final JsonNode settings, final String at) {
        final List<Key> given = new ArrayList<>();
        keys(settings, "", List.of(), given);
        final List<String> refusals = new ArrayList<>();
        for (final String field : INSTRUMENT_OWNED.keySet().stream().sorted().toList()) {
            final String why = INSTRUMENT_OWNED.get(field);
            for (final String written : spellings(given, field)) {
                refusals.add(written.equals(field)
                        ? at + "." + field + ": the simulator writes it, from " + why + "; remove it"
                        : at + (written.startsWith("[") ? "" : ".") + written + ": the market reads it as " + field
                                + ", which the simulator writes, from " + why + "; remove it");
            }
        }
        return refusals;
    }

    /**
     * What is wrong with a scenario and its {@code market.yaml} together,
     * for the market the simulator launches: an instrument whose tick the
     * market cannot hold, one with more than {@value #PRICE_DECIMALS}
     * decimals, named with its tick; with binary order entry on (T-0138),
     * an instrument whose symbol is longer than a FIXP session holds,
     * which the market refuses at its start; and a symbol in {@value
     * #BY_INSTRUMENT} that the scenario does not list. Each names the file
     * it is in. Empty if nothing is.
     *
     * @param scenario   the bundle's scenario
     * @param protocols  every agent's protocols, in the scenario's order
     * @param marketYaml the bundle's {@code market.yaml}, or {@code null}
     * @return each thing wrong, as a line beginning with the file it is in
     */
    public static List<String> scenarioRefusals(final Scenario scenario,
                                                final List<Deployment.AgentProtocols> protocols,
                                                final @Nullable String marketYaml) {
        final List<String> refusals = new ArrayList<>();
        tickRefusals(scenario).forEach(refusal -> refusals.add(Bundle.SCENARIO + ": " + refusal));
        symbolRefusals(scenario, protocols).forEach(refusal -> refusals.add(Bundle.SCENARIO + ": " + refusal));
        if (scenario.timeMode() == Scenario.TimeMode.ACCELERATED
                && (marketYaml == null || !clockMoved(settings(marketYaml).path("clock")))) {
            refusals.add(Bundle.MARKET + ": market.clock: an ACCELERATED scenario's market runs its clock "
                    + scenario.timeRate() + " times as fast as this machine's, from a time market.yaml gives with "
                    + "market.clock.start or offset; give one");
        }
        if (marketYaml != null) {
            final ObjectNode by = part(marketYaml, BY_INSTRUMENT);
            for (final Iterator<String> symbols = by.fieldNames(); symbols.hasNext(); ) {
                final String symbol = symbols.next();
                if (scenario.instruments().stream().noneMatch(instrument -> instrument.id().equals(symbol))) {
                    refusals.add(Bundle.MARKET + ": " + BY_INSTRUMENT + "." + symbol
                            + ": the scenario lists no instrument " + symbol);
                }
            }
        }
        return refusals;
    }

    /**
     * The scenario's instruments whose tick the launched market cannot
     * hold, each named with its tick: one with more than {@value
     * #PRICE_DECIMALS} decimals. Empty if every tick can be held.
     *
     * @param scenario the scenario
     * @return a line for each instrument whose tick cannot be held, beginning with its id
     */
    public static List<String> tickRefusals(final Scenario scenario) {
        final List<String> refusals = new ArrayList<>();
        for (final Scenario.InstrumentSpec instrument : scenario.instruments()) {
            final BigDecimal tick = tick(instrument);
            if (tick.scale() > PRICE_DECIMALS) {
                refusals.add(instrument.id() + ": its tick_size, " + tick.toPlainString() + ", has more than the "
                        + PRICE_DECIMALS + " decimals the market holds prices to");
            }
        }
        return refusals;
    }

    /**
     * With binary order entry on (T-0138), the scenario's instruments whose symbol is longer than a FIXP
     * session holds, every one of them: the market refuses at its start any configured symbol it could not
     * carry. Empty with it off.
     */
    private static List<String> symbolRefusals(final Scenario scenario,
                                               final List<Deployment.AgentProtocols> protocols) {
        int most = Integer.MAX_VALUE;
        String spoken = "";
        for (final Deployment.AgentProtocols agent : protocols) {
            final Deployment.Protocol orderEntry = agent.orderEntry();
            final int length = orderEntry.traits().symbolLength();
            if (BuiltProtocols.of(orderEntry).isFixp() && length > 0 && length < most) {
                most = length;
                spoken = orderEntry.name() + " with " + orderEntry.settings().get(Deployment.Protocol.APPLICATION);
            }
        }
        final List<String> refusals = new ArrayList<>();
        for (final Scenario.InstrumentSpec instrument : scenario.instruments()) {
            if (instrument.id().length() > most) {
                refusals.add(instrument.id() + ": its symbol has " + instrument.id().length() + " characters, and "
                        + "binary order entry, on for " + spoken + ", holds at most " + most + "; the market "
                        + "refuses at its start a symbol it could not carry");
            }
        }
        return refusals;
    }

    /** The instrument's tick as written: the shortest decimal of the number read, without trailing zeros. */
    private static BigDecimal tick(final Scenario.InstrumentSpec instrument) {
        final BigDecimal tick = BigDecimal.valueOf(instrument.tickSize()).stripTrailingZeros();
        return tick.scale() < 0 ? tick.setScale(0) : tick;
    }

    /**
     * Each agent's RFQ role, in the scenario's order (#116): with an RFQ
     * population, {@code DEALER} for a dealer and {@code REQUESTER} for
     * every other agent, so that only dealers are invited to quote;
     * without one, none, the market's {@code BOTH}.
     */
    private static List<@Nullable String> rfqRoles(final Scenario scenario, final int agents) {
        final List<@Nullable String> roles = new ArrayList<>(agents);
        boolean rfq = false;
        for (final Scenario.PopulationSpec population : scenario.populations()) {
            rfq |= population.kind() == AgentKind.RFQ_REQUESTER || population.kind() == AgentKind.RFQ_DEALER;
        }
        if (!rfq) {
            for (int i = 0; i < agents; i++) {
                roles.add(null);
            }
            return roles;
        }
        for (final Scenario.PopulationSpec population : scenario.populations()) {
            for (int k = 0; k < population.count(); k++) {
                roles.add(population.kind() == AgentKind.RFQ_DEALER ? "DEALER" : "REQUESTER");
            }
        }
        if (roles.size() != agents) {
            throw new IllegalArgumentException("the scenario has " + roles.size() + " agents and the deployment "
                    + agents + " session names");
        }
        return roles;
    }

    private static ObjectNode session(final ObjectNode session, final String targetCompId) {
        session.put("target-comp-id", targetCompId);
        session.put("heartbeat-interval", HEARTBEAT_SECONDS);
        session.put("cancel-on-disconnect", false);
        return session;
    }

    /** A firm's FIXP order-entry session (T-0138): its protocol, and no FIX heartbeat. */
    private static ObjectNode fixpSession(final ObjectNode session, final String targetCompId) {
        session.put("target-comp-id", targetCompId);
        session.put("protocol", "FIXP");
        session.put("cancel-on-disconnect", false);
        return session;
    }

    private static ObjectNode settings(final String marketYaml) {
        return part(marketYaml, "market");
    }

    private static ObjectNode part(final String marketYaml, final String name) {
        try {
            final JsonNode root = YAML.readTree(marketYaml);
            final JsonNode part = root == null ? null : root.path(name);
            return part instanceof ObjectNode mapping ? mapping : NODES.objectNode();
        } catch (final JsonProcessingException e) {
            throw new IllegalArgumentException("market.yaml is not YAML", e);
        }
    }

    /**
     * The clock of the market a {@code market.yaml} describes, against this
     * machine's, when the simulator writes {@code anchor} as the moment it
     * counts from and {@code rate} as its rate: at the anchor it reads
     * {@code market.clock.start}, or the anchor plus {@code offset}, or the
     * anchor; then it runs at the rate.
     *
     * @param marketYaml the file's text, without {@link #refusals}; or
     *                   {@code null} if the bundle has none
     * @param anchor     the anchor {@link #write} was given
     * @param rate       the scenario's time rate, which {@link #write} gave
     *                   the market
     * @return the market's clock as this machine's clock sees it
     */
    public static VenueClock venueClock(final @Nullable String marketYaml, final Instant anchor, final double rate) {
        Objects.requireNonNull(anchor, "anchor");
        if (marketYaml == null) {
            return new VenueClock(anchor, anchor, rate);
        }
        final JsonNode clock = settings(marketYaml).path("clock");
        final JsonNode start = clock.path("start");
        if (start.isTextual()) {
            return new VenueClock(anchor, Instant.parse(start.asText()), rate);
        }
        final JsonNode offset = clock.path("offset");
        if (!offset.isMissingNode() && !offset.isNull()) {
            final Duration duration = duration(offset.asText());
            if (duration == null) {
                throw new IllegalArgumentException("market.clock.offset is not a duration: " + offset.asText());
            }
            return new VenueClock(anchor, anchor.plus(duration), rate);
        }
        return new VenueClock(anchor, anchor, rate);
    }

    /** The settings the simulator writes for a {@code market.yaml} whose {@code market:} part is {@code market}. */
    static List<String> ownedKeys(final @Nullable JsonNode market) {
        final List<String> keys = new ArrayList<>(ownedKeys());
        if (market != null && clockMoved(market.path("clock"))) {
            keys.add(CLOCK_ANCHOR);
        }
        return keys;
    }

    private static boolean clockMoved(final JsonNode clock) {
        return present(clock.path("start")) || present(clock.path("offset"));
    }

    private static boolean present(final JsonNode node) {
        return !node.isMissingNode() && !node.isNull();
    }

    /** What is wrong with {@code market.clock}: a clock the simulator cannot keep in step with. */
    private static List<String> clockRefusals(final JsonNode clock) {
        final List<String> refusals = new ArrayList<>();
        if (!clock.isObject()) {
            return refusals;
        }
        final JsonNode start = clock.path("start");
        if (present(start)) {
            try {
                Instant.parse(start.asText());
            } catch (final DateTimeParseException e) {
                refusals.add("market.clock.start: not an instant (e.g. 2026-10-27T13:25:00Z): " + start.asText());
            }
        }
        final JsonNode offset = clock.path("offset");
        if (present(offset) && duration(offset.asText()) == null) {
            refusals.add("market.clock.offset: not a duration (e.g. -6h or PT-6H): " + offset.asText());
        }
        return refusals;
    }

    /** A duration in ISO-8601 or Spring's short form, as the market reads one; {@code null} if it is neither. */
    private static @Nullable Duration duration(final String text) {
        final Matcher shortForm = SHORT_DURATION.matcher(text.trim());
        if (shortForm.matches()) {
            final long amount = Long.parseLong(shortForm.group(1));
            return switch (shortForm.group(2)) {
                case "ns" -> Duration.ofNanos(amount);
                case "us" -> Duration.ofNanos(amount * 1_000L);
                case "ms" -> Duration.ofMillis(amount);
                case "s" -> Duration.ofSeconds(amount);
                case "m" -> Duration.ofMinutes(amount);
                case "h" -> Duration.ofHours(amount);
                default -> Duration.ofDays(amount);
            };
        }
        try {
            return Duration.parse(text.trim());
        } catch (final DateTimeParseException e) {
            return null;
        }
    }

    /** Lay {@code over} on {@code base}: mappings merge key by key, anything else replaces. */
    private static void merge(final ObjectNode base, final ObjectNode over) {
        for (final Iterator<Map.Entry<String, JsonNode>> fields = over.fields(); fields.hasNext(); ) {
            final Map.Entry<String, JsonNode> field = fields.next();
            final JsonNode existing = base.get(field.getKey());
            if (existing instanceof ObjectNode mapping && field.getValue() instanceof ObjectNode overMapping) {
                merge(mapping, overMapping);
            } else {
                base.set(field.getKey(), field.getValue().deepCopy());
            }
        }
    }

    /**
     * The market's ports: those it is given, 0 for one it chooses itself,
     * or those it bound.
     *
     * @param orderEntry its FIX order-entry acceptor
     * @param marketData its FIX market-data acceptor
     * @param dropCopy   its FIX drop-copy acceptor, which the simulator
     *                   does not use but must keep from colliding
     * @param web        its HTTP server: health and the administrative
     *                   commands
     * @param fixp       its binary order-entry acceptor, FIXP 1.1
     *                   (T-0138); 0 when it has none or chooses it
     */
    public record Ports(int orderEntry, int marketData, int dropCopy, int web, int fixp) {

        /**
         * The ports of a market without binary order entry.
         *
         * @param orderEntryArg its FIX order-entry acceptor
         * @param marketDataArg its FIX market-data acceptor
         * @param dropCopyArg   its FIX drop-copy acceptor
         * @param webArg        its HTTP server
         */
        public Ports(final int orderEntryArg, final int marketDataArg, final int dropCopyArg, final int webArg) {
            this(orderEntryArg, marketDataArg, dropCopyArg, webArg, 0);
        }
    }
}

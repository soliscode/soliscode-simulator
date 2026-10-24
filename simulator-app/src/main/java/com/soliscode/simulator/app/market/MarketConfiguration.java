package com.soliscode.simulator.app.market;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.soliscode.simulator.config.Scenario;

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
 *       them; the acceptor's CompID; the ports; and the readiness file
 *       and working directory. {@code market.yaml} may not set any of
 *       these ({@link #refusals}): there would be two sources for one
 *       fact.</li>
 * </ol>
 *
 * <p>{@code market.yaml}'s {@value MarketSettings#LEFT_OUT} part, which
 * names the settings it leaves out, is not passed on.
 *
 * <p>Every string is written quoted. The market reads YAML 1.1, in which
 * a bare {@code YES}, {@code NO}, and a few other words are booleans,
 * and some ticker symbols are such words.
 *
 * <p>Prices: the simulator sends whole numbers of its ticks as wire
 * prices, and the market's price settings are the wire price × 10,000
 * (market release 1.0.3), so a {@code tick-size} of 10,000 is one tick.
 */
public final class MarketConfiguration {

    /** The market's internal price units in one unit of wire price. */
    static final long PRICE_SCALE = 10_000L;
    /** The highest price an instrument may trade at, in the simulator's ticks: $1,000,000 at a cent. */
    static final long MAX_PRICE_TICKS = 100_000_000L;
    static final long MAX_ORDER_QUANTITY = 100_000_000L;
    private static final int HEARTBEAT_SECONDS = 30;

    /**
     * Keys under {@code market:} that the simulator writes and {@code
     * market.yaml} may not: each with what it is derived from.
     */
    private static final Map<String, String> OWNED = Map.of(
            "instruments", "the scenario's instruments",
            "firms", "the scenario's agents and the deployment's session names",
            "sessions.list", "the scenario's agents and the deployment's session names",
            "sessions.acceptor-comp-id", "the deployment's comp_id",
            "order-entry.port", "the deployment, or 0 for a port the market chooses",
            "market-data.port", "the deployment, or 0 for a port the market chooses",
            "drop-copy.port", "0, for a port the market chooses",
            "readiness-file", "the run directory",
            "work-dir", "the run directory");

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
        for (final Iterator<String> keys = root.fieldNames(); keys.hasNext(); ) {
            final String key = keys.next();
            if (!"market".equals(key) && !MarketSettings.LEFT_OUT.equals(key)) {
                refusals.add(key + ": only market: settings are passed to the market");
            }
        }
        final JsonNode leftOut = root.path(MarketSettings.LEFT_OUT);
        if (!leftOut.isMissingNode()) {
            if (!leftOut.isObject()) {
                refusals.add(MarketSettings.LEFT_OUT + ": must be a mapping of settings to why each is left out");
            } else {
                for (final Iterator<Map.Entry<String, JsonNode>> names = leftOut.fields(); names.hasNext(); ) {
                    final Map.Entry<String, JsonNode> name = names.next();
                    if (!name.getValue().isTextual()) {
                        refusals.add(MarketSettings.LEFT_OUT + ": " + name.getKey() + ": must be the reason, as text");
                    }
                }
            }
        }
        final JsonNode market = root.path("market");
        if (!market.isMissingNode() && !market.isObject()) {
            refusals.add("market: must be a mapping of the market's settings");
            return refusals;
        }
        for (final Map.Entry<String, String> owned : OWNED.entrySet().stream()
                .sorted(Map.Entry.comparingByKey()).toList()) {
            final String[] path = owned.getKey().split("\\.");
            JsonNode at = market;
            for (final String part : path) {
                at = at.path(part);
            }
            if (!at.isMissingNode()) {
                refusals.add("market." + owned.getKey() + ": the simulator writes it, from "
                        + owned.getValue() + "; remove it");
            }
        }
        return refusals;
    }

    /**
     * The market's configuration file for a run.
     *
     * @param scenario      the scenario, for its instruments
     * @param sessionNames  every agent's name, in the scenario's order; an
     *                      agent's sessions are the name with {@code .OE}
     *                      and {@code .MD}
     * @param marketCompId  the CompID the market answers to
     * @param marketYaml    the bundle's {@code market.yaml}, or {@code null}
     * @param ports         the market's ports, 0 for each it chooses
     * @param readinessFile where the market writes that it is ready
     * @param workDirectory where the market puts its working files
     * @throws IllegalArgumentException if {@code marketYaml} has {@link
     *                                  #refusals}
     */
    public static String write(final Scenario scenario, final List<String> sessionNames, final String marketCompId,
                               final @Nullable String marketYaml, final Ports ports, final Path readinessFile,
                               final Path workDirectory) {
        Objects.requireNonNull(scenario, "scenario");
        Objects.requireNonNull(sessionNames, "sessionNames");
        Objects.requireNonNull(marketCompId, "marketCompId");
        Objects.requireNonNull(ports, "ports");
        Objects.requireNonNull(readinessFile, "readinessFile");
        Objects.requireNonNull(workDirectory, "workDirectory");
        final ObjectNode root = NODES.objectNode();
        final ObjectNode market = root.putObject("market");
        if (marketYaml != null) {
            final List<String> refusals = refusals(marketYaml);
            if (!refusals.isEmpty()) {
                throw new IllegalArgumentException("market.yaml cannot be passed to the market: " + refusals);
            }
            merge(market, settings(marketYaml));
        }

        market.withObjectProperty("order-entry").put("port", ports.orderEntry());
        market.withObjectProperty("market-data").put("port", ports.marketData());
        market.withObjectProperty("drop-copy").put("port", ports.dropCopy());
        market.put("readiness-file", readinessFile.toString());
        market.put("work-dir", workDirectory.toString());
        market.set("instruments", instruments(scenario));
        final ArrayNode firms = market.putArray("firms");
        final ArrayNode marketData = NODES.arrayNode();
        for (int i = 0; i < sessionNames.size(); i++) {
            final String name = sessionNames.get(i);
            final ObjectNode firm = firms.addObject();
            firm.put("name", name);
            firm.put("id", i + 1);
            session(firm.putArray("sessions").addObject(), name + ".OE").put("allowed-instruments", "*");
            session(marketData.addObject(), name + ".MD").put("session-type", "MARKET_DATA");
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

    private static ArrayNode instruments(final Scenario scenario) {
        final ArrayNode instruments = NODES.arrayNode();
        int id = 1;
        for (final Scenario.InstrumentSpec instrument : scenario.instruments()) {
            final ObjectNode entry = instruments.addObject();
            // Small, dense ids: the market sizes some of its tables by the highest id.
            entry.put("id", id++);
            entry.put("symbol", instrument.id());
            entry.put("tick-size", PRICE_SCALE);
            entry.put("min-price", PRICE_SCALE);
            entry.put("max-price", MAX_PRICE_TICKS * PRICE_SCALE);
            entry.put("min-qty", instrument.lotSize());
            entry.put("max-qty", MAX_ORDER_QUANTITY);
            entry.put("lot-size", instrument.lotSize());
            // The market matches on one thread; every instrument is on its shard 0.
            entry.put("shard", 0);
        }
        return instruments;
    }

    private static ObjectNode session(final ObjectNode session, final String targetCompId) {
        session.put("target-comp-id", targetCompId);
        session.put("heartbeat-interval", HEARTBEAT_SECONDS);
        session.put("cancel-on-disconnect", false);
        return session;
    }

    private static ObjectNode settings(final String marketYaml) {
        try {
            final JsonNode market = YAML.readTree(marketYaml).path("market");
            return market.isObject() ? (ObjectNode) market : NODES.objectNode();
        } catch (final JsonProcessingException e) {
            throw new IllegalArgumentException("market.yaml is not YAML", e);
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
     */
    public record Ports(int orderEntry, int marketData, int dropCopy, int web) { }
}

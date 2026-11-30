/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.market;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.soliscode.simulator.config.Deployment;

/**
 * The settings a release of the market reads, as the release publishes
 * them (market release 0.1.22, M-17): {@value #CATALOG} in the market's
 * jar, giving each setting's key, type, default, and where it applies.
 *
 * <p>A bundle that launches the market sets every one of them in its
 * {@code market.yaml}, or names it under {@value #LEFT_OUT}{@code :}
 * with the reason, so that the market it describes does not change when
 * a release changes a default (F-010 R-06a, T-0079). The settings the
 * simulator writes itself ({@link MarketConfiguration#refusals}) count
 * as set. {@link #check} says where a {@code market.yaml} falls short:
 * a setting neither set nor left out, a setting the release does not
 * have, and a name under {@value #LEFT_OUT}{@code :} that names nothing
 * the release has. So moving to a new release says which settings are
 * new and which are gone.
 *
 * <p>Under {@value #LEFT_OUT}{@code :} a key is written as the release
 * writes it, {@code {n}} included, or as a prefix ending {@code .*}, for
 * every setting under it. A setting given a value is set even when a
 * prefix left out covers it.
 *
 * <p>With binary order entry on, which the simulator switches on for a
 * deployment with a population on {@code fixp-1.1} (T-0138), a name under
 * {@value #LEFT_OUT}{@code :} may not cover a setting under {@value
 * #FIXP}: the market reads them all then.
 */
public final class MarketSettings {

    /** Where a release of the market keeps the list of its settings, in its jar. */
    public static final String CATALOG = "META-INF/market-settings.json";
    /** The part of {@code market.yaml} that names the settings a bundle leaves out. Not passed to the market. */
    public static final String LEFT_OUT = "left-out";
    /** The prefix of binary order entry's settings, which are read when it is on (T-0138). */
    static final String FIXP = "market.order-entry.fixp.";
    /** Every setting under a prefix, as {@value #LEFT_OUT} names it. */
    private static final String UNDER = ".*";
    /** A key's part that stands for a number: {@code shard-{n}}. */
    private static final String NUMBER = "{n}";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private final String release;
    private final List<Setting> settings;

    private MarketSettings(final String releaseArg, final List<Setting> settingsArg) {
        this.release = releaseArg;
        this.settings = List.copyOf(settingsArg);
    }

    /**
     * The list a market's jar publishes.
     *
     * @param jar the market's executable jar
     * @return the settings the jar's release reads
     * @throws MarketSettingsException if the jar cannot be read or
     *                                 publishes no list
     */
    public static MarketSettings of(final Path jar) {
        Objects.requireNonNull(jar, "jar");
        if (!Files.isRegularFile(jar)) {
            throw new MarketSettingsException("the market's jar " + jar + " does not exist, so its settings cannot "
                    + "be checked");
        }
        try (JarFile file = new JarFile(jar.toFile())) {
            final JarEntry entry = file.getJarEntry(CATALOG);
            if (entry == null) {
                throw new MarketSettingsException("the market's jar " + jar + " publishes no list of its settings ("
                        + CATALOG + "), so a market.yaml cannot be checked against it; the market's releases have "
                        + "one from 0.1.22");
            }
            try (InputStream in = file.getInputStream(entry)) {
                return parse(jar + "!/" + CATALOG, in.readAllBytes());
            }
        } catch (final IOException e) {
            throw new MarketSettingsException("cannot read " + jar + ": " + e.getMessage());
        }
    }

    /**
     * A list in the market's format.
     *
     * @param source where it came from, for messages
     * @param json   the list
     * @return the settings the list gives
     * @throws MarketSettingsException if it is not in that format
     */
    static MarketSettings parse(final String source, final byte[] json) {
        final JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (final IOException e) {
            throw new MarketSettingsException(source + " is not JSON: " + e.getMessage());
        }
        final JsonNode list = root == null ? null : root.get("settings");
        if (list == null || !list.isArray()) {
            throw new MarketSettingsException(source + " holds no settings list");
        }
        final List<Setting> settings = new ArrayList<>();
        for (final JsonNode entry : list) {
            final String key = entry.path("key").asText("");
            if (!key.startsWith("market.")) {
                throw new MarketSettingsException(source + ": a setting's key does not start market.: " + entry);
            }
            final JsonNode value = entry.get("default");
            settings.add(new Setting(key, value == null || value.isNull() ? null : value.asText()));
        }
        final String release = root.path("venue").asText("market") + " " + root.path("version").asText("?");
        return new MarketSettings(release, settings);
    }

    /**
     * Everything wrong with a bundle's {@code market.yaml} as settings for
     * the market its deployment names: what {@link
     * MarketConfiguration#refusals} finds, and, for a bundle that launches
     * the market, what {@link #check} finds against the launched release.
     * Empty if nothing is.
     *
     * @param marketYaml the file's text, or {@code null} if the bundle has none
     * @param launch     the deployment's launch, or {@code null} if it
     *                   connects to a market already running
     * @param binaryOrderEntry whether the simulator switches the market's
     *                   binary order entry on, for a population on FIXP
     *                   order entry (T-0138)
     * @return each thing wrong, as a line beginning with the setting it is about
     */
    public static List<String> refusals(final @Nullable String marketYaml,
                                        final Deployment.@Nullable MarketLaunch launch,
                                        final boolean binaryOrderEntry) {
        if (marketYaml == null) {
            return launch == null ? List.of() : List.of("is missing: a bundle that launches the market sets every "
                    + "one of the market's settings in it, or names it as left out");
        }
        final List<String> refusals = MarketConfiguration.refusals(marketYaml);
        if (launch == null || !refusals.isEmpty()) {
            return refusals;
        }
        try {
            return of(MarketProcess.jar(launch)).check(marketYaml, binaryOrderEntry).refusals();
        } catch (final MarketSettingsException e) {
            return List.of(e.getMessage());
        }
    }

    /**
     * The release the list is of.
     *
     * @return the release's venue and version, as {@code market 0.1.22}
     */
    public String release() {
        return release;
    }

    /**
     * How many settings the release has.
     *
     * @return the number of settings in the list
     */
    public int size() {
        return settings.size();
    }

    /**
     * How a {@code market.yaml} covers the release's settings, for a market
     * without binary order entry. It must already have no {@link
     * MarketConfiguration#refusals}.
     *
     * @param marketYaml the file's text
     * @return what is wrong, and how many settings it sets, leaves out, and leaves to the simulator
     */
    public Check check(final String marketYaml) {
        return check(marketYaml, false);
    }

    /**
     * How a {@code market.yaml} covers the release's settings. It must
     * already have no {@link MarketConfiguration#refusals}.
     *
     * @param marketYaml       the file's text
     * @param binaryOrderEntry whether the simulator switches binary order
     *                         entry on (T-0138): then no setting under
     *                         {@value #FIXP} may be left out
     * @return what is wrong, and how many settings it sets, leaves out, and leaves to the simulator
     */
    public Check check(final String marketYaml, final boolean binaryOrderEntry) {
        Objects.requireNonNull(marketYaml, "marketYaml");
        final JsonNode root;
        try {
            root = YAML.readTree(marketYaml);
        } catch (final JsonProcessingException e) {
            return new Check(List.of("is not YAML: " + e.getOriginalMessage()), 0, 0, 0);
        }
        final List<String> refusals = new ArrayList<>();
        final @Nullable JsonNode market = root == null ? null : root.get("market");
        final Set<String> set = setKeys(market, refusals);
        final Set<String> owned = ownedKeys(market, set);
        final Set<String> leftOut = leftOut(root == null ? null : root.get(LEFT_OUT), set, refusals);
        if (binaryOrderEntry) {
            refuseFixpLeftOut(root == null ? null : root.get(LEFT_OUT), set, owned, refusals);
        }
        refuseUncovered(set, owned, leftOut, refusals);
        leftOut.removeAll(set);
        return new Check(refusals, set.size(), leftOut.size(), owned.size());
    }

    /** The settings {@code market.yaml}'s {@code market} gives a value, in the file's order. */
    private Set<String> setKeys(final @Nullable JsonNode market, final List<String> refusals) {
        final Set<String> set = new LinkedHashSet<>();
        if (market != null && market.isObject()) {
            for (final Iterator<Map.Entry<String, JsonNode>> fields = market.fields(); fields.hasNext(); ) {
                final Map.Entry<String, JsonNode> field = fields.next();
                walk("market." + field.getKey(), field.getValue(), set, refusals);
            }
        }
        return set;
    }

    /** The settings the simulator writes itself, of those {@code market.yaml} does not set. */
    private Set<String> ownedKeys(final @Nullable JsonNode market, final Set<String> set) {
        final Set<String> owned = new LinkedHashSet<>();
        for (final String key : MarketConfiguration.ownedKeys(market)) {
            final Setting setting = setting(key);
            if (setting != null && !set.contains(setting.key())) {
                owned.add(setting.key());
            }
        }
        return owned;
    }

    /** Refuse each of the release's settings that is neither set, written by the simulator, nor left out. */
    private void refuseUncovered(final Set<String> set, final Set<String> owned, final Set<String> leftOut,
                                 final List<String> refusals) {
        for (final Setting setting : settings) {
            if (!set.contains(setting.key()) && !owned.contains(setting.key()) && !leftOut.contains(setting.key())) {
                refusals.add(setting.key() + ": not set; set it, or name it under " + LEFT_OUT + ": with the reason ("
                        + (setting.defaultValue() == null ? release + " gives it no default"
                        : release + "'s default: " + setting.defaultValue()) + ")");
            }
        }
    }

    /** Note the setting at {@code path} as set, or find the settings under it. */
    private void walk(final String path, final JsonNode node, final Set<String> set, final List<String> refusals) {
        final Setting setting = setting(path);
        if (setting != null) {
            if (node.isNull()) {
                refusals.add(path + ": has no value; give it one, or name it under " + LEFT_OUT + ":");
            } else {
                set.add(setting.key());
            }
            return;
        }
        if (node.isObject() && leads(path)) {
            for (final Iterator<Map.Entry<String, JsonNode>> fields = node.fields(); fields.hasNext(); ) {
                final Map.Entry<String, JsonNode> field = fields.next();
                walk(path + "." + field.getKey(), field.getValue(), set, refusals);
            }
            return;
        }
        refusals.add(path + ": " + release + " has no such setting");
    }

    /** The settings {@value #LEFT_OUT} names, each with a reason. */
    private Set<String> leftOut(final @Nullable JsonNode names, final Set<String> set, final List<String> refusals) {
        final Set<String> leftOut = new LinkedHashSet<>();
        if (names == null || !names.isObject()) {
            return leftOut;
        }
        for (final Iterator<Map.Entry<String, JsonNode>> fields = names.fields(); fields.hasNext(); ) {
            final Map.Entry<String, JsonNode> field = fields.next();
            final String name = field.getKey();
            final boolean under = name.endsWith(UNDER);
            final String prefix = under ? name.substring(0, name.length() - UNDER.length()) + "." : name;
            final List<String> covered = settings.stream().map(Setting::key)
                    .filter(key -> under ? key.startsWith(prefix) : key.equals(name)).toList();
            if (covered.isEmpty()) {
                refusals.add(LEFT_OUT + ": " + name + ": " + release + " has no such setting");
            } else if (field.getValue().asText("").isBlank()) {
                refusals.add(LEFT_OUT + ": " + name + ": say why it is left out");
            } else if (!under && set.contains(name)) {
                refusals.add(LEFT_OUT + ": " + name + ": it is set as well");
            }
            leftOut.addAll(covered);
        }
        return leftOut;
    }

    /**
     * With binary order entry on (T-0138), each name under {@value #LEFT_OUT} that covers a setting under
     * {@value #FIXP} that is neither set nor written by the simulator, naming those it covers.
     */
    private void refuseFixpLeftOut(final @Nullable JsonNode names, final Set<String> set, final Set<String> owned,
                                   final List<String> refusals) {
        if (names == null || !names.isObject()) {
            return;
        }
        for (final Iterator<String> fields = names.fieldNames(); fields.hasNext(); ) {
            final String name = fields.next();
            final boolean under = name.endsWith(UNDER);
            final String prefix = under ? name.substring(0, name.length() - UNDER.length()) + "." : name;
            final List<String> covered = settings.stream().map(Setting::key)
                    .filter(key -> key.startsWith(FIXP) && (under ? key.startsWith(prefix) : key.equals(name)))
                    .filter(key -> !set.contains(key) && !owned.contains(key)).toList();
            if (!covered.isEmpty()) {
                refusals.add(LEFT_OUT + ": " + name + ": binary order entry is on, as a population's order entry "
                        + "is FIXP, so the market reads " + String.join(", ", covered) + "; set "
                        + (covered.size() == 1 ? "it" : "them"));
            }
        }
    }

    /** The setting {@code path} names, if it names one. */
    private @Nullable Setting setting(final String path) {
        final String[] parts = path.split("\\.");
        for (final Setting setting : settings) {
            final String[] keyParts = setting.key().split("\\.");
            if (keyParts.length == parts.length && matches(keyParts, parts)) {
                return setting;
            }
        }
        return null;
    }

    /** Whether some setting lies under {@code path}. */
    private boolean leads(final String path) {
        final String[] parts = path.split("\\.");
        for (final Setting setting : settings) {
            final String[] keyParts = setting.key().split("\\.");
            if (keyParts.length > parts.length && matches(keyParts, parts)) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code parts} are the first parts of a key, {@code {n}} matching a number. */
    private static boolean matches(final String[] keyParts, final String[] parts) {
        for (int i = 0; i < parts.length; i++) {
            final String keyPart = keyParts[i];
            final int number = keyPart.indexOf(NUMBER);
            if (number < 0) {
                if (!keyPart.equals(parts[i])) {
                    return false;
                }
            } else if (!parts[i].matches(Pattern.quote(keyPart.substring(0, number)) + "[0-9]+"
                    + Pattern.quote(keyPart.substring(number + NUMBER.length())))) {
                return false;
            }
        }
        return true;
    }

    /**
     * How a {@code market.yaml} covers a release's settings.
     *
     * @param refusals what is wrong; empty if nothing is
     * @param set      the settings it gives a value
     * @param leftOut  the settings it names as left out, and does not set
     * @param owned    the settings the simulator writes, which it does not set
     */
    public record Check(List<String> refusals, int set, int leftOut, int owned) {

        /**
         * Keeps a copy of the refusals.
         *
         * @param refusals what is wrong; empty if nothing is
         * @param set      the settings it gives a value
         * @param leftOut  the settings it names as left out, and does not set
         * @param owned    the settings the simulator writes, which it does not set
         */
        public Check {
            refusals = List.copyOf(refusals);
        }
    }

    /** One setting: its key, as the release writes it, and its default as text, or {@code null} for none. */
    private record Setting(String key, @Nullable String defaultValue) { }
}

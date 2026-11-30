/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.market;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.config.Deployment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link MarketSettings} (T-0079): a bundle that launches
 * the market sets every setting the release lists, or names it as left
 * out with the reason; a setting the release does not have, and a name
 * left out that names nothing, are refused.
 */
final class MarketSettingsTest {

    /** A release's list, in the market's format (market release 0.1.22). */
    static final String CATALOG = """
            { "venue": "market", "version": "9.9.9", "format": 1, "settings": [
              { "key": "market.instruments", "type": "list", "default": null },
              { "key": "market.sessions.list", "type": "list", "default": null },
              { "key": "market.sessions.acceptor-comp-id", "type": "string", "default": "MARKET" },
              { "key": "market.sessions.max-auth-failures", "type": "integer", "default": "5" },
              { "key": "market.market-data.depth", "type": "integer", "default": "10" },
              { "key": "market.md-fix.dialects", "type": "map", "default": "{}" },
              { "key": "market.cluster.base-port", "type": "integer", "default": null },
              { "key": "market.cluster.shard-{n}.dir", "type": "string", "default": null },
              { "key": "market.clock.start", "type": "java.time.Instant", "default": null }
            ] }
            """;
    private static final MarketSettings SETTINGS = MarketSettings.parse("test", CATALOG.getBytes(
            StandardCharsets.UTF_8));
    private static final long SECOND = 1_000_000_000L;

    @TempDir
    private Path directory;

    @Test
    void shouldAcceptEverySettingSetOrLeftOut() {
        final MarketSettings.Check check = SETTINGS.check("""
                market:
                  market-data: { depth: 5 }
                  sessions: { max-auth-failures: 3 }
                  md-fix:
                    dialects: { custom: { base: fix.4.4.standard } }
                left-out:
                  market.cluster.*: only a cluster reads them
                  market.clock.start: the machine's time
                """);

        assertThat(check.refusals()).isEmpty();
        assertThat(check.set()).isEqualTo(3);
        assertThat(check.leftOut()).isEqualTo(3);
        assertThat(check.owned()).isEqualTo(3);
        assertThat(SETTINGS.release()).isEqualTo("market 9.9.9");
        assertThat(SETTINGS.size()).isEqualTo(9);
    }

    @Test
    void shouldCountTheClocksAnchorAsTheSimulatorsWhenTheBundleMovesTheClock() {
        final MarketSettings clock = MarketSettings.parse("test", """
                { "venue": "market", "version": "9.9.9", "format": 1, "settings": [
                  { "key": "market.clock.start", "type": "java.time.Instant", "default": null },
                  { "key": "market.clock.anchor", "type": "java.time.Instant", "default": null }
                ] }
                """.getBytes(StandardCharsets.UTF_8));

        final MarketSettings.Check moved = clock.check("market:\n  clock: { start: \"2026-10-27T13:25:00Z\" }\n");
        assertThat(moved.refusals()).isEmpty();
        assertThat(moved.owned()).isEqualTo(1);
        assertThat(clock.check("left-out:\n  market.clock.start: the machine's time\n").refusals())
                .as("a clock on the machine's time leaves the anchor to the bundle")
                .containsExactly("market.clock.anchor: not set; set it, or name it under left-out: with the reason "
                        + "(market 9.9.9 gives it no default)");
    }

    /** T-0138, F-010 R-06a and AC-29: with binary order entry on, none of its settings is left out. */
    @Test
    void shouldRefuseWithBinaryOrderEntryOnALeftOutNameCoveringItsSettings() {
        final MarketSettings fixp = MarketSettings.parse("test", """
                { "venue": "market", "version": "9.9.9", "format": 1, "settings": [
                  { "key": "market.order-entry.fixp.enabled", "type": "boolean", "default": "false" },
                  { "key": "market.order-entry.fixp.port", "type": "integer", "default": "9880" },
                  { "key": "market.order-entry.fixp.bind-host", "type": "string", "default": "0.0.0.0" },
                  { "key": "market.order-entry.fixp.keepalive.min", "type": "duration", "default": "100ms" },
                  { "key": "market.order-entry.fixp.keepalive.max", "type": "duration", "default": "60s" }
                ] }
                """.getBytes(StandardCharsets.UTF_8));
        final String leftOut = """
                left-out:
                  market.order-entry.fixp.*: read only when binary order entry is on
                """;
        final String someLeftOut = """
                market:
                  order-entry: { fixp: { bind-host: "127.0.0.1" } }
                left-out:
                  market.order-entry.fixp.keepalive.*: the defaults
                  market.order-entry.fixp.port: the simulator's
                """;

        assertThat(fixp.check(leftOut).refusals()).as("off").isEmpty();
        assertThat(fixp.check(leftOut).owned()).as("enabled and port, the simulator's").isEqualTo(2);
        assertThat(fixp.check(leftOut, true).refusals()).containsExactly("left-out: market.order-entry.fixp.*: "
                + "binary order entry is on, as a population's order entry is FIXP, so the market reads "
                + "market.order-entry.fixp.bind-host, market.order-entry.fixp.keepalive.min, "
                + "market.order-entry.fixp.keepalive.max; set them");
        assertThat(fixp.check(someLeftOut, true).refusals()).containsExactly("left-out: "
                + "market.order-entry.fixp.keepalive.*: binary order entry is on, as a population's order entry is "
                + "FIXP, so the market reads market.order-entry.fixp.keepalive.min, "
                + "market.order-entry.fixp.keepalive.max; set them");
        assertThat(fixp.check("""
                market:
                  order-entry: { fixp: { bind-host: "127.0.0.1", keepalive: { min: 100ms } } }
                left-out:
                  market.order-entry.fixp.keepalive.max: the default
                """, true).refusals()).containsExactly("left-out: market.order-entry.fixp.keepalive.max: binary "
                + "order entry is on, as a population's order entry is FIXP, so the market reads "
                + "market.order-entry.fixp.keepalive.max; set it");
        assertThat(fixp.check("""
                market:
                  order-entry: { fixp: { bind-host: "127.0.0.1", keepalive: { min: 100ms, max: 60s } } }
                """, true).refusals()).isEmpty();
    }

    @Test
    void shouldNameEverySettingNeitherSetNorLeftOut() {
        final MarketSettings.Check check = SETTINGS.check("""
                market:
                  md-fix: { dialects: {} }
                left-out:
                  market.cluster.*: only a cluster reads them
                """);

        assertThat(check.refusals()).containsExactly(
                "market.sessions.max-auth-failures: not set; set it, or name it under left-out: with the reason "
                        + "(market 9.9.9's default: 5)",
                "market.market-data.depth: not set; set it, or name it under left-out: with the reason "
                        + "(market 9.9.9's default: 10)",
                "market.clock.start: not set; set it, or name it under left-out: with the reason "
                        + "(market 9.9.9 gives it no default)");
    }

    @Test
    void shouldRefuseWhatTheReleaseDoesNotHave() {
        final MarketSettings.Check check = SETTINGS.check("""
                market:
                  market-data: { depth: 5, dpeth: 5 }
                  sessions: { max-auth-failures: ~ }
                  md-fix: { dialects: {} }
                  gone: true
                left-out:
                  market.cluster.*: only a cluster reads them
                  market.clock.start: ""
                  market.market-data.depth: set as well
                  market.gone.*: gone
                """);

        assertThat(check.refusals()).containsExactly(
                "market.market-data.dpeth: market 9.9.9 has no such setting",
                "market.sessions.max-auth-failures: has no value; give it one, or name it under left-out:",
                "market.gone: market 9.9.9 has no such setting",
                "left-out: market.clock.start: say why it is left out",
                "left-out: market.market-data.depth: it is set as well",
                "left-out: market.gone.*: market 9.9.9 has no such setting",
                "market.sessions.max-auth-failures: not set; set it, or name it under left-out: with the reason "
                        + "(market 9.9.9's default: 5)");
    }

    @Test
    void shouldReadANumberedKeyAsAnyNumber() {
        final MarketSettings.Check check = SETTINGS.check("""
                market:
                  market-data: { depth: 5 }
                  sessions: { max-auth-failures: 3 }
                  md-fix: { dialects: {} }
                  cluster:
                    base-port: 9000
                    shard-2: { dir: /cluster/2 }
                    shard-x: { dir: /cluster/x }
                left-out:
                  market.clock.start: the machine's time
                """);

        assertThat(check.refusals()).containsExactly("market.cluster.shard-x: market 9.9.9 has no such setting");
        assertThat(check.set()).isEqualTo(5);
    }

    @Test
    void shouldReadTheListFromTheMarketsJar() throws IOException {
        final Path jar = jar("with.jar", CATALOG);

        assertThat(MarketSettings.of(jar).size()).isEqualTo(9);
        assertThatThrownBy(() -> MarketSettings.of(jar("without.jar", null)))
                .isInstanceOf(MarketSettingsException.class)
                .hasMessageContaining("publishes no list of its settings (META-INF/market-settings.json)");
        assertThatThrownBy(() -> MarketSettings.of(directory.resolve("none.jar")))
                .isInstanceOf(MarketSettingsException.class).hasMessageContaining("does not exist");
    }

    @Test
    void shouldCheckABundleAgainstTheReleaseItLaunches() throws IOException {
        final Deployment.MarketLaunch launch = new Deployment.MarketLaunch(jar("market.jar", CATALOG), null,
                directory.resolve("market.yaml"), SECOND, SECOND, "1g");

        assertThat(MarketSettings.refusals(null, null, false)).isEmpty();
        assertThat(MarketSettings.refusals("market:\n  anything: 1\n", null, false)).as("a market already running")
                .isEmpty();
        assertThat(MarketSettings.refusals(null, launch, false)).singleElement().asString().startsWith("is missing");
        assertThat(MarketSettings.refusals("market:\n  instruments: []\n", launch, false)).singleElement().asString()
                .startsWith("market.instruments: the simulator writes it");
        // market.md-fix.dialects, in the list, is one the simulator writes (T-0136), so it counts as given.
        assertThat(MarketSettings.refusals("market:\n  market-data: { depth: 5 }\n", launch, false))
                .hasSize(4).allMatch(refusal -> refusal.contains(": not set;"));
    }

    @Test
    void shouldRefuseAListNotInTheMarketsFormat() {
        assertThatThrownBy(() -> parse("{ not json")).isInstanceOf(MarketSettingsException.class)
                .hasMessageStartingWith("list.json is not JSON: ");
        assertThatThrownBy(() -> parse("")).hasMessage("list.json holds no settings list");
        assertThatThrownBy(() -> parse("{ \"venue\": \"market\" }")).hasMessage("list.json holds no settings list");
        assertThatThrownBy(() -> parse("{ \"settings\": { \"key\": \"market.a\" } }"))
                .hasMessage("list.json holds no settings list");
        assertThatThrownBy(() -> parse("{ \"settings\": [ { \"key\": \"server.port\" } ] }"))
                .hasMessage("list.json: a setting's key does not start market.: {\"key\":\"server.port\"}");
    }

    @Test
    void shouldReadASettingWithNoDefaultInAListThatDoesNotNameItsRelease() {
        final MarketSettings unnamed = parse("{ \"settings\": [ { \"key\": \"market.a\" } ] }");

        assertThat(unnamed.release()).isEqualTo("market ?");
        assertThat(unnamed.check("").refusals()).containsExactly(
                "market.a: not set; set it, or name it under left-out: with the reason (market ? gives it no default)");
    }

    private static MarketSettings parse(final String json) {
        return MarketSettings.parse("list.json", json.getBytes(StandardCharsets.UTF_8));
    }

    /** A jar holding the list, or nothing much. */
    private Path jar(final String name, final @Nullable String catalog) throws IOException {
        final Path jar = directory.resolve(name);
        try (OutputStream file = Files.newOutputStream(jar); JarOutputStream out = new JarOutputStream(file)) {
            out.putNextEntry(new JarEntry(catalog == null ? "META-INF/other.txt" : MarketSettings.CATALOG));
            out.write((catalog == null ? "" : catalog).getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return jar;
    }
}

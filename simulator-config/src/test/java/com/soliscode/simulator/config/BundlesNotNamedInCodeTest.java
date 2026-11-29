/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * No code knows a scenario bundle (F-010 AC-11). A bundle is data: the
 * simulator runs it without any class, schema, or test fixture naming
 * it or, in production code, any of its symbols. Decided with the user
 * on 2026-10-14: production sources and resources, the schemas among
 * them, are scanned for each bundle's name and every symbol in its
 * instrument table; test sources only for the bundle's name, since
 * tests use common tickers such as AAPL as examples.
 *
 * <p>A symbol counts as named only in quotes, {@code "OPEN"} or {@code
 * 'OPEN'}, as code that names one writes it (decided with the user on
 * 2026-10-30, T-0088). With every stock an exchange lists, some tickers
 * are ordinary words of the code, such as OPEN, BID and RUN, which as
 * words name no symbol. The FIX dictionaries, copies of the standard's,
 * are not scanned for symbols: its enumeration values, such as {@code
 * "Z"}, are one or two letters in quotes, as some tickers are.
 *
 * <p>A few words the code quotes for its own meaning are also NYSE
 * tickers: {@code "A"} (FIX's ExecType values, A to H among them),
 * {@code "ALL"}, {@code "FIX"} and {@code "MD"} (decided with the user
 * on 2026-11-01, T-0090). {@link #CODE_WORDS} names each file and the
 * words it quotes so, and what they mean there; any other word, or the
 * same word in any other file, still fails.
 *
 * <p>The bundles are found in the repository's {@code scenarios/}
 * directory, so this test names none of them itself.
 */
final class BundlesNotNamedInCodeTest {

    private static final Set<String> SCANNED = Set.of("java", "json", "yaml", "yml", "xml", "properties", "csv",
            "txt", "md");
    /** What separates the words of a bundle's name; splitting on it drops trailing empty strings. */
    private static final Pattern WORD_SEPARATORS = Pattern.compile("[-_ ]+");
    /** Copies of a standard, not the project's own text: scanned for bundle names, not for symbols. */
    private static final Set<String> STANDARDS = Set.of("simulator-connector/src/main/resources/fix/FIX44.xml",
            // The standard FIX 5.0 SP2 dictionary, cut to the market-data messages (T-0136).
            "simulator-connector/src/main/resources/fix/FIX50SP2.xml");
    /**
     * Words the code quotes for its own meaning that are also tickers, by the file that quotes them: FIX's
     * ExecType values, A (Pending New) to H (Trade Cancel), as the FIX dictionary has them; the deployment's
     * topology A; the instruments selector ALL, which a scenario writes bare and a symbol list never does
     * ({@code [ALL]}, {@code EXPLICIT([ALL])}); the protocol's name in the market link's probe; and the
     * market-data session's kind, beside {@code "OE"}.
     */
    private static final Map<String, Set<String>> CODE_WORDS = Map.of(
            "simulator-agent-api/src/main/java/com/soliscode/simulator/agent/api/ExecType.java",
            Set.of("A", "B", "C", "D", "E", "F", "G", "H"),
            "simulator-config/src/main/resources/schemas/deployment.schema.json", Set.of("A"),
            "simulator-config/src/main/java/com/soliscode/simulator/config/ScenarioLoader.java", Set.of("ALL"),
            "simulator-app/src/main/java/com/soliscode/simulator/app/ArtioMarketLink.java", Set.of("FIX"),
            "simulator-connector/src/main/java/com/soliscode/simulator/connector/ArtioMarketConnector.java",
            Set.of("MD"));

    @Test
    void noSourceNamesABundleOrProductionCodeOneOfItsSymbols() throws IOException {
        final Path root = repositoryRoot();
        final List<Path> bundles;
        try (Stream<Path> entries = Files.list(root.resolve("scenarios"))) {
            bundles = entries.filter(BundleLoader::isBundle).sorted().toList();
        }
        assertThat(bundles).as("bundles in scenarios/").isNotEmpty();

        final List<String> found = new ArrayList<>();
        for (final Path bundle : bundles) {
            final String name = bundle.getFileName().toString();
            final Pattern bundleName = namePattern(name);
            final List<String> symbols = symbols(bundle.resolve(Bundle.INSTRUMENTS));
            final @Nullable Pattern symbol = symbols.isEmpty() ? null : symbolPattern(symbols);
            for (final Path file : sources(root, "main")) {
                final String text = Files.readString(file, StandardCharsets.UTF_8);
                report(found, root, file, name, bundleName, text);
                final String relative = root.relativize(file).toString();
                if (symbol != null && !STANDARDS.contains(relative)) {
                    final @Nullable String named = namedSymbol(relative, text, symbol);
                    if (named != null) {
                        found.add(relative + " names " + named + ", a symbol of " + name);
                    }
                }
            }
            for (final Path file : sources(root, "test")) {
                report(found, root, file, name, bundleName, Files.readString(file, StandardCharsets.UTF_8));
            }
        }

        assertThat(found).as("sources that name a bundle, or production sources that name its symbols").isEmpty();
    }

    @Test
    void theScanFindsANameWrittenAnyOfTheUsualWays() {
        final Pattern pattern = namePattern("some-bundle");

        assertThat(List.of("some-bundle", "SOME_BUNDLE", "SomeBundle", "some bundle", "someBundle"))
                .allMatch(text -> pattern.matcher(text).find());
        assertThat(pattern.matcher("somebody bundled").find()).isFalse();
    }

    @Test
    void theScanFindsAQuotedSymbolButNotTheSameWordUnquoted() {
        final Pattern pattern = symbolPattern(List.of(Pattern.quote("META"), Pattern.quote("OPEN")));

        assertThat(List.of("\"META\"", "symbol = 'OPEN';", "List.of(\"OPEN\")"))
                .allMatch(text -> pattern.matcher(text).find());
        // T-0079: the market's jar keeps its settings list under META-INF; T-0088: OPEN is a word of the code.
        assertThat(List.of("META-INF/market-settings.json", "symbol: META", "Phase.OPEN", "\"OPENING\"",
                "\"META-INF\""))
                .noneMatch(text -> pattern.matcher(text).find());
    }

    @Test
    void aCodeWordPassesOnlyInTheFilesThatQuoteItForTheirOwnMeaning() {
        final Pattern pattern = symbolPattern(List.of(Pattern.quote("ALL"), Pattern.quote("META")));
        final String loader = "simulator-config/src/main/java/com/soliscode/simulator/config/ScenarioLoader.java";

        assertThat(namedSymbol(loader, "if (\"ALL\".equals(text))", pattern)).isNull();
        assertThat(namedSymbol(loader, "\"ALL\" or \"META\"", pattern)).isEqualTo("META");
        assertThat(namedSymbol("simulator-app/src/main/java/Other.java", "\"ALL\"", pattern)).isEqualTo("ALL");
    }

    @Test
    void everyCodeWordIsStillQuotedInItsFile() throws IOException {
        final Path root = repositoryRoot();
        final Set<String> tickers = new HashSet<>();
        try (Stream<Path> entries = Files.list(root.resolve("scenarios"))) {
            for (final Path bundle : entries.filter(BundleLoader::isBundle).toList()) {
                tickers.addAll(rawSymbols(bundle.resolve(Bundle.INSTRUMENTS)));
            }
        }
        final List<String> stale = new ArrayList<>();
        for (final var entry : CODE_WORDS.entrySet()) {
            final Path file = root.resolve(entry.getKey());
            final String text = Files.exists(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
            for (final String word : entry.getValue()) {
                if (!symbolPattern(List.of(Pattern.quote(word))).matcher(text).find()) {
                    stale.add(entry.getKey() + " no longer quotes " + word);
                }
                if (!tickers.contains(word)) {
                    stale.add(word + " is no longer a symbol of any bundle");
                }
            }
        }
        assertThat(stale).as("CODE_WORDS entries to remove").isEmpty();
    }

    /** The first symbol the file names, past the words {@link #CODE_WORDS} gives it; null if none. */
    private static @Nullable String namedSymbol(final String file, final String text, final Pattern symbol) {
        final Matcher matcher = symbol.matcher(text);
        while (matcher.find()) {
            final String word = matcher.group(2);
            if (!CODE_WORDS.getOrDefault(file, Set.of()).contains(word)) {
                return word;
            }
        }
        return null;
    }

    /** The symbols, each in double or single quotes on its own, as code that names one writes it. */
    private static Pattern symbolPattern(final List<String> quotedSymbols) {
        return Pattern.compile("([\"'])(" + String.join("|", quotedSymbols) + ")\\1");
    }

    /** The bundle's name, in any case, with its words joined by a hyphen, an underscore, a space, or nothing. */
    private static Pattern namePattern(final String name) {
        final String[] words = WORD_SEPARATORS.split(name.toLowerCase(Locale.ROOT));
        return Pattern.compile("(?i)\\b" + String.join("[-_ ]?", words) + "\\b");
    }

    private static void report(final List<String> found, final Path root, final Path file, final String name,
                               final Pattern bundleName, final String text) {
        if (bundleName.matcher(text).find()) {
            found.add(root.relativize(file) + " names the bundle " + name);
        }
    }

    /** The symbols of an instrument table, each quoted for a pattern. */
    private static List<String> symbols(final Path table) throws IOException {
        return rawSymbols(table).stream().map(Pattern::quote).toList();
    }

    /** The symbols of an instrument table: its first column, past comments and the header. */
    private static List<String> rawSymbols(final Path table) throws IOException {
        if (!Files.exists(table)) {
            return List.of();
        }
        return Files.readAllLines(table, StandardCharsets.UTF_8).stream()
                .filter(line -> !line.isBlank() && !line.startsWith("#"))
                .skip(1)
                .map(line -> line.split(",", 2)[0].trim().replace("\"", ""))
                .filter(symbol -> !symbol.isEmpty())
                .toList();
    }

    /** Every text file under {@code simulator-*}{@code /src/<set>}, outside build output. */
    private static List<Path> sources(final Path root, final String set) {
        try (Stream<Path> modules = Files.list(root)) {
            final List<Path> files = new ArrayList<>();
            for (final Path module : modules.filter(m -> m.getFileName().toString().startsWith("simulator-")
                    && Files.isDirectory(m.resolve("src").resolve(set))).sorted().toList()) {
                try (Stream<Path> walk = Files.walk(module.resolve("src").resolve(set))) {
                    walk.filter(Files::isRegularFile).filter(BundlesNotNamedInCodeTest::scanned).forEach(files::add);
                }
            }
            return files;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean scanned(final Path file) {
        final String name = file.getFileName().toString();
        final int dot = name.lastIndexOf('.');
        return dot > 0 && SCANNED.contains(name.substring(dot + 1));
    }

    /** The repository's root: the module's parent, where {@code scenarios/} is. */
    private static Path repositoryRoot() {
        for (@Nullable Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            if (Files.isDirectory(dir.resolve("scenarios"))) {
                return dir;
            }
        }
        throw new IllegalStateException("no directory above " + Path.of("").toAbsolutePath() + " holds scenarios/");
    }
}

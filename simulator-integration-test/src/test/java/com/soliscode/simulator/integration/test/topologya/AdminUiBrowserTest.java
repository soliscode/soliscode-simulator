/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.assertions.LocatorAssertions;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.MouseButton;
import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.service.OrchestratorApplication;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;

/**
 * The admin interface in a browser (T-0065), as an operator uses it:
 * the orchestrator service in this JVM, the webui monolith with this
 * build's plugin jar and application definition as a separate process,
 * the framework's browser shell, and headless Chrome driven by
 * Playwright. A bundle is listed, started from its row, watched while
 * its agents trade, and stopped from the run's row.
 *
 * <p>Runs in every {@code verify}, by the user's decision of 2026-10-15,
 * and fails, saying what is missing, without its prerequisites. Everything
 * of the webui framework's comes from one release, {@code webui.version}
 * (T-0068), never from a checkout: the monolith is the release's executable
 * jar, which the build copies out of the local Maven repository
 * ({@code webui.monolith.jar}), and the shell is built for
 * {@code ws://localhost:8090/swp} in the release's source, checked out from
 * its tag ({@code webui.dir}, {@code ~/.soliscode/webui-src/<version>}),
 * whose {@code node_modules} provide {@code vite preview}. It also needs
 * Chrome, and ports 8090 and 4174 free. The shell's gateway port is fixed
 * when it is built, so the monolith must be on 8090.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
final class AdminUiBrowserTest {

    private static final Logger LOG = LoggerFactory.getLogger(AdminUiBrowserTest.class);
    private static final int MONOLITH_PORT = 8090;
    private static final int SHELL_PORT = 4174;
    private static final String SWP_URL = "ws://localhost:" + MONOLITH_PORT + "/swp";
    private static final String BUNDLE = "browser-test";
    private static final String BUNDLES = "panel.bundles";
    private static final String RUNS = "panel.runs";
    private static final String AGENTS = "panel.agents";
    private static final String MARKET_LOG = "panel.market-log";
    private static final Map<String, String> TITLES = Map.of(BUNDLES, "Bundles", RUNS, "Runs", AGENTS, "Agents",
            MARKET_LOG, "Market Log");
    private static final Duration START_LIMIT = Duration.ofSeconds(120);
    private static final double UI_TIMEOUT_MS = 30_000;

    private static @Nullable ConfigurableApplicationContext service;
    private static final List<Process> PROCESSES = new ArrayList<>();
    private static @Nullable Playwright playwright;
    private static @Nullable Browser browser;
    private static @Nullable Page page;
    private static @Nullable Path work;
    private static String runId = "";

    @BeforeAll
    static void startTheStack() throws Exception {
        final String release = property("webui.version");
        final Path webui = Path.of(property("webui.dir")).toAbsolutePath().normalize();
        final Path monolithJar = Path.of(property("webui.monolith.jar"));
        final Path demo = webui.resolve("client/apps/demo");
        final Path vite = demo.resolve("node_modules/.bin/vite");
        final Path pluginJar = Path.of(property("admin-ui.plugin.jar"));
        final Path definition = Path.of(property("admin-ui.definition"));
        require(Files.isRegularFile(monolithJar), "the monolith of webui release " + release + " is not at "
                + monolithJar + ": the build copies com.soliscode.webui:webui-monolith-app:" + release
                + " there from the local Maven repository, which needs the webui-release profile in"
                + " ~/.m2/settings.xml (build-and-test.md)");
        require(Files.isDirectory(webui), "the source of webui release " + release + " is not checked out at "
                + webui + ": git -C <webui checkout> worktree add --detach " + webui + " v" + release
                + ", then build the shell there (" + shellCommand() + ")");
        require(Files.isRegularFile(vite), "the dependencies of webui release " + release
                + " are not installed: " + vite + " (in " + webui + ": " + shellCommand() + ")");
        require(shellBuiltFor(demo.resolve("dist")), "the shell of webui release " + release + " in "
                + demo.resolve("dist") + " is not built for " + SWP_URL + " (in " + webui + ": " + shellCommand()
                + ")");
        require(Files.isRegularFile(pluginJar), "the plugin jar is not built: " + pluginJar);
        require(free(MONOLITH_PORT) && free(SHELL_PORT), "ports " + MONOLITH_PORT + " and " + SHELL_PORT
                + " must be free: the shell is built to reach the monolith on " + MONOLITH_PORT);

        work = Files.createTempDirectory("simulator-admin-ui-");
        final Path bundles = Files.createDirectories(work.resolve("bundles"));
        writeBundle(bundles.resolve(BUNDLE));
        final Path plugins = Files.createDirectories(work.resolve("plugins"));
        Files.copy(pluginJar, plugins.resolve(pluginJar.getFileName()));

        service = OrchestratorApplication.start(0, bundles, work.resolve("runs"), 50, ArtioMarketLink::connect);
        final int servicePort = ((WebServerApplicationContext) service).getWebServer().getPort();

        final ProcessBuilder monolith = new ProcessBuilder(javaCommand(), "-jar", monolithJar.toString(),
                "--spring.profiles.active=dev", "--server.port=" + MONOLITH_PORT,
                "--webui.metadata.bundled=file:" + definition.toAbsolutePath())
                .redirectErrorStream(true).redirectOutput(work.resolve("monolith.log").toFile());
        monolith.environment().putAll(Map.of("SIMULATOR_SERVICE_URL", "http://127.0.0.1:" + servicePort,
                "WEBUI_PLUGINS_DIR", plugins.toString()));
        PROCESSES.add(monolith.start());
        final ProcessBuilder shell = new ProcessBuilder(vite.toString(), "preview", "--port",
                Integer.toString(SHELL_PORT), "--strictPort", "--host", "127.0.0.1")
                .directory(demo.toFile()).redirectErrorStream(true).redirectOutput(work.resolve("shell.log").toFile());
        shell.environment().put("VITE_SWP_URL", SWP_URL);
        PROCESSES.add(shell.start());
        awaitHttp("http://127.0.0.1:" + MONOLITH_PORT + "/actuator/health");
        awaitHttp("http://127.0.0.1:" + SHELL_PORT + "/shell.html");

        playwright = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
        browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setChannel("chrome").setHeadless(true));
        page = browser.newPage(new Browser.NewPageOptions().setViewportSize(1600, 1000));
        page.setDefaultTimeout(UI_TIMEOUT_MS);
        page.navigate("http://localhost:" + SHELL_PORT + "/shell.html");
        assertThat(page.getByTestId("state")).hasText("connected");
        for (final String title : List.of("Bundles", "Runs", "Agents", "Market Log")) {
            openPanel(title);
        }
    }

    @AfterAll
    static void stopTheStack() throws IOException {
        final Browser open = browser;
        if (open != null) {
            open.close();
        }
        final Playwright driver = playwright;
        if (driver != null) {
            driver.close();
        }
        for (final Process process : PROCESSES) {
            process.destroy();
        }
        for (final Process process : PROCESSES) {
            try {
                if (!process.waitFor(30, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
        final ConfigurableApplicationContext running = service;
        if (running != null) {
            running.close();
        }
        final Path dir = work;
        if (dir != null) {
            LOG.info("Admin UI browser test: monolith log {}", dir.resolve("monolith.log"));
        }
    }

    @Test
    @Order(1)
    void theBundlesPanelShouldListTheBundle() {
        final Locator bundle = row(BUNDLES, BUNDLE);

        assertThat(cell(bundle, "valid")).hasText("true");
        assertThat(cell(bundle, "agents")).hasText("3");
        assertThat(cell(bundle, "launches")).hasText("true");
    }

    @Test
    @Order(2)
    void aRunStartedFromTheBundleRowShouldReachRunning() {
        runAction(row(BUNDLES, BUNDLE), "start");

        final Locator run = panel(RUNS).locator(".sc-row[data-key^=\"" + BUNDLE + "-\"]");
        assertThat(run).hasCount(1);
        runId = run.getAttribute("data-key");
        assertThat(cell(run, "state")).hasText("RUNNING",
                new LocatorAssertions.HasTextOptions().setTimeout(START_LIMIT.toMillis()));
        assertThat(cell(run, "agents")).hasText("3");
    }

    @Test
    @Order(3)
    void selectingTheRunShouldShowItsAgentsTradingAndItsMarketLog() {
        cell(row(RUNS, runId), "runId").click();

        final Locator agents = panel(AGENTS).locator(".sc-row");
        assertThat(agents).hasCount(3);
        Awaitility.await("fills shown for the market maker").atMost(Duration.ofSeconds(60))
                .pollInterval(Duration.ofMillis(500))
                .until(() -> fillsOf(agents) > 0L);
        // The market log's last lines: past start-up they are the market's trading, not VENUE_READY.
        final Locator log = panel(MARKET_LOG).locator(".sc-row .sc-cell[data-col=\"text\"]");
        Awaitility.await("the selected run's market log").atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofMillis(500)).until(() -> log.count() >= 10);
        assertThat(log.filter(new Locator.FilterOptions().setHasText("[market]")).first()).isVisible();
    }

    @Test
    @Order(4)
    void stoppingTheRunFromItsRowShouldFinishIt() {
        runAction(row(RUNS, runId), "stop");

        assertThat(cell(row(RUNS, runId), "state")).hasText("FINISHED");
        assertThat(cell(row(RUNS, runId), "failure")).hasText("");
    }

    /** The largest fill count any agent row shows. */
    private static long fillsOf(final Locator agents) {
        long most = 0L;
        for (final String text : agents.locator(".sc-cell[data-col=\"fills\"]").allInnerTexts()) {
            try {
                most = Math.max(most, Long.parseLong(text.trim().replace(",", "")));
            } catch (final NumberFormatException _) {
                // A cell not yet filled in: read again.
            }
        }
        return most;
    }

    /** Right-click a row, choose a row action, and confirm it. */
    private static void runAction(final Locator target, final String action) {
        target.locator(".sc-cell").first().click(new Locator.ClickOptions().setButton(MouseButton.RIGHT));
        page().locator(".sc-row-menu [data-action=\"" + action + "\"]").click();
        page().locator(".sc-confirm-action [data-confirm-action=\"run\"]").click();
        assertThat(page().locator(".sc-confirm-action")).hasCount(0);
    }

    /** Open a panel from the shell's catalog, as an operator does. */
    private static void openPanel(final String title) {
        page().getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Add Panel")).click();
        page().locator(".sc-catalog-dialog").getByText(title, new Locator.GetByTextOptions().setExact(true)).click();
        // The catalog is a drawer whose body takes clicks until it has closed.
        page().locator(".ant-drawer-open .ant-drawer-close").first().click();
        assertThat(page().locator(".ant-drawer-open")).hasCount(0);
        assertThat(page().locator(".sc-panel-tab", new Page.LocatorOptions().setHasText(title)).first()).isVisible();
    }

    /**
     * A panel, brought to the front: the panels open in one tab group,
     * and a panel in a background tab is not rendered.
     */
    private static Locator panel(final String id) {
        final Locator panel = page().locator("[data-sc-panel=\"" + id + "\"]");
        try {
            if (!panel.isVisible()) {
                // The title itself: the tab's middle is near its pop-out and close buttons.
                page().locator(".sc-panel-tab").getByText(TITLES.get(id), new Locator.GetByTextOptions()
                        .setExact(true)).first().click(new Locator.ClickOptions().setTimeout(5_000));
            }
            assertThat(panel).isVisible();
        } catch (final RuntimeException | AssertionError e) {
            final Path shot = Path.of("target", "admin-ui-" + id + ".png").toAbsolutePath();
            page().screenshot(new Page.ScreenshotOptions().setPath(shot));
            LOG.error("Panel {} not shown; the page is in {}", id, shot);
            throw e;
        }
        return panel;
    }

    private static Locator row(final String panelId, final String key) {
        return panel(panelId).locator(".sc-row[data-key=\"" + key + "\"]");
    }

    private static Locator cell(final Locator row, final String column) {
        return row.locator(".sc-cell[data-col=\"" + column + "\"]");
    }

    private static Page page() {
        return Objects.requireNonNull(page, "page");
    }

    /** A bundle of two instruments, a maker and two noise traders, launching the build's market release. */
    private static void writeBundle(final Path bundle) throws IOException {
        Files.createDirectories(bundle);
        Files.writeString(bundle.resolve("scenario.yaml"), """
                schema_version: 1
                scenario: { id: %s, duration: ongoing, seed: 65 }
                instruments:
                  - { id: AAA, starting_price: 100.00, tick_size: 0.01 }
                  - { id: BBB, starting_price: 50.00, tick_size: 0.01 }
                populations:
                  makers:
                    kind: MarketMakerAgent
                    count: 1
                    instruments: ALL
                    parameters: { half_spread_ticks: 2, quote_size: 100, inventory_limit: 5000,
                                  requote_interval: 250ms }
                  noise:
                    kind: NoiseAgent
                    count: 2
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 4, order_size: 10, order_type: MARKET }
                """.formatted(BUNDLE));
        Files.writeString(bundle.resolve("deployment.yaml"), """
                schema_version: 1
                deployment:
                  market:
                    launch: { release: %s, ready_timeout: 90s }
                """.formatted(property("market.version")));
        LaunchedMarketSettings.writeTo(bundle);
    }

    /** Whether the shell's built bundle dials the monolith's port. */
    private static boolean shellBuiltFor(final Path dist) throws IOException {
        if (!Files.isDirectory(dist.resolve("assets"))) {
            return false;
        }
        try (Stream<Path> assets = Files.list(dist.resolve("assets"))) {
            for (final Path asset : assets.filter(p -> p.getFileName().toString().startsWith("swp.worker"))
                    .filter(p -> p.toString().endsWith(".js")).toList()) {
                if (Files.readString(asset, StandardCharsets.UTF_8).contains(SWP_URL)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void awaitHttp(final String url) {
        // HTTP/1.1: the vite preview of webui release 0.1.2 never answers the h2c upgrade an HTTP/2 client sends.
        final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        Awaitility.await("ready: " + url).atMost(START_LIMIT).pollInterval(Duration.ofMillis(250))
                .ignoreExceptions().until(() -> http.send(HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(2)).build(), HttpResponse.BodyHandlers.discarding())
                        .statusCode() == 200);
    }

    /** Whether nothing answers on the port, on either loopback address. */
    private static boolean free(final int port) {
        for (final String host : List.of("127.0.0.1", "::1")) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), 500);
                return false;
            } catch (final IOException _) {
                // Nothing there.
            }
        }
        return true;
    }

    private static String javaCommand() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    /** The commands that build the release's shell for the monolith's port, in its source. */
    private static String shellCommand() {
        return "pnpm install --frozen-lockfile && VITE_SWP_URL=" + SWP_URL + " pnpm build";
    }

    private static String property(final String name) {
        return Objects.requireNonNull(System.getProperty(name), name + ", which the build passes to the tests");
    }

    private static void require(final boolean condition, final String what) {
        if (!condition) {
            throw new IllegalStateException("AdminUiBrowserTest cannot run: " + what);
        }
    }
}

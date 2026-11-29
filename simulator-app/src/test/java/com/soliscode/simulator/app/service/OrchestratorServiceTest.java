/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.app.MarketLink;
import com.soliscode.simulator.app.ScenarioRunException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The orchestrator service's HTTP API (T-0065), through a real server on
 * a free port, with bundles that connect to a market that is not there:
 * every route, the refusals, and one active run at a time. Runs against a
 * market the service starts are covered by the integration tests.
 */
final class OrchestratorServiceTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long WAIT_NANOS = TimeUnit.SECONDS.toNanos(20);
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    @TempDir
    private Path directory;

    private volatile MarketLink link = new RefusingLink();
    private ConfigurableApplicationContext service;
    private HttpClient http;
    private String base;

    @BeforeEach
    void startService() throws IOException {
        bundle("good", "5s");
        bundle("other", "5s");
        Files.createDirectories(directory.resolve("bundles/broken"));
        Files.writeString(directory.resolve("bundles/broken/scenario.yaml"), "schema_version: 1\n");
        Files.writeString(directory.resolve("bundles/broken/deployment.yaml"), "schema_version: 1\n");
        service = OrchestratorApplication.start(0, directory.resolve("bundles"), directory.resolve("runs"), 50,
                address -> link);
        final int port = ((WebServerApplicationContext) service).getWebServer().getPort();
        base = "http://127.0.0.1:" + port + "/api";
        http = HttpClient.newHttpClient();
    }

    @AfterEach
    void stopService() {
        if (service != null) {
            service.close();
        }
    }

    @Test
    void shouldListAndValidateBundlesByName() throws Exception {
        final JsonNode bundles = get("/bundles", 200);

        assertThat(bundles).hasSize(3);
        assertThat(bundles.get(0).path("name").asText()).isEqualTo("broken");
        assertThat(bundles.get(0).path("valid").asBoolean()).isFalse();
        assertThat(bundles.get(0).path("problems").get(0).asText()).startsWith("scenario.yaml");
        assertThat(bundles.get(1).path("name").asText()).isEqualTo("good");
        assertThat(bundles.get(1).path("valid").asBoolean()).isTrue();
        assertThat(bundles.get(1).path("scenarioId").asText()).isEqualTo("good");
        assertThat(bundles.get(1).path("agents").asInt()).isEqualTo(1);
        assertThat(bundles.get(1).path("launches").asBoolean()).isFalse();

        assertThat(post("/bundles/good/validate", "", 200).path("valid").asBoolean()).isTrue();
        assertThat(post("/bundles/nothing/validate", "", 404).path("code").asText()).isEqualTo("NO_SUCH_BUNDLE");
        assertThat(post("/bundles/-good/validate", "", 404).path("code").asText()).isEqualTo("NO_SUCH_BUNDLE");
        // A name that is a path never reaches the service: the server refuses an encoded slash itself.
        assertThat(http.send(HttpRequest.newBuilder(URI.create(base + "/bundles/..%2Fbundles%2Fgood/validate"))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
                .statusCode()).isEqualTo(400);
    }

    @Test
    void shouldRunABundleAndReportItsFailure() throws Exception {
        final JsonNode started = post("/runs", "{\"bundle\": \"good\"}", 201);
        final String runId = started.path("runId").asText();
        assertThat(runId).startsWith("good-");

        final JsonNode ended = awaitFinal(runId);

        assertThat(ended.path("state").asText()).isEqualTo("FAILED");
        assertThat(ended.path("failure").asText()).isEqualTo("the logon of SIM_AGENT1 was refused by the test");
        assertThat(get("/runs", 200)).hasSize(1);
        assertThat(get("/runs/" + runId + "/agents", 200)).isEmpty();
        assertThat(get("/runs/" + runId + "/market-log", 200)).isEmpty();
        assertThat(post("/runs/" + runId + "/stop", "", 200).path("state").asText()).isEqualTo("FAILED");
        assertThat(Instant.parse(ended.path("since").asText())).isNotNull();
    }

    @Test
    void shouldRefuseWhatCannotBeDone() throws Exception {
        assertThat(post("/runs", "{}", 400).path("code").asText()).isEqualTo("MISSING_BUNDLE");
        assertThat(post("/runs", "{\"bundle\": \"broken\"}", 409).path("code").asText())
                .isEqualTo("BUNDLE_INVALID");
        assertThat(post("/runs", "{\"bundle\": \"nothing\"}", 404).path("code").asText())
                .isEqualTo("NO_SUCH_BUNDLE");
        assertThat(get("/runs/none", 404).path("code").asText()).isEqualTo("NO_SUCH_RUN");
        assertThat(post("/runs/none/stop", "", 404).path("code").asText()).isEqualTo("NO_SUCH_RUN");
        assertThat(get("/runs/none/agents", 404).path("code").asText()).isEqualTo("NO_SUCH_RUN");
    }

    @Test
    void shouldHoldOneActiveRunAtATime() throws Exception {
        // The first run's logon is held until released, so it stays active.
        final CountDownLatch release = new CountDownLatch(1);
        link = new HoldingLink(release);
        final String first = post("/runs", "{\"bundle\": \"good\"}", 201).path("runId").asText();

        final JsonNode refused = post("/runs", "{\"bundle\": \"other\"}", 409);

        assertThat(refused.path("code").asText()).isEqualTo("RUN_ACTIVE");
        assertThat(refused.path("message").asText()).startsWith("run " + first + " is still CONNECTING");
        release.countDown();
        awaitFinal(first);
        link = new RefusingLink();
        assertThat(post("/runs", "{\"bundle\": \"other\"}", 201).path("runId").asText()).startsWith("other-");
        assertThat(get("/runs", 200)).hasSize(2);
    }

    private JsonNode awaitFinal(final String runId) throws Exception {
        final long deadline = System.nanoTime() + WAIT_NANOS;
        while (true) {
            final JsonNode status = get("/runs/" + runId, 200);
            final String state = status.path("state").asText();
            if ("FINISHED".equals(state) || "FAILED".equals(state)) {
                return status;
            }
            assertThat(System.nanoTime() - deadline).as("run " + runId + " ended in time").isNegative();
            LockSupport.parkNanos(POLL_NANOS);
        }
    }

    private JsonNode get(final String path, final int status) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(base + path)).GET(), status);
    }

    private JsonNode post(final String path, final String body, final int status) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)), status);
    }

    private JsonNode send(final HttpRequest.Builder request, final int status) throws Exception {
        final HttpResponse<String> response = http.send(request.timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (status != 0) {
            assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        }
        return JSON.readTree(response.body().isEmpty() ? "null" : response.body());
    }

    private void bundle(final String name, final String duration) throws IOException {
        final Path bundle = Files.createDirectories(directory.resolve("bundles").resolve(name));
        Files.writeString(bundle.resolve("scenario.yaml"), """
                schema_version: 1
                scenario: { id: %s, duration: %s }
                instruments: [ { id: AAA, starting_price: 10 } ]
                populations:
                  noise:
                    kind: NoiseAgent
                    count: 1
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                """.formatted(name, duration));
        Files.writeString(bundle.resolve("deployment.yaml"), """
                schema_version: 1
                deployment:
                  market: { connect_to: { host: 127.0.0.1, port_a: 9876, port_b: 9877 } }
                """);
    }

    /** A market whose logons wait until released, and are then refused. */
    private static final class HoldingLink implements MarketLink {

        private final CountDownLatch release;

        HoldingLink(final CountDownLatch releaseArg) {
            this.release = releaseArg;
        }

        @Override
        public MarketConnector open(final AgentId agent, final KernelHandle kernel, final MailboxSink mailbox) {
            try {
                release.await(WAIT_NANOS, TimeUnit.NANOSECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new ScenarioRunException("the logon of " + agent.value() + " was released and refused");
        }

        @Override
        public boolean drop(final AgentId agent) {
            // Opens no connector, so has none to drop.
            return false;
        }

        @Override
        public boolean reconnects() {
            return true;
        }

        @Override
        public void close() {
            // Nothing held.
        }
    }

    /** A market that refuses every logon. */
    private static final class RefusingLink implements MarketLink {

        @Override
        public MarketConnector open(final AgentId agent, final KernelHandle kernel, final MailboxSink mailbox) {
            throw new ScenarioRunException("the logon of " + agent.value() + " was refused by the test");
        }

        @Override
        public boolean drop(final AgentId agent) {
            // Opens no connector, so has none to drop.
            return false;
        }

        @Override
        public boolean reconnects() {
            return true;
        }

        @Override
        public void close() {
            // Nothing held.
        }
    }
}

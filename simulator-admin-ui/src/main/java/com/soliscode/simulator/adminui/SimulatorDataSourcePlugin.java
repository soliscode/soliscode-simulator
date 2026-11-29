/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.adminui;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.NotificationSeverity;
import com.soliscode.webui.datasource.spi.NotificationSpec;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * The admin interface's tables (F-010, T-0065): a pull source over the
 * simulator's orchestrator service. The host reads each table on its
 * {@code refreshMs} and diffs the answer; this plugin keeps no rows.
 *
 * <table>
 *   <caption>Tables</caption>
 *   <tr><th>Resource</th><th>Key</th><th>Read from</th><th>Scope</th></tr>
 *   <tr><td>{@code bundles}</td><td>{@code name}</td><td>{@code GET /api/bundles}</td><td>none</td></tr>
 *   <tr><td>{@code runs}</td><td>{@code runId}</td><td>{@code GET /api/runs}</td><td>none</td></tr>
 *   <tr><td>{@code agents}</td><td>{@code runId|agentId}</td><td>{@code GET /api/runs/{runId}/agents}</td>
 *       <td>{@code runId}, optional</td></tr>
 *   <tr><td>{@code market-log}</td><td>{@code runId|line}</td><td>{@code GET /api/runs/{runId}/market-log}</td>
 *       <td>{@code runId}, optional</td></tr>
 * </table>
 *
 * <p>The per-run tables serve every run's rows when no {@code runId}
 * scopes them, and an interface shows one run's by filtering on the
 * selected run: the framework scopes only a record view by a param, not a
 * table view.
 *
 * <p>A table is mapped to a resource by its id, with any {@code table.}
 * prefix taken off, or by a {@code table.<tableId>} config entry: the
 * monolith does not pass a table's {@code sourceOptions} on (the market's
 * admin interface found the same).
 *
 * <p>A run that fails after the plugin first sees the runs raises an
 * error notification, once.
 *
 * <p>Config: {@code serviceUrl} (required), {@code httpTimeoutMs} (default
 * 5000), {@code table.<tableId>}.
 */
public final class SimulatorDataSourcePlugin implements DataSourcePlugin {

    /** The plugin id an application definition's data source names. */
    public static final String PLUGIN_ID = "soliscode.agent-simulator";
    /** The scope param of the per-run tables. */
    public static final String RUN_ID = "runId";
    /** What every refused scope is told, whatever the cause: one reason, so it reveals nothing. */
    static final String REFUSED = "choose a run of this orchestrator service";

    /** Must equal the manifest's SolisCode-SPI-Version (the pom's solis.spi.version); PluginJarIT checks. */
    static final Version SPI_VERSION = Version.of(0, 5, 0);

    private static final Version PLUGIN_VERSION = Version.of(0, 1, 0);
    private static final String TABLE_PREFIX = "table.";
    private static final String KEY_SEPARATOR = "|";
    private static final int LOG_LINES = 100;

    private final AtomicReference<HealthStatus> health = new AtomicReference<>(HealthStatus.down("not started"));
    private final Set<String> notified = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean runsSeen = new AtomicBoolean();
    private @Nullable PluginContext ctx;
    private @Nullable String serviceUrl;
    private Duration timeout = Duration.ofMillis(OrchestratorClient.DEFAULT_HTTP_TIMEOUT_MS);
    private volatile @Nullable OrchestratorClient client;

    /** Discovery instantiates it reflectively. */
    public SimulatorDataSourcePlugin() {
    }

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor(PLUGIN_ID, PLUGIN_VERSION, SPI_VERSION, Set.of(Capability.SNAPSHOT), Set.of(),
                null, Set.of(RUN_ID), Set.of());
    }

    @Override
    public void init(final PluginContext context) {
        this.ctx = context;
        this.serviceUrl = context.config().getString(OrchestratorClient.SERVICE_URL).filter(u -> !u.isBlank())
                .orElseThrow(() -> new IllegalStateException(PLUGIN_ID + " needs config '"
                        + OrchestratorClient.SERVICE_URL + "', the orchestrator service's address"));
        this.timeout = Duration.ofMillis(context.config().getLong(OrchestratorClient.HTTP_TIMEOUT_MS,
                OrchestratorClient.DEFAULT_HTTP_TIMEOUT_MS));
    }

    @Override
    public synchronized void start() {
        if (client == null) {
            final String url = serviceUrl;
            if (url == null) {
                throw new IllegalStateException(PLUGIN_ID + " was started before it was initialised");
            }
            client = new OrchestratorClient(url, timeout);
        }
        health.set(HealthStatus.up());
    }

    @Override
    public synchronized void stop() {
        final OrchestratorClient running = client;
        client = null;
        if (running != null) {
            running.close();
        }
        health.set(HealthStatus.down("stopped"));
    }

    @Override
    public HealthStatus health() {
        return health.get();
    }

    @Override
    public Optional<String> refuseScope(final TableSpec table, final FieldMap params) {
        final Resource resource = Resource.of(resourceName(table));
        if (resource != null && params.has(RUN_ID) && (!resource.scoped || runIdOf(params) == null)) {
            return Optional.of(REFUSED);
        }
        return Optional.empty();
    }

    @Override
    public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
        final OrchestratorClient service = client;
        if (service == null) {
            throw new IllegalStateException(PLUGIN_ID + " is not running");
        }
        final String name = resourceName(table);
        final Resource resource = Resource.of(name);
        if (resource == null) {
            throw new IllegalStateException(PLUGIN_ID + " serves no table '" + name + "'");
        }
        final String runId = runIdOf(request.params());
        if (request.params().has(RUN_ID) && (!resource.scoped || runId == null)) {
            // Params are untrusted: a scope this table does not take is refused on every read.
            throw new IllegalArgumentException(REFUSED);
        }
        final Map<RecordKey, FieldMap> rows = new LinkedHashMap<>();
        try {
            switch (resource) {
                case BUNDLES -> bundles(service, rows);
                case RUNS -> runs(service, rows);
                case AGENTS -> {
                    for (final String run : runIds(service, runId)) {
                        agents(service, run, rows);
                    }
                }
                case MARKET_LOG -> {
                    for (final String run : runIds(service, runId)) {
                        marketLog(service, run, rows);
                    }
                }
                default -> throw new IllegalStateException("unreachable");
            }
        } catch (final IOException e) {
            health.set(HealthStatus.down("the orchestrator service cannot be reached: " + e.getMessage()));
            throw new IllegalStateException("the orchestrator service cannot be reached", e);
        }
        health.set(HealthStatus.up());
        final List<Map.Entry<RecordKey, FieldMap>> limited = new ArrayList<>(rows.entrySet());
        final boolean truncated = limited.size() > request.maxRows();
        final Iterator<Map.Entry<RecordKey, FieldMap>> iterator = (truncated
                ? limited.subList(0, request.maxRows()) : limited).iterator();
        return new SnapshotResult() {
            @Override
            public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                return iterator;
            }

            @Override
            public boolean truncated() {
                return truncated;
            }

            @Override
            public void close() {
                // Nothing held: the rows were read whole.
            }
        };
    }

    private static void bundles(final OrchestratorClient service, final Map<RecordKey, FieldMap> rows)
            throws IOException {
        for (final JsonNode bundle : list(service.get("/bundles"))) {
            final String name = bundle.path("name").asText();
            final List<String> problems = new ArrayList<>();
            bundle.path("problems").forEach(p -> problems.add(p.asText()));
            rows.put(RecordKey.of(name), FieldMap.builder()
                    .string("name", name)
                    .bool("valid", bundle.path("valid").asBoolean())
                    .string("scenarioId", bundle.path("scenarioId").asText(""))
                    .int64("instruments", bundle.path("instruments").asLong())
                    .int64("agents", bundle.path("agents").asLong())
                    .bool("launches", bundle.path("launches").asBoolean())
                    .int64("problemCount", problems.size())
                    .string("problems", String.join("\n", problems))
                    .build());
        }
    }

    private void runs(final OrchestratorClient service, final Map<RecordKey, FieldMap> rows) throws IOException {
        final boolean firstRead = runsSeen.compareAndSet(false, true);
        for (final JsonNode run : list(service.get("/runs"))) {
            final String runId = run.path("runId").asText();
            final String state = run.path("state").asText();
            final String failure = run.path("failure").isTextual() ? run.path("failure").asText() : "";
            rows.put(RecordKey.of(runId), FieldMap.builder()
                    .string("runId", runId)
                    .string("bundle", run.path("bundle").asText())
                    .string("scenarioId", run.path("scenarioId").asText())
                    .string("state", state)
                    .string("since", run.path("since").asText())
                    .string("runDirectory", run.path("runDirectory").asText())
                    .bool("marketLaunched", run.path("marketLaunched").asBoolean())
                    .int64("marketPid", run.path("marketPid").asLong())
                    .int64("orderEntryPort", run.path("orderEntryPort").asLong())
                    .int64("marketDataPort", run.path("marketDataPort").asLong())
                    .int64("agents", run.path("agents").asLong())
                    .string("failure", failure)
                    .build());
            if ("FAILED".equals(state) && notified.add(runId) && !firstRead) {
                notifyFailed(runId, failure);
            }
        }
    }

    private void notifyFailed(final String runId, final String failure) {
        final PluginContext context = ctx;
        if (context != null) {
            context.raiseNotification(new NotificationSpec(NotificationSeverity.ERROR, "Run " + runId + " failed",
                    failure, "simulator.run.failed", List.of()));
        }
    }

    private static void agents(final OrchestratorClient service, final String runId,
                               final Map<RecordKey, FieldMap> rows) throws IOException {
        for (final JsonNode agent : list(service.get("/runs/" + OrchestratorClient.segment(runId) + "/agents"))) {
            final String agentId = agent.path("agentId").asText();
            rows.put(RecordKey.of(runId + KEY_SEPARATOR + agentId), FieldMap.builder()
                    .string(RUN_ID, runId)
                    .string("agentId", agentId)
                    .string("population", agent.path("population").asText())
                    .int64("index", agent.path("index").asLong())
                    .string("kind", agent.path("kind").asText())
                    .string("state", agent.path("state").asText())
                    .int64("fills", agent.path("fills").asLong())
                    .int64("traded", agent.path("traded").asLong())
                    .bool("failed", agent.path("failed").asBoolean())
                    .build());
        }
    }

    private static void marketLog(final OrchestratorClient service, final String runId,
                                  final Map<RecordKey, FieldMap> rows) throws IOException {
        final JsonNode lines = list(service.get("/runs/" + OrchestratorClient.segment(runId)
                + "/market-log?lines=" + LOG_LINES));
        for (int i = 0; i < lines.size(); i++) {
            rows.put(RecordKey.of(runId + KEY_SEPARATOR + i), FieldMap.builder()
                    .string(RUN_ID, runId)
                    .int64("line", i)
                    .string("text", lines.get(i).asText())
                    .build());
        }
    }

    /** The body of a successful read of a list; a run that does not exist (any longer) reads as empty. */
    private static JsonNode list(final OrchestratorClient.Reply reply) throws IOException {
        if (reply.status() == 404) {
            return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        }
        if (!reply.ok() || !reply.body().isArray()) {
            throw new IOException(reply.code() + ": " + reply.message());
        }
        return reply.body();
    }

    private String resourceName(final TableSpec table) {
        final String id = table.tableId();
        final PluginContext context = ctx;
        final String configured = context == null ? null
                : context.config().getString(TABLE_PREFIX + id).orElse(null);
        if (configured != null) {
            return configured;
        }
        return id.startsWith(TABLE_PREFIX) ? id.substring(TABLE_PREFIX.length()) : id;
    }

    private static @Nullable String runIdOf(final FieldMap params) {
        if (!params.has(RUN_ID)) {
            return null;
        }
        final Object value = params.get(RUN_ID);
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    /** The one run asked for, or every run. */
    private static List<String> runIds(final OrchestratorClient service, final @Nullable String runId)
            throws IOException {
        if (runId != null) {
            return List.of(runId);
        }
        final List<String> ids = new ArrayList<>();
        list(service.get("/runs")).forEach(run -> ids.add(run.path("runId").asText()));
        return ids;
    }

    /** What a table can be. */
    enum Resource {
        BUNDLES("bundles", false),
        RUNS("runs", false),
        AGENTS("agents", true),
        MARKET_LOG("market-log", true);

        private final String id;
        private final boolean scoped;

        Resource(final String idArg, final boolean scopedArg) {
            this.id = idArg;
            this.scoped = scopedArg;
        }

        static @Nullable Resource of(final String name) {
            for (final Resource resource : values()) {
                if (resource.id.equals(name)) {
                    return resource;
                }
            }
            return null;
        }
    }
}

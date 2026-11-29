/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.adminui;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.FieldError;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Version;

/**
 * The admin interface's commands (F-010, T-0065), carried out by the
 * simulator's orchestrator service over HTTP.
 *
 * <table>
 *   <caption>Commands</caption>
 *   <tr><th>Command</th><th>Params</th><th>Does</th></tr>
 *   <tr><td>{@value #VALIDATE}</td><td>{@code bundle}</td><td>checks a bundle; its problems come back
 *       as field errors on {@code bundle}</td></tr>
 *   <tr><td>{@value #START}</td><td>{@code bundle}</td><td>starts a run; the result carries its
 *       {@code runId}</td></tr>
 *   <tr><td>{@value #STOP}</td><td>{@code runId}</td><td>asks a run to stop</td></tr>
 * </table>
 *
 * <p>A refusal carries the service's code ({@code NO_SUCH_BUNDLE}, {@code
 * RUN_ACTIVE}, {@code BUNDLE_INVALID}, {@code NO_SUCH_RUN}), or {@code
 * UNAVAILABLE} if the service cannot be reached. The form offers the
 * valid bundles' names as the choices for {@code bundle} ({@link #params}).
 *
 * <p>Config: {@code serviceUrl} (required), {@code httpTimeoutMs} (default 5000).
 */
public final class SimulatorCommandPlugin implements ActionPlugin {

    /** The plugin id an application definition's data source names. */
    public static final String PLUGIN_ID = "soliscode.agent-simulator-admin";
    /** The command that checks a bundle, given its name in {@code bundle}. */
    public static final String VALIDATE = "sim.bundle.validate";
    /** The command that starts a run of the bundle named in {@code bundle}. */
    public static final String START = "sim.run.start";
    /** The command that asks the run named in {@code runId} to stop. */
    public static final String STOP = "sim.run.stop";
    static final String BUNDLE = "bundle";
    static final String RUN_ID = "runId";

    /** Must equal the manifest's SolisCode-Action-SPI-Version (the pom's solis.action.spi.version). */
    static final Version ACTION_SPI_VERSION = Version.of(1, 0, 0);

    private static final Version PLUGIN_VERSION = Version.of(0, 1, 0);

    private final AtomicReference<HealthStatus> health = new AtomicReference<>(HealthStatus.down("not started"));
    private @Nullable String serviceUrl;
    private Duration timeout = Duration.ofMillis(OrchestratorClient.DEFAULT_HTTP_TIMEOUT_MS);
    private volatile @Nullable OrchestratorClient client;

    /** Discovery instantiates it reflectively. */
    public SimulatorCommandPlugin() {
    }

    @Override
    public PluginDescriptor descriptor() {
        return PluginDescriptor.forActions(PLUGIN_ID, PLUGIN_VERSION, ACTION_SPI_VERSION);
    }

    @Override
    public void init(final PluginContext context) {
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

    /** For a form with a {@code bundle} field: the valid bundles, by name. */
    @Override
    public ActionParams params(final ActionParamsRequest request) {
        final OrchestratorClient service = client;
        if (service == null) {
            return ActionParams.failed("UNAVAILABLE", PLUGIN_ID + " is not running");
        }
        try {
            final OrchestratorClient.Reply reply = service.get("/bundles");
            if (!reply.ok()) {
                return ActionParams.failed(reply.code(), reply.message());
            }
            final List<String> names = new ArrayList<>();
            for (final JsonNode bundle : reply.body()) {
                if (bundle.path("valid").asBoolean()) {
                    names.add(bundle.path("name").asText());
                }
            }
            return ActionParams.of(Map.of(), Map.of(BUNDLE, names));
        } catch (final IOException e) {
            return ActionParams.failed("UNAVAILABLE", "the orchestrator service cannot be reached");
        }
    }

    @Override
    public void execute(final CommandRequest command, final CommandCallback callback) {
        final @Nullable String param = paramOf(command.commandId());
        if (param == null) {
            callback.reject("NO_SUCH_COMMAND", "unknown simulator command " + command.commandId(), List.of());
            return;
        }
        final String value = text(command.params(), param);
        if (value == null) {
            callback.reject("MISSING_PARAM", param + " is required", List.of(new FieldError(param, "required")));
            return;
        }
        final OrchestratorClient service = client;
        if (service == null) {
            callback.reject("UNAVAILABLE", PLUGIN_ID + " is not running", List.of());
            return;
        }
        callback.ack();
        final OrchestratorClient.Reply reply;
        try {
            reply = send(service, command.commandId(), value);
        } catch (final IOException e) {
            callback.reject("UNAVAILABLE", "the orchestrator service cannot be reached: " + e.getMessage(),
                    List.of());
            return;
        }
        if (!reply.ok()) {
            callback.reject(reply.code(), reply.message(), fieldErrors(reply));
            return;
        }
        final JsonNode body = reply.body();
        if (VALIDATE.equals(command.commandId()) && !body.path("valid").asBoolean()) {
            final List<FieldError> problems = new ArrayList<>();
            body.path("problems").forEach(p -> problems.add(new FieldError(BUNDLE, p.asText())));
            callback.reject("BUNDLE_INVALID", "bundle " + value + " has " + problems.size() + " problem"
                    + (problems.size() == 1 ? "" : "s"), problems);
            return;
        }
        callback.result(result(command.commandId(), value, body));
    }

    /** The parameter a command names its bundle or run by, or {@code null} for a command there is not. */
    private static @Nullable String paramOf(final String commandId) {
        return switch (commandId) {
            case VALIDATE, START -> BUNDLE;
            case STOP -> RUN_ID;
            default -> null;
        };
    }

    /** Ask the service to carry out a known command on the bundle or run {@code value} names. */
    private static OrchestratorClient.Reply send(final OrchestratorClient service, final String commandId,
                                                 final String value) throws IOException {
        return switch (commandId) {
            case VALIDATE -> service.post("/bundles/" + OrchestratorClient.segment(value) + "/validate", "");
            case START -> service.post("/runs", "{\"bundle\": " + OrchestratorClient.quote(value) + "}");
            default -> service.post("/runs/" + OrchestratorClient.segment(value) + "/stop", "");
        };
    }

    /** A refusal's field error, on the parameter its code is about, if it is about one. */
    private static List<FieldError> fieldErrors(final OrchestratorClient.Reply reply) {
        if ("NO_SUCH_BUNDLE".equals(reply.code()) || "BUNDLE_INVALID".equals(reply.code())) {
            return List.of(new FieldError(BUNDLE, reply.message()));
        }
        if ("NO_SUCH_RUN".equals(reply.code())) {
            return List.of(new FieldError(RUN_ID, reply.message()));
        }
        return List.of();
    }

    private static FieldMap result(final String commandId, final String value, final JsonNode body) {
        if (VALIDATE.equals(commandId)) {
            return FieldMap.builder()
                    .string(BUNDLE, value)
                    .bool("valid", true)
                    .string("scenarioId", body.path("scenarioId").asText(""))
                    .int64("instruments", body.path("instruments").asLong())
                    .int64("agents", body.path("agents").asLong())
                    .build();
        }
        return FieldMap.builder()
                .string(RUN_ID, body.path("runId").asText())
                .string("state", body.path("state").asText())
                .build();
    }

    private static @Nullable String text(final FieldMap params, final String column) {
        if (!params.has(column)) {
            return null;
        }
        final Object value = params.get(column);
        return value instanceof String s && !s.isBlank() ? s : null;
    }
}

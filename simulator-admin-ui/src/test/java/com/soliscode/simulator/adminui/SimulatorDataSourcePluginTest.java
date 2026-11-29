/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.adminui;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.NotificationSeverity;
import com.soliscode.webui.datasource.spi.NotificationSpec;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link SimulatorDataSourcePlugin} against a stub
 * orchestrator service: each table's rows, the per-run tables with and
 * without a run, refusals, a failed run's notification, and a service
 * that cannot be reached.
 */
final class SimulatorDataSourcePluginTest {

    private final StubService service = Answers.serving();
    private final List<NotificationSpec> notifications = new ArrayList<>();
    private final SimulatorDataSourcePlugin plugin = new SimulatorDataSourcePlugin();

    @AfterEach
    void stop() {
        plugin.stop();
        service.close();
    }

    @Test
    void shouldServeTheBundles() {
        start(Map.of());

        final Map<RecordKey, FieldMap> rows = read("bundles", FieldMap.empty());

        assertThat(rows.keySet()).extracting(RecordKey::value).containsExactly("broken", "small");
        final FieldMap broken = rows.get(RecordKey.of("broken"));
        assertThat(broken.getBool("valid")).isFalse();
        assertThat(broken.getLong("problemCount")).isEqualTo(2L);
        assertThat(broken.getString("problems")).isEqualTo("scenario.yaml: x\ndeployment.yaml: y");
        assertThat(rows.get(RecordKey.of("small")).getLong("agents")).isEqualTo(3L);
        assertThat(rows.get(RecordKey.of("small")).getBool("launches")).isTrue();
    }

    @Test
    void shouldServeTheRuns() {
        start(Map.of());

        final FieldMap run = read("runs", FieldMap.empty()).get(RecordKey.of(Answers.RUN_ID));

        assertThat(run.getString("state")).isEqualTo("RUNNING");
        assertThat(run.getLong("marketPid")).isEqualTo(4242L);
        assertThat(run.getLong("orderEntryPort")).isEqualTo(9880L);
        assertThat(run.getString("failure")).isEmpty();
        assertThat(plugin.health()).isEqualTo(HealthStatus.up());
    }

    @Test
    void shouldServeEveryRunsAgentsOrOneRuns() {
        start(Map.of());

        final Map<RecordKey, FieldMap> all = read("table.agents", FieldMap.empty());
        final Map<RecordKey, FieldMap> one = read("agents", FieldMap.builder()
                .string(SimulatorDataSourcePlugin.RUN_ID, Answers.RUN_ID).build());

        assertThat(all).isEqualTo(one);
        assertThat(one.keySet()).extracting(RecordKey::value)
                .containsExactly(Answers.RUN_ID + "|SIM_AGENT1", Answers.RUN_ID + "|SIM_AGENT2");
        assertThat(one.get(RecordKey.of(Answers.RUN_ID + "|SIM_AGENT2")).getBool("failed")).isTrue();
        assertThat(one.get(RecordKey.of(Answers.RUN_ID + "|SIM_AGENT1")).getLong("fills")).isEqualTo(53L);
    }

    @Test
    void shouldServeTheMarketLogLineByLine() {
        start(Map.of("table.log", "market-log"));

        final Map<RecordKey, FieldMap> rows = read("log", FieldMap.empty());

        assertThat(rows.values()).extracting(row -> row.getString("text"))
                .containsExactly("starting", "VENUE_READY: order-entry-port=9880");
        assertThat(rows.get(RecordKey.of(Answers.RUN_ID + "|1")).getLong("line")).isEqualTo(1L);
    }

    @Test
    void shouldRefuseScopesItDoesNotTake() {
        start(Map.of());
        final FieldMap run = FieldMap.builder().string(SimulatorDataSourcePlugin.RUN_ID, Answers.RUN_ID).build();
        final FieldMap blank = FieldMap.builder().string(SimulatorDataSourcePlugin.RUN_ID, " ").build();

        assertThat(plugin.refuseScope(TableSpec.of("runs", List.of("runId")), run))
                .contains(SimulatorDataSourcePlugin.REFUSED);
        assertThat(plugin.refuseScope(TableSpec.of("agents", List.of("runId", "agentId")), blank))
                .contains(SimulatorDataSourcePlugin.REFUSED);
        assertThat(plugin.refuseScope(TableSpec.of("agents", List.of("runId", "agentId")), run)).isEmpty();
        assertThatThrownBy(() -> read("runs", run)).hasMessage(SimulatorDataSourcePlugin.REFUSED);
        assertThatThrownBy(() -> read("nothing", FieldMap.empty())).hasMessageContaining("serves no table");
    }

    @Test
    void aReadScopedToABlankRunShouldBeRefused() {
        start(Map.of());
        final FieldMap blank = FieldMap.builder().string(SimulatorDataSourcePlugin.RUN_ID, " ").build();

        assertThatThrownBy(() -> read("agents", blank)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage(SimulatorDataSourcePlugin.REFUSED);
    }

    @Test
    void aReadShouldStopAtTheRowsAskedForAndSaySo() {
        start(Map.of());

        try (SnapshotResult result = plugin.snapshot(TableSpec.of("bundles", List.of("key")),
                SnapshotRequest.of(FieldMap.empty(), 1))) {
            final List<String> keys = new ArrayList<>();
            result.rows().forEachRemaining(row -> keys.add(row.getKey().value()));

            assertThat(keys).as("the first of two bundles").containsExactly("broken");
            assertThat(result.truncated()).isTrue();
        }
        try (SnapshotResult result = plugin.snapshot(TableSpec.of("bundles", List.of("key")),
                SnapshotRequest.of(FieldMap.empty(), 2))) {
            assertThat(result.truncated()).as("exactly as many as asked for").isFalse();
        }
    }

    @Test
    void aReadBeforeTheStartShouldBeRefused() {
        assertThatThrownBy(() -> read("runs", FieldMap.empty())).isInstanceOf(IllegalStateException.class)
                .hasMessage(SimulatorDataSourcePlugin.PLUGIN_ID + " is not running");
    }

    @Test
    void aRunThatFailsShouldBeNotifiedOnce() {
        start(Map.of());
        read("runs", FieldMap.empty());
        service.answer("GET /api/runs", 200, Answers.FAILED_RUNS);

        read("runs", FieldMap.empty());
        read("runs", FieldMap.empty());

        assertThat(notifications).singleElement().satisfies(n -> {
            assertThat(n.severity()).isEqualTo(NotificationSeverity.ERROR);
            assertThat(n.title()).isEqualTo("Run " + Answers.RUN_ID + " failed");
            assertThat(n.body()).isEqualTo("the market exited during the run, with status 137");
        });
    }

    @Test
    void aRunAlreadyFailedWhenFirstSeenShouldNotBeNotified() {
        service.answer("GET /api/runs", 200, Answers.FAILED_RUNS);
        start(Map.of());

        read("runs", FieldMap.empty());

        assertThat(notifications).isEmpty();
    }

    @Test
    void aServiceThatCannotBeReachedShouldFailTheReadAndTheHealth() {
        start(Map.of());
        service.close();

        assertThatThrownBy(() -> read("runs", FieldMap.empty()))
                .hasMessage("the orchestrator service cannot be reached");
        assertThat(plugin.health().state()).isNotEqualTo(HealthStatus.up().state());
    }

    @Test
    void theServiceAddressShouldBeRequired() {
        assertThatThrownBy(() -> plugin.init(new SimplePluginContext("simulator", Map.of(),
                new VirtualThreadScheduler()))).hasMessageContaining("serviceUrl");
    }

    private void start(final Map<String, String> extra) {
        final Map<String, String> config = new LinkedHashMap<>(extra);
        config.put("serviceUrl", service.url());
        plugin.init(new SimplePluginContext("simulator", config, new VirtualThreadScheduler(),
                (source, spec) -> notifications.add(spec)));
        plugin.start();
    }

    private Map<RecordKey, FieldMap> read(final String table, final FieldMap params) {
        final Map<RecordKey, FieldMap> rows = new LinkedHashMap<>();
        try (SnapshotResult result = plugin.snapshot(TableSpec.of(table, List.of("key")),
                SnapshotRequest.of(params, 1_000))) {
            result.rows().forEachRemaining(row -> rows.put(row.getKey(), row.getValue()));
        }
        return rows;
    }
}

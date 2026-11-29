/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.adminui;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.test.datasource.AbstractDataSourcePluginTck;

/**
 * The framework's conformance kit, against the data-source plugin reading
 * the agents table of one run from a stub service, so that its snapshot
 * cases see real rows under the scope they asked for.
 */
final class SimulatorDataSourcePluginTckTest extends AbstractDataSourcePluginTck {

    private static final StubService SERVICE = Answers.serving();

    @AfterAll
    static void stopService() {
        SERVICE.close();
    }

    @Override
    protected DataSourcePlugin createPlugin() {
        return new SimulatorDataSourcePlugin();
    }

    @Override
    protected Map<String, String> config() {
        return Map.of("serviceUrl", SERVICE.url());
    }

    @Override
    protected TableSpec table() {
        return TableSpec.of("agents", List.of("runId", "agentId"));
    }

    @Override
    protected boolean providesSnapshot() {
        return true;
    }

    @Override
    protected List<FieldMap> indistinguishableRefusals() {
        return List.of(FieldMap.builder().string(SimulatorDataSourcePlugin.RUN_ID, " ").build(),
                FieldMap.builder().int64(SimulatorDataSourcePlugin.RUN_ID, 7L).build());
    }

    @Override
    protected FieldMap scopeParams() {
        return FieldMap.builder().string(SimulatorDataSourcePlugin.RUN_ID, Answers.RUN_ID).build();
    }
}

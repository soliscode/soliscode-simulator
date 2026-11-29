/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.adminui;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.metadata.MetadataValidator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The admin interface's application definition ({@code webui/simulator-admin.json},
 * T-0065): the framework's own validator accepts it, its data sources name
 * this module's plugins, every table is one the data-source plugin serves,
 * and every command is one the action plugin carries out.
 */
final class AppDefinitionTest {

    private static final Path DEFINITION = Path.of("webui", "simulator-admin.json");
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void theFrameworksValidatorShouldAcceptIt() throws IOException {
        assertThat(new MetadataValidator().validate(Files.readString(DEFINITION))).isEmpty();
    }

    @Test
    void itShouldUseOnlyWhatThePluginsServe() throws IOException {
        final JsonNode definition = JSON.readTree(Files.readString(DEFINITION));
        final Set<String> plugins = new HashSet<>();
        definition.path("dataSources").forEach(source -> plugins.add(source.path("plugin").asText()));
        assertThat(plugins).containsExactlyInAnyOrder(SimulatorDataSourcePlugin.PLUGIN_ID,
                SimulatorCommandPlugin.PLUGIN_ID);
        for (final JsonNode table : definition.path("tables")) {
            assertThat(SimulatorDataSourcePlugin.Resource.of(table.path("id").asText()))
                    .as("a resource for table %s", table.path("id")).isNotNull();
        }
        for (final JsonNode command : definition.path("commands")) {
            assertThat(command.path("id").asText()).isIn(SimulatorCommandPlugin.VALIDATE,
                    SimulatorCommandPlugin.START, SimulatorCommandPlugin.STOP);
        }
    }
}

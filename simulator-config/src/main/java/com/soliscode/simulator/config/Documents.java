/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.soliscode.simulator.config.ScenarioException.Problem;

/** What the scenario and deployment loaders share: reading YAML, loading a schema, wording a finding. */
final class Documents {

    /**
     * Reads numbers with a fraction as {@link java.math.BigDecimal}, so
     * that a price is divided into ticks exactly as written.
     */
    private static final ObjectMapper YAML = new ObjectMapper(
            YAMLFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private Documents() { }

    /** A Draft 2020-12 schema from this module's {@code schemas/} resources. */
    static JsonSchema schema(final String fileName) {
        return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
                .getSchema(SchemaLocation.of("classpath:schemas/" + fileName));
    }

    /** The file's text, or {@code null} with a problem added if it cannot be read. */
    static @Nullable String read(final Path file, final List<Problem> problems) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            problems.add(new Problem("", "cannot be read: " + e.getMessage()));
            return null;
        }
    }

    /**
     * The YAML as a tree, or {@code null} with a problem added if it is
     * empty or not valid YAML. A repeated mapping key is not valid.
     */
    static @Nullable JsonNode readTree(final String yaml, final List<Problem> problems) {
        try {
            final JsonNode root = YAML.readTree(yaml);
            if (root == null || root.isMissingNode()) {
                problems.add(new Problem("", "the document is empty"));
                return null;
            }
            return root;
        } catch (final JsonProcessingException e) {
            final JsonLocation at = e.getLocation();
            final String where = at == null ? "" : "line " + at.getLineNr() + ", column " + at.getColumnNr();
            problems.add(new Problem(where, "not valid YAML: " + e.getOriginalMessage()));
            return null;
        }
    }

    /** Where a schema finding is, as {@code a.b[0]} rather than {@code $.a.b[0]}. */
    static String locationOf(final ValidationMessage message) {
        final String jsonPath = message.getInstanceLocation().toString();
        if (jsonPath.startsWith("$.")) {
            return jsonPath.substring(2);
        }
        return jsonPath.startsWith("$") ? jsonPath.substring(1) : jsonPath;
    }

    /** A schema finding in the validator's own words, without its leading path. */
    static Problem problemOf(final ValidationMessage message) {
        String text = message.getMessage();
        final int colon = text.indexOf(": ");
        if (text.startsWith("$") && colon >= 0) {
            text = text.substring(colon + 2);
        }
        return new Problem(locationOf(message), text);
    }

    /** The finding for a {@code schema_version} this build does not read. */
    static Problem unsupportedVersion(final JsonNode root, final int supported) {
        return new Problem("schema_version", "unsupported schema_version " + root.path("schema_version").asText()
                + "; this version reads schema_version " + supported);
    }
}

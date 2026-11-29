/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.adminui;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The simulator's orchestrator service, over HTTP (F-010, T-0065): the
 * only way the plugins reach the simulator. JSON in and out; a refusal is
 * a status of 400 or above with {@code {"code", "message"}}.
 *
 * <p>Thread-safe: the plugins call it from the host's scheduler threads.
 */
final class OrchestratorClient implements AutoCloseable {

    /** The plugins' config key for the service's address, such as {@code http://127.0.0.1:8095}. */
    static final String SERVICE_URL = "serviceUrl";
    /** The plugins' config key for the HTTP timeout, in milliseconds. */
    static final String HTTP_TIMEOUT_MS = "httpTimeoutMs";
    static final long DEFAULT_HTTP_TIMEOUT_MS = 5_000L;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final String base;
    private final Duration timeout;
    private final HttpClient http;

    OrchestratorClient(final String serviceUrl, final Duration timeoutArg) {
        final String url = Objects.requireNonNull(serviceUrl, "serviceUrl");
        this.base = (url.endsWith("/") ? url.substring(0, url.length() - 1) : url) + "/api";
        this.timeout = Objects.requireNonNull(timeoutArg, "timeout");
        this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    /** {@code GET} a path under {@code /api}. */
    Reply get(final String path) throws IOException {
        return send(HttpRequest.newBuilder(URI.create(base + path)).GET());
    }

    /** {@code POST} a JSON body, or none, to a path under {@code /api}. */
    Reply post(final String path, final String jsonBody) throws IOException {
        return send(HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody)));
    }

    /** A value made safe to put in a path segment. */
    static String segment(final String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** A JSON string literal. */
    static String quote(final String value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (final JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private Reply send(final HttpRequest.Builder request) throws IOException {
        final HttpResponse<String> response;
        try {
            response = http.send(request.timeout(timeout).build(), HttpResponse.BodyHandlers.ofString());
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
        final String body = response.body();
        final JsonNode json;
        try {
            json = body == null || body.isBlank() ? JSON.nullNode() : JSON.readTree(body);
        } catch (final JsonProcessingException e) {
            throw new IOException("the orchestrator service answered " + response.statusCode()
                    + " with something that is not JSON", e);
        }
        return new Reply(response.statusCode(), json);
    }

    @Override
    public void close() {
        http.close();
    }

    /**
     * An answer from the service.
     *
     * @param status the HTTP status
     * @param body   the JSON body, or a JSON null
     */
    record Reply(int status, JsonNode body) {

        boolean ok() {
            return status / 100 == 2;
        }

        /** The refusal's code, or {@code HTTP_<status>} if it gave none. */
        String code() {
            return body.path("code").asText("HTTP_" + status);
        }

        /** The refusal's message, or the status if it gave none. */
        String message() {
            return body.path("message").asText("the orchestrator service answered " + status);
        }
    }
}

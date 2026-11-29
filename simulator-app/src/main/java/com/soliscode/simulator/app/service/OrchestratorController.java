/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.service;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.soliscode.simulator.app.AgentStatus;
import com.soliscode.simulator.app.orchestrator.RunStatus;

/**
 * The orchestrator service's HTTP API (F-010, T-0065), JSON in and out,
 * agreed with the user on 2026-10-15. A refused request is answered with
 * a status (400, 404, 409) and {@code {"code": ..., "message": ...}}.
 *
 * <pre>
 * GET  /api/bundles                  every bundle, checked
 * POST /api/bundles/{name}/validate  one bundle, checked
 * GET  /api/runs                     every run's status
 * POST /api/runs        {"bundle"}   start a run; its status
 * GET  /api/runs/{id}                one run's status
 * POST /api/runs/{id}/stop           ask a run to stop; its status
 * GET  /api/runs/{id}/agents         every agent of a run
 * GET  /api/runs/{id}/market-log     the end of a run's market log (?lines=, default 100)
 * </pre>
 */
@RestController
@RequestMapping("/api")
public class OrchestratorController {

    private static final int DEFAULT_LOG_LINES = 100;

    private final RunService service;

    /**
     * The API over the service's runs.
     *
     * @param serviceArg the service that holds the runs
     */
    public OrchestratorController(final RunService serviceArg) {
        this.service = Objects.requireNonNull(serviceArg, "service");
    }

    /**
     * {@code GET /api/bundles}: every bundle, checked.
     *
     * @return each bundle under the service's bundles directory, by name
     */
    @GetMapping("/bundles")
    public List<RunService.BundleInfo> bundles() {
        return service.bundles();
    }

    /**
     * {@code POST /api/bundles/{name}/validate}: one bundle, checked.
     *
     * @param name the bundle's name
     * @return the bundle, with its problems if it has any
     */
    @PostMapping("/bundles/{name}/validate")
    public RunService.BundleInfo validate(@PathVariable("name") final String name) {
        return service.validate(name);
    }

    /**
     * {@code GET /api/runs}: every run's status.
     *
     * @return the status of every run the service holds
     */
    @GetMapping("/runs")
    public List<RunStatus> runs() {
        return service.runs();
    }

    /**
     * {@code POST /api/runs}: start a run of a bundle.
     *
     * @param request names the bundle
     * @return the new run's status, as {@code 201 Created}
     */
    @PostMapping("/runs")
    public ResponseEntity<RunStatus> start(@RequestBody final StartRequest request) {
        final String bundle = request.bundle();
        if (bundle == null || bundle.isBlank()) {
            throw new BadRequestException("MISSING_BUNDLE", "give the bundle to run, as {\"bundle\": \"<name>\"}");
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(service.start(bundle));
    }

    /**
     * {@code GET /api/runs/{id}}: one run's status.
     *
     * @param id the run's id
     * @return its status
     */
    @GetMapping("/runs/{id}")
    public RunStatus run(@PathVariable("id") final String id) {
        return service.run(id);
    }

    /**
     * {@code POST /api/runs/{id}/stop}: ask a run to stop.
     *
     * @param id the run's id
     * @return its status
     */
    @PostMapping("/runs/{id}/stop")
    public RunStatus stop(@PathVariable("id") final String id) {
        return service.stop(id);
    }

    /**
     * {@code GET /api/runs/{id}/agents}: every agent of a run.
     *
     * @param id the run's id
     * @return each agent's status, in the scenario's order
     */
    @GetMapping("/runs/{id}/agents")
    public List<AgentStatus> agents(@PathVariable("id") final String id) {
        return service.agents(id);
    }

    /**
     * {@code GET /api/runs/{id}/market-log}: the end of a run's market log.
     *
     * @param id    the run's id
     * @param lines how many lines from the end, 100 by default
     * @return the log's last lines, oldest first
     */
    @GetMapping("/runs/{id}/market-log")
    public List<String> marketLog(@PathVariable("id") final String id,
                                  @RequestParam(name = "lines", defaultValue = "" + DEFAULT_LOG_LINES)
                                  final int lines) {
        return service.marketLog(id, lines);
    }

    @ExceptionHandler(RunService.NotFoundException.class)
    ResponseEntity<Map<String, String>> notFound(final RunService.ServiceException e) {
        return refused(HttpStatus.NOT_FOUND, e.code(), Objects.requireNonNullElse(e.getMessage(), e.toString()));
    }

    @ExceptionHandler(RunService.ConflictException.class)
    ResponseEntity<Map<String, String>> conflict(final RunService.ServiceException e) {
        return refused(HttpStatus.CONFLICT, e.code(), Objects.requireNonNullElse(e.getMessage(), e.toString()));
    }

    @ExceptionHandler(BadRequestException.class)
    ResponseEntity<Map<String, String>> badRequest(final BadRequestException e) {
        return refused(HttpStatus.BAD_REQUEST, e.code, Objects.requireNonNullElse(e.getMessage(), e.toString()));
    }

    private static ResponseEntity<Map<String, String>> refused(final HttpStatus status, final String code,
                                                               final String message) {
        return ResponseEntity.status(status).body(Map.of("code", code, "message", message));
    }

    /**
     * The body of a request to start a run.
     *
     * @param bundle the bundle's name
     */
    public record StartRequest(@Nullable String bundle) { }

    /** A request that is malformed. */
    static final class BadRequestException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String code;

        BadRequestException(final String codeArg, final String message) {
            super(message);
            this.code = codeArg;
        }
    }
}

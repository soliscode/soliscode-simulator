/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.adminui;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.FieldError;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link SimulatorCommandPlugin} against a stub
 * orchestrator service: each command's request, its result, its
 * refusals with their field errors, and the bundle choices for a form.
 */
final class SimulatorCommandPluginTest {

    private final StubService service = Answers.serving();
    private final SimulatorCommandPlugin plugin = new SimulatorCommandPlugin();

    @BeforeEach
    void start() {
        plugin.init(new SimplePluginContext("simulator-admin", Map.of("serviceUrl", service.url()),
                new VirtualThreadScheduler()));
        plugin.start();
    }

    @AfterEach
    void stop() {
        plugin.stop();
        service.close();
    }

    @Test
    void startShouldStartARunAndReturnItsId() {
        service.answer("POST /api/runs", 201, "{\"runId\": \"small-1\", \"state\": \"CREATED\"}");

        final Outcome outcome = execute(SimulatorCommandPlugin.START, "bundle", "small");

        assertThat(outcome.acked).isTrue();
        assertThat(outcome.result.getString("runId")).isEqualTo("small-1");
        assertThat(service.requests()).contains("POST /api/runs {\"bundle\": \"small\"}");
    }

    @Test
    void aSecondRunShouldBeRefusedWithTheServicesCode() {
        service.answer("POST /api/runs", 409, "{\"code\": \"RUN_ACTIVE\", \"message\": \"run x is still RUNNING\"}");

        final Outcome outcome = execute(SimulatorCommandPlugin.START, "bundle", "small");

        assertThat(outcome.code).isEqualTo("RUN_ACTIVE");
        assertThat(outcome.message).isEqualTo("run x is still RUNNING");
        assertThat(outcome.errors).isEmpty();
    }

    @Test
    void validateShouldReturnABundlesProblemsAsFieldErrors() {
        service.answer("POST /api/bundles/broken/validate", 200, """
                {"name": "broken", "valid": false, "problems": ["scenario.yaml: x", "deployment.yaml: y"]}""");
        service.answer("POST /api/bundles/small/validate", 200, """
                {"name": "small", "valid": true, "problems": [], "scenarioId": "small", "instruments": 2,
                 "agents": 3}""");

        final Outcome broken = execute(SimulatorCommandPlugin.VALIDATE, "bundle", "broken");
        final Outcome small = execute(SimulatorCommandPlugin.VALIDATE, "bundle", "small");

        assertThat(broken.code).isEqualTo("BUNDLE_INVALID");
        assertThat(broken.message).isEqualTo("bundle broken has 2 problems");
        assertThat(broken.errors).extracting(FieldError::field).containsOnly("bundle");
        assertThat(broken.errors).extracting(FieldError::message)
                .containsExactly("scenario.yaml: x", "deployment.yaml: y");
        assertThat(small.result.getLong("agents")).isEqualTo(3L);
    }

    @Test
    void stopShouldStopARunAndNameAMissingOne() {
        service.answer("POST /api/runs/small-1/stop", 200, "{\"runId\": \"small-1\", \"state\": \"STOPPING\"}");
        service.answer("POST /api/runs/gone/stop", 404, "{\"code\": \"NO_SUCH_RUN\", \"message\": \"no run gone\"}");

        assertThat(execute(SimulatorCommandPlugin.STOP, "runId", "small-1").result.getString("state"))
                .isEqualTo("STOPPING");
        final Outcome gone = execute(SimulatorCommandPlugin.STOP, "runId", "gone");
        assertThat(gone.code).isEqualTo("NO_SUCH_RUN");
        assertThat(gone.errors).extracting(FieldError::field).containsExactly("runId");
    }

    @Test
    void aCommandWithoutItsParamOrUnknownShouldBeRefusedWithoutAsking() {
        assertThat(execute(SimulatorCommandPlugin.START, "other", "x").code).isEqualTo("MISSING_PARAM");
        assertThat(execute("sim.run.pause", "runId", "x").code).isEqualTo("NO_SUCH_COMMAND");
        assertThat(service.requests()).isEmpty();
    }

    @Test
    void aServiceThatCannotBeReachedShouldBeUnavailable() {
        service.close();

        assertThat(execute(SimulatorCommandPlugin.START, "bundle", "small").code).isEqualTo("UNAVAILABLE");
    }

    @Test
    void aFormShouldBeOfferedTheValidBundles() {
        final ActionPlugin.ActionParams params = plugin.params(
                new ActionPlugin.ActionParamsRequest(SimulatorCommandPlugin.START, "bundles", List.of()));

        assertThat(params.isFailure()).isFalse();
        assertThat(params.options()).containsEntry("bundle", List.of("small"));
    }

    private Outcome execute(final String command, final String param, final String value) {
        final Outcome outcome = new Outcome();
        plugin.execute(new CommandRequest(command, UUID.randomUUID(), FieldMap.builder().string(param, value).build(),
                Map.of(), Duration.ofSeconds(5)), outcome);
        return outcome;
    }

    /** What a command's callback was told. */
    private static final class Outcome implements CommandCallback {

        private boolean acked;
        private FieldMap result = FieldMap.empty();
        private String code = "";
        private String message = "";
        private List<FieldError> errors = new ArrayList<>();

        @Override
        public void ack() {
            acked = true;
        }

        @Override
        public void result(final FieldMap payload) {
            result = payload;
        }

        @Override
        public void reject(final String codeArg, final String messageArg, final List<FieldError> fieldErrors) {
            code = codeArg;
            message = messageArg;
            errors = List.copyOf(fieldErrors);
        }
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.cli.SimulatorMain;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code run} as a separate process, as from the command line (T-0060,
 * F-008): through {@link SimulatorMain#main}, so with the tool's own
 * logging and not the test JVM's. Standard output holds the run summary
 * and nothing else, the log lines go to standard error, and the level is
 * raised by a system property without rebuilding.
 */
final class CommandLineOutputTest {

    private static final String SCENARIO = "scenarios/short-run.yaml";
    private static final long RUN_LIMIT_SECONDS = 120L;
    /** What the simulator's Agrona, Aeron, and Artio need, as F-008 gives them for {@code MAVEN_OPTS}. */
    private static final List<String> JVM_FLAGS = List.of(
            "--enable-preview", "--sun-misc-unsafe-memory-access=allow", "-XX:+EnableDynamicAgentLoading",
            "--add-exports", "java.base/jdk.internal.ref=ALL-UNNAMED",
            "--add-exports", "java.base/jdk.internal.misc=ALL-UNNAMED",
            "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED");

    @TempDir
    private Path directory;

    @Nullable private TopologyAFixture fixture;

    @BeforeEach
    void start() {
        fixture = TopologyAFixture.startWithoutConnectors(ArtioConnectorBootstrap.BootstrapConfig.defaults());
    }

    @AfterEach
    void stop() {
        final TopologyAFixture f = fixture;
        if (f != null) {
            f.close();
        }
    }

    @Test
    void standardOutputShouldHoldTheSummaryAndTheLogStandardError() throws Exception {
        final Output output = run();

        assertThat(output.status).as(output.err).isZero();
        final List<String> lines = output.out.lines().toList();
        assertThat(lines).as("standard output").isNotEmpty();
        assertThat(lines.get(0)).startsWith("Scenario short-run ran ").endsWith("and reached its duration.");
        assertThat(lines.subList(1, lines.size())).as("one line per agent and nothing else")
                .isNotEmpty().allSatisfy(line -> assertThat(line).startsWith("  SIM_AGENT"));
        assertThat(output.err).as("the log, on standard error")
                .contains("INFO  [").contains("ScenarioRunner").doesNotContain("DEBUG");
        assertThat(output.err.lines())
                .as("no warning or error from the kernel or the connector on a run where every agent connects (T-0067)")
                .noneMatch(line -> line.matches(".*(WARN|ERROR) .*(simulator\\.kernel|c\\.s\\.s\\.c\\.|connector).*"));
    }

    @Test
    void theLevelShouldRiseWithASystemPropertyAndLeaveStandardOutputAlone() throws Exception {
        final Output output = run("-Dsimulator.log.level=DEBUG");

        assertThat(output.status).as(output.err).isZero();
        assertThat(output.err).contains("DEBUG [");
        assertThat(output.out.lines()).as("standard output")
                .allSatisfy(line -> assertThat(line).matches("Scenario short-run ran .*|  SIM_AGENT.*"));
    }

    /** Run the scenario against the embedded market in a JVM of its own, through {@code main}. */
    private Output run(final String... properties) throws IOException, InterruptedException {
        final TopologyAFixture f = running();
        final Path scenario = directory.resolve("short-run.yaml");
        try (InputStream in = CommandLineOutputTest.class.getClassLoader().getResourceAsStream(SCENARIO)) {
            assertThat(in).as(SCENARIO).isNotNull();
            Files.write(scenario, in.readAllBytes());
        }
        final List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(JVM_FLAGS);
        command.addAll(Arrays.asList(properties));
        command.add("-cp");
        command.add(classPath());
        command.add(SimulatorMain.class.getName());
        command.addAll(List.of("run", scenario.toString(), "--host", "127.0.0.1",
                "--oe-port", Integer.toString(f.orderEntryPort()), "--md-port", Integer.toString(f.marketDataPort()),
                "--runs", directory.resolve("runs").toString()));
        final Path out = directory.resolve("out.txt");
        final Path err = directory.resolve("err.txt");
        final Process process = new ProcessBuilder(command).redirectOutput(out.toFile()).redirectError(err.toFile())
                .start();
        try {
            assertThat(process.waitFor(RUN_LIMIT_SECONDS, TimeUnit.SECONDS)).as("run finished").isTrue();
        } finally {
            process.destroyForcibly();
        }
        return new Output(process.exitValue(), Files.readString(out, StandardCharsets.UTF_8),
                Files.readString(err, StandardCharsets.UTF_8));
    }

    /**
     * This JVM's class path without the test-only logging backend, so
     * that the command runs on Logback, as it does from the command line.
     */
    private static String classPath() {
        return Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(entry -> !Path.of(entry).getFileName().toString().startsWith("slf4j-simple"))
                .collect(Collectors.joining(File.pathSeparator));
    }

    private TopologyAFixture running() {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();
        return f;
    }

    private record Output(int status, String out, String err) { }
}

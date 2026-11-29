/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.orchestrator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.app.BuiltProtocols;
import com.soliscode.simulator.app.MarketLink;
import com.soliscode.simulator.app.ScenarioRunException;
import com.soliscode.simulator.app.ScenarioRunner;
import com.soliscode.simulator.app.StopSignal;
import com.soliscode.simulator.config.Bundle;
import com.soliscode.simulator.config.BundleLoader;
import com.soliscode.simulator.report.ReportSettings;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link BundleRun} with a market it does not start: its
 * directory, its status as it moves, and a failure. How a run that starts
 * a market ends is in {@code BundleRunEndTest}, against a stand-in jar;
 * runs that start the real market, in the integration tests
 * ({@code UpCommandTest}).
 */
final class BundleRunTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-15T14:30:05Z"), ZoneOffset.UTC);

    @TempDir
    private Path directory;

    @Test
    void aRefusedLogonShouldFailTheRunWithItsCause() throws IOException {
        final BundleRun run = new BundleRun(bundle(), directory.resolve("runs"), ScenarioRunner.Options.defaults(),
                address -> new RefusingLink(), new StopSignal(), CLOCK);
        final List<RunState> seen = new ArrayList<>();
        run.addListener(status -> seen.add(status.state()));

        assertThat(run.status().state()).isEqualTo(RunState.CREATED);
        assertThat(run.status().runId()).isEqualTo("small-20261015-143005");
        final BundleRun.RunResult result = run.run();

        assertThat(seen).containsExactly(RunState.CONNECTING, RunState.STOPPING, RunState.FAILED);
        assertThat(result.status().failure()).isEqualTo("the logon of SIM_AGENT1 was refused by the test");
        assertThat(result.summary()).isNull();
        assertThat(result.marketFailed()).isFalse();
        assertThat(result.status().marketLaunched()).isFalse();
        assertThat(result.status().orderEntryPort()).isEqualTo(9876);
        assertThat(run.runDirectory()).isDirectory().isEqualTo(directory.resolve("runs/small-20261015-143005"));
    }

    @Test
    void twoRunsInOneSecondShouldHaveTheirOwnDirectories() throws IOException {
        final Bundle bundle = bundle();

        final BundleRun first = new BundleRun(bundle, directory, ScenarioRunner.Options.defaults(),
                address -> new RefusingLink(), new StopSignal(), CLOCK);
        final BundleRun second = new BundleRun(bundle, directory, ScenarioRunner.Options.defaults(),
                address -> new RefusingLink(), new StopSignal(), CLOCK);

        assertThat(second.status().runId()).isEqualTo(first.status().runId() + "-2");
    }

    @Test
    void theReportShouldScaleVolatilityToTheScenariosTradingDay() throws IOException {
        // As up gives it: the default report settings, which the scenario's trading day overrides.
        final BundleRun day = new BundleRun(bundle("16h"), directory.resolve("runs"),
                ScenarioRunner.Options.defaults().withReport(ReportSettings.in(directory, Map.of())),
                address -> new RefusingLink(), new StopSignal(), CLOCK);
        final BundleRun none = new BundleRun(bundle(), directory.resolve("runs"),
                ScenarioRunner.Options.defaults().withReport(ReportSettings.in(directory, Map.of())),
                address -> new RefusingLink(), new StopSignal(), CLOCK);

        assertThat(day.report()).isNotNull();
        assertThat(day.report().sessionNanos()).as("session_length: 16h").isEqualTo(16L * 3_600_000_000_000L);
        assertThat(none.report()).isNotNull();
        assertThat(none.report().sessionNanos()).as("no session_length: the default")
                .isEqualTo(ReportSettings.DEFAULT_SESSION_NANOS);
    }

    private Bundle bundle() throws IOException {
        return bundle(null);
    }

    /** A small bundle; with a session length, its instrument's fundamental value is spread over it. */
    private Bundle bundle(final @Nullable String sessionLength) throws IOException {
        final Path bundle = directory.resolve(sessionLength == null ? "bundle" : "bundle-" + sessionLength);
        Files.createDirectories(bundle);
        final String instrument = sessionLength == null ? "{ id: AAA, starting_price: 10 }"
                : "{ id: AAA, starting_price: 10, fundamental: { kappa: 0, daily_volatility_pct: 2, session_length: "
                        + sessionLength + " } }";
        Files.writeString(bundle.resolve(Bundle.SCENARIO), """
                schema_version: 1
                scenario: { id: small, duration: 5s }
                instruments: [ %s ]
                populations:
                  noise:
                    kind: NoiseAgent
                    count: 1
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                """.formatted(instrument));
        Files.writeString(bundle.resolve(Bundle.DEPLOYMENT), """
                schema_version: 1
                deployment:
                  market: { connect_to: { host: 127.0.0.1, port_a: 9876, port_b: 9877 } }
                """);
        return BundleLoader.load(bundle, BuiltProtocols.CATALOG);
    }

    /** A market that refuses every logon. */
    private static final class RefusingLink implements MarketLink {

        @Override
        public MarketConnector open(final AgentId agent, final KernelHandle kernel, final MailboxSink mailbox) {
            throw new ScenarioRunException("the logon of " + agent.value() + " was refused by the test");
        }

        @Override
        public boolean drop(final AgentId agent) {
            // Opens no connector, so has none to drop.
            return false;
        }

        @Override
        public boolean reconnects() {
            return true;
        }

        @Override
        public void close() {
            // Nothing held.
        }
    }
}

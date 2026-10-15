package com.soliscode.simulator.app.orchestrator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.app.MarketLink;
import com.soliscode.simulator.app.ScenarioRunException;
import com.soliscode.simulator.app.ScenarioRunner;
import com.soliscode.simulator.app.StopSignal;
import com.soliscode.simulator.config.Bundle;
import com.soliscode.simulator.config.BundleLoader;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link BundleRun} with a market it does not start: its
 * directory, its status as it moves, and a failure. Runs that start the
 * market are covered by the integration tests ({@code UpCommandTest}).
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

    private Bundle bundle() throws IOException {
        final Path bundle = directory.resolve("bundle");
        Files.createDirectories(bundle);
        Files.writeString(bundle.resolve(Bundle.SCENARIO), """
                schema_version: 1
                scenario: { id: small, duration: 5s }
                instruments: [ { id: AAA, starting_price: 10 } ]
                populations:
                  noise:
                    kind: NoiseAgent
                    count: 1
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                """);
        Files.writeString(bundle.resolve(Bundle.DEPLOYMENT), """
                schema_version: 1
                deployment:
                  market: { connect_to: { host: 127.0.0.1, port_a: 9876, port_b: 9877 } }
                """);
        return BundleLoader.load(bundle);
    }

    /** A market that refuses every logon. */
    private static final class RefusingLink implements MarketLink {

        @Override
        public MarketConnector open(final AgentId agent, final KernelHandle kernel, final MailboxSink mailbox) {
            throw new ScenarioRunException("the logon of " + agent.value() + " was refused by the test");
        }

        @Override
        public void close() {
            // Nothing held.
        }
    }
}

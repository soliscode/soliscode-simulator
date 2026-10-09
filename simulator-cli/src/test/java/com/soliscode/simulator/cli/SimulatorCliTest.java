package com.soliscode.simulator.cli;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.MarketLink;
import com.soliscode.simulator.app.ScenarioRunException;
import com.soliscode.simulator.app.StopSignal;
import com.soliscode.simulator.connector.SubscriptionRequestMode;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link SimulatorCli}: what each command prints and
 * exits with, command-line parsing, and that nothing is connected to
 * unless a valid scenario is being run. No market: the link is a stub
 * that records the address it was asked for and then refuses.
 */
final class SimulatorCliTest {

    private static final String VALID = """
            schema_version: 1
            scenario: { id: cli-test, duration: 1s }
            instruments:
              - { id: AAPL, starting_price: 100 }
            populations:
              noise:
                kind: NoiseAgent
                count: 3
                instruments: ALL
                parameters: { wakeup_rate_hz: 1, order_size: 1 }
            """;

    @TempDir
    private Path directory;
    private Path valid;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private final List<ArtioMarketLink.Address> dialled = new ArrayList<>();

    @BeforeEach
    void writeScenario() throws IOException {
        valid = directory.resolve("valid.yaml");
        Files.writeString(valid, VALID);
    }

    // ---- validate ----------------------------------------------------------

    @Test
    void validateShouldSayAValidScenarioIsValidAndConnectToNothing() {
        final int status = execute("validate", valid.toString());

        assertThat(status).isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(text(out)).contains("valid.yaml: valid").contains("scenario cli-test")
                .contains("1 instrument(s)").contains("3 agent(s) in 1 population(s)");
        assertThat(text(err)).isEmpty();
        assertThat(dialled).isEmpty();
    }

    @Test
    void validateShouldListEveryProblemAndExitNonZero() throws IOException {
        final Path broken = directory.resolve("broken.yaml");
        Files.writeString(broken, VALID.replace("schema_version: 1", "schema_version: 9")
                .replace("instruments: ALL", "instruments: [MSFT]").replace("order_size: 1", "order_size: 0"));

        final int status = execute("validate", broken.toString());

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(out)).isEmpty();
        assertThat(text(err)).contains("broken.yaml: 3 problems")
                .contains("schema_version: unsupported schema_version 9")
                .contains("populations.noise.instruments: unknown instrument MSFT")
                .contains("populations.noise.parameters.order_size");
        assertThat(dialled).isEmpty();
    }

    @Test
    void validateShouldReportAFileThatCannotBeRead() {
        final int status = execute("validate", directory.resolve("absent.yaml").toString());

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("absent.yaml").contains("cannot be read");
    }

    // ---- run ---------------------------------------------------------------

    @Test
    void runShouldDialTheMarketItWasGiven() {
        final int status = execute("run", valid.toString(), "--host", "market.local",
                "--oe-port", "9876", "--md-port", "9877", "--market-comp-id", "VENUE");

        assertThat(dialled).containsExactly(new ArtioMarketLink.Address("market.local", 9876, 9877, "VENUE",
                SubscriptionRequestMode.PER_INSTRUMENT));
        assertThat(status).as("the stub market refuses").isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("cannot run").contains("valid.yaml").contains("stub market is not there");
        assertThat(text(out)).isEmpty();
    }

    @Test
    void runShouldDefaultTheMarketCompId() {
        execute("run", valid.toString(), "--host", "127.0.0.1", "--oe-port", "1", "--md-port", "2");

        assertThat(dialled).containsExactly(
                new ArtioMarketLink.Address("127.0.0.1", 1, 2, "MARKET", SubscriptionRequestMode.PER_INSTRUMENT));
    }

    @Test
    void runShouldTakeTheMarketDataRequestMode() {
        execute("run", valid.toString(), "--host", "h", "--oe-port", "1", "--md-port", "2",
                "--md-requests", "combined");
        execute("run", valid.toString(), "--host", "h", "--oe-port", "1", "--md-port", "2",
                "--md-requests", "per-instrument");

        assertThat(dialled).extracting(ArtioMarketLink.Address::subscriptionRequests)
                .containsExactly(SubscriptionRequestMode.COMBINED, SubscriptionRequestMode.PER_INSTRUMENT);
    }

    @Test
    void runShouldNotDialForAnInvalidScenario() throws IOException {
        final Path broken = directory.resolve("broken.yaml");
        Files.writeString(broken, VALID.replace("NoiseAgent", "NoisyAgent"));

        final int status = execute("run", broken.toString(), "--host", "h", "--oe-port", "1", "--md-port", "2");

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("unknown agent kind");
        assertThat(dialled).isEmpty();
    }

    @Test
    void runShouldRefuseAcceleratedTimeWithoutStartingAnything() throws IOException {
        final Path accelerated = directory.resolve("accelerated.yaml");
        Files.writeString(accelerated, VALID.replace("duration: 1s", "duration: 1s, time_mode: ACCELERATED"));
        final RecordingLink link = new RecordingLink();

        final int status = SimulatorCli.execute(
                new String[] {"run", accelerated.toString(), "--host", "h", "--oe-port", "1", "--md-port", "2"},
                print(out), print(err), new StopSignal(), address -> link);

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).contains("ACCELERATED").contains("not supported yet");
        assertThat(link.opened).as("no session was opened").isZero();
        assertThat(link.closed).isTrue();
    }

    // ---- the command line --------------------------------------------------

    @Test
    void shouldExplainABadCommandLine() {
        assertUsage("no command given");
        assertUsage("unknown command: launch", "launch", valid.toString());
        assertUsage("validate takes one scenario file, got 0", "validate");
        assertUsage("validate takes one scenario file, got 2", "validate", "a.yaml", "b.yaml");
        assertUsage("unknown option for validate: --host", "validate", valid.toString(), "--host", "h");
        assertUsage("run needs --host", "run", valid.toString(), "--oe-port", "1", "--md-port", "2");
        assertUsage("run needs --md-port", "run", valid.toString(), "--host", "h", "--oe-port", "1");
        assertUsage("--oe-port must be a whole number from 1 to 65535, was: http",
                "run", valid.toString(), "--host", "h", "--oe-port", "http", "--md-port", "2");
        assertUsage("--md-port must be a whole number from 1 to 65535, was: 70000",
                "run", valid.toString(), "--host", "h", "--oe-port", "1", "--md-port", "70000");
        assertUsage("option --md-port needs a value", "run", valid.toString(), "--host", "h", "--md-port");
        assertUsage("option --host given twice", "run", valid.toString(), "--host", "h", "--host", "i");
        assertUsage("unknown option for run: --port", "run", valid.toString(), "--port", "1");
        assertUsage("--step-ms must be a whole number from 1 to 60000, was: 0",
                "run", valid.toString(), "--host", "h", "--oe-port", "1", "--md-port", "2", "--step-ms", "0");
        assertUsage("--md-requests must be per-instrument or combined, was: both",
                "run", valid.toString(), "--host", "h", "--oe-port", "1", "--md-port", "2", "--md-requests", "both");
        assertThat(dialled).isEmpty();
    }

    private void assertUsage(final String message, final String... args) {
        out.reset();
        err.reset();
        assertThat(execute(args)).as("%s", message).isEqualTo(SimulatorCli.EXIT_USAGE);
        assertThat(text(err)).contains(message).contains("usage:").contains("simulator run <scenario.yaml>");
        assertThat(text(out)).isEmpty();
    }

    // ---- helpers -----------------------------------------------------------

    /** Run a command against a market that records the address asked for and is then not there. */
    private int execute(final String... args) {
        return SimulatorCli.execute(args, print(out), print(err), new StopSignal(), address -> {
            dialled.add(address);
            throw new ScenarioRunException("stub market is not there");
        });
    }

    private static PrintStream print(final ByteArrayOutputStream bytes) {
        return new PrintStream(bytes, true, StandardCharsets.UTF_8);
    }

    private static String text(final ByteArrayOutputStream bytes) {
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static final class RecordingLink implements MarketLink {

        private int opened;
        private boolean closed;

        @Override
        public MarketConnector open(final AgentId agent, final KernelHandle kernel, final MailboxSink mailbox) {
            opened++;
            throw new ScenarioRunException("should not be asked");
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}

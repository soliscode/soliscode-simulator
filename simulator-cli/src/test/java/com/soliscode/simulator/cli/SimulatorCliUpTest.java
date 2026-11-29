/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.cli;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.app.MarketLink;
import com.soliscode.simulator.app.ScenarioRunException;
import com.soliscode.simulator.app.StopSignal;
import com.soliscode.simulator.app.market.MarketProcess;
import com.soliscode.simulator.app.market.MarketSettings;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * How {@code up} ends (F-010 R-07): a finished run prints its summary;
 * a run whose market fails says so with the end of the market's log, or
 * that the log is empty; a run directory that cannot be made is refused.
 * And {@code serve} on a port that is taken says why it cannot start.
 * The launched market is a jar that lists no settings and has no main
 * class, so its process exits at once, saying so in its log.
 */
final class SimulatorCliUpTest {

    @TempDir
    private Path directory;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @Test
    void aRunStoppedAtOnceFinishesAndPrintsItsSummary() throws IOException {
        final Path bundle = bundle("connect_to: { host: 127.0.0.1, port_a: 9876, port_b: 9877 }");
        final StopSignal stop = new StopSignal();
        stop.request();
        final OpeningLink link = new OpeningLink();

        final int status = SimulatorCli.execute(new String[] {"up", bundle.toString(), "--runs", runs()},
                print(out), print(err), stop, address -> link);

        assertThat(status).as(text(err)).isEqualTo(SimulatorCli.EXIT_OK);
        assertThat(text(out)).contains("was stopped").contains("SIM_AGENT1");
        assertThat(text(err)).isEmpty();
        assertThat(link.opened).hasValue(1);
    }

    @Test
    void aMarketThatExitsAsItStartsFailsTheRunWithTheEndOfItsLog() throws IOException {
        final Path bundle = launching();

        final int status = SimulatorCli.execute(new String[] {"up", bundle.toString(), "--runs", runs()},
                print(out), print(err), new StopSignal(), address -> new OpeningLink());

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).startsWith("cannot run " + bundle + ": the market exited with status ")
                .contains(" before it was ready\n  the end of the market's log, ")
                .contains(MarketProcess.LOG + ":\n    ")
                .contains("market.jar");
        assertThat(text(out)).isEmpty();
    }

    @Test
    void aRunStoppedWhileItsMarketStartsSaysTheMarketsLogIsEmpty() throws IOException {
        final Path bundle = launching();
        final StopSignal stop = new StopSignal();
        stop.request();

        final int status = SimulatorCli.execute(new String[] {"up", bundle.toString(), "--runs", runs()},
                print(out), print(err), stop, address -> new OpeningLink());

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).startsWith("cannot run " + bundle
                        + ": the run was stopped while the market was starting\n")
                .contains("  the market's log, ").endsWith(MarketProcess.LOG + ", has nothing in it\n");
    }

    @Test
    void aRunDirectoryThatCannotBeMadeIsRefused() throws IOException {
        final Path bundle = bundle("connect_to: { host: 127.0.0.1, port_a: 9876, port_b: 9877 }");
        final Path file = Files.writeString(directory.resolve("not-a-directory"), "");

        final int status = SimulatorCli.execute(new String[] {"up", bundle.toString(), "--runs", file.toString()},
                print(out), print(err), new StopSignal(), address -> new OpeningLink());

        assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
        assertThat(text(err)).startsWith("cannot run " + bundle + ": cannot create a run directory under " + file);
    }

    @Test
    void serveOnAPortThatIsTakenSaysWhy() throws IOException {
        try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            final int port = taken.getLocalPort();

            final int status = SimulatorCli.execute(new String[] {"serve", "--port", Integer.toString(port),
                    "--bundles", directory.toString(), "--runs", runs()}, print(out), print(err), new StopSignal(),
                    address -> {
                        throw new ScenarioRunException("not used");
                    });

            assertThat(status).isEqualTo(SimulatorCli.EXIT_FAILED);
            assertThat(text(err)).startsWith("cannot start the orchestrator service on port " + port + ": ")
                    .doesNotContain("Exception");
            assertThat(text(out)).isEmpty();
        }
    }

    private String runs() {
        return directory.resolve("runs").toString();
    }

    /** A bundle of one noise trader whose deployment's market is {@code market}. */
    private Path bundle(final String market) throws IOException {
        final Path bundle = Files.createDirectories(directory.resolve("bundle"));
        Files.writeString(bundle.resolve("scenario.yaml"), """
                schema_version: 1
                scenario: { id: cli-up, duration: 60s }
                instruments: [ { id: AAA, starting_price: 10 } ]
                populations:
                  noise:
                    kind: NoiseAgent
                    count: 1
                    instruments: ALL
                    parameters: { wakeup_rate_hz: 1, order_size: 1 }
                """);
        Files.writeString(bundle.resolve("deployment.yaml"), """
                schema_version: 1
                deployment:
                  market:
                    %s
                """.formatted(market));
        return bundle;
    }

    /** A bundle that launches the market from a jar beside it that lists no settings and has no main class. */
    private Path launching() throws IOException {
        final Path bundle = bundle("launch: { jar: ../market.jar, stop_timeout: 10s }");
        try (OutputStream file = Files.newOutputStream(directory.resolve("market.jar"));
             JarOutputStream jar = new JarOutputStream(file)) {
            jar.putNextEntry(new JarEntry(MarketSettings.CATALOG));
            jar.write("{ \"venue\": \"market\", \"version\": \"9.9.9\", \"format\": 1, \"settings\": [] }"
                    .getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }
        Files.writeString(bundle.resolve("market.yaml"), "market: {}\n");
        return bundle;
    }

    private static PrintStream print(final ByteArrayOutputStream bytes) {
        return new PrintStream(bytes, true, StandardCharsets.UTF_8);
    }

    private static String text(final ByteArrayOutputStream bytes) {
        return bytes.toString(StandardCharsets.UTF_8);
    }

    /** A market that lets every agent log on. */
    private static final class OpeningLink implements MarketLink {

        private final AtomicInteger opened = new AtomicInteger();

        @Override
        public MarketConnector open(final AgentId agent, final KernelHandle kernel, final MailboxSink mailbox) {
            opened.incrementAndGet();
            return new FillingConnector(agent, mailbox);
        }

        @Override
        public boolean drop(final AgentId agent) {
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

    /** Fills each order in full as it is sent, and cancels at once; no RFQ. */
    private static final class FillingConnector implements MarketConnector {

        private final AgentId agent;
        private final MailboxSink mailbox;
        private final AtomicInteger nextId = new AtomicInteger();

        FillingConnector(final AgentId agentArg, final MailboxSink mailboxArg) {
            this.agent = agentArg;
            this.mailbox = mailboxArg;
        }

        @Override
        public void connect() { }

        @Override
        public void disconnect() { }

        @Override
        public ClOrdId submit(final Order order) {
            final ClOrdId id = nextId();
            mailbox.enqueue(agent, new ExecutionReportEvent(0L, id, null, order.instrument(), order.side(),
                    ExecType.TRADE, 0L, order.quantity(), order.quantity(), order.limitPriceTicks(), null));
            return id;
        }

        @Override
        public ClOrdId cancel(final CancelRequest request) {
            final ClOrdId id = nextId();
            mailbox.enqueue(agent, new ExecutionReportEvent(0L, id, request.origClOrdId(), request.instrument(),
                    request.side(), ExecType.CANCELED, 0L, 0L, 0L, 0L, null));
            return id;
        }

        @Override
        public ClOrdId replace(final ReplaceRequest request) {
            return nextId();
        }

        @Override
        public void subscribe(final MarketDataSubscriptionRequest request) { }

        @Override
        public QuoteReqId requestQuote(final RfqRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ClOrdId acceptQuote(final QuoteAcceptance acceptance) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void passQuote(final QuoteId quote, final String instrument) {
            throw new UnsupportedOperationException();
        }

        @Override
        public QuoteId sendQuote(final DealerQuote quote) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void withdrawQuote(final QuoteReqId request, final QuoteId quote, final String instrument) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void declineRequest(final QuoteReqId request, final String instrument) {
            throw new UnsupportedOperationException();
        }

        @Override
        public QuoteStatusReqId requestQuoteStatus(final String instrument) {
            throw new UnsupportedOperationException();
        }

        @Override
        public MarketConnectorState state() {
            return MarketConnectorState.READY;
        }

        @Override
        public AgentId agentId() {
            return agent;
        }

        private ClOrdId nextId() {
            return new ClOrdId(agent.value() + "-" + nextId.incrementAndGet());
        }
    }
}

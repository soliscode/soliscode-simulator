/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteCounter;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.MarketLink;
import com.soliscode.simulator.app.StopSignal;
import com.soliscode.simulator.cli.SimulatorCli;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.BootstrapConfig;
import com.soliscode.simulator.connector.ArtioMarketConnector;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The simulator's ClOrdIDs never repeat for a session name (F-003 R-19,
 * T-0078): not when the same agent's connector is made again, and not
 * across two runs against the same market. Before T-0078 a new connector
 * started again at {@code <agent>-1}, and the market refused the repeats
 * as duplicates.
 */
final class ClOrdIdsNeverRepeatTest {

    private static final int ORDERS = 5;
    /// One share, immediate or cancel, at the lowest price: always answered, never resting.
    private static final Order ORDER = new Order(
            TopologyAFixture.INSTRUMENT, Side.BUY, OrderType.LIMIT, TimeInForce.IMMEDIATE_OR_CANCEL, 1L, 1L, null);
    private static final String OE_COMP_ID = TopologyAFixture.AGENT3_ID + ".OE";
    private static final String MD_COMP_ID = TopologyAFixture.AGENT3_ID + ".MD";

    @TempDir
    private Path directory;
    @Nullable private TopologyAFixture fixture;

    @BeforeEach
    void start() {
        fixture = TopologyAFixture.startWithoutConnectors(BootstrapConfig.defaults());
    }

    @AfterEach
    void stop() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    void aConnectorMadeAgainForTheSameAgentRepeatsNoClOrdId() {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();
        final List<ClOrdId> sent = new ArrayList<>();
        final Reports reports = new Reports(null);
        for (int connection = 0; connection < 2; connection++) {
            Awaitility.await("the market released " + OE_COMP_ID).atMost(15, TimeUnit.SECONDS)
                    .pollInterval(10, TimeUnit.MILLISECONDS)
                    .until(() -> !f.marketHasOrderEntrySession(OE_COMP_ID)
                            && !f.marketHasMarketDataSession(MD_COMP_ID));
            final ArtioMarketConnector connector =
                    f.createSplitConnector(TopologyAFixture.AGENT3_ID, f.marketDataPort(), reports);
            try {
                for (int i = 0; i < ORDERS; i++) {
                    final ClOrdId id = connector.submit(ORDER);
                    sent.add(id);
                    Awaitility.await("an answer to " + id).atMost(5, TimeUnit.SECONDS)
                            .pollInterval(5, TimeUnit.MILLISECONDS).until(() -> reports.answered(id));
                }
            } finally {
                connector.disconnect();
                assertThat(f.awaitLogouts(TimeUnit.SECONDS.toNanos(10))).as("logged out").isTrue();
            }
        }

        assertInOrderWithoutRepeats(sent);
        assertThat(reports.rejected()).as("orders the market refused").isEmpty();
    }

    @Test
    void twoRunsAgainstTheSameMarketRepeatNoClOrdId() throws IOException {
        final TopologyAFixture f = fixture;
        assertThat(f).isNotNull();
        final Path scenario = scenarioFile("scenarios/short-run.yaml");
        final Map<AgentId, List<ClOrdId>> sentByAgent = new ConcurrentHashMap<>();
        final List<ExecutionReportEvent> rejected = new CopyOnWriteArrayList<>();
        for (int run = 0; run < 2; run++) {
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final ByteArrayOutputStream err = new ByteArrayOutputStream();
            final int status = SimulatorCli.execute(
                    new String[] {"run", scenario.toString(), "--host", "127.0.0.1",
                            "--oe-port", Integer.toString(f.orderEntryPort()),
                            "--md-port", Integer.toString(f.marketDataPort()),
                            "--runs", directory.resolve("runs-" + run).toString()},
                    print(out), print(err), new StopSignal(),
                    address -> new RecordingLink(ArtioMarketLink.connect(address), sentByAgent, rejected::add));
            assertThat(status).as(err.toString(StandardCharsets.UTF_8)).isEqualTo(SimulatorCli.EXIT_OK);
        }

        assertThat(sentByAgent).isNotEmpty();
        sentByAgent.forEach((agent, sent) -> {
            assertThat(sent).as("%s sent orders", agent).isNotEmpty();
            assertInOrderWithoutRepeats(sent);
        });
        assertThat(rejected).as("orders the market refused").isEmpty();
    }

    /** No ClOrdID repeats, and each sorts after the one sent before it, as text. */
    private static void assertInOrderWithoutRepeats(final List<ClOrdId> sent) {
        final Set<ClOrdId> distinct = new HashSet<>(sent);
        assertThat(distinct).as("distinct ClOrdIDs of %s", sent).hasSize(sent.size());
        for (int i = 1; i < sent.size(); i++) {
            assertThat(sent.get(i).value()).as("in order").isGreaterThan(sent.get(i - 1).value());
        }
    }

    private Path scenarioFile(final String resource) throws IOException {
        final Path file = directory.resolve(Path.of(resource).getFileName().toString());
        try (InputStream in = ClOrdIdsNeverRepeatTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as("scenario resource %s", resource).isNotNull();
            Files.copy(in, file);
        }
        return file;
    }

    private static PrintStream print(final ByteArrayOutputStream bytes) {
        return new PrintStream(bytes, true, StandardCharsets.UTF_8);
    }

    /** Execution reports a connector delivers, passed on to a mailbox when there is one. */
    private static final class Reports implements MailboxSink {

        private final Set<ClOrdId> answered = ConcurrentHashMap.newKeySet();
        private final List<ExecutionReportEvent> rejected = new CopyOnWriteArrayList<>();
        @Nullable private final MailboxSink next;

        Reports(final @Nullable MailboxSink nextArg) {
            this.next = nextArg;
        }

        boolean answered(final ClOrdId id) {
            return answered.contains(id);
        }

        List<ExecutionReportEvent> rejected() {
            return rejected;
        }

        @Override
        public void enqueue(final AgentId target, final Event event) {
            if (event instanceof ExecutionReportEvent report) {
                answered.add(report.clOrdId());
                if (report.execType() == ExecType.REJECTED) {
                    rejected.add(report);
                }
            }
            if (next != null) {
                next.enqueue(target, event);
            }
        }
    }

    /** A run's market link that records every ClOrdID its connectors send and every order refused. */
    private static final class RecordingLink implements MarketLink {

        private final MarketLink link;
        private final Map<AgentId, List<ClOrdId>> sentByAgent;
        private final Consumer<ExecutionReportEvent> onRejected;

        RecordingLink(final MarketLink linkArg, final Map<AgentId, List<ClOrdId>> sentByAgentArg,
                      final Consumer<ExecutionReportEvent> onRejectedArg) {
            this.link = linkArg;
            this.sentByAgent = sentByAgentArg;
            this.onRejected = onRejectedArg;
        }

        @Override
        public MarketConnector open(final AgentId agent, final KernelHandle kernel, final MailboxSink mailbox) {
            final List<ClOrdId> sent = sentByAgent.computeIfAbsent(agent, _ -> new CopyOnWriteArrayList<>());
            final MailboxSink watching = (target, event) -> {
                if (event instanceof ExecutionReportEvent report && report.execType() == ExecType.REJECTED) {
                    onRejected.accept(report);
                }
                mailbox.enqueue(target, event);
            };
            return new RecordingConnector(link.open(agent, kernel, watching), sent);
        }

        @Override
        public void onLost(final Consumer<String> listener) {
            link.onLost(listener);
        }

        @Override
        public boolean awaitDisconnected() {
            return link.awaitDisconnected();
        }

        @Override
        public boolean drop(final AgentId agent) {
            return link.drop(agent);
        }

        @Override
        public boolean reconnects() {
            return link.reconnects();
        }

        @Override
        public void close() {
            link.close();
        }
    }

    /** A connector that records the ClOrdID of every order, cancel, and replace it sends. */
    private record RecordingConnector(MarketConnector connector, List<ClOrdId> sent) implements MarketConnector {

        @Override
        public void connect() {
            connector.connect();
        }

        @Override
        public void disconnect() {
            connector.disconnect();
        }

        @Override
        public ClOrdId submit(final Order order) {
            return record(connector.submit(order));
        }

        @Override
        public ClOrdId cancel(final CancelRequest request) {
            return record(connector.cancel(request));
        }

        @Override
        public ClOrdId replace(final ReplaceRequest request) {
            return record(connector.replace(request));
        }

        @Override
        public void subscribe(final MarketDataSubscriptionRequest request) {
            connector.subscribe(request);
        }

        @Override
        public QuoteReqId requestQuote(final RfqRequest request) {
            return connector.requestQuote(request);
        }

        @Override
        public ClOrdId acceptQuote(final QuoteAcceptance acceptance) {
            return connector.acceptQuote(acceptance);
        }

        @Override
        public void passQuote(final QuoteId quote, final String instrument) {
            connector.passQuote(quote, instrument);
        }

        @Override
        public QuoteId sendQuote(final DealerQuote quote) {
            return connector.sendQuote(quote);
        }

        @Override
        public void withdrawQuote(final QuoteReqId request, final QuoteId quote, final String instrument) {
            connector.withdrawQuote(request, quote, instrument);
        }

        @Override
        public void declineRequest(final QuoteReqId request, final String instrument) {
            connector.declineRequest(request, instrument);
        }

        @Override
        public QuoteStatusReqId requestQuoteStatus(final String instrument) {
            return connector.requestQuoteStatus(instrument);
        }

        @Override
        public ClOrdId counterQuote(final QuoteCounter counter) {
            return connector.counterQuote(counter);
        }

        @Override
        public ClOrdId acceptCounter(final QuoteId ownQuote, final String instrument, final long priceTicks) {
            return connector.acceptCounter(ownQuote, instrument, priceTicks);
        }

        @Override
        public void declineCounter(final QuoteId ownQuote, final String instrument) {
            connector.declineCounter(ownQuote, instrument);
        }

        @Override
        public MarketConnectorState state() {
            return connector.state();
        }

        @Override
        public AgentId agentId() {
            return connector.agentId();
        }

        private ClOrdId record(final ClOrdId id) {
            sent.add(id);
            return id;
        }
    }
}

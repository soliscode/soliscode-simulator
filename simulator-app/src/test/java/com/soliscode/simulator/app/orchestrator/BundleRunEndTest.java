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
import java.util.concurrent.atomic.AtomicInteger;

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
import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.BuiltProtocols;
import com.soliscode.simulator.app.MarketLink;
import com.soliscode.simulator.app.ScenarioRunException;
import com.soliscode.simulator.app.ScenarioRunner;
import com.soliscode.simulator.app.StopSignal;
import com.soliscode.simulator.app.market.FakeMarketJar;
import com.soliscode.simulator.app.market.FakeMarketMain;
import com.soliscode.simulator.app.market.MarketProcess;
import com.soliscode.simulator.config.Bundle;
import com.soliscode.simulator.config.BundleLoader;
import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.report.ReportSettings;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * How a {@link BundleRun} ends (F-010 R-07): finished; failed because
 * the market could not be started, or exited during the run, with the
 * market the cause; and failed for another reason, with the market it
 * started stopped all the same. The market is a stand-in ({@link
 * FakeMarketJar}) in a process of its own.
 */
final class BundleRunEndTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-15T14:30:05Z"), ZoneOffset.UTC);
    private static final String CONNECT_TO = "{ connect_to: { host: 127.0.0.1, port_a: 9876, port_b: 9877 } }";
    private static final String LAUNCH = "{ launch: { jar: ../jars/fake-market.jar, stop_timeout: 10s } }";

    @TempDir
    private Path directory;

    @Test
    void aRunStoppedAtOnceFinishesWithItsSummary() throws IOException {
        final StopSignal stop = new StopSignal();
        stop.request();
        final OpeningLink link = new OpeningLink();
        final BundleRun run = new BundleRun(bundle(CONNECT_TO), directory.resolve("runs"),
                ScenarioRunner.Options.defaults(), address -> link, stop, CLOCK);
        final List<RunState> seen = new ArrayList<>();
        run.addListener(status -> seen.add(status.state()));

        final BundleRun.RunResult result = run.run();

        assertThat(seen).containsSubsequence(RunState.CONNECTING, RunState.RUNNING, RunState.STOPPING,
                RunState.FINISHED).endsWith(RunState.FINISHED);
        assertThat(result.status().failure()).isNull();
        assertThat(result.marketFailed()).isFalse();
        assertThat(result.marketLogTail()).isEmpty();
        assertThat(result.summary()).isNotNull();
        assertThat(result.summary().stoppedOnSignal()).isTrue();
        assertThat(link.opened).hasValue(1);
        assertThat(run.runDirectory().resolve(BundleRun.SUMMARY)).isRegularFile();
    }

    @Test
    void aMarketThatCannotBeStartedFailsTheRunWithTheMarketTheCause() throws IOException {
        final BundleRun run = new BundleRun(bundle("{ launch: { jar: none.jar } }"), directory.resolve("runs"),
                ScenarioRunner.Options.defaults(), address -> new OpeningLink(), new StopSignal(), CLOCK);

        final BundleRun.RunResult result = run.run();

        assertThat(result.status().state()).isEqualTo(RunState.FAILED);
        assertThat(result.status().failure()).startsWith("the market's jar ").contains("none.jar does not exist");
        assertThat(result.marketFailed()).isTrue();
        assertThat(result.summary()).isNull();
    }

    @Test
    void aMarketThatExitsDuringTheRunIsTheFailure() throws IOException {
        fakeMarket(FakeMarketJar.Mode.READY_THEN_EXIT);
        final BundleRun run = new BundleRun(bundle(LAUNCH),
                directory.resolve("runs"), ScenarioRunner.Options.defaults(), address -> new OpeningLink(),
                new StopSignal(), CLOCK);

        final BundleRun.RunResult result = run.run();

        assertThat(result.status().state()).isEqualTo(RunState.FAILED);
        assertThat(result.status().failure())
                .isEqualTo("the market exited during the run, with status " + FakeMarketMain.EXIT_STATUS);
        assertThat(result.status().orderEntryPort()).as("the port the market bound")
                .isEqualTo(FakeMarketMain.ORDER_ENTRY_PORT);
        assertThat(result.marketFailed()).isTrue();
        assertThat(result.summary()).as("the agents ran, and were stopped when the market exited").isNotNull();
        assertThat(result.summary().stoppedOnSignal()).isTrue();
    }

    @Test
    void aRunThatFailsWithItsMarketRunningStopsTheMarket() throws IOException {
        fakeMarket(FakeMarketJar.Mode.READY);
        final BundleRun run = new BundleRun(bundle(LAUNCH),
                directory.resolve("runs"), ScenarioRunner.Options.defaults(), address -> new RefusingLink(),
                new StopSignal(), CLOCK);

        final BundleRun.RunResult result = run.run();

        assertThat(result.status().failure()).isEqualTo("the logon of SIM_AGENT1 was refused by the test");
        assertThat(result.marketFailed()).as("the market is not the cause").isFalse();
        assertThat(result.status().marketPid()).isPositive();
        assertThat(ProcessHandle.of(result.status().marketPid()).map(ProcessHandle::isAlive).orElse(false))
                .as("the market it started is stopped").isFalse();
        assertThat(run.runDirectory().resolve(MarketProcess.PID)).isRegularFile();
    }

    /**
     * T-0138, F-010 R-06 and AC-29: {@code up} on a bundle whose noise trader's order entry is {@code fixp-1.1}
     * switches the launched market's binary order entry on, at a port it chooses, takes the port it bound from
     * its readiness file, and dials it; the summary and the report name the protocol.
     */
    @Test
    void aRunWithAPopulationOnFixpSwitchesTheMarketsBinaryOrderEntryOnAndDialsItsPort() throws IOException {
        fakeMarket(FakeMarketJar.Mode.READY);
        final StopSignal stop = new StopSignal();
        final List<ArtioMarketLink.Address> dialled = new ArrayList<>();
        final OpeningLink link = new OpeningLink();
        final BundleRun run = new BundleRun(bundle(LAUNCH, """
                  sessions: { status_requests: market_data }
                  protocols:
                    order_entry: { protocol: fixp-1.1, application: oe-sbe-v1 }
                """), directory.resolve("runs"),
                ScenarioRunner.Options.defaults().withReport(ReportSettings.in(directory, Map.of())), address -> {
                    dialled.add(address);
                    stop.request();
                    return link;
                }, stop, CLOCK);

        final BundleRun.RunResult result = run.run();

        assertThat(result.status().failure()).isNull();
        assertThat(result.status().fixpPort()).isEqualTo(FakeMarketMain.FIXP_PORT);
        assertThat(dialled).singleElement().extracting(ArtioMarketLink.Address::fixpPort)
                .isEqualTo(FakeMarketMain.FIXP_PORT);
        final String configuration = Files.readString(run.runDirectory().resolve(MarketProcess.CONFIGURATION));
        assertThat(configuration).contains("enabled: true").contains("protocol: \"FIXP\"");
        assertThat(result.summary()).isNotNull();
        assertThat(result.summary().describe()).contains("oe=fixp-1.1 md=fix-4.4");
        assertThat(Files.readString(run.runDirectory().resolve("report-agents.csv"))).contains("fixp-1.1");
    }

    /** The stand-in for the market's jar that {@link #LAUNCH} names, outside the bundle. */
    private void fakeMarket(final FakeMarketJar.Mode mode) throws IOException {
        final Path jars = directory.resolve("jars");
        Files.createDirectories(jars);
        FakeMarketJar.write(jars.resolve("fake-market.jar"), mode);
    }

    /** A small bundle whose deployment's {@code market} is {@code market}. */
    private Bundle bundle(final String market) throws IOException {
        return bundle(market, "");
    }

    /** A small bundle whose deployment's {@code market} is {@code market}, with more of the deployment after it. */
    private Bundle bundle(final String market, final String more) throws IOException {
        final Path bundle = directory.resolve("bundle");
        Files.createDirectories(bundle);
        Files.writeString(bundle.resolve(Bundle.SCENARIO), """
                schema_version: 1
                scenario: { id: small, duration: 60s }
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
                  market: %s
                """.formatted(market) + more);
        return BundleLoader.load(bundle, BuiltProtocols.CATALOG);
    }

    /** A market that lets every agent log on, and fills each order the moment it is sent. */
    private static final class OpeningLink implements MarketLink {

        private final AtomicInteger opened = new AtomicInteger();

        @Override
        public MarketConnector open(final AgentId agent, final KernelHandle kernel, final MailboxSink mailbox) {
            opened.incrementAndGet();
            return new FillingConnector(agent, mailbox);
        }

        /** Any protocols: it speaks whatever it is asked to (T-0138). */
        @Override
        public MarketConnector open(final AgentId agent, final Deployment.AgentProtocols protocols,
                                    final KernelHandle kernel, final MailboxSink mailbox) {
            return open(agent, kernel, mailbox);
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

    /** A market that refuses every logon. */
    private static final class RefusingLink implements MarketLink {

        @Override
        public MarketConnector open(final AgentId agent, final KernelHandle kernel, final MailboxSink mailbox) {
            throw new ScenarioRunException("the logon of " + agent.value() + " was refused by the test");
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

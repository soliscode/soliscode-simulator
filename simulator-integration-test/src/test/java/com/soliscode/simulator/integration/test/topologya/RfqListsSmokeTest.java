/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agents.core.RfqDealerAgent;
import com.soliscode.simulator.agents.core.RfqRequesterAgent;
import com.soliscode.simulator.agents.core.TradingAgent;
import com.soliscode.simulator.app.LocalScenario;
import com.soliscode.simulator.config.AgentKind;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap;
import com.soliscode.simulator.report.MarketTape;
import com.soliscode.simulator.report.Report;
import com.soliscode.simulator.report.ReportSettings;
import com.soliscode.simulator.report.RfqLine;
import com.soliscode.simulator.report.RfqLists;
import com.soliscode.simulator.report.RfqTape;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RFQ lists driven by the simulator's agents against the embedded market
 * (T-0119, F-005 AC-28, F-010 AC-19): one client sending half its requests
 * as a list of two securities, invited to the dealers whole, and half as
 * single requests, and two dealers
 * each the cheaper on one of them, so that each list's lines trade with
 * both. Every position is what the market reported, and the RFQ report's
 * counts, the lists' and the single requests', are the agents' own.
 */
final class RfqListsSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(RfqListsSmokeTest.class);
    private static final String SCENARIO = "scenarios/rfq-lists.yaml";
    private static final List<String> SECURITIES = List.of(TopologyAFixture.RFQ_INSTRUMENT,
            TopologyAFixture.RFQ_SECOND_INSTRUMENT);
    private static final long SECOND = 1_000_000_000L;
    private static final long STEP = 50_000_000L;

    private @Nullable TopologyAFixture fixture;
    private @Nullable MarketTape tape;

    @BeforeEach
    void setUp() {
        // No connector opens before the tape is in front of the agents' mailboxes (#116).
        fixture = TopologyAFixture.startWithoutConnectors(ArtioConnectorBootstrap.BootstrapConfig.defaults(),
                "--market.rfq.enabled=true",
                // Release 0.1.29 checks RFQ trades against the risk limits (its T-0308): the fixture's position
                // and quantity limits, sized for the stock smokes, would refuse a bond trade of millions.
                "--market.risk.max-net-long-position=0",
                "--market.risk.max-net-short-position=0",
                "--market.risk.max-gross-position=0",
                "--market.risk.max-daily-qty=0",
                "--market.rfq.quote-window.timer-seconds=3",
                "--market.rfq.execution-mode=EXPLICIT",
                "--market.rfq.anonymization.strategy=ANONYMOUS",
                "--market.rfq.quote-type.default-value=TRADEABLE",
                "--market.rfq.quote-presentation=LIVE",
                "--market.rfq.selection-timeout-seconds=1",
                "--market.rfq.dealer-feedback=TRADED_AWAY",
                // Each dealer is sent a list whole, so that it knows the list's lines as a list (F-003 R-26).
                "--market.rfq.list.invitation=WHOLE_LIST", "--market.rfq.list.max-lines=40");
    }

    @AfterEach
    void tearDown() {
        final TopologyAFixture f = fixture;
        if (f == null) {
            return;
        }
        try {
            assertThat(f.inboundDecodeFailures()).as("inbound messages that failed to decode").isZero();
        } finally {
            f.close();
        }
    }

    @Test
    void listsTradeLineByLineWithBothDealersAndTheReportAgreesWithTheAgents() {
        final Run run = run(30 * SECOND);
        final RfqRequesterAgent client = run.client;

        assertThat(client.listsSent()).as("lists sent").isGreaterThanOrEqualTo(3L);
        assertThat(client.listLinesSent()).as("two lines a list").isEqualTo(2 * client.listsSent());
        assertThat(client.requestsSent()).as("single requests beside the lists").isGreaterThanOrEqualTo(3L);
        assertThat(client.listLinesTraded()).as("lines traded").isGreaterThanOrEqualTo(4L);
        assertThat(client.traded()).as("single requests traded").isPositive();
        assertThat(run.dealers).allSatisfy(d -> {
            assertThat(d.listLinesInvited()).as("%s invited to lists' lines", d.id()).isPositive();
            assertThat(d.listLinesWon()).as("%s won lines", d.id()).isPositive();
        });
        assertThat(run.dealers.stream().mapToLong(RfqDealerAgent::listLinesWon).sum()).as("one winner a line")
                .isEqualTo(client.listLinesTraded());
        assertThat(run.dealers.stream().mapToLong(RfqDealerAgent::won).sum()).as("one winner a trade")
                .isEqualTo(client.listLinesTraded() + client.traded());
        // The agents apply their last fills on the kernel's threads, a moment after the ledger has them.
        Awaitility.await("the books agree with the market").atMost(15, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> run.all().stream().allMatch(a -> agrees(a, fixture().ledger())));
        for (final TradingAgent agent : run.all()) {
            assertThat(agent.untrackedFills()).as("%s's untracked fills", agent.id()).isZero();
            assertThat(agent.duplicateFillReports()).as("%s's repeated fills", agent.id()).isZero();
            assertThat(agent.businessRejects()).as("%s's messages refused", agent.id()).isZero();
        }

        final long at = fixture().scheduler().currentTime() + RfqTape.SETTLE_NANOS;
        Awaitility.await("the RFQ report agrees with the agents").atMost(15, TimeUnit.SECONDS)
                .pollInterval(200, TimeUnit.MILLISECONDS)
                .until(() -> disagreements(run, tape().report(at, false)).isEmpty());
        tape().rfq().settleAll();
        final Report report = tape().report(at, false);
        assertThat(disagreements(run, report)).as("the report against the agents' counts").isEmpty();
        final RfqLists lists = report.rfqLists();
        LOG.info("RFQ lists report: {}", lists);
        assertThat(lists.listsSent()).isEqualTo(client.listsSent());
        assertThat(lists.invitedWhole()).as("every list invited whole").isEqualTo(client.listsSent());
        assertThat(lists.tradedWithDealers(2)).as("lists whose two lines traded with the two dealers")
                .isPositive();
        assertThat(report.unmatchedRequests()).as("records no call confirmed").isZero();
        assertThat(report.unmatchedFills()).as("fills no acceptance claimed").isZero();
    }

    private static boolean agrees(final TradingAgent agent, final FillLedger ledger) {
        for (final String security : SECURITIES) {
            if (agent.position(security) != ledger.netPosition(agent.id(), security)) {
                return false;
            }
        }
        return true;
    }

    /** Each list column, summed over the securities, that differs from the agents' count of it. */
    private static List<String> disagreements(final Run run, final Report report) {
        final RfqRequesterAgent c = run.client;
        long sent = 0L;
        long refused = 0L;
        long quoted = 0L;
        long traded = 0L;
        long passed = 0L;
        long expired = 0L;
        long forgotten = 0L;
        long shown = 0L;
        long accepted = 0L;
        long acceptancesRefused = 0L;
        long dealerLines = 0L;
        for (final RfqLine line : report.rfqRun()) {
            final RfqLine.Lists l = line.lists();
            sent += l.linesSent();
            refused += l.linesRefused();
            quoted += l.linesQuoted();
            traded += l.linesTraded();
            passed += l.linesPassed();
            expired += l.linesExpired();
            forgotten += l.linesForgotten();
            shown += l.quotesShown();
            accepted += l.accepted();
            acceptancesRefused += l.acceptancesRefused();
            dealerLines += l.dealerListLines();
        }
        final List<String> wrong = new ArrayList<>();
        // The single requests' columns, as RfqAgentsSmokeTest checks them, now beside lists' lines.
        long single = 0L;
        long singleTraded = 0L;
        long singlePassed = 0L;
        long singleExpired = 0L;
        long singleQuoted = 0L;
        long singleAccepted = 0L;
        long invitations = 0L;
        long dealerQuoted = 0L;
        long dealerDeclined = 0L;
        for (final RfqLine line : report.rfqRun()) {
            single += line.sent();
            singleTraded += line.traded();
            singlePassed += line.passed();
            singleExpired += line.expired();
            singleQuoted += line.quoted();
            singleAccepted += line.accepted();
            invitations += line.invitations();
            dealerQuoted += line.dealerQuoted();
            dealerDeclined += line.dealerDeclined();
        }
        check(wrong, "sent", single, c.requestsSent());
        check(wrong, "traded", singleTraded, c.traded());
        check(wrong, "passed", singlePassed, c.passed());
        check(wrong, "expired", singleExpired, c.endedByMarket());
        check(wrong, "quoted", singleQuoted, c.requestsQuoted());
        check(wrong, "accepted", singleAccepted, c.acceptancesSent());
        check(wrong, "invitations", invitations,
                run.dealers.stream().mapToLong(d -> d.invited() + d.declined()).sum());
        check(wrong, "dealer quotes", dealerQuoted, run.dealers.stream().mapToLong(RfqDealerAgent::quoted).sum());
        check(wrong, "dealer declines", dealerDeclined,
                run.dealers.stream().mapToLong(d -> d.passed() + d.declined()).sum());
        check(wrong, "list_lines_sent", sent, c.listLinesSent());
        check(wrong, "list_lines_refused", refused, c.listLinesRefused());
        check(wrong, "list_lines_quoted", quoted, c.listLinesQuoted());
        check(wrong, "list_lines_traded", traded, c.listLinesTraded());
        check(wrong, "list_lines_passed", passed, c.listLinesPassed());
        check(wrong, "list_lines_expired", expired, c.listLinesEndedByMarket());
        check(wrong, "list_lines_forgotten", forgotten, c.listLinesForgotten());
        check(wrong, "list_quotes_shown", shown, c.listQuotesShown());
        check(wrong, "list_accepted", accepted, c.listAcceptancesSent());
        check(wrong, "list_acceptances_refused", acceptancesRefused, c.listAcceptancesRefused());
        check(wrong, "dealer_list_lines", dealerLines,
                run.dealers.stream().mapToLong(RfqDealerAgent::listLinesInvited).sum());
        return wrong;
    }

    private static void check(final List<String> wrong, final String column, final long tapeCount,
                              final long agents) {
        if (tapeCount != agents) {
            wrong.add(column + ": the report " + tapeCount + ", the agents " + agents);
        }
    }

    private Run run(final long durationNanos) {
        final TopologyAFixture f = fixture();
        f.tap(ledger -> {
            tape = new MarketTape(ledger, SECURITIES, List.of(0.00390625, 0.00390625), f.scheduler().currentTime(),
                    SECOND, ReportSettings.DEFAULT_SESSION_NANOS);
            return tape;
        });
        final RfqTape rfq = tape().rfq();
        final LocalScenario scenario = f.assemble(SCENARIO, (population, connector) -> rfq.record(connector,
                population.kind() == AgentKind.RFQ_DEALER ? RfqTape.Role.DEALER : RfqTape.Role.CLIENT,
                f.scheduler()::currentTime));
        rfq.valueFrom(scenario.fundamentals()::lastValue);
        final RfqRequesterAgent client = scenario.agent("client", 0, RfqRequesterAgent.class);
        final List<RfqDealerAgent> dealers = List.of(scenario.agent("dealer_ten", 0, RfqDealerAgent.class),
                scenario.agent("dealer_two", 0, RfqDealerAgent.class));
        // Dealers first: only dealers logged on when a request opens are invited.
        for (final RfqDealerAgent dealer : dealers) {
            f.register(dealer);
        }
        f.register(client);
        scenario.startObservations();
        f.runPaced(durationNanos, STEP);
        LOG.info("RFQ lists: lists={} lines={} quoted={} traded={} passed={} expired={} refused={}; dealers "
                        + "invited={} quoted={} passed={} won={}",
                client.listsSent(), client.listLinesSent(), client.listLinesQuoted(), client.listLinesTraded(),
                client.listLinesPassed(), client.listLinesEndedByMarket(), client.listLinesRefused(),
                dealers.stream().mapToLong(RfqDealerAgent::listLinesInvited).sum(),
                dealers.stream().mapToLong(RfqDealerAgent::listLinesQuoted).sum(),
                dealers.stream().mapToLong(RfqDealerAgent::listLinesPassed).sum(),
                dealers.stream().mapToLong(RfqDealerAgent::listLinesWon).sum());
        return new Run(client, dealers);
    }

    private MarketTape tape() {
        return Objects.requireNonNull(tape, "tape not tapped");
    }

    private TopologyAFixture fixture() {
        return Objects.requireNonNull(fixture, "fixture not started");
    }

    /** The run's agents. */
    private record Run(RfqRequesterAgent client, List<RfqDealerAgent> dealers) {

        List<TradingAgent> all() {
            final List<TradingAgent> all = new ArrayList<>(dealers);
            all.add(client);
            return all;
        }
    }
}

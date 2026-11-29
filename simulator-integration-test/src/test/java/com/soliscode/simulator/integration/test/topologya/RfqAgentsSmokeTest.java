/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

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
import com.soliscode.simulator.report.RfqTape;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The market project's RFQ Phase 1 scenario (soliscode/soliscode-market#305),
 * driven by the simulator's RFQ agents against the embedded market (T-0087,
 * F-005 AC-22): one requester and four dealers on one security, built from
 * a scenario.
 *
 * <p>From release 0.1.27, which takes an acceptance and a pass as FIX
 * 4.4 has them (soliscode/soliscode-market#351) and invites every
 * logged-on dealer to an instrument with no dealer list (#352).
 */
final class RfqAgentsSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(RfqAgentsSmokeTest.class);
    private static final String SCENARIO = "scenarios/rfq-phase-1.yaml";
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
                // With quotes, a request outlives its window until the requester chooses, or this passes.
                "--market.rfq.selection-timeout-seconds=1",
                "--market.rfq.dealer-feedback=TRADED_AWAY");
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

    /** F-005 AC-22. */
    @Test
    void theRequesterAsksTradesWithTheBestOrPassesAndEveryPositionIsWhatTheMarketReported() {
        final Phase1 run = run(30 * SECOND);

        assertThat(run.requester.requestsSent()).as("requests sent").isGreaterThanOrEqualTo(5L);
        assertThat(run.requester.requestsQuoted()).as("requests quoted").isGreaterThanOrEqualTo(3L);
        assertThat(run.requester.quotesShown()).as("several quotes a request")
                .isGreaterThan(run.requester.requestsQuoted());
        assertThat(run.dealers).allSatisfy(d -> assertThat(d.invited()).as("every dealer invited").isPositive());
        assertThat(run.requester.traded()).as("requests traded").isGreaterThanOrEqualTo(2L);
        assertThat(run.requester.passed()).as("requests passed").isPositive();
        assertThat(run.dealers.stream().mapToLong(RfqDealerAgent::won).sum()).as("one winner a trade")
                .isEqualTo(run.requester.traded());
        assertThat(run.dealers.stream().mapToLong(RfqDealerAgent::lost).sum()).as("the others told done away")
                .isPositive();
        // The agents apply their last fills on the kernel's threads, a moment after the ledger has them.
        Awaitility.await("the books agree with the market").atMost(15, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> run.all().stream().allMatch(
                        a -> a.position(0) == fixture().ledger().netPosition(a.id())));
        long net = 0L;
        for (final TradingAgent agent : run.all()) {
            assertThat(agent.position(0)).as("%s's position", agent.id())
                    .isEqualTo(fixture().ledger().netPosition(agent.id()));
            assertThat(agent.untrackedFills()).as("%s's untracked fills", agent.id()).isZero();
            assertThat(agent.duplicateFillReports()).as("%s's repeated fills", agent.id()).isZero();
            assertThat(agent.businessRejects()).as("%s's messages refused", agent.id()).isZero();
            net += agent.position(0);
        }
        assertThat(net).as("the five positions net to zero").isZero();
        theRfqReportAgreesWithTheAgentsOwnCounts(run);
    }

    /**
     * F-010 AC-17: the RFQ report's counts against the agents' own, column
     * by column as the F-010 design lists them, in a run with none of the
     * cases where they differ by design (a reconnect, a business reject, a
     * request timeout).
     */
    private void theRfqReportAgreesWithTheAgentsOwnCounts(final Phase1 run) {
        final RfqRequesterAgent client = run.requester;
        assertThat(client.forgotten()).as("no request timed out").isZero();
        assertThat(run.all()).allSatisfy(a -> assertThat(a.businessRejects()).isZero());
        // Simulated time stands still once the run is over: the last events reach the tape and the agents,
        // and a report a settling time past the end settles every request that has ended.
        final long at = fixture().scheduler().currentTime() + RfqTape.SETTLE_NANOS;
        Awaitility.await("the RFQ report agrees with the agents").atMost(15, TimeUnit.SECONDS)
                .pollInterval(200, TimeUnit.MILLISECONDS)
                .until(() -> disagreements(run, tape().report(at, false)).isEmpty());
        // As a run's last report does: whatever the tape could still not match counts as unmatched.
        tape().rfq().settleAll();
        final Report report = tape().report(at, false);
        final RfqLine line = report.rfqRun().get(0);
        LOG.info("RFQ report: {}", line);
        assertThat(disagreements(run, report)).as("the report against the agents' counts").isEmpty();
        // The agent ignores a quote it handles after it ended the request, which the tape may have counted
        // before the end was recorded: at most one such quote a request.
        assertThat(line.quotesShown()).as("quotes shown")
                .isBetween(client.quotesShown(), client.quotesShown() + client.requestsSent());
        assertThat(line.traded()).as("traded").isPositive();
        assertThat(line.quotesPerRequest()).as("quotes a request").isBetween(1.0, 4.0);
        assertThat(line.quotedToValueBps()).as("a quote's distance from value").isFinite();
        assertThat(line.tradedToValueBps()).as("a trade's distance from value").isFinite();
        assertThat(report.unmatchedRequests()).as("records no call confirmed").isZero();
        assertThat(report.unmatchedFills()).as("fills no acceptance claimed").isZero();
    }

    /** Each column of the report that differs from the count the F-010 design checks it against. */
    private static List<String> disagreements(final Phase1 run, final Report report) {
        final RfqRequesterAgent c = run.requester;
        final RfqLine line = report.rfqRun().get(0);
        final List<String> wrong = new ArrayList<>();
        check(wrong, "sent", line.sent(), c.requestsSent());
        check(wrong, "refused", line.refused(), c.requestsRefused());
        check(wrong, "traded", line.traded(), c.traded());
        check(wrong, "passed", line.passed(), c.passed());
        check(wrong, "expired", line.expired(), c.endedByMarket());
        check(wrong, "forgotten", line.forgotten(), 0L);
        check(wrong, "quoted", line.quoted(), c.requestsQuoted());
        check(wrong, "accepted", line.accepted(), c.acceptancesSent());
        check(wrong, "acceptances refused", line.acceptancesRefused(), c.acceptancesRefused());
        check(wrong, "invitations", line.invitations(),
                run.dealers.stream().mapToLong(d -> d.invited() + d.declined()).sum());
        check(wrong, "dealer quotes", line.dealerQuoted(),
                run.dealers.stream().mapToLong(RfqDealerAgent::quoted).sum());
        check(wrong, "dealer declines", line.dealerDeclined(),
                run.dealers.stream().mapToLong(d -> d.passed() + d.declined()).sum());
        check(wrong, "revisions", line.revisions(), run.dealers.stream().mapToLong(RfqDealerAgent::revised).sum());
        check(wrong, "withdrawals", line.withdrawals(),
                run.dealers.stream().mapToLong(RfqDealerAgent::withdrawn).sum());
        return wrong;
    }

    private static void check(final List<String> wrong, final String column, final long tape, final long agents) {
        if (tape != agents) {
            wrong.add(column + ": the report " + tape + ", the agents " + agents);
        }
    }

    private Phase1 run(final long durationNanos) {
        final TopologyAFixture f = fixture();
        f.tap(ledger -> {
            tape = new MarketTape(ledger, List.of("UST10Y"), List.of(0.00390625), f.scheduler().currentTime(),
                    SECOND, ReportSettings.DEFAULT_SESSION_NANOS);
            return tape;
        });
        final RfqTape rfq = tape().rfq();
        final LocalScenario scenario = f.assemble(SCENARIO, (population, connector) -> rfq.record(connector,
                population.kind() == AgentKind.RFQ_DEALER ? RfqTape.Role.DEALER : RfqTape.Role.CLIENT,
                f.scheduler()::currentTime));
        rfq.valueFrom(scenario.fundamentals()::lastValue);
        final RfqRequesterAgent requester = scenario.agent("client", 0, RfqRequesterAgent.class);
        final List<RfqDealerAgent> dealers = List.of(
                scenario.agent("dealers", 0, RfqDealerAgent.class),
                scenario.agent("dealers", 1, RfqDealerAgent.class),
                scenario.agent("dealers", 2, RfqDealerAgent.class),
                scenario.agent("dealers", 3, RfqDealerAgent.class));
        // Dealers first: only dealers logged on when a request opens are invited.
        for (final RfqDealerAgent dealer : dealers) {
            f.register(dealer);
        }
        f.register(requester);
        scenario.startObservations();
        f.runPaced(durationNanos, STEP);
        LOG.info("RFQ Phase 1: requests={} quoted={} quotes={} accepted={} passed={} traded={} refused={} "
                        + "business-rejects={}; dealers invited={} quoted={} passed={} revised={} won={} lost={}",
                requester.requestsSent(), requester.requestsQuoted(), requester.quotesShown(),
                requester.acceptancesSent(), requester.passed(), requester.traded(), requester.requestsRefused(),
                requester.businessRejects(),
                dealers.stream().mapToLong(RfqDealerAgent::invited).sum(),
                dealers.stream().mapToLong(RfqDealerAgent::quoted).sum(),
                dealers.stream().mapToLong(RfqDealerAgent::passed).sum(),
                dealers.stream().mapToLong(RfqDealerAgent::revised).sum(),
                dealers.stream().mapToLong(RfqDealerAgent::won).sum(),
                dealers.stream().mapToLong(RfqDealerAgent::lost).sum());
        return new Phase1(requester, dealers);
    }

    private MarketTape tape() {
        return Objects.requireNonNull(tape, "tape not tapped");
    }

    private TopologyAFixture fixture() {
        return Objects.requireNonNull(fixture, "fixture not started");
    }

    private record Phase1(RfqRequesterAgent requester, List<RfqDealerAgent> dealers) {
        List<TradingAgent> all() {
            return Stream.concat(Stream.of(requester), dealers.stream()).map(TradingAgent.class::cast).toList();
        }
    }
}

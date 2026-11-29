/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agents.core.RfqDealerAgent;
import com.soliscode.simulator.agents.core.RfqRequesterAgent;
import com.soliscode.simulator.agents.core.ScenarioAgents.Member;
import com.soliscode.simulator.agents.core.TradingAgent;
import com.soliscode.simulator.app.LocalScenario;
import com.soliscode.simulator.config.AgentKind;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap;
import com.soliscode.simulator.report.MarketTape;
import com.soliscode.simulator.report.ReportSettings;
import com.soliscode.simulator.report.RfqLine;
import com.soliscode.simulator.report.RfqTape;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RFQ timers driven by the simulator's agents against the embedded market
 * (T-0129, F-005 AC-41, F-010 AC-26): clients that give dealers a window
 * and choose at its end, and dealers whose quotes are good a while after
 * it. The market's longest window is 1 s, so a patient client's 3 s is cut
 * and its quotes lapse before it chooses; a hurried client's 50 ms is
 * mostly too short for the dealers. The RFQ report's timer counts are the
 * agents' own.
 */
final class RfqTimersSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(RfqTimersSmokeTest.class);
    private static final String SCENARIO = "scenarios/rfq-timers.yaml";
    private static final long SECOND = 1_000_000_000L;
    private static final long STEP = 50_000_000L;

    private @Nullable TopologyAFixture fixture;
    private @Nullable MarketTape tape;
    /** The dealers' invitations with a window, and without. */
    private final AtomicLong timedInvitations = new AtomicLong();
    private final AtomicLong untimedInvitations = new AtomicLong();

    @BeforeEach
    void setUp() {
        // No connector opens before the tape is in front of the agents' mailboxes (#116).
        fixture = TopologyAFixture.startWithoutConnectors(ArtioConnectorBootstrap.BootstrapConfig.defaults(),
                "--market.rfq.enabled=true",
                // Release 0.1.29 checks RFQ trades against the risk limits (its T-0308): the fixture's limits,
                // sized for the stock smokes, would refuse a bond trade of millions.
                "--market.risk.max-net-long-position=0",
                "--market.risk.max-net-short-position=0",
                "--market.risk.max-gross-position=0",
                "--market.risk.max-daily-qty=0",
                "--market.rfq.quote-window.timer-seconds=1",
                // The longest window a request may give (T-0361): the patient clients' 3 s is cut to it.
                "--market.rfq.quote-window.max-timer-seconds=1",
                "--market.rfq.quote-life=PAST_CLOSE",
                "--market.rfq.execution-mode=EXPLICIT",
                "--market.rfq.quote-type.default-value=TRADEABLE",
                "--market.rfq.quote-presentation=LIVE",
                "--market.rfq.selection-timeout-seconds=2",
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

    @Test
    void clientsTradeAtTheirWindowsEndQuotesLapseAndTheReportAgreesWithTheAgents() {
        final Run run = run(40 * SECOND);

        long windowsAsked = 0L;
        for (final RfqRequesterAgent client : run.clients()) {
            assertThat(client.windowsAsked()).as("%s sends every request with a window", client.id())
                    .isEqualTo(client.requestsSent()).isPositive();
            windowsAsked += client.windowsAsked();
        }
        assertThat(run.population("prompt").stream().mapToLong(RfqRequesterAgent::traded).sum())
                .as("prompt clients trade at their window's end").isPositive();
        assertThat(run.population("patient").stream().mapToLong(RfqRequesterAgent::quotesExpired).sum())
                .as("a patient client's quotes lapse before it chooses").isPositive();
        long quotesTimed = 0L;
        long dealersExpired = 0L;
        long windowsMissed = 0L;
        for (final RfqDealerAgent dealer : run.dealers()) {
            quotesTimed += dealer.quotesTimed();
            dealersExpired += dealer.quotesExpired();
            windowsMissed += dealer.windowsMissed();
            assertThat(dealer.quotesTimed()).as("%s gives every quote a life", dealer.id()).isPositive();
        }
        assertThat(dealersExpired).as("the dealers told their quotes expired").isPositive();
        assertThat(windowsMissed).as("windows the dealers could not make").isPositive();
        assertThat(timedInvitations.get()).as("invitations with a window").isPositive();
        assertThat(untimedInvitations.get()).as("every invitation carries the window").isZero();
        for (final TradingAgent agent : run.all()) {
            assertThat(agent.untrackedFills()).as("%s's untracked fills", agent.id()).isZero();
            assertThat(agent.businessRejects()).as("%s's messages refused", agent.id()).isZero();
        }

        final long at = fixture().scheduler().currentTime() + RfqTape.SETTLE_NANOS;
        final long asked = windowsAsked;
        final long timed = quotesTimed;
        final long expired = dealersExpired;
        Awaitility.await("the RFQ report agrees with the agents").atMost(15, TimeUnit.SECONDS)
                .pollInterval(200, TimeUnit.MILLISECONDS)
                .until(() -> agrees(line(at).timers(), asked, timed, expired));
        tape().rfq().settleAll();
        final RfqLine.Timers timers = line(at).timers();
        LOG.info("RFQ timers: {}; windows missed {}", timers, windowsMissed);
        assertThat(timers.requests()).isEqualTo(asked);
        assertThat(timers.quotes()).isEqualTo(timed);
        assertThat(timers.quotesExpired()).isEqualTo(expired);
        assertThat(timers.windowSeconds()).as("the mean window asked").isPositive();
        assertThat(timers.endedQuotesExpired()).as("patient requests ended with their quotes lapsed").isGreaterThan(1L);
    }

    private static boolean agrees(final RfqLine.Timers timers, final long asked, final long timed,
                                  final long expired) {
        return timers.requests() == asked && timers.quotes() == timed && timers.quotesExpired() == expired;
    }

    private RfqLine line(final long at) {
        return tape().report(at, false).rfqRun().get(0);
    }

    private Run run(final long durationNanos) {
        final TopologyAFixture f = fixture();
        final List<RfqDealerAgent> dealers = new ArrayList<>();
        f.tap(ledger -> {
            final MailboxSink recording = (target, event) -> {
                if (event instanceof QuoteRequestEvent invitation
                        && dealers.stream().anyMatch(d -> d.id().equals(target))) {
                    (invitation.windowNanos() == RfqEvent.NO_WINDOW ? untimedInvitations : timedInvitations)
                            .incrementAndGet();
                }
                ledger.enqueue(target, event);
            };
            tape = new MarketTape(recording, List.of(TopologyAFixture.RFQ_INSTRUMENT), List.of(0.00390625),
                    f.scheduler().currentTime(), SECOND, ReportSettings.DEFAULT_SESSION_NANOS);
            return tape;
        });
        final RfqTape rfq = tape().rfq();
        final LocalScenario scenario = f.assemble(SCENARIO, (population, connector) -> rfq.record(connector,
                population.kind() == AgentKind.RFQ_DEALER ? RfqTape.Role.DEALER : RfqTape.Role.CLIENT,
                f.scheduler()::currentTime));
        rfq.valueFrom(scenario.fundamentals()::lastValue);
        final List<Member> clients = new ArrayList<>();
        for (final Member member : scenario.members()) {
            if (member.agent() instanceof RfqDealerAgent dealer) {
                dealers.add(dealer);
            } else {
                clients.add(member);
            }
        }
        // Dealers first: only dealers logged on when a request opens are invited.
        for (final RfqDealerAgent dealer : dealers) {
            f.register(dealer);
        }
        for (final Member client : clients) {
            f.register(client.agent());
        }
        scenario.startObservations();
        f.runPaced(durationNanos, STEP);
        for (final Member m : clients) {
            final RfqRequesterAgent c = (RfqRequesterAgent) m.agent();
            LOG.info("Client {} ({}): requests {}, traded {}, ended by the market {}, quotes expired {}", c.id(),
                    m.population(), c.requestsSent(), c.traded(), c.endedByMarket(), c.quotesExpired());
        }
        for (final RfqDealerAgent d : dealers) {
            LOG.info("Dealer {}: quoted {}, timed {}, expired {}, windows missed {}", d.id(), d.quoted(),
                    d.quotesTimed(), d.quotesExpired(), d.windowsMissed());
        }
        return new Run(clients, dealers);
    }

    private MarketTape tape() {
        return Objects.requireNonNull(tape, "tape not tapped");
    }

    private TopologyAFixture fixture() {
        return Objects.requireNonNull(fixture, "fixture not started");
    }

    /** The run's agents, the clients with their populations. */
    private record Run(List<Member> members, List<RfqDealerAgent> dealers) {

        List<RfqRequesterAgent> clients() {
            return members.stream().map(m -> (RfqRequesterAgent) m.agent()).toList();
        }

        List<RfqRequesterAgent> population(final String name) {
            return members.stream().filter(m -> name.equals(m.population()))
                    .map(m -> (RfqRequesterAgent) m.agent()).toList();
        }

        List<TradingAgent> all() {
            final List<TradingAgent> all = new ArrayList<>(dealers);
            all.addAll(clients());
            return all;
        }
    }
}

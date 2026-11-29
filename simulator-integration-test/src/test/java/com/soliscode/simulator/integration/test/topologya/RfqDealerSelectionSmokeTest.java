/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agents.core.RfqDealerAgent;
import com.soliscode.simulator.agents.core.RfqRequesterAgent;
import com.soliscode.simulator.agents.core.ScenarioAgents.Member;
import com.soliscode.simulator.agents.core.TradingAgent;
import com.soliscode.simulator.app.LocalScenario;
import com.soliscode.simulator.config.AgentKind;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap;
import com.soliscode.simulator.report.MarketTape;
import com.soliscode.simulator.report.ReportSettings;
import com.soliscode.simulator.report.RfqDealers;
import com.soliscode.simulator.report.RfqTape;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RFQ dealer selection driven by the simulator's agents against the
 * embedded market (T-0122, F-005 AC-30, F-010 AC-20): two clients, each
 * with a panel of three of four dealers, asking two a request. Each dealer
 * is invited exactly as often as the clients named it, a dealer in no panel
 * never; the quotes name their dealers, so the clients' records grow; and
 * the RFQ report's counts by dealer and by client are the agents' own.
 */
final class RfqDealerSelectionSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(RfqDealerSelectionSmokeTest.class);
    private static final String SCENARIO = "scenarios/rfq-dealer-selection.yaml";
    private static final long SECOND = 1_000_000_000L;
    private static final long STEP = 50_000_000L;

    private @Nullable TopologyAFixture fixture;
    private @Nullable MarketTape tape;
    /** Every quote shown to a client, by the client, as the market sent it. */
    private final Map<AgentId, List<QuoteEvent>> shown = new ConcurrentHashMap<>();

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
                "--market.rfq.quote-window.timer-seconds=3",
                "--market.rfq.execution-mode=EXPLICIT",
                // Each quote shown names its dealer (release 0.1.31, T-0313), which the clients' records need.
                "--market.rfq.anonymization.strategy=FULL_DISCLOSURE",
                "--market.rfq.quote-type.default-value=TRADEABLE",
                "--market.rfq.quote-presentation=LIVE",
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

    @Test
    void eachDealerIsInvitedAsOftenAsItIsNamedAndTheReportAgreesWithTheAgents() {
        final Run run = run(30 * SECOND);

        final Set<String> panelled = new HashSet<>();
        for (final RfqRequesterAgent client : run.clients) {
            assertThat(client.requestsSent()).as("%s's requests", client.id()).isGreaterThanOrEqualTo(5L);
            assertThat(client.dealersNamed()).as("two dealers a request").isEqualTo(2 * client.requestsSent());
            assertThat(client.traded()).as("%s traded", client.id()).isPositive();
            panelled.addAll(client.panel().partyIds());
        }
        assertThat(run.parties).as("the seed leaves a dealer out of both panels")
                .anyMatch(p -> !panelled.contains(p));
        // The agents settle their last requests a moment after the market has said so.
        Awaitility.await("each dealer invited as often as named").atMost(15, TimeUnit.SECONDS)
                .pollInterval(200, TimeUnit.MILLISECONDS).until(() -> invitationsMatch(run));
        for (int d = 0; d < run.dealers.size(); d++) {
            final String party = run.parties.get(d);
            final long invited = run.dealers.get(d).invited() + run.dealers.get(d).declined();
            assertThat(invited).as("dealer %s's invitations", party).isEqualTo(named(run, party));
            if (!panelled.contains(party)) {
                assertThat(invited).as("dealer %s is in no panel", party).isZero();
            }
        }
        // Every quote shown names one of the client's panel dealers.
        for (final RfqRequesterAgent client : run.clients) {
            final List<QuoteEvent> quotes = shown.getOrDefault(client.id(), List.of());
            assertThat(quotes).as("%s's quotes", client.id()).isNotEmpty();
            assertThat(quotes).as("%s's quotes name its panel dealers", client.id())
                    .allSatisfy(q -> assertThat(q.dealer()).isIn(client.panel().partyIds()));
        }
        // A quote that named no dealer would credit no one: the records show the market named them.
        assertThat(run.clients).allSatisfy(c -> assertThat(c.panel().partyIds()).anySatisfy(
                p -> assertThat(Objects.requireNonNull(c.record(p)).credit()).as("%s's record of %s", c.id(), p)
                        .isPositive()));
        for (final TradingAgent agent : run.all()) {
            assertThat(agent.untrackedFills()).as("%s's untracked fills", agent.id()).isZero();
            assertThat(agent.businessRejects()).as("%s's messages refused", agent.id()).isZero();
        }

        final long at = fixture().scheduler().currentTime() + RfqTape.SETTLE_NANOS;
        Awaitility.await("the RFQ report agrees with the agents").atMost(15, TimeUnit.SECONDS)
                .pollInterval(200, TimeUnit.MILLISECONDS)
                .until(() -> disagreements(run, tape().report(at, false).rfqDealers()).isEmpty());
        tape().rfq().settleAll();
        final RfqDealers report = tape().report(at, false).rfqDealers();
        LOG.info("RFQ by dealer: {}; by client: {}", report.dealers(), report.panels());
        assertThat(disagreements(run, report)).as("the report against the agents' counts").isEmpty();
        assertThat(report.meanRequestDealers()).isEqualTo(2.0);
    }

    private static boolean invitationsMatch(final Run run) {
        for (int d = 0; d < run.dealers.size(); d++) {
            final RfqDealerAgent dealer = run.dealers.get(d);
            if (dealer.invited() + dealer.declined() != named(run, run.parties.get(d))) {
                return false;
            }
        }
        return true;
    }

    /** How many requests named the dealer, over the clients. */
    private static long named(final Run run, final String party) {
        long named = 0L;
        for (final RfqRequesterAgent client : run.clients) {
            final RfqRequesterAgent.DealerRecord r = client.record(party);
            named += r == null ? 0L : r.named();
        }
        return named;
    }

    /** Each figure of the report by dealer and by client that differs from the agents' count of it. */
    private static List<String> disagreements(final Run run, final RfqDealers report) {
        final List<String> wrong = new ArrayList<>();
        if (report.dealers().size() != run.dealers.size()) {
            wrong.add("dealer rows: " + report.dealers().size());
            return wrong;
        }
        for (int d = 0; d < run.dealers.size(); d++) {
            final RfqDealerAgent agent = run.dealers.get(d);
            final RfqDealers.Dealer row = report.dealers().get(d);
            check(wrong, row.dealer() + " party", row.partyId(), run.parties.get(d));
            check(wrong, row.dealer() + " invitations", row.invitations(), agent.invited() + agent.declined());
            check(wrong, row.dealer() + " quoted", row.quoted(), agent.quoted());
            check(wrong, row.dealer() + " declined", row.declined(), agent.passed() + agent.declined());
            check(wrong, row.dealer() + " won", row.won(), agent.won());
        }
        for (final RfqRequesterAgent client : run.clients) {
            for (int d = 0; d < run.dealers.size(); d++) {
                final String dealer = run.dealers.get(d).id().value();
                final RfqRequesterAgent.DealerRecord r = client.record(run.parties.get(d));
                final long named = report.panels().stream()
                        .filter(p -> p.client().equals(client.id().value()) && p.dealer().equals(dealer))
                        .mapToLong(RfqDealers.Panel::named).sum();
                check(wrong, client.id().value() + " named " + dealer, named, r == null ? 0L : r.named());
            }
            final long sent = report.panels().stream().filter(p -> p.client().equals(client.id().value()))
                    .mapToLong(RfqDealers.Panel::clientRequests).max().orElse(0L);
            check(wrong, client.id().value() + " requests", sent, client.requestsSent());
        }
        return wrong;
    }

    private static void check(final List<String> wrong, final String what, final @Nullable Object report,
                              final @Nullable Object agents) {
        if (!Objects.equals(report, agents)) {
            wrong.add(what + ": the report " + report + ", the agents " + agents);
        }
    }

    private Run run(final long durationNanos) {
        final TopologyAFixture f = fixture();
        f.tap(ledger -> {
            final MailboxSink recording = (target, event) -> {
                if (event instanceof QuoteEvent q) {
                    shown.computeIfAbsent(target, _ -> new CopyOnWriteArrayList<>()).add(q);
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
        final List<RfqRequesterAgent> clients = new ArrayList<>();
        final List<RfqDealerAgent> dealers = new ArrayList<>();
        final List<String> parties = new ArrayList<>();
        int n = 0;
        for (final Member member : scenario.members()) {
            n++;
            final String party = Integer.toString(TopologyAFixture.firmOf(n));
            rfq.describe(member.agent().id(), member.population(), party);
            if (member.agent() instanceof RfqDealerAgent dealer) {
                dealers.add(dealer);
                parties.add(party);
            } else {
                clients.add((RfqRequesterAgent) member.agent());
            }
        }
        // Dealers first: only dealers logged on when a request opens are invited.
        for (final RfqDealerAgent dealer : dealers) {
            f.register(dealer);
        }
        for (final RfqRequesterAgent client : clients) {
            f.register(client);
        }
        scenario.startObservations();
        f.runPaced(durationNanos, STEP);
        for (final RfqRequesterAgent c : clients) {
            LOG.info("Client {}: panel {}, requests {}, traded {}, named {}", c.id(), c.panel().partyIds(),
                    c.requestsSent(), c.traded(), c.dealersNamed());
        }
        return new Run(clients, dealers, parties);
    }

    private MarketTape tape() {
        return Objects.requireNonNull(tape, "tape not tapped");
    }

    private TopologyAFixture fixture() {
        return Objects.requireNonNull(fixture, "fixture not started");
    }

    /** The run's agents, and each dealer's party id, in the dealers' order. */
    private record Run(List<RfqRequesterAgent> clients, List<RfqDealerAgent> dealers, List<String> parties) {

        List<TradingAgent> all() {
            final List<TradingAgent> all = new ArrayList<>(dealers);
            all.addAll(clients);
            return all;
        }
    }
}

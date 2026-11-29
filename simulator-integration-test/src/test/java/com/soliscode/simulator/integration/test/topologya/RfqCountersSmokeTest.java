/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.awaitility.core.ConditionFactory;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.BusinessRejectEvent;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteCounter;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agents.core.RfqDealerAgent;
import com.soliscode.simulator.agents.core.RfqRequesterAgent;
import com.soliscode.simulator.agents.core.ScenarioAgents.Member;
import com.soliscode.simulator.agents.core.TradingAgent;
import com.soliscode.simulator.app.LocalScenario;
import com.soliscode.simulator.config.AgentKind;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap;
import com.soliscode.simulator.connector.ArtioMarketConnector;
import com.soliscode.simulator.report.MarketTape;
import com.soliscode.simulator.report.ReportSettings;
import com.soliscode.simulator.report.RfqLine;
import com.soliscode.simulator.report.RfqTape;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RFQ counters against the embedded market (T-0121, release 0.1.32, its
 * T-0357, negotiation on). By the connector (F-003 AC-69): a counter on a
 * quote shown reaches its dealer with its price, side, size and id; the
 * dealer's accept trades at the counter's price; a re-quote is shown naming
 * the requester's counter and trades; a decline leaves the quote standing,
 * still accepted; with negotiation off a counter is refused. By the agents
 * (F-005 AC-36): clients that counter and dealers that answer, every answer
 * seen, and the RFQ report's counts the agents' own.
 */
final class RfqCountersSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(RfqCountersSmokeTest.class);
    private static final String BOND = TopologyAFixture.RFQ_INSTRUMENT;
    private static final String SCENARIO = "scenarios/rfq-counters.yaml";
    private static final long SIZE = 5_000_000L;
    /** 99.5 on a tick of 1/256: dealer A's offer. */
    private static final long OFFER = 25_472L;
    /** Two ticks under it: the requester's counter. */
    private static final long COUNTER = OFFER - 2L;
    /** A tick under the offer: dealer A's re-quote. */
    private static final long REQUOTE = OFFER - 1L;
    private static final long SECOND = 1_000_000_000L;
    private static final long STEP = 50_000_000L;

    private @Nullable TopologyAFixture fixture;
    private @Nullable MarketTape tape;
    private RfqProbeAgent requester;
    private RfqProbeAgent dealerA;
    private ArtioMarketConnector requesterConnector;
    private ArtioMarketConnector dealerAConnector;

    /** The market's settings for RFQ, with negotiation as asked. */
    private static String[] args(final boolean negotiation) {
        return new String[] {
            "--market.rfq.enabled=true",
            // Release 0.1.29 checks RFQ trades against the risk limits (its T-0308): the fixture's, sized for the
            // stock smokes, would refuse a bond trade of millions.
            "--market.risk.max-net-long-position=0",
            "--market.risk.max-net-short-position=0",
            "--market.risk.max-gross-position=0",
            "--market.risk.max-daily-qty=0",
            "--market.rfq.quote-window.timer-seconds=4",
            "--market.rfq.execution-mode=EXPLICIT",
            "--market.rfq.quote-type.default-value=TRADEABLE",
            // Under LIVE a counter is taken while quoting is open, on a quote shown (the contract, 8. Counter).
            "--market.rfq.quote-presentation=LIVE",
            "--market.rfq.selection-timeout-seconds=3",
            "--market.rfq.dealer-feedback=TRADED_AWAY",
            "--market.rfq.allow-negotiation=" + negotiation,
            "--market.rfq.negotiation-timeout-seconds=5"};
    }

    /** The market, and a requester and one dealer on it, as probes. */
    private void start(final boolean negotiation) {
        fixture = TopologyAFixture.start(args(negotiation));
        requesterConnector = fixture().connector(1);
        dealerAConnector = fixture().connector(2);
        requester = probe(1);
        dealerA = probe(2);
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

    // ---- F-003 AC-69: by the connector -------------------------------------

    @Test
    void aCounterReachesItsDealerAndTheDealersAcceptTradesAtTheCountersPrice() {
        start(true);
        final Quoted q = quoted();

        final ClOrdId counter = requesterConnector.counterQuote(new QuoteCounter(q.shown.quote(), BOND, Side.BUY,
                SIZE, COUNTER));
        final QuoteResponseEvent told = countered(q);
        assertThat(told.priceTicks()).isEqualTo(COUNTER);
        assertThat(told.side()).isEqualTo(Side.BUY);
        assertThat(told.quantity()).isEqualTo(SIZE);
        assertThat(told.responseId()).as("the market's id of the counter").isNotNull();

        dealerAConnector.acceptCounter(q.quote, BOND, COUNTER);

        final ExecutionReportEvent bought = await("the requester's fill").until(() -> requester.first(
                ExecutionReportEvent.class, r -> counter.equals(r.clOrdId()) && r.execType() == ExecType.TRADE)
                .orElse(null), Objects::nonNull);
        assertThat(bought.side()).isEqualTo(Side.BUY);
        assertThat(bought.lastPriceTicks()).as("at the counter's price").isEqualTo(COUNTER);
        assertThat(bought.lastQty()).isEqualTo(SIZE);
        final ExecutionReportEvent sold = await("the dealer's fill").until(() -> dealerA.first(
                ExecutionReportEvent.class, r -> q.quote.value().equals(r.clOrdId().value())
                        && r.execType() == ExecType.TRADE).orElse(null), Objects::nonNull);
        assertThat(sold.side()).isEqualTo(Side.SELL);
        assertThat(sold.lastPriceTicks()).isEqualTo(COUNTER);
        assertThat(businessRejects()).isEmpty();
    }

    @Test
    void aReQuoteIsShownNamingTheRequestersCounterAndTrades() {
        start(true);
        final Quoted q = quoted();

        final ClOrdId counter = requesterConnector.counterQuote(new QuoteCounter(q.shown.quote(), BOND, Side.BUY,
                SIZE, COUNTER));
        final QuoteResponseEvent told = countered(q);
        final String responseId = Objects.requireNonNull(told.responseId(), "the counter's id");

        final QuoteId requote = dealerAConnector.sendQuote(new DealerQuote(q.invitation.request(), BOND, Side.BUY,
                REQUOTE, SIZE).answering(responseId));

        await("the countered quote removed").until(() -> requester.first(QuoteStatusEvent.class,
                s -> q.shown.quote().equals(s.quote())
                        && s.status() == QuoteStatusEvent.Status.REMOVED_FROM_MARKET).isPresent());
        final QuoteEvent shown = await("the re-quote shown").until(() -> requester.first(QuoteEvent.class,
                e -> q.request.equals(e.request()) && !e.quote().equals(q.shown.quote())).orElse(null),
                Objects::nonNull);
        assertThat(shown.counter()).as("the requester's own counter").isEqualTo(counter.value());
        assertThat(shown.tradeable()).isTrue();
        assertThat(shown.offerPriceTicks()).isEqualTo(REQUOTE);

        final ClOrdId lift = requesterConnector.acceptQuote(new QuoteAcceptance(shown.quote(), BOND, Side.BUY, SIZE));
        final ExecutionReportEvent bought = await("the requester's fill").until(() -> requester.first(
                ExecutionReportEvent.class, r -> lift.equals(r.clOrdId()) && r.execType() == ExecType.TRADE)
                .orElse(null), Objects::nonNull);
        assertThat(bought.lastPriceTicks()).isEqualTo(REQUOTE);
        await("the dealer's fill on its re-quote").until(() -> dealerA.first(ExecutionReportEvent.class,
                r -> requote.value().equals(r.clOrdId().value()) && r.execType() == ExecType.TRADE).isPresent());
        assertThat(businessRejects()).isEmpty();
    }

    @Test
    void aDeclineLeavesTheQuoteStandingAndItCanStillBeAccepted() {
        start(true);
        final Quoted q = quoted();

        final ClOrdId counter = requesterConnector.counterQuote(new QuoteCounter(q.shown.quote(), BOND, Side.BUY,
                SIZE, COUNTER));
        countered(q);
        dealerAConnector.declineCounter(q.quote, BOND);

        final QuoteStatusEvent declined = await("the requester told its counter is declined").until(
                () -> requester.first(QuoteStatusEvent.class, s -> counter.value().equals(s.responseId()))
                        .orElse(null), Objects::nonNull);
        assertThat(declined.status()).isEqualTo(QuoteStatusEvent.Status.ACCEPTED);
        assertThat(declined.quote()).as("about the countered quote").isEqualTo(q.shown.quote());

        final ClOrdId lift = requesterConnector.acceptQuote(new QuoteAcceptance(q.shown.quote(), BOND, Side.BUY,
                SIZE));
        final ExecutionReportEvent bought = await("the requester's fill").until(() -> requester.first(
                ExecutionReportEvent.class, r -> lift.equals(r.clOrdId()) && r.execType() == ExecType.TRADE)
                .orElse(null), Objects::nonNull);
        assertThat(bought.lastPriceTicks()).as("the quote that stood").isEqualTo(OFFER);
        assertThat(businessRejects()).isEmpty();
    }

    @Test
    void withNegotiationOffACounterIsRefusedByABusinessRejectNamingIt() {
        start(false);
        final Quoted q = quoted();

        final ClOrdId counter = requesterConnector.counterQuote(new QuoteCounter(q.shown.quote(), BOND, Side.BUY,
                SIZE, COUNTER));

        final BusinessRejectEvent refused = await("the counter refused").until(() -> requester.first(
                BusinessRejectEvent.class, b -> counter.value().equals(b.refId())).orElse(null), Objects::nonNull);
        assertThat(refused.refMsgType()).isEqualTo("AJ");
        assertThat(dealerA.all(QuoteResponseEvent.class)).as("nothing passed on to the dealer")
                .noneMatch(r -> r.responseType() == QuoteResponseEvent.ResponseType.COUNTER);
    }

    /** A buy request, dealer A's offer on it, and the quote as the requester is shown it. */
    private Quoted quoted() {
        final QuoteReqId request = requesterConnector.requestQuote(new RfqRequest(BOND, Side.BUY, SIZE));
        final QuoteRequestEvent invitation = await("the invitation to dealer A").until(() -> dealerA.first(
                QuoteRequestEvent.class, e -> BOND.equals(e.instrument())).orElse(null), Objects::nonNull);
        final QuoteId quote = dealerAConnector.sendQuote(new DealerQuote(invitation.request(), BOND, Side.BUY, OFFER,
                SIZE));
        final QuoteEvent shown = await("dealer A's quote shown").until(() -> requester.first(QuoteEvent.class,
                e -> request.equals(e.request())).orElse(null), Objects::nonNull);
        assertThat(shown.counter()).isNull();
        return new Quoted(request, invitation, quote, shown);
    }

    /** The counter as dealer A is told it, naming its quote. */
    private QuoteResponseEvent countered(final Quoted q) {
        return await("the counter passed on to dealer A").until(() -> dealerA.first(QuoteResponseEvent.class,
                r -> r.responseType() == QuoteResponseEvent.ResponseType.COUNTER && q.quote.equals(r.quote()))
                .orElse(null), Objects::nonNull);
    }

    /** One request quoted by dealer A: the requester's id, the invitation, A's quote, the quote shown. */
    private record Quoted(QuoteReqId request, QuoteRequestEvent invitation, QuoteId quote, QuoteEvent shown) { }

    // ---- F-005 AC-36: by the agents ----------------------------------------

    @Test
    void clientsCounterDealersAcceptReQuoteAndDeclineAndTheReportAgreesWithTheAgents() {
        fixture = TopologyAFixture.startWithoutConnectors(ArtioConnectorBootstrap.BootstrapConfig.defaults(),
                args(true));
        final Run run = run(60 * SECOND);

        long sent = 0L;
        long clientAccepted = 0L;
        for (final RfqRequesterAgent client : run.clients) {
            sent += client.countersSent();
            clientAccepted += client.countersAccepted();
            LOG.info("Client {}: requests {}, counters {} (accepted {}, re-quoted {}, declined {}, refused {}), "
                            + "re-quotes traded {}", client.id(), client.requestsSent(), client.countersSent(),
                    client.countersAccepted(), client.countersRequoted(), client.countersDeclined(),
                    client.countersRefused(), client.requotesTraded());
        }
        long accepted = 0L;
        long requoted = 0L;
        long declined = 0L;
        for (final RfqDealerAgent dealer : run.dealers) {
            accepted += dealer.countersAccepted();
            requoted += dealer.countersRequoted();
            declined += dealer.countersDeclined();
            LOG.info("Dealer {}: counters {} (accepted {}, re-quoted {}, declined {}, expired {}, refused {})",
                    dealer.id(), dealer.countersReceived(), dealer.countersAccepted(), dealer.countersRequoted(),
                    dealer.countersDeclined(), dealer.countersExpired(), dealer.counterAnswersRefused());
        }
        assertThat(sent).as("counters sent").isPositive();
        assertThat(accepted).as("counters accepted").isPositive();
        assertThat(requoted).as("counters re-quoted").isPositive();
        assertThat(declined).as("counters declined").isPositive();
        // Each counter a dealer accepted traded, and its client saw the fill.
        final long dealersAccepted = accepted;
        Awaitility.await("each accepted counter's fill").atMost(15, TimeUnit.SECONDS)
                .pollInterval(200, TimeUnit.MILLISECONDS)
                .until(() -> clientsAccepted(run) == dealersAccepted);
        assertThat(clientsAccepted(run)).isEqualTo(dealersAccepted);
        assertThat(clientAccepted).isLessThanOrEqualTo(dealersAccepted);

        long net = 0L;
        for (final TradingAgent agent : run.all()) {
            assertThat(agent.untrackedFills()).as("%s's untracked fills", agent.id()).isZero();
            net += agent.position(0);
        }
        assertThat(net).as("every trade's two sides").isZero();

        final long at = fixture().scheduler().currentTime() + RfqTape.SETTLE_NANOS;
        final long sentCounters = sent;
        final long requotedCounters = requoted;
        final long declinedCounters = declined;
        Awaitility.await("the RFQ report agrees with the agents").atMost(15, TimeUnit.SECONDS)
                .pollInterval(200, TimeUnit.MILLISECONDS)
                .until(() -> agrees(line(at).counters(), sentCounters, dealersAccepted, requotedCounters,
                        declinedCounters));
        tape().rfq().settleAll();
        final RfqLine.Counters counters = line(at).counters();
        LOG.info("RFQ counters: {}", counters);
        assertThat(counters.sent()).isEqualTo(sentCounters);
        assertThat(counters.accepted()).isEqualTo(dealersAccepted);
        assertThat(counters.requoted()).isEqualTo(requotedCounters);
        assertThat(counters.declined()).isEqualTo(declinedCounters);
        assertThat(counters.improvementBps()).as("an accepted counter's improvement").isPositive();
    }

    private static boolean agrees(final RfqLine.Counters counters, final long sent, final long accepted,
                                  final long requoted, final long declined) {
        return counters.sent() == sent && counters.accepted() == accepted && counters.requoted() == requoted
                && counters.declined() == declined;
    }

    private static long clientsAccepted(final Run run) {
        long n = 0L;
        for (final RfqRequesterAgent client : run.clients) {
            n += client.countersAccepted();
        }
        return n;
    }

    private RfqLine line(final long at) {
        return tape().report(at, false).rfqRun().get(0);
    }

    private Run run(final long durationNanos) {
        final TopologyAFixture f = fixture();
        f.tap(ledger -> {
            tape = new MarketTape(ledger, List.of(TopologyAFixture.RFQ_INSTRUMENT), List.of(0.00390625),
                    f.scheduler().currentTime(), SECOND, ReportSettings.DEFAULT_SESSION_NANOS);
            return tape;
        });
        final RfqTape rfq = tape().rfq();
        final LocalScenario scenario = f.assemble(SCENARIO, (population, connector) -> {
            final MarketConnector recorded = rfq.record(connector,
                    population.kind() == AgentKind.RFQ_DEALER ? RfqTape.Role.DEALER : RfqTape.Role.CLIENT,
                    f.scheduler()::currentTime);
            return recorded;
        });
        rfq.valueFrom(scenario.fundamentals()::lastValue);
        final List<RfqRequesterAgent> clients = new ArrayList<>();
        final List<RfqDealerAgent> dealers = new ArrayList<>();
        for (final Member member : scenario.members()) {
            if (member.agent() instanceof RfqDealerAgent dealer) {
                dealers.add(dealer);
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
        return new Run(clients, dealers);
    }

    /** The run's agents. */
    private record Run(List<RfqRequesterAgent> clients, List<RfqDealerAgent> dealers) {

        List<TradingAgent> all() {
            final List<TradingAgent> all = new ArrayList<>(dealers);
            all.addAll(clients);
            return all;
        }
    }

    // ---- helpers ------------------------------------------------------------

    private RfqProbeAgent probe(final int n) {
        final RfqProbeAgent agent = new RfqProbeAgent(new AgentId("SIM_AGENT" + n));
        fixture().register(agent);
        return agent;
    }

    private List<BusinessRejectEvent> businessRejects() {
        final List<BusinessRejectEvent> rejects = new ArrayList<>(requester.all(BusinessRejectEvent.class));
        rejects.addAll(dealerA.all(BusinessRejectEvent.class));
        return rejects;
    }

    private MarketTape tape() {
        return Objects.requireNonNull(tape, "tape not tapped");
    }

    private static ConditionFactory await(final String what) {
        return Awaitility.await(what).atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(50));
    }

    private TopologyAFixture fixture() {
        return Objects.requireNonNull(fixture, "fixture not started");
    }
}

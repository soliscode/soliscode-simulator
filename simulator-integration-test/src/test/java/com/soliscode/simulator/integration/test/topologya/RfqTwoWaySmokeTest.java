/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteCounter;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.RfqRequest;
import com.soliscode.simulator.agent.api.Side;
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
 * RFQ two-way requests driven by the simulator's agents against the
 * embedded market (T-0124, F-005 AC-33, F-010 AC-21): two clients asking
 * two-way half the time, three dealers quoting both sides. Two-way
 * requests reach the dealers without a side, their quotes are shown with
 * both prices, and each trades on the side its client took, a buyer at
 * the offer and a seller at the bid; the RFQ report's two-way counts are
 * the agents' own.
 */
final class RfqTwoWaySmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(RfqTwoWaySmokeTest.class);
    private static final String SCENARIO = "scenarios/rfq-two-way.yaml";
    private static final long SECOND = 1_000_000_000L;
    private static final long STEP = 50_000_000L;

    private @Nullable TopologyAFixture fixture;
    private @Nullable MarketTape tape;
    /** Every quote shown to a client, by the client and the market's quote id. */
    private final Map<String, QuoteEvent> shown = new ConcurrentHashMap<>();
    /** Every acceptance a client sent, by the client and its id. */
    private final Map<String, QuoteAcceptance> accepted = new ConcurrentHashMap<>();
    /** Every fill to a client, by the client and the acceptance's id. */
    private final Map<String, ExecutionReportEvent> fills = new ConcurrentHashMap<>();
    /** The dealer agents: a client's session may be invited too, and declines. */
    private final Set<AgentId> dealerIds = ConcurrentHashMap.newKeySet();
    private final AtomicLong twoWayInvitations = new AtomicLong();
    private final AtomicLong oneWayInvitations = new AtomicLong();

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
                // Release 0.1.32 refuses a two-way request under AUTO_BEST: the client chooses.
                "--market.rfq.execution-mode=EXPLICIT",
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
    void twoWayRequestsTradeOnTheSideEachClientTookAndTheReportAgreesWithTheAgents() {
        final Run run = run(40 * SECOND);

        long twoWaySent = 0L;
        long twoWayTraded = 0L;
        long traded = 0L;
        for (final RfqRequesterAgent client : run.clients) {
            twoWaySent += client.twoWaySent();
            twoWayTraded += client.twoWayTraded();
            traded += client.traded();
            assertThat(client.quotesShown()).as("%s's quotes", client.id()).isPositive();
        }
        assertThat(twoWaySent).as("two-way requests sent").isPositive();
        assertThat(twoWayTraded).as("two-way requests traded").isPositive();
        assertThat(traded - twoWayTraded).as("one-way requests traded").isPositive();

        // Every dealer is invited to every request: three invitations a request, two-way without a side.
        Awaitility.await("the dealers' two-way invitations").atMost(15, TimeUnit.SECONDS)
                .pollInterval(200, TimeUnit.MILLISECONDS)
                .until(() -> dealersTwoWayInvited(run) == 3 * sent(run, true));
        assertThat(twoWayInvitations.get()).isEqualTo(3 * sent(run, true));
        assertThat(oneWayInvitations.get()).isEqualTo(3 * sent(run, false));
        long twoWayQuoted = 0L;
        for (final RfqDealerAgent dealer : run.dealers) {
            assertThat(dealer.twoWayQuoted()).as("%s's two-way quotes", dealer.id()).isPositive();
            twoWayQuoted += dealer.twoWayQuoted();
        }

        // Each fill to a client is on the side its acceptance took, at that side's price of the quote taken.
        int twoWayFills = 0;
        for (final Map.Entry<String, ExecutionReportEvent> e : fills.entrySet()) {
            final QuoteAcceptance acceptance = accepted.get(e.getKey());
            assertThat(acceptance).as("the acceptance of fill %s", e.getKey()).isNotNull();
            final String client = e.getKey().substring(0, e.getKey().indexOf('\u0000'));
            final QuoteEvent quote = shown.get(client + '\u0000' + acceptance.quote().value());
            assertThat(quote).as("the quote fill %s took", e.getKey()).isNotNull();
            final ExecutionReportEvent fill = e.getValue();
            assertThat(fill.side()).as("fill %s's side", e.getKey()).isEqualTo(acceptance.side());
            assertThat(fill.lastPriceTicks()).as("fill %s's price", e.getKey()).isEqualTo(
                    quote.priceFor(acceptance.side()));
            if (quote.bidPriceTicks() != RfqEvent.NO_PRICE && quote.offerPriceTicks() != RfqEvent.NO_PRICE) {
                twoWayFills++;
                assertThat(quote.bidPriceTicks()).isLessThan(quote.offerPriceTicks());
            }
        }
        assertThat(twoWayFills).as("fills of two-way quotes").isPositive();
        boolean bought = false;
        boolean sold = false;
        for (final ExecutionReportEvent fill : fills.values()) {
            bought |= fill.side() == Side.BUY;
            sold |= fill.side() == Side.SELL;
        }
        assertThat(bought && sold).as("trades on both sides").isTrue();
        long net = 0L;
        for (final TradingAgent agent : run.all()) {
            assertThat(agent.untrackedFills()).as("%s's untracked fills", agent.id()).isZero();
            assertThat(agent.businessRejects()).as("%s's messages refused", agent.id()).isZero();
            net += agent.position(0);
        }
        assertThat(net).as("every trade's two sides").isZero();

        final long at = fixture().scheduler().currentTime() + RfqTape.SETTLE_NANOS;
        final long sentTwoWay = twoWaySent;
        final long tradedTwoWay = twoWayTraded;
        final long quotedTwoWay = twoWayQuoted;
        Awaitility.await("the RFQ report agrees with the agents").atMost(15, TimeUnit.SECONDS)
                .pollInterval(200, TimeUnit.MILLISECONDS)
                .until(() -> agrees(line(at), sentTwoWay, tradedTwoWay, quotedTwoWay));
        tape().rfq().settleAll();
        final RfqLine line = line(at);
        LOG.info("RFQ two-way: {}; one-way spread {} bp", line.twoWay(), 2.0 * line.quotedToValueBps());
        assertThat(line.twoWay().sent()).isEqualTo(sentTwoWay);
        assertThat(line.twoWay().traded()).isEqualTo(tradedTwoWay);
        assertThat(line.twoWay().dealerQuoted()).isEqualTo(quotedTwoWay);
        assertThat(line.twoWay().widthBps()).as("a two-way quote's width").isPositive();
        assertThat(line.twoWay().tradedToValueBps()).isNotNaN();
    }

    private static boolean agrees(final RfqLine line, final long sent, final long traded, final long quoted) {
        return line.twoWay().sent() == sent && line.twoWay().traded() == traded
                && line.twoWay().dealerQuoted() == quoted;
    }

    private static long sent(final Run run, final boolean twoWay) {
        long n = 0L;
        for (final RfqRequesterAgent client : run.clients) {
            n += twoWay ? client.twoWaySent() : client.requestsSent() - client.twoWaySent();
        }
        return n;
    }

    private static long dealersTwoWayInvited(final Run run) {
        long n = 0L;
        for (final RfqDealerAgent dealer : run.dealers) {
            n += dealer.twoWayInvited();
        }
        return n;
    }

    private RfqLine line(final long at) {
        return tape().report(at, false).rfqRun().get(0);
    }

    private Run run(final long durationNanos) {
        final TopologyAFixture f = fixture();
        f.tap(ledger -> {
            final MailboxSink recording = (target, event) -> {
                observe(target, event);
                ledger.enqueue(target, event);
            };
            tape = new MarketTape(recording, List.of(TopologyAFixture.RFQ_INSTRUMENT), List.of(0.00390625),
                    f.scheduler().currentTime(), SECOND, ReportSettings.DEFAULT_SESSION_NANOS);
            return tape;
        });
        final RfqTape rfq = tape().rfq();
        final LocalScenario scenario = f.assemble(SCENARIO, (population, connector) -> {
            final MarketConnector recorded = rfq.record(connector,
                    population.kind() == AgentKind.RFQ_DEALER ? RfqTape.Role.DEALER : RfqTape.Role.CLIENT,
                    f.scheduler()::currentTime);
            return population.kind() == AgentKind.RFQ_DEALER ? recorded : new Accepting(recorded);
        });
        rfq.valueFrom(scenario.fundamentals()::lastValue);
        final List<RfqRequesterAgent> clients = new ArrayList<>();
        final List<RfqDealerAgent> dealers = new ArrayList<>();
        for (final Member member : scenario.members()) {
            if (member.agent() instanceof RfqDealerAgent dealer) {
                dealers.add(dealer);
                dealerIds.add(dealer.id());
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
            LOG.info("Client {}: requests {}, two-way {}, traded {}, two-way traded {}", c.id(), c.requestsSent(),
                    c.twoWaySent(), c.traded(), c.twoWayTraded());
        }
        return new Run(clients, dealers);
    }

    /** Notes what the test checks of an event on its way to an agent: quotes shown, invitations, fills. */
    private void observe(final AgentId target, final Event event) {
        if (event instanceof QuoteEvent q) {
            shown.put(target.value() + '\u0000' + q.quote().value(), q);
        } else if (event instanceof QuoteRequestEvent invitation && dealerIds.contains(target)) {
            (invitation.side() == null ? twoWayInvitations : oneWayInvitations).incrementAndGet();
        } else if (event instanceof ExecutionReportEvent e && e.lastQty() > 0L && isTrade(e.execType())
                && accepted.containsKey(target.value() + '\u0000' + e.clOrdId().value())) {
            fills.put(target.value() + '\u0000' + e.clOrdId().value(), e);
        }
    }

    /** Whether an execution report of this type is a trade. */
    private static boolean isTrade(final ExecType execType) {
        return execType == ExecType.TRADE || execType == ExecType.FILL || execType == ExecType.PARTIAL_FILL;
    }

    private MarketTape tape() {
        return Objects.requireNonNull(tape, "tape not tapped");
    }

    private TopologyAFixture fixture() {
        return Objects.requireNonNull(fixture, "fixture not started");
    }

    /** The run's agents. */
    private record Run(List<RfqRequesterAgent> clients, List<RfqDealerAgent> dealers) {

        List<TradingAgent> all() {
            final List<TradingAgent> all = new ArrayList<>(dealers);
            all.addAll(clients);
            return all;
        }
    }

    /** A client's connector that notes each acceptance it sends, by the client and the acceptance's id. */
    private final class Accepting implements MarketConnector {

        private final MarketConnector delegate;

        Accepting(final MarketConnector delegateArg) {
            this.delegate = delegateArg;
        }

        @Override
        public ClOrdId acceptQuote(final QuoteAcceptance acceptance) {
            final ClOrdId id = delegate.acceptQuote(acceptance);
            accepted.put(delegate.agentId().value() + '\u0000' + id.value(), acceptance);
            return id;
        }

        @Override
        public void connect() {
            delegate.connect();
        }

        @Override
        public void disconnect() {
            delegate.disconnect();
        }

        @Override
        public ClOrdId submit(final Order order) {
            return delegate.submit(order);
        }

        @Override
        public ClOrdId cancel(final CancelRequest request) {
            return delegate.cancel(request);
        }

        @Override
        public ClOrdId replace(final ReplaceRequest request) {
            return delegate.replace(request);
        }

        @Override
        public void subscribe(final MarketDataSubscriptionRequest request) {
            delegate.subscribe(request);
        }

        @Override
        public QuoteReqId requestQuote(final RfqRequest request) {
            return delegate.requestQuote(request);
        }

        @Override
        public QuoteReqId requestQuoteList(final List<RfqRequest> lines) {
            return delegate.requestQuoteList(lines);
        }

        @Override
        public void passQuote(final QuoteId quote, final String instrument) {
            delegate.passQuote(quote, instrument);
        }

        @Override
        public QuoteId sendQuote(final DealerQuote quote) {
            return delegate.sendQuote(quote);
        }

        @Override
        public void withdrawQuote(final QuoteReqId request, final QuoteId quote, final String instrument) {
            delegate.withdrawQuote(request, quote, instrument);
        }

        @Override
        public void declineRequest(final QuoteReqId request, final String instrument) {
            delegate.declineRequest(request, instrument);
        }

        @Override
        public QuoteStatusReqId requestQuoteStatus(final String instrument) {
            return delegate.requestQuoteStatus(instrument);
        }

        @Override
        public ClOrdId counterQuote(final QuoteCounter counter) {
            return delegate.counterQuote(counter);
        }

        @Override
        public ClOrdId acceptCounter(final QuoteId ownQuote, final String instrument, final long priceTicks) {
            return delegate.acceptCounter(ownQuote, instrument, priceTicks);
        }

        @Override
        public void declineCounter(final QuoteId ownQuote, final String instrument) {
            delegate.declineCounter(ownQuote, instrument);
        }

        @Override
        public MarketConnectorState state() {
            return delegate.state();
        }

        @Override
        public AgentId agentId() {
            return delegate.agentId();
        }
    }
}

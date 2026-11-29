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
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteRequestEvent;
import com.soliscode.simulator.agent.api.QuoteResponseEvent;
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
import com.soliscode.simulator.connector.ArtioMarketConnector;
import com.soliscode.simulator.report.MarketTape;
import com.soliscode.simulator.report.ReportSettings;
import com.soliscode.simulator.report.RfqDealers;
import com.soliscode.simulator.report.RfqLine;
import com.soliscode.simulator.report.RfqTape;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What losing dealers learn, against the embedded market (T-0123, release
 * 0.1.32, its T-0314). By the connector (F-003 AC-71): a request quoted by
 * three dealers and traded tells the second-best dealer it was the cover
 * and the third it was traded away, with no price under the market's
 * {@code COVER} level and with the traded price and the requester's side
 * under {@code BEST}. By the agents (F-005 AC-38): dealers that learn from
 * what they are told, and the RFQ report's covers and traded-aways the
 * agents' own.
 */
final class RfqCoverSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(RfqCoverSmokeTest.class);
    private static final String BOND = TopologyAFixture.RFQ_INSTRUMENT;
    private static final String SCENARIO = "scenarios/rfq-cover.yaml";
    private static final long SIZE = 5_000_000L;
    /** 99.5 on a tick of 1/256: dealer A's offer, the best. */
    private static final long BEST_OFFER = 25_472L;
    private static final long SECOND = 1_000_000_000L;
    private static final long STEP = 50_000_000L;

    private @Nullable TopologyAFixture fixture;
    private @Nullable MarketTape tape;

    /** The market's settings for RFQ, with losing dealers told by {@code level}. */
    private static String[] args(final String level) {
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
            "--market.rfq.quote-presentation=LIVE",
            "--market.rfq.selection-timeout-seconds=3",
            "--market.rfq.dealer-feedback=" + level};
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

    // ---- F-003 AC-71: by the connector -------------------------------------

    @Test
    void underCoverTheSecondBestIsTheCoverAndTheThirdTradedAwayNeitherWithAPrice() {
        final Told told = traded("COVER");

        assertThat(told.second.responseType()).isEqualTo(QuoteResponseEvent.ResponseType.COVER);
        assertThat(told.second.priceTicks()).isEqualTo(RfqEvent.NO_PRICE);
        assertThat(told.third.responseType()).isEqualTo(QuoteResponseEvent.ResponseType.DONE_AWAY);
        assertThat(told.third.priceTicks()).isEqualTo(RfqEvent.NO_PRICE);
    }

    @Test
    void underBestEachLoserIsToldTheTradedPriceAndTheRequestersSide() {
        final Told told = traded("BEST");

        assertThat(told.second.responseType()).isEqualTo(QuoteResponseEvent.ResponseType.COVER);
        assertThat(told.third.responseType()).isEqualTo(QuoteResponseEvent.ResponseType.DONE_AWAY);
        for (final QuoteResponseEvent loser : List.of(told.second, told.third)) {
            assertThat(loser.priceTicks()).as("the traded price").isEqualTo(BEST_OFFER);
            assertThat(loser.side()).as("the side the requester traded").isEqualTo(Side.BUY);
        }
    }

    /** A buy request quoted by A (the best), B and C, and lifted on A's: what B and C are told. */
    private Told traded(final String level) {
        fixture = TopologyAFixture.start(args(level));
        final ArtioMarketConnector requesterConnector = fixture().connector(1);
        final List<ArtioMarketConnector> dealerConnectors = List.of(fixture().connector(2), fixture().connector(3),
                fixture().connector(4));
        final RfqProbeAgent requester = probe(1);
        final List<RfqProbeAgent> dealers = List.of(probe(2), probe(3), probe(4));

        final QuoteReqId request = requesterConnector.requestQuote(new RfqRequest(BOND, Side.BUY, SIZE));
        final List<QuoteId> quotes = new ArrayList<>();
        for (int k = 0; k < dealers.size(); k++) {
            final RfqProbeAgent dealer = dealers.get(k);
            final QuoteRequestEvent invitation = await("the invitation to dealer " + k).until(() -> dealer.first(
                    QuoteRequestEvent.class, e -> BOND.equals(e.instrument())).orElse(null), Objects::nonNull);
            quotes.add(dealerConnectors.get(k).sendQuote(new DealerQuote(invitation.request(), BOND, Side.BUY,
                    BEST_OFFER + 2L * k, SIZE)));
        }
        final QuoteEvent best = await("the three quotes shown").until(() -> {
            final List<QuoteEvent> shown = requester.all(QuoteEvent.class).stream()
                    .filter(e -> request.equals(e.request())).toList();
            return shown.size() == dealers.size()
                    ? shown.stream().filter(e -> e.offerPriceTicks() == BEST_OFFER).findFirst().orElse(null) : null;
        }, Objects::nonNull);
        final ClOrdId lift = requesterConnector.acceptQuote(new QuoteAcceptance(best.quote(), BOND, Side.BUY, SIZE));
        await("the requester's fill").until(() -> requester.first(ExecutionReportEvent.class,
                r -> lift.equals(r.clOrdId()) && r.execType() == ExecType.TRADE).isPresent());

        final QuoteResponseEvent second = toldAbout(dealers.get(1), quotes.get(1));
        final QuoteResponseEvent third = toldAbout(dealers.get(2), quotes.get(2));
        assertThat(dealers.get(0).all(QuoteResponseEvent.class)).as("the winner is told nothing more").isEmpty();
        return new Told(second, third);
    }

    private static QuoteResponseEvent toldAbout(final RfqProbeAgent dealer, final QuoteId quote) {
        return await("the loser told about its quote").until(() -> dealer.first(QuoteResponseEvent.class,
                r -> quote.equals(r.quote())).orElse(null), Objects::nonNull);
    }

    /** What the second-best and third dealers were told. */
    private record Told(QuoteResponseEvent second, QuoteResponseEvent third) { }

    // ---- F-005 AC-38: by the agents ----------------------------------------

    @Test
    void underCoverTheDealersLearnFromCoversAndTradedAwaysAndTheReportAgreesWithThem() {
        fixture = TopologyAFixture.startWithoutConnectors(ArtioConnectorBootstrap.BootstrapConfig.defaults(),
                args("COVER"));
        final Run run = run(40 * SECOND);

        long covered = 0L;
        long tradedAway = 0L;
        long priced = 0L;
        boolean moved = false;
        for (final RfqDealerAgent dealer : run.dealers) {
            covered += dealer.covered();
            tradedAway += dealer.tradedAway();
            priced += dealer.pricedLosses();
            moved |= dealer.spreadMultiplier(0) != 1.0;
            LOG.info("Dealer {}: quoted {}, won {}, covered {}, traded away {}, priced {}, multiplier {}",
                    dealer.id(), dealer.quoted(), dealer.won(), dealer.covered(), dealer.tradedAway(),
                    dealer.pricedLosses(), dealer.spreadMultiplier(0));
        }
        assertThat(covered).as("covers").isPositive();
        assertThat(tradedAway).as("traded away").isPositive();
        assertThat(priced).as("no price under COVER").isZero();
        assertThat(moved).as("a dealer's spread moved").isTrue();
        positionsHold(run);

        final long dealersCovered = covered;
        final long at = fixture().scheduler().currentTime() + RfqTape.SETTLE_NANOS;
        Awaitility.await("the RFQ report agrees with the dealers").atMost(15, TimeUnit.SECONDS)
                .pollInterval(200, TimeUnit.MILLISECONDS).until(() -> dealersAgree(run, at));
        tape().rfq().settleAll();
        assertThat(dealersAgree(run, at)).isTrue();
        final RfqLine.Covers covers = line(at).covers();
        LOG.info("RFQ covers: {}, dealers told {} covers", covers, dealersCovered);
        // The same trades from the client's side, but for a quote the market had and the client was not yet shown
        // as it traded, which nothing here makes likely (the dealers answer in 200 ms, the clients choose at 1 s).
        assertThat(covers.trades()).as("trades with a cover").isBetween(dealersCovered - 1L, dealersCovered + 1L);
        assertThat(covers.distanceBps()).as("the cover's distance").isGreaterThanOrEqualTo(0.0);
    }

    @Test
    void underBestTheLosersLearnFromThePriceTraded() {
        fixture = TopologyAFixture.startWithoutConnectors(ArtioConnectorBootstrap.BootstrapConfig.defaults(),
                args("BEST"));
        final Run run = run(30 * SECOND);

        long priced = 0L;
        long lost = 0L;
        for (final RfqDealerAgent dealer : run.dealers) {
            priced += dealer.pricedLosses();
            lost += dealer.lost();
        }
        LOG.info("Losses {}, learnt from the price {}", lost, priced);
        assertThat(priced).as("losses learnt from the price").isPositive();
        assertThat(priced).isLessThanOrEqualTo(lost);
        positionsHold(run);
    }

    private static void positionsHold(final Run run) {
        long net = 0L;
        for (final TradingAgent agent : run.all()) {
            assertThat(agent.untrackedFills()).as("%s's untracked fills", agent.id()).isZero();
            net += agent.position(0);
        }
        assertThat(net).as("every trade's two sides").isZero();
    }

    /** Each dealer's covers and traded-aways in the report, its own. */
    private boolean dealersAgree(final Run run, final long at) {
        final List<RfqDealers.Dealer> rows = tape().report(at, false).rfqDealers().dealers();
        for (final RfqDealerAgent dealer : run.dealers) {
            final RfqDealers.Dealer row = rows.stream().filter(d -> d.dealer().equals(dealer.id().value()))
                    .findFirst().orElse(null);
            if (row == null || row.covered() != dealer.covered() || row.tradedAway() != dealer.tradedAway()) {
                return false;
            }
        }
        return true;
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
        final LocalScenario scenario = f.assemble(SCENARIO, (population, connector) -> rfq.record(connector,
                population.kind() == AgentKind.RFQ_DEALER ? RfqTape.Role.DEALER : RfqTape.Role.CLIENT,
                f.scheduler()::currentTime));
        rfq.valueFrom(scenario.fundamentals()::lastValue);
        final List<RfqRequesterAgent> clients = new ArrayList<>();
        final List<RfqDealerAgent> dealers = new ArrayList<>();
        for (final Member member : scenario.members()) {
            rfq.describe(member.agent().id(), member.population(), null);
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

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.awaitility.Awaitility;
import org.awaitility.core.ConditionFactory;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.QuoteEvent;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteStatusEvent;
import com.soliscode.simulator.agent.api.RfqEvent;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agents.core.RfqDealerAgent;
import com.soliscode.simulator.agents.core.RfqRequesterAgent;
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
 * RFQ after a reconnect, driven by the simulator's RFQ agents against the
 * embedded market (T-0131, F-005 AC-25, R-18; release 0.1.28): one
 * requester and two dealers, built from a scenario, their sessions dropped
 * mid-request while the run goes on.
 *
 * <ol>
 *   <li>The tight dealer's sessions dropped while its quote is live and the
 *       wide dealer is still in the request: at its reconnect it asks, is
 *       told its quote was withdrawn and the invitation is still open, and
 *       quotes again; the requester is shown the new quote and trades it.</li>
 *   <li>The requester's sessions dropped with a request open: it is told
 *       the request ended, "Requester disconnected", and counts it lost.</li>
 *   <li>A market-data session dropped alone: no status request is sent.</li>
 * </ol>
 *
 * <p>The report's recovered and lost counts then equal the agents', and
 * no inbound message failed to decode.
 */
final class RfqReconnectSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(RfqReconnectSmokeTest.class);
    private static final String SCENARIO = "scenarios/rfq-reconnect.yaml";
    private static final long SECOND = 1_000_000_000L;
    private static final long STEP = 50_000_000L;
    /** Longer than the test needs: the run is ended once the drops have been seen through. */
    private static final long MOST_NANOS = 120 * SECOND;
    /** The scenario's agents on the fixture's connectors, in the file's order. */
    private static final int REQUESTER = 1;
    private static final int TIGHT = 2;
    private static final int WIDE = 3;
    private static final String REQUESTER_DISCONNECTED = "Requester disconnected";

    private @Nullable TopologyAFixture fixture;
    private @Nullable MarketTape tape;
    private final Seen seen = new Seen();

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
                // Longer than a reconnect's back-off, status_wait and the requester's quote_wait together.
                "--market.rfq.quote-window.timer-seconds=30",
                "--market.rfq.execution-mode=EXPLICIT",
                "--market.rfq.anonymization.strategy=ANONYMOUS",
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

    /** F-005 AC-25. */
    @Test
    void afterAReconnectTheAgentsAskTakeUpWhatIsOpenAndEndTheRestAndTheReportAgrees() {
        final TopologyAFixture f = fixture();
        final Run run = assemble();
        final AtomicBoolean done = new AtomicBoolean();
        final CompletableFuture<Void> paced = CompletableFuture.runAsync(
                () -> f.runPaced(MOST_NANOS, STEP, done::get));
        try {
            aDealerDroppedWithItsQuoteLiveQuotesAgainAndTheRequesterTradesIt(run);
            aRequesterDroppedWithARequestOpenIsToldItEndedAndCountsItLost(run);
            aMarketDataDropAloneSendsNoStatusRequest(run);
        } finally {
            done.set(true);
            paced.join();
        }
        LOG.info("RFQ reconnect: requests={} traded={} passed={} ended={} recovered={} lost={} status={}; "
                        + "tight quoted={} revised={} won={} invitations recovered={} lost={} quotes recovered={} "
                        + "lost={}; wide quoted={} lost={}",
                run.requester.requestsSent(), run.requester.traded(), run.requester.passed(),
                run.requester.endedByMarket(), run.requester.requestsRecovered(), run.requester.requestsLost(),
                run.requester.statusRequests(), run.tight.quoted(), run.tight.revised(), run.tight.won(),
                run.tight.invitationsRecovered(), run.tight.invitationsLost(), run.tight.quotesRecovered(),
                run.tight.quotesLost(), run.wide.quoted(), run.wide.lost());
        theReportsRecoveredAndLostCountsAreTheAgents(run);
    }

    /** 1: the tight dealer dropped with its quote live, the wide one still in the request. */
    private void aDealerDroppedWithItsQuoteLiveQuotesAgainAndTheRequesterTradesIt(final Run run) {
        final AgentId tight = run.tight.id();
        final AgentId client = run.requester.id();
        final Predicate<QuoteStatusEvent> quoteTaken = s -> s.statusRequest() == null && s.quote() != null
                && s.status() == QuoteStatusEvent.Status.ACCEPTED;
        final int before = seen.count(tight, QuoteStatusEvent.class, quoteTaken);
        // A quote just taken is on a request a moment old: the requester chooses six seconds after it asked.
        await("a fresh quote of the tight dealer's live, the wide dealer in the request")
                .until(() -> seen.count(tight, QuoteStatusEvent.class, quoteTaken) > before
                        && run.wide.openResponses() > 0 && run.requester.hasOpenRequest(0));
        final QuoteStatusEvent live = seen.last(tight, QuoteStatusEvent.class, quoteTaken).orElseThrow();
        final long asked = run.tight.statusRequests();
        final long revised = run.tight.revised();
        final long won = run.tight.won();
        final int mark = seen.size();

        assertThat(fixture().connector(TIGHT).dropConnection()).as("the tight dealer dropped while READY").isTrue();

        // The market withdraws its quote, and tells the requester.
        final QuoteStatusEvent withdrawn = await("the requester told the tight dealer's quote is withdrawn")
                .until(() -> seen.after(mark, client, QuoteStatusEvent.class, s -> s.statusRequest() == null
                        && s.quote() != null && s.status() == QuoteStatusEvent.Status.REMOVED_FROM_MARKET)
                        .orElse(null), Objects::nonNull);
        final QuoteReqId request = Objects.requireNonNull(withdrawn.request(), "the request of the withdrawn quote");
        // At its reconnect it asks, and is told its quote was withdrawn and the invitation is open.
        await("the tight dealer reconnected, its order entry with it").until(() -> seen.after(mark, tight,
                SessionStateEvent.class, SessionStateEvent::orderEntryReconnected).isPresent());
        final QuoteStatusEvent aboutQuote = await("the answer about its quote").until(() -> seen.after(mark, tight,
                QuoteStatusEvent.class, s -> s.statusRequest() != null && live.quote().equals(s.quote()))
                .orElse(null), Objects::nonNull);
        final QuoteStatusEvent aboutInvitation = await("the answer about the invitation").until(() -> seen.after(
                mark, tight, QuoteStatusEvent.class, s -> s.statusRequest() != null
                        && !live.quote().equals(s.quote())).orElse(null), Objects::nonNull);
        assertThat(aboutQuote.status()).as("%s", aboutQuote).isEqualTo(QuoteStatusEvent.Status.REMOVED_FROM_MARKET);
        assertThat(aboutInvitation.request()).as("%s", aboutInvitation).isEqualTo(live.request());
        assertThat(aboutInvitation.status()).isEqualTo(QuoteStatusEvent.Status.ACCEPTED);
        // Seen records the answers as they are enqueued, which can be before the dealer has counted its request.
        await("the tight dealer counts its status request").until(() -> run.tight.statusRequests() > asked);
        assertThat(run.tight.statusRequests()).as("one status request, for its one instrument")
                .isEqualTo(asked + 1);
        // ...and quotes again, counted as a revision, its old quote lost and the invitation recovered.
        await("the tight dealer quotes again").until(() -> run.tight.revised() > revised);
        assertThat(run.tight.quotesLost()).as("its withdrawn quote lost").isEqualTo(1L);
        assertThat(run.tight.invitationsRecovered()).as("the invitation taken up").isEqualTo(1L);
        assertThat(run.tight.quotesRecovered()).isZero();
        // The requester is shown the new quote, and trades it at its choice.
        final QuoteEvent requoted = await("the new quote shown to the requester").until(() -> seen.after(mark,
                client, QuoteEvent.class, q -> request.equals(q.request())).orElse(null), Objects::nonNull);
        final int shownAt = seen.indexOf(requoted);
        final ExecutionReportEvent fill = await("the requester trades the new quote").until(() -> seen.after(
                shownAt, client, ExecutionReportEvent.class, r -> r.execType() == ExecType.TRADE).orElse(null),
                Objects::nonNull);
        // At the new quote's price, or a revision's of it: the dealer may revise again at its next observation
        // before the requester chooses, and under load it sometimes does (found in T-0121's verify).
        final int filledAt = seen.indexOf(fill);
        final List<Long> newPrices = seen.between(shownAt, filledAt, client, QuoteEvent.class,
                q -> request.equals(q.request())).stream().map(q -> q.priceFor(fill.side())).toList();
        assertThat(newPrices).as("the new quotes shown before the trade").contains(requoted.priceFor(fill.side()));
        assertThat(fill.lastPriceTicks()).as("at a new quote's price").isIn(newPrices);
        await("the tight dealer wins it").until(() -> run.tight.won() > won);
        // Nothing ended the request between the drop and the trade: no report about it but the withdrawal.
        final Optional<QuoteStatusEvent> ended = seen.after(mark, client, QuoteStatusEvent.class,
                s -> request.equals(s.request()) && !Objects.equals(withdrawn.quote(), s.quote())
                        && s.status() != QuoteStatusEvent.Status.ACCEPTED);
        assertThat(ended.map(seen::indexOf).orElse(Integer.MAX_VALUE)).as("the request not ended before the trade: %s",
                ended).isGreaterThan(seen.indexOf(fill));
    }

    /** 2: the requester dropped with a request open. */
    private void aRequesterDroppedWithARequestOpenIsToldItEndedAndCountsItLost(final Run run) {
        final AgentId client = run.requester.id();
        final Predicate<QuoteStatusEvent> requestTaken = s -> s.statusRequest() == null && s.request() != null
                && s.status() == QuoteStatusEvent.Status.ACCEPTED;
        final int before = seen.count(client, QuoteStatusEvent.class, requestTaken);
        await("a fresh request of the requester's open").until(() -> seen.count(client, QuoteStatusEvent.class,
                requestTaken) > before && run.requester.hasOpenRequest(0));
        final QuoteReqId open = Objects.requireNonNull(
                seen.last(client, QuoteStatusEvent.class, requestTaken).orElseThrow().request());
        final long lost = run.requester.requestsLost();
        final long ended = run.requester.endedByMarket();
        final long asked = run.requester.statusRequests();
        final int mark = seen.size();

        assertThat(fixture().connector(REQUESTER).dropConnection()).as("the requester dropped while READY").isTrue();

        final QuoteStatusEvent told = await("the requester told its request ended").until(() -> seen.after(mark,
                client, QuoteStatusEvent.class, s -> s.statusRequest() != null && open.equals(s.request()))
                .orElse(null), Objects::nonNull);
        assertThat(told.status()).as("%s", told).isEqualTo(QuoteStatusEvent.Status.REMOVED_FROM_MARKET);
        assertThat(told.text()).isEqualTo(REQUESTER_DISCONNECTED);
        // Counted lost before ended by the market: wait for both.
        await("the request counted lost").until(() -> run.requester.requestsLost() > lost
                && run.requester.endedByMarket() > ended);
        assertThat(run.requester.requestsLost()).isEqualTo(lost + 1);
        assertThat(run.requester.endedByMarket()).as("ended by the market").isEqualTo(ended + 1);
        assertThat(run.requester.statusRequests()).as("one status request").isEqualTo(asked + 1);
        assertThat(run.requester.requestsRecovered()).isZero();
    }

    /** 3: a market-data session dropped alone, the requester's and the tight dealer's. */
    private void aMarketDataDropAloneSendsNoStatusRequest(final Run run) {
        final List<AgentId> dropped = List.of(run.requester.id(), run.tight.id());
        final long requesterAsked = run.requester.statusRequests();
        final long dealerAsked = run.tight.statusRequests();
        final int mark = seen.size();

        for (final AgentId id : dropped) {
            assertThat(fixture().dropMarketDataSessionFromMarket(id.value() + ".MD"))
                    .as("the market had %s's market-data session to drop", id).isTrue();
        }

        for (final AgentId id : dropped) {
            await(id + " READY again").until(() -> seen.after(mark, id, SessionStateEvent.class,
                    s -> MarketConnectorState.READY.name().equals(s.newState())).isPresent());
            assertThat(seen.after(mark, id, SessionStateEvent.class, s -> !"READY".equals(s.newState())))
                    .as("%s's connector went down with its market-data session", id).isPresent();
            assertThat(seen.after(mark, id, SessionStateEvent.class, SessionStateEvent::orderEntryReconnected))
                    .as("%s's order entry did not reconnect", id).isEmpty();
        }
        // An agent asks at the READY it is handed, if it asks at all: give it time to, and see that it did not.
        Awaitility.await("no status request after a market-data drop").during(Duration.ofSeconds(2))
                .atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100))
                .until(() -> run.requester.statusRequests() == requesterAsked
                        && run.tight.statusRequests() == dealerAsked);
        assertThat(seen.after(mark, null, QuoteStatusEvent.class, s -> s.statusRequest() != null))
                .as("no answer to a status request").isEmpty();
    }

    /** The report's recovered and lost counts against the agents' (F-010, "Reconnects"). */
    private void theReportsRecoveredAndLostCountsAreTheAgents(final Run run) {
        // Simulated time stands still once the run is over. A report a recovery's window past the end has every
        // recovery the tape followed decided, and every request that has ended settled.
        final long at = fixture().scheduler().currentTime() + RfqTape.RECOVERY_NANOS + RfqTape.SETTLE_NANOS;
        LOG.info("RFQ report at the run's end: {}", tape().report(at, false).rfqRun().get(0));
        Awaitility.await("the RFQ report agrees with the agents").atMost(15, TimeUnit.SECONDS)
                .pollInterval(200, TimeUnit.MILLISECONDS)
                .untilAsserted(() -> assertThat(disagreements(run, tape().report(at, false))).isEmpty());
        final Report report = tape().report(at, false);
        final RfqLine line = report.rfqRun().get(0);
        LOG.info("RFQ report: {}", line);
        assertThat(disagreements(run, report)).as("the report against the agents' counts").isEmpty();
        assertThat(line.requestsLost()).as("the requester's request lost").isEqualTo(1L);
        assertThat(line.quotesLost()).as("the tight dealer's quote lost").isPositive();
    }

    private static List<String> disagreements(final Run run, final Report report) {
        final RfqLine line = report.rfqRun().get(0);
        final List<String> wrong = new ArrayList<>();
        check(wrong, "requests recovered", line.requestsRecovered(), run.requester.requestsRecovered());
        check(wrong, "requests lost", line.requestsLost(), run.requester.requestsLost());
        check(wrong, "quotes recovered", line.quotesRecovered(),
                run.tight.quotesRecovered() + run.wide.quotesRecovered());
        check(wrong, "quotes lost", line.quotesLost(), run.tight.quotesLost() + run.wide.quotesLost());
        return wrong;
    }

    private static void check(final List<String> wrong, final String column, final long tape, final long agents) {
        if (tape != agents) {
            wrong.add(column + ": the report " + tape + ", the agents " + agents);
        }
    }

    private Run assemble() {
        final TopologyAFixture f = fixture();
        f.tap(ledger -> {
            tape = new MarketTape(ledger, List.of("UST10Y"), List.of(0.00390625), f.scheduler().currentTime(),
                    SECOND, ReportSettings.DEFAULT_SESSION_NANOS);
            return seen.inFrontOf(tape);
        });
        final RfqTape rfq = tape().rfq();
        final LocalScenario scenario = f.assemble(SCENARIO, (population, connector) -> rfq.record(connector,
                population.kind() == AgentKind.RFQ_DEALER ? RfqTape.Role.DEALER : RfqTape.Role.CLIENT,
                f.scheduler()::currentTime));
        rfq.valueFrom(scenario.fundamentals()::lastValue);
        final Run run = new Run(scenario.agent("client", 0, RfqRequesterAgent.class),
                scenario.agent("tight", 0, RfqDealerAgent.class), scenario.agent("wide", 0, RfqDealerAgent.class));
        assertThat(List.of(run.requester.id(), run.tight.id(), run.wide.id())).extracting(AgentId::value)
                .as("the agents on the fixture's connectors, in the file's order")
                .containsExactly("SIM_AGENT" + REQUESTER, "SIM_AGENT" + TIGHT, "SIM_AGENT" + WIDE);
        // Dealers first: only dealers logged on when a request opens are invited.
        f.register(run.tight);
        f.register(run.wide);
        f.register(run.requester);
        scenario.startObservations();
        return run;
    }

    private static ConditionFactory await(final String what) {
        return Awaitility.await(what).atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(20));
    }

    private MarketTape tape() {
        return Objects.requireNonNull(tape, "tape not tapped");
    }

    private TopologyAFixture fixture() {
        return Objects.requireNonNull(fixture, "fixture not started");
    }

    private record Run(RfqRequesterAgent requester, RfqDealerAgent tight, RfqDealerAgent wide) {
    }

    /** What reaches each agent's mailbox of RFQ, fills and session states, in the order it is delivered. */
    private static final class Seen implements MailboxSink {

        private final List<Delivered> delivered = new CopyOnWriteArrayList<>();
        private volatile @Nullable MailboxSink next;

        MailboxSink inFrontOf(final MailboxSink nextArg) {
            next = nextArg;
            return this;
        }

        @Override
        public void enqueue(final AgentId target, final Event event) {
            if (event instanceof RfqEvent || event instanceof SessionStateEvent
                    || event instanceof ExecutionReportEvent) {
                delivered.add(new Delivered(target, event));
            }
            Objects.requireNonNull(next, "nothing behind").enqueue(target, event);
        }

        int size() {
            return delivered.size();
        }

        int indexOf(final Event event) {
            final List<Delivered> all = List.copyOf(delivered);
            for (int i = 0; i < all.size(); i++) {
                if (all.get(i).event() == event) {
                    return i;
                }
            }
            throw new IllegalArgumentException("not seen: " + event);
        }

        <T extends Event> int count(final AgentId to, final Class<T> type, final Predicate<T> matching) {
            return (int) matches(0, to, type, matching).count();
        }

        <T extends Event> Optional<T> last(final AgentId to, final Class<T> type, final Predicate<T> matching) {
            return matches(0, to, type, matching).reduce((_, b) -> b);
        }

        /** Every match delivered from {@code from} up to, not including, {@code to}'s index {@code until}. */
        <T extends Event> List<T> between(final int from, final int until, final AgentId to, final Class<T> type,
                                          final Predicate<T> matching) {
            final List<Delivered> all = List.copyOf(delivered);
            return all.subList(Math.min(from, all.size()), Math.min(until, all.size())).stream()
                    .filter(d -> to.equals(d.to()))
                    .map(Delivered::event)
                    .filter(type::isInstance)
                    .map(type::cast)
                    .filter(matching)
                    .toList();
        }

        /** The first match delivered at or after {@code from}; to anyone if {@code to} is null. */
        <T extends Event> Optional<T> after(final int from, final @Nullable AgentId to, final Class<T> type,
                                            final Predicate<T> matching) {
            return matches(from, to, type, matching).findFirst();
        }

        private <T extends Event> Stream<T> matches(final int from, final @Nullable AgentId to,
                                                   final Class<T> type, final Predicate<T> matching) {
            final List<Delivered> all = List.copyOf(delivered);
            return all.subList(Math.min(from, all.size()), all.size()).stream()
                    .filter(d -> to == null || to.equals(d.to()))
                    .map(Delivered::event)
                    .filter(type::isInstance)
                    .map(type::cast)
                    .filter(matching);
        }
    }

    private record Delivered(AgentId to, Event event) {
    }
}

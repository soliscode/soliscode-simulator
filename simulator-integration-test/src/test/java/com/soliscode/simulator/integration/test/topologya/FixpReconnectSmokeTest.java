/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.BootstrapConfig;
import com.soliscode.simulator.connector.ArtioMarketConnector;
import com.soliscode.simulator.connector.FixpCounters;
import com.soliscode.simulator.connector.ReconnectPolicy;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-003 AC-85 (T-0138, R-33): a FIXP order-entry session dropped and
 * recovered against the embedded market (release 0.1.35). The connector
 * re-establishes the same FIXP session, and what the market sent while it
 * was down is retransmitted and reaches the agent once, in order.
 */
final class FixpReconnectSmokeTest {

    /// Long enough for the counterparty's orders to trade, and be told to it, while the FIXP agent is down.
    private static final long INITIAL_BACKOFF_MS = 2_000L;
    private static final ReconnectPolicy POLICY = new ReconnectPolicy(
            TimeUnit.MILLISECONDS.toNanos(INITIAL_BACKOFF_MS), TimeUnit.MILLISECONDS.toNanos(4_000L), 5);
    private static final String AAPL = TopologyAFixture.INSTRUMENT;
    private static final long PRICE = 5_000L;
    private static final long WAIT_SECONDS = 20L;
    private static final AgentId FIX_AGENT = new AgentId(TopologyAFixture.AGENT1_ID);
    private static final AgentId FIXP_AGENT = new AgentId(TopologyAFixture.AGENT2_ID);

    private final Queue<Delivered> delivered = new ConcurrentLinkedQueue<>();
    @Nullable private TopologyAFixture fixture;

    @BeforeEach
    void start() {
        final TopologyAFixture f = TopologyAFixture.startFixpWithoutConnectors(
                BootstrapConfig.defaults().withReconnectPolicy(POLICY));
        fixture = f;
        f.tap(ledger -> (target, event) -> {
            delivered.add(new Delivered(target, event));
            ledger.enqueue(target, event);
        });
    }

    @AfterEach
    void stop() {
        final TopologyAFixture f = fixture;
        if (f != null) {
            f.close();
        }
    }

    @Test
    void fillsWhileTheSessionIsDownAreRetransmittedOnceInOrderAfterTheSameSessionIsReEstablished() {
        final TopologyAFixture f = fixture();
        final ArtioMarketConnector counterparty = f.connector1();
        final ArtioMarketConnector agent = f.connector2();
        final ClOrdId resting = agent.submit(limit(Side.BUY, 100L));
        awaitReport(FIXP_AGENT, resting, ExecType.NEW);

        assertThat(agent.dropConnection()).as("dropped while READY").isTrue();
        Awaitility.await("the FIXP agent told it is DEGRADED").atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                .until(() -> !states(FIXP_AGENT).isEmpty()
                        && MarketConnectorState.DEGRADED.name().equals(states(FIXP_AGENT).getLast().newState()));
        final int mark = states(FIXP_AGENT).size();

        // Two fills of the resting order while its session is down: the market stores the reports.
        final ClOrdId first = counterparty.submit(limit(Side.SELL, 40L));
        awaitFill(FIX_AGENT, first);
        final ClOrdId second = counterparty.submit(limit(Side.SELL, 60L));
        awaitFill(FIX_AGENT, second);
        assertThat(agent.state()).as("the counterparty traded while the FIXP agent was down")
                .isEqualTo(MarketConnectorState.DEGRADED);
        assertThat(fills(FIXP_AGENT, resting)).as("no fill reached the agent while it was down").isEmpty();

        // The same FIXP session is established again, and the two fills come over by retransmission.
        Awaitility.await("READY again, order entry reconnected").atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                .until(() -> states(FIXP_AGENT).stream().skip(mark).anyMatch(s ->
                        MarketConnectorState.READY.name().equals(s.newState()) && s.orderEntryReconnected()));
        Awaitility.await("both fills delivered").atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                .until(() -> fills(FIXP_AGENT, resting).size() >= 2);
        final List<ExecutionReportEvent> fills = fills(FIXP_AGENT, resting);
        assertThat(fills).as("each fill once, in the market's order").hasSize(2);
        assertThat(fills).extracting(ExecutionReportEvent::lastQty).containsExactly(40L, 60L);
        assertThat(fills).extracting(ExecutionReportEvent::cumQty).containsExactly(40L, 100L);
        final FixpCounters counters = f.fixpCounters();
        assertThat(counters.negotiations()).as("the one session, negotiated once").isEqualTo(1L);
        assertThat(counters.establishments()).as("established at the start and after the drop").isEqualTo(2L);

        // The fills reached the agent before the READY that says order entry reconnected.
        final int fillIndex = indexOf(FIXP_AGENT, fills.getLast());
        final int readyIndex = indexOfReconnectedReady(mark);
        assertThat(fillIndex).as("the last fill before the READY").isLessThan(readyIndex);

        // An order sent now is acknowledged.
        final ClOrdId after = agent.submit(limit(Side.BUY, 10L));
        awaitReport(FIXP_AGENT, after, ExecType.NEW);
        assertNothingLostOrTakenTwice(f);
        assertThat(fills(FIXP_AGENT, resting)).as("no fill delivered again").hasSize(2);
    }

    @Test
    void anOrderSentJustBeforeADropIsAnsweredOnceOrCountedAsNotApplied() {
        final TopologyAFixture f = fixture();
        f.connector1();
        final ArtioMarketConnector agent = f.connector2();
        final long notAppliedBefore = f.fixpCounters().notApplied();

        final ClOrdId sent = agent.submit(limit(Side.BUY, 10L));
        assertThat(agent.dropConnection()).as("dropped while READY").isTrue();
        Awaitility.await("READY again").atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                .until(() -> states(FIXP_AGENT).stream().anyMatch(s ->
                        MarketConnectorState.READY.name().equals(s.newState()) && s.orderEntryReconnected()));
        // The answer, if the market took the order, is delivered by the time the session is up again;
        // a NotApplied comes in answer to the Establish. Either has arrived once a later order is answered.
        final ClOrdId later = agent.submit(limit(Side.BUY, 10L));
        awaitReport(FIXP_AGENT, later, ExecType.NEW);

        final long answers = reports(FIXP_AGENT).stream().filter(r -> r.clOrdId().equals(sent)).count();
        final long notApplied = f.fixpCounters().notApplied() - notAppliedBefore;
        assertThat(answers).as("answers to the order sent before the drop").isLessThanOrEqualTo(1L);
        assertThat(answers == 1L ^ notApplied > 0L)
                .as("answered (%d) or not applied (%d), not both and not neither", answers, notApplied).isTrue();
        assertNothingLostOrTakenTwice(f);
    }

    private static void assertNothingLostOrTakenTwice(final TopologyAFixture f) {
        final FixpCounters counters = f.fixpCounters();
        assertThat(counters.unrecovered()).as("fixpUnrecovered").isZero();
        assertThat(counters.sequenceErrors()).as("fixpSequenceErrors").isZero();
        assertThat(f.inboundDuplicates()).as("inboundDuplicates").isZero();
        assertThat(f.inboundDecodeFailures()).as("inboundDecodeFailures").isZero();
    }

    private static Order limit(final Side side, final long quantity) {
        return new Order(AAPL, side, OrderType.LIMIT, TimeInForce.DAY, quantity, PRICE, null);
    }

    private TopologyAFixture fixture() {
        return Objects.requireNonNull(fixture, "fixture not started");
    }

    private void awaitReport(final AgentId agent, final ClOrdId id, final ExecType type) {
        Awaitility.await(type + " for " + id.value()).atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                .until(() -> reports(agent).stream().anyMatch(r -> r.clOrdId().equals(id) && r.execType() == type));
    }

    private void awaitFill(final AgentId agent, final ClOrdId id) {
        Awaitility.await("fill of " + id.value()).atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                .until(() -> !fills(agent, id).isEmpty());
    }

    private List<ExecutionReportEvent> fills(final AgentId agent, final ClOrdId id) {
        return reports(agent).stream().filter(r -> r.clOrdId().equals(id))
                .filter(r -> r.execType() == ExecType.TRADE || r.execType() == ExecType.FILL
                        || r.execType() == ExecType.PARTIAL_FILL)
                .toList();
    }

    private List<ExecutionReportEvent> reports(final AgentId agent) {
        return of(agent, ExecutionReportEvent.class);
    }

    private List<SessionStateEvent> states(final AgentId agent) {
        return of(agent, SessionStateEvent.class);
    }

    private <T extends Event> List<T> of(final AgentId agent, final Class<T> type) {
        return delivered.stream().filter(d -> d.target().equals(agent)).map(Delivered::event)
                .filter(type::isInstance).map(type::cast).toList();
    }

    /** Where an event is among everything given to the agent. */
    private int indexOf(final AgentId agent, final Event event) {
        final List<Event> all = delivered.stream().filter(d -> d.target().equals(agent)).map(Delivered::event)
                .toList();
        return all.indexOf(event);
    }

    /** Where the first READY with order entry reconnected, after the first {@code mark} states, is. */
    private int indexOfReconnectedReady(final int mark) {
        final SessionStateEvent ready = states(FIXP_AGENT).stream().skip(mark)
                .filter(s -> MarketConnectorState.READY.name().equals(s.newState()) && s.orderEntryReconnected())
                .findFirst().orElseThrow();
        return indexOf(FIXP_AGENT, ready);
    }

    /** An event and the agent it was given to. */
    private record Delivered(AgentId target, Event event) { }
}

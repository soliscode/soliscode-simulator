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
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.BootstrapConfig;
import com.soliscode.simulator.connector.ArtioMarketConnector;
import com.soliscode.simulator.connector.FixpCounters;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-003 AC-84 (T-0138, R-33): binary order entry, FIXP 1.1 with the
 * market's SBE schema {@code oe-sbe-v1}, against the embedded market
 * (release 0.1.35) with binary order entry on. Two agents' order entry
 * is FIXP ({@code SIM_AGENT2}, {@code SIM_AGENT3}), their market data
 * FIX 4.4; the third, {@code SIM_AGENT1}, is all FIX 4.4 and trades
 * with them. Every report is counted as it reaches the agents' mailboxes.
 */
final class FixpOrderEntrySmokeTest {

    private static final String AAPL = TopologyAFixture.INSTRUMENT;
    private static final String NICKEL = TopologyAFixture.NICKEL_INSTRUMENT;
    private static final String BOND = TopologyAFixture.BOND_INSTRUMENT;
    /** 50.00 at a cent: below anything else in the book, so it rests. */
    private static final long RESTING_PRICE = 5_000L;
    /** 20.05 at a tick of 0.05. */
    private static final long NICKEL_PRICE = 401L;
    /** 100.05 at a tick of 0.05: above the instrument's highest price, 100, so the market refuses it. */
    private static final long NICKEL_TOO_HIGH = 2_001L;
    /** 99.51953125 at a tick of 1/256. */
    private static final long BOND_PRICE = 25_477L;
    private static final long WAIT_SECONDS = 15L;
    private static final AgentId MAKER = new AgentId(TopologyAFixture.AGENT1_ID);
    private static final AgentId FIXP_A = new AgentId(TopologyAFixture.AGENT2_ID);
    private static final AgentId FIXP_B = new AgentId(TopologyAFixture.AGENT3_ID);

    private final Queue<Delivered> delivered = new ConcurrentLinkedQueue<>();
    @Nullable private TopologyAFixture fixture;

    @BeforeEach
    void start() {
        final TopologyAFixture f = TopologyAFixture.startFixpWithoutConnectors(BootstrapConfig.defaults());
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
    void ordersAreAcknowledgedReplacedCancelledRejectedAndFilledOverFixp() {
        final TopologyAFixture f = fixture();
        final ArtioMarketConnector maker = f.connector1();
        // READY only once the check of order entry, SIM-OE-CHECK on FIXP, has been answered.
        final ArtioMarketConnector a = f.connector2();
        final ArtioMarketConnector b = f.connector3();
        assertThat(List.of(maker.state(), a.state(), b.state())).containsOnly(MarketConnectorState.READY);
        assertThat(f.marketHasFixpConnection(TopologyAFixture.AGENT2_ID + ".OE")).isTrue();
        assertThat(f.marketHasFixpConnection(TopologyAFixture.AGENT3_ID + ".OE")).isTrue();
        assertThat(f.fixpCounters().negotiations()).as("one FIXP session negotiated for each").isEqualTo(2L);

        // An order rests and is acknowledged; it is replaced, and then cancelled.
        final ClOrdId resting = a.submit(limit(AAPL, Side.BUY, 100L, RESTING_PRICE));
        awaitReport(FIXP_A, resting, ExecType.NEW);
        final ClOrdId replaced = a.replace(new ReplaceRequest(resting, AAPL, Side.BUY, OrderType.LIMIT, 200L,
                RESTING_PRICE + 1L));
        final ExecutionReportEvent replace = awaitReport(FIXP_A, replaced, ExecType.REPLACED);
        assertThat(replace.origClOrdId()).isEqualTo(resting);
        assertThat(replace.leavesQty()).isEqualTo(200L);
        final ClOrdId cancel = a.cancel(new CancelRequest(replaced, AAPL, Side.BUY, 200L));
        final ExecutionReportEvent cancelled = awaitReport(FIXP_A, cancel, ExecType.CANCELED);
        assertThat(cancelled.origClOrdId()).isEqualTo(replaced);
        assertThat(cancelled.leavesQty()).isZero();

        // A cancel of an order the market never saw is rejected; so is an order above the highest price.
        final ClOrdId unknown = a.cancel(new CancelRequest(new ClOrdId("NO-SUCH-ORDER"), AAPL, Side.BUY, 100L));
        final OrderCancelRejectEvent reject = awaitCancelReject(FIXP_A, unknown);
        assertThat(reject.responseTo()).isEqualTo(OrderCancelRejectEvent.ResponseTo.CANCEL);
        final ClOrdId refused = a.submit(limit(NICKEL, Side.BUY, 10L, NICKEL_TOO_HIGH));
        assertThat(awaitReport(FIXP_A, refused, ExecType.REJECTED).text()).isNotBlank();

        // A FIXP order takes a FIX order resting on a tick of 0.05; a FIX order takes a FIXP order resting
        // on a tick of 1/256. Each side's fill comes back in the ticks it was sent in.
        final ClOrdId nickelOffer = maker.submit(limit(NICKEL, Side.SELL, 10L, NICKEL_PRICE));
        awaitReport(MAKER, nickelOffer, ExecType.NEW);
        final ClOrdId nickelBid = a.submit(limit(NICKEL, Side.BUY, 10L, NICKEL_PRICE));
        final ClOrdId bondOffer = b.submit(limit(BOND, Side.SELL, 3L, BOND_PRICE));
        awaitReport(FIXP_B, bondOffer, ExecType.NEW);
        final ClOrdId bondBid = maker.submit(limit(BOND, Side.BUY, 3L, BOND_PRICE));

        for (final Fill fill : List.of(new Fill(FIXP_A, nickelBid, NICKEL_PRICE, 10L),
                new Fill(MAKER, nickelOffer, NICKEL_PRICE, 10L), new Fill(FIXP_B, bondOffer, BOND_PRICE, 3L),
                new Fill(MAKER, bondBid, BOND_PRICE, 3L))) {
            Awaitility.await(fill + " filled").atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                    .until(() -> !fills(fill.agent(), fill.id()).isEmpty());
            final ExecutionReportEvent report = fills(fill.agent(), fill.id()).getFirst();
            assertThat(report.lastPriceTicks()).as("%s's fill price, in ticks", fill).isEqualTo(fill.price());
            assertThat(report.lastQty()).as("%s's fill quantity", fill).isEqualTo(fill.quantity());
            assertThat(report.leavesQty()).isZero();
        }

        // Each report reached its agent once, and nothing was taken twice, off the tick, or unread.
        assertThat(reports(FIXP_A)).as("the FIXP agent's reports").doesNotHaveDuplicates();
        assertThat(reports(FIXP_B)).as("the FIXP agent's reports").doesNotHaveDuplicates();
        assertThat(cancelRejects(FIXP_A)).as("its cancel rejects").hasSize(1);
        assertThat(f.inboundDuplicates()).as("messages taken in twice").isZero();
        assertThat(f.inboundDecodeFailures()).as("messages that failed to decode").isZero();
        assertThat(f.inboundOffTickPrices()).as("prices that came back off the tick").isZero();
        final FixpCounters counters = f.fixpCounters();
        assertThat(counters.unrecovered()).isZero();
        assertThat(counters.sequenceErrors()).isZero();
        assertThat(counters.frameErrors()).isZero();
        assertThat(counters.notApplied()).isZero();
        assertThat(counters.numberMismatches()).isZero();

        // disconnect() leaves no FIXP connection open at the market.
        a.disconnect();
        b.disconnect();
        Awaitility.await("both FIXP connectors stopped").atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                .until(() -> a.state() == MarketConnectorState.STOPPED && b.state() == MarketConnectorState.STOPPED);
        f.awaitNoFixpConnection();
        assertThat(f.marketHasFixpConnection(TopologyAFixture.AGENT2_ID + ".OE")).isFalse();
        assertThat(f.marketHasFixpConnection(TopologyAFixture.AGENT3_ID + ".OE")).isFalse();
        assertThat(maker.state()).as("the FIX agent goes on").isEqualTo(MarketConnectorState.READY);
    }

    private static Order limit(final String instrument, final Side side, final long quantity, final long price) {
        return new Order(instrument, side, OrderType.LIMIT, TimeInForce.DAY, quantity, price, null);
    }

    private TopologyAFixture fixture() {
        return Objects.requireNonNull(fixture, "fixture not started");
    }

    private ExecutionReportEvent awaitReport(final AgentId agent, final ClOrdId id, final ExecType type) {
        Awaitility.await(type + " for " + id.value() + " to " + agent.value())
                .atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                .until(() -> report(agent, id, type) != null);
        return Objects.requireNonNull(report(agent, id, type));
    }

    private @Nullable ExecutionReportEvent report(final AgentId agent, final ClOrdId id, final ExecType type) {
        return reports(agent).stream().filter(r -> r.clOrdId().equals(id) && r.execType() == type)
                .findFirst().orElse(null);
    }

    private OrderCancelRejectEvent awaitCancelReject(final AgentId agent, final ClOrdId id) {
        Awaitility.await("cancel reject of " + id.value()).atMost(WAIT_SECONDS, TimeUnit.SECONDS)
                .until(() -> cancelRejects(agent).stream().anyMatch(r -> r.clOrdId().equals(id)));
        return cancelRejects(agent).stream().filter(r -> r.clOrdId().equals(id)).findFirst().orElseThrow();
    }

    private List<ExecutionReportEvent> fills(final AgentId agent, final ClOrdId id) {
        return reports(agent).stream().filter(r -> r.clOrdId().equals(id))
                .filter(r -> r.execType() == ExecType.TRADE || r.execType() == ExecType.FILL
                        || r.execType() == ExecType.PARTIAL_FILL)
                .toList();
    }

    /** The execution reports given to one agent, but for their delivery time, in the order given. */
    private List<ExecutionReportEvent> reports(final AgentId agent) {
        return of(agent, ExecutionReportEvent.class).stream().map(r -> new ExecutionReportEvent(0L, r.clOrdId(),
                r.origClOrdId(), r.instrument(), r.side(), r.execType(), r.leavesQty(), r.cumQty(), r.lastQty(),
                r.lastPriceTicks(), r.text(), r.previouslyQuoted())).toList();
    }

    private List<OrderCancelRejectEvent> cancelRejects(final AgentId agent) {
        return of(agent, OrderCancelRejectEvent.class);
    }

    private <T extends Event> List<T> of(final AgentId agent, final Class<T> type) {
        return delivered.stream().filter(d -> d.target().equals(agent)).map(Delivered::event)
                .filter(type::isInstance).map(type::cast).toList();
    }

    /** An event and the agent it was given to. */
    private record Delivered(AgentId target, Event event) { }

    /** A fill an agent is waiting for. */
    private record Fill(AgentId agent, ClOrdId id, long price, long quantity) { }
}

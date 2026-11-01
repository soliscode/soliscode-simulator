package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;
import com.soliscode.simulator.agent.api.TradingStatusEvent;
import com.soliscode.simulator.agent.api.TradingStatusEvent.Phase;
import com.soliscode.simulator.agents.core.MarketMakerAgent;
import com.soliscode.simulator.agents.core.OpenOrder;
import com.soliscode.simulator.agents.core.ValueAgent;
import com.soliscode.simulator.app.LocalScenario;
import com.soliscode.simulator.connector.ArtioMarketConnector;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The market's trading phases reach the agents (T-0088, F-003): the
 * market's SecurityStatus (35=f) for an instrument an agent subscribes
 * to arrives as a {@link TradingStatusEvent}, once a change, read by FIX
 * 4.4's meaning; and orders for the opening cross, TimeInForce At the
 * Opening, rest in the call and trade in the cross.
 */
final class TradingPhasesSmokeTest {

    private static final long QUANTITY = 100L;
    private static final long PRICE_TICKS = 50L;
    /// The fixture's second instrument uncrosses at 09:30:00 UTC and opens a second later; the clock starts
    /// 20 seconds before, in the opening call.
    private static final String[] BEFORE_THE_OPEN = {
        "--market.clock.start=2026-01-05T09:29:40Z",
    };
    private static final long OPEN_WITHIN_SECONDS = 60L;
    private static final long STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    @Nullable private TopologyAFixture fixture;

    @AfterEach
    void stop() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    void theAgentsLearnEachPhaseAndTheirOrdersForTheOpeningCrossTradeInIt() {
        final TopologyAFixture f = TopologyAFixture.start(BEFORE_THE_OPEN);
        fixture = f;
        final Recorder buyer = new Recorder(new AgentId(TopologyAFixture.AGENT1_ID));
        final Recorder seller = new Recorder(new AgentId(TopologyAFixture.AGENT2_ID));
        f.register(buyer);
        f.register(seller);
        subscribe(f.connector1());
        subscribe(f.connector2());

        final ClOrdId buy = f.connector1().submit(onTheOpen(Side.BUY));
        final ClOrdId sell = f.connector2().submit(onTheOpen(Side.SELL));
        Awaitility.await("both orders for the cross rest in the call").atMost(15, TimeUnit.SECONDS)
                .pollInterval(20, TimeUnit.MILLISECONDS)
                .until(() -> buyer.reports(buy, ExecType.NEW) == 1 && seller.reports(sell, ExecType.NEW) == 1);
        assertThat(buyer.reports(buy, ExecType.TRADE)).as("nothing matches in the call").isZero();

        Awaitility.await("the instrument opens").atMost(OPEN_WITHIN_SECONDS, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> buyer.phases().contains(Phase.TRADING) && seller.phases().contains(Phase.TRADING));
        Awaitility.await("the orders trade in the cross").atMost(15, TimeUnit.SECONDS)
                .pollInterval(20, TimeUnit.MILLISECONDS)
                .until(() -> buyer.reports(buy, ExecType.TRADE) == 1 && seller.reports(sell, ExecType.TRADE) == 1);

        assertThat(buyer.statuses()).as("each status for the subscribed instrument only")
                .allMatch(s -> s.instrument().equals(TopologyAFixture.SECOND_INSTRUMENT));
        assertThat(buyer.phases()).as("the call, then trading, each once: %s", buyer.statuses())
                .containsExactly(Phase.CALL, Phase.TRADING);
        assertThat(seller.phases()).as("the call, then trading, each once: %s", seller.statuses())
                .containsExactly(Phase.CALL, Phase.TRADING);
        assertThat(f.inboundDecodeFailures()).isZero();
    }

    @Test
    void phaseAwareAgentsFromAScenarioSendTheirOwnOrderForTheOpeningCrossAndItTradesThere() {
        final TopologyAFixture f = TopologyAFixture.start(BEFORE_THE_OPEN);
        fixture = f;
        final LocalScenario scenario = f.assemble("scenarios/trading-phases.yaml");
        final MarketMakerAgent maker = scenario.agent("market_maker", 0, MarketMakerAgent.class);
        final ValueAgent value = scenario.agent("value", 0, ValueAgent.class);
        f.register(maker);
        f.register(value);
        scenario.startObservations();

        // An agent takes an instrument to trade until told otherwise: first, the market says it is in its call.
        Awaitility.await("the agents learn the instrument is in its opening call").atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> value.phase(0) == Phase.CALL && maker.phase(0) == Phase.CALL);

        // In the call: the maker quotes, and the value trader's order for the cross rests, unfilled.
        @Nullable ClOrdId crossOrder = null;
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(OPEN_WITHIN_SECONDS);
        while (value.phase(0) != Phase.TRADING && System.nanoTime() < deadline) {
            f.runPaced(TimeUnit.MILLISECONDS.toNanos(500), STEP_NANOS);
            if (value.phase(0) == Phase.CALL && !value.inClosingCall(0)
                    && value.workingQuantity(0, Side.BUY) > 0L && value.boughtQuantity(0) == 0L
                    && value.openOrderCount() == 1) {
                crossOrder = value.openOrder(0).clOrdId();
            }
        }
        assertThat(value.phase(0)).as("the instrument opened").isEqualTo(Phase.TRADING);
        assertThat(crossOrder).as("the value trader's own order rested in the opening call").isNotNull();
        final ClOrdId restingOrder = crossOrder;

        final FillLedger ledger = f.ledger();
        final String atTheOpen = state(value, maker);
        Awaitility.await("the value trader's order traded in the cross; at the open: " + atTheOpen)
                .atMost(15, TimeUnit.SECONDS).pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> ledger.filled(restingOrder) > 0L);
        Awaitility.await("the books agree with the market")
                .atMost(15, TimeUnit.SECONDS).pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> value.position(0) == ledger.netPosition(value.id())
                        && maker.position(0) == ledger.netPosition(maker.id()));
        assertThat(value.position(0) + maker.position(0)).as("the cross's two sides").isZero();
        assertThat(f.inboundDecodeFailures()).isZero();
    }

    /** What the two agents hold, for a failure's message. */
    private static String state(final ValueAgent value, final MarketMakerAgent maker) {
        final StringBuilder orders = new StringBuilder();
        for (int i = 0; i < value.openOrderCount(); i++) {
            final OpenOrder o = value.openOrder(i);
            orders.append(o.side()).append(' ').append(o.leavesQty()).append('@').append(o.priceTicks()).append(' ');
        }
        return "value phase=" + value.phase(0) + " bought=" + value.boughtQuantity(0) + " orders=[" + orders
                + "] book=" + value.bestBid(0) + "/" + value.bestAsk(0) + " maker phase=" + maker.phase(0)
                + " quotes=" + quote(maker.bidQuote(0)) + "/" + quote(maker.askQuote(0))
                + " position=" + maker.position(0);
    }

    private static String quote(final @Nullable OpenOrder order) {
        return order == null ? "none" : order.leavesQty() + "@" + order.priceTicks();
    }

    private static void subscribe(final ArtioMarketConnector connector) {
        connector.subscribe(new MarketDataSubscriptionRequest(List.of(TopologyAFixture.SECOND_INSTRUMENT), 1,
                /* includeTrades */ true, /* incremental */ false));
    }

    private static Order onTheOpen(final Side side) {
        return new Order(TopologyAFixture.SECOND_INSTRUMENT, side, OrderType.LIMIT, TimeInForce.AT_THE_OPENING,
                QUANTITY, PRICE_TICKS, null);
    }

    /** Records each trading status and execution report it is given. */
    private static final class Recorder extends Agent {

        private final List<TradingStatusEvent> statuses = new CopyOnWriteArrayList<>();
        private final List<ExecutionReportEvent> reports = new CopyOnWriteArrayList<>();

        Recorder(final AgentId idArg) {
            super(idArg);
        }

        @Override
        public void onTradingStatus(final TradingStatusEvent e) {
            statuses.add(e);
        }

        @Override
        public void onExecutionReport(final ExecutionReportEvent e) {
            reports.add(e);
        }

        List<TradingStatusEvent> statuses() {
            return List.copyOf(statuses);
        }

        List<Phase> phases() {
            return statuses.stream().map(TradingStatusEvent::phase).toList();
        }

        long reports(final ClOrdId order, final ExecType type) {
            return reports.stream().filter(r -> r.clOrdId().equals(order) && r.execType() == type).count();
        }
    }
}

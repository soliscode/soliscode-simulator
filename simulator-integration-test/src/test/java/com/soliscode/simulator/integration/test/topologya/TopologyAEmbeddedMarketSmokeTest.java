package com.soliscode.simulator.integration.test.topologya;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ExecType;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataEvent;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agents.core.NoiseAgent;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap;
import com.soliscode.simulator.connector.ArtioMarketConnector;
import com.soliscode.simulator.kernel.AgentKernel;
import com.soliscode.simulator.kernel.DefaultScheduler;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Topology A embedded-market smoke (F-004 / T-0018, tightened in T-0019).
 * First real end-to-end FIX 4.4 round-trip between the simulator and
 * the sibling market — both running inside this JVM — that also
 * exercises the matching engine.
 *
 * <p>Two {@link NoiseAgent}s ({@code SIM_AGENT1}, {@code SIM_AGENT2})
 * each open an OE+MD FIX session pair against the embedded market and
 * submit random-direction LIMIT orders at the same {@code AAPL} price.
 * Random sides plus two firms (so self-match-prevention does not fire)
 * means cross-agent fills are practically guaranteed. The market state
 * is explicitly opened in {@link #startMarketAndConnector()} so the
 * matching engine accepts orders instead of returning
 * {@code REJECTED("Market not open for trading")}.
 *
 * <p>Both agents also subscribe to {@code AAPL} market data on their MD
 * session (T-0020): agent 1 in full-refresh mode (35=W), agent 2 in
 * incremental mode (35=X). The orders the agents rest and match move
 * the book, so each agent must see decoded {@link MarketDataEvent}s.
 *
 * <p>The cancel / cancel-replace smokes (T-0021) instead drive a single
 * {@link ScriptedAmendAgent} that rests a LIMIT buy well below any
 * offer, then cancels or replaces it, and assert on the market's
 * confirmation. Two more have the market reject a cancel and a replace
 * for an order it has never seen.
 *
 * <p>Teardown order (per F-004 R-10): agents {@code requestStop} →
 * connectors {@code disconnect} → market context close → bootstrap
 * close (FixLibrary, FixEngine, MediaDriver).
 */
final class TopologyAEmbeddedMarketSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(TopologyAEmbeddedMarketSmokeTest.class);

    private static final String AGENT1_ID = "SIM_AGENT1";
    private static final String AGENT2_ID = "SIM_AGENT2";
    private static final String MARKET_COMP_ID = "MARKET";
    private static final String INSTRUMENT = "AAPL";
    private static final long ORDER_QTY = 100L;
    /// AAPL `tick-size` is 1 in the fixture YAML, so `limitPriceTicks`
    /// is a raw integer price. Both agents use the same price so their
    /// random-side orders cross.
    private static final long ORDER_PRICE_TICKS = 100L;
    private static final int MD_DEPTH = 5;
    /// Far below ORDER_PRICE_TICKS, and nothing else quotes in the amend
    /// smokes, so a buy at this price rests instead of matching.
    private static final long RESTING_PRICE_TICKS = 50L;
    private static final long REPLACEMENT_QTY = 150L;
    /// FIX 4.4 `CxlRejReason (102) = 1`, unknown order.
    private static final int CXL_REJ_UNKNOWN_ORDER = 1;

    @Nullable private ConfigurableApplicationContext marketContext;
    @Nullable private ArtioConnectorBootstrap bootstrap;
    @Nullable private DefaultScheduler scheduler;
    @Nullable private AgentKernel kernel;
    @Nullable private ForkJoinPool fjp;
    @Nullable private ArtioMarketConnector connector1;
    @Nullable private ArtioMarketConnector connector2;
    @Nullable private NoiseAgent agent1;
    @Nullable private NoiseAgent agent2;
    private final List<Agent> registered = new ArrayList<>();

    @BeforeEach
    void startMarketAndConnector() {
        final int oePort = FreePort.allocate();
        final int mdPort = FreePort.allocate();
        final int dcPort = FreePort.allocate();
        LOG.info("Topology A smoke: OE port={} MD port={} DC port={}", oePort, mdPort, dcPort);

        // application-topology-a.yml lives at the root of this module's
        // test classpath; Spring loads it automatically on top of the
        // market-app jar's own application.yml when the topology-a
        // profile group is active. Port overrides go in via command-
        // line args because profile-YAML properties outrank
        // SpringApplicationBuilder.properties(Map) (DefaultProperties).
        marketContext = new SpringApplicationBuilder(MarketApplication.class)
                .profiles("topology-a")
                .web(WebApplicationType.NONE)
                .run(
                        "--spring.main.banner-mode=off",
                        "--market.order-entry.port=" + oePort,
                        "--market.market-data.port=" + mdPort,
                        "--market.drop-copy.port=" + dcPort);

        // Open the market so submitted orders book / match instead of
        // rejecting with "Market not open for trading".
        marketContext.getBean(MarketStateManager.class).open();

        Awaitility.await("market OE port bind")
                .atMost(20, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> portIsOpen("127.0.0.1", oePort));
        Awaitility.await("market MD port bind")
                .atMost(20, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> portIsOpen("127.0.0.1", mdPort));

        bootstrap = new ArtioConnectorBootstrap(ArtioConnectorBootstrap.BootstrapConfig.defaults());

        scheduler = new DefaultScheduler();
        fjp = new ForkJoinPool(2);
        kernel = new AgentKernel(scheduler, fjp);

        connector1 = openConnector(bootstrap, kernel, AGENT1_ID, oePort, mdPort);
        connector2 = openConnector(bootstrap, kernel, AGENT2_ID, oePort, mdPort);
    }

    /** Registers the two crossing, market-data-subscribed noise agents. */
    private void registerNoiseAgents() {
        agent1 = new NoiseAgent(
                new AgentId(AGENT1_ID), connector1,
                new Random(42L),
                /* arrivalRateHz */ 20.0,
                /* stopAfterWakeups */ 50L,
                INSTRUMENT, ORDER_QTY, ORDER_PRICE_TICKS,
                new MarketDataSubscriptionRequest(
                        List.of(INSTRUMENT), MD_DEPTH, /* includeTrades */ true, /* incremental */ false));
        agent2 = new NoiseAgent(
                new AgentId(AGENT2_ID), connector2,
                new Random(99L),
                20.0,
                50L,
                INSTRUMENT, ORDER_QTY, ORDER_PRICE_TICKS,
                new MarketDataSubscriptionRequest(
                        List.of(INSTRUMENT), MD_DEPTH, /* includeTrades */ true, /* incremental */ true));
        register(agent1);
        register(agent2);
    }

    @Test
    void crossingAgentsProduceAtLeastOneTrade() {
        registerNoiseAgents();
        // Drive simulated time forward — the scheduler dispatches each
        // wakeup synchronously. 2 s × 20 Hz × 2 agents → ~80 outbound
        // orders; random sides on the same instrument+price produce
        // cross-agent matches via the open AAPL book.
        scheduler.runUntil(2_000_000_000L);

        final NoiseAgent a1 = agent1;
        final NoiseAgent a2 = agent2;
        assertThat(a1).as("agent1 registered").isNotNull();
        assertThat(a2).as("agent2 registered").isNotNull();

        Awaitility.await("agents submitted at least one order each")
                .atMost(10, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> a1.submittedOrders() >= 1L && a2.submittedOrders() >= 1L);

        // The strict tightening — at least one ExecType.TRADE landed on
        // one of the two agents, which can only happen if the matching
        // engine matched orders end-to-end.
        Awaitility.await("at least one ExecType.TRADE delivered")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> a1.receivedTrades() + a2.receivedTrades() >= 1L);

        assertThat(a1.submittedOrders()).as("agent1 submitted orders").isPositive();
        assertThat(a2.submittedOrders()).as("agent2 submitted orders").isPositive();
        assertThat(a1.receivedReports() + a2.receivedReports())
                .as("total execution reports").isPositive();
        assertThat(a1.receivedTrades() + a2.receivedTrades())
                .as("cross-agent trades").isPositive();
    }

    @Test
    void subscribedAgentsReceiveDecodedMarketData() {
        registerNoiseAgents();
        scheduler.runUntil(2_000_000_000L);

        final NoiseAgent a1 = agent1;
        final NoiseAgent a2 = agent2;
        assertThat(a1).as("agent1 registered").isNotNull();
        assertThat(a2).as("agent2 registered").isNotNull();

        Awaitility.await("full-refresh subscriber received market data")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> a1.receivedMarketData() >= 1L);
        Awaitility.await("incremental subscriber received market data")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> a2.receivedMarketData() >= 1L);

        assertMarketDataForInstrument(a1.lastMarketData());
        assertMarketDataForInstrument(a2.lastMarketData());
        LOG.info("Topology A smoke: market data events agent1={} agent2={}",
                a1.receivedMarketData(), a2.receivedMarketData());
    }

    private static void assertMarketDataForInstrument(final @Nullable MarketDataEvent event) {
        assertThat(event).as("last market data event").isNotNull();
        assertThat(event.instrument()).isEqualTo(INSTRUMENT);
        // Every order in this test is priced at ORDER_PRICE_TICKS, so any
        // level or trade the market reports must carry that price.
        assertThat(event.bids()).allSatisfy(l -> assertThat(l.priceTicks()).isEqualTo(ORDER_PRICE_TICKS));
        assertThat(event.asks()).allSatisfy(l -> assertThat(l.priceTicks()).isEqualTo(ORDER_PRICE_TICKS));
        assertThat(event.lastTradePriceTicks()).isIn(0L, ORDER_PRICE_TICKS);
    }

    @Test
    void restingOrderIsCancelled() {
        final ScriptedAmendAgent agent = registerAmendAgent(ScriptedAmendAgent.Script.CANCEL);

        final ExecutionReportEvent cancelled = awaitReport(agent, ExecType.CANCELED);

        assertThat(cancelled.clOrdId()).as("cancel request id").isEqualTo(agent.amendId());
        assertThat(cancelled.origClOrdId()).as("cancelled order id").isEqualTo(agent.restingId());
        assertThat(cancelled.instrument()).isEqualTo(INSTRUMENT);
        assertThat(cancelled.leavesQty()).isZero();
        assertThat(cancelled.cumQty()).isZero();
        assertThat(agent.cancelRejects()).isEmpty();
    }

    @Test
    void restingOrderQuantityIsReplaced() {
        final ScriptedAmendAgent agent = registerAmendAgent(ScriptedAmendAgent.Script.REPLACE_QUANTITY);

        final ExecutionReportEvent replaced = awaitReport(agent, ExecType.REPLACED);

        assertThat(replaced.clOrdId()).as("replacement order id").isEqualTo(agent.amendId());
        assertThat(replaced.origClOrdId()).as("replaced order id").isEqualTo(agent.restingId());
        assertThat(replaced.instrument()).isEqualTo(INSTRUMENT);
        assertThat(replaced.leavesQty()).as("restated quantity").isEqualTo(REPLACEMENT_QTY);
        assertThat(replaced.cumQty()).isZero();
        assertThat(agent.cancelRejects()).isEmpty();
    }

    @Test
    void cancelOfUnknownOrderIsRejected() {
        final ScriptedAmendAgent agent = registerAmendAgent(ScriptedAmendAgent.Script.CANCEL_UNKNOWN_ORDER);

        final OrderCancelRejectEvent reject = awaitCancelReject(agent);

        assertThat(reject.clOrdId()).as("rejected request id").isEqualTo(agent.amendId());
        assertThat(reject.origClOrdId()).isEqualTo(ScriptedAmendAgent.UNKNOWN_ORDER);
        assertThat(reject.responseTo()).isEqualTo(OrderCancelRejectEvent.ResponseTo.CANCEL);
        assertThat(reject.rejectReason()).as("CxlRejReason: unknown order").isEqualTo(CXL_REJ_UNKNOWN_ORDER);
        assertThat(reject.text()).isNotBlank();
        assertThat(agent.reports()).isEmpty();
    }

    @Test
    void replaceOfUnknownOrderIsRejectedAsAReplace() {
        final ScriptedAmendAgent agent = registerAmendAgent(ScriptedAmendAgent.Script.REPLACE_UNKNOWN_ORDER);

        final OrderCancelRejectEvent reject = awaitCancelReject(agent);

        // The connector reports what the market sent: the request kind comes
        // from CxlRejResponseTo on the wire, not from connector bookkeeping.
        assertThat(reject.clOrdId()).as("rejected request id").isEqualTo(agent.amendId());
        assertThat(reject.origClOrdId()).isEqualTo(ScriptedAmendAgent.UNKNOWN_ORDER);
        assertThat(reject.responseTo()).isEqualTo(OrderCancelRejectEvent.ResponseTo.REPLACE);
        assertThat(reject.rejectReason()).as("CxlRejReason: unknown order").isEqualTo(CXL_REJ_UNKNOWN_ORDER);
        assertThat(agent.reports()).isEmpty();
    }

    @AfterEach
    void teardown() {
        // Per F-004 R-10: agents → connectors → market context → bootstrap.
        for (final Agent agent : registered) {
            stopAgent(agent.id());
        }
        disconnectQuietly(connector1);
        disconnectQuietly(connector2);
        if (marketContext != null) {
            try {
                marketContext.close();
            } catch (final RuntimeException e) {
                LOG.warn("market context close threw during teardown", e);
            }
        }
        if (bootstrap != null) {
            try {
                bootstrap.close();
            } catch (final RuntimeException e) {
                LOG.warn("bootstrap close threw during teardown", e);
            }
        }
        if (fjp != null) {
            fjp.shutdownNow();
        }
    }

    // ---- helpers ---------------------------------------------------------

    private void register(final Agent agent) {
        kernel.register(agent);
        registered.add(agent);
    }

    private ScriptedAmendAgent registerAmendAgent(final ScriptedAmendAgent.Script script) {
        final ScriptedAmendAgent agent = new ScriptedAmendAgent(
                new AgentId(AGENT1_ID), connector1, script,
                INSTRUMENT, ORDER_QTY, REPLACEMENT_QTY, RESTING_PRICE_TICKS);
        register(agent);
        return agent;
    }

    private static ExecutionReportEvent awaitReport(final ScriptedAmendAgent agent, final ExecType type) {
        Awaitility.await(type + " report delivered")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> firstReport(agent, type).isPresent());
        return firstReport(agent, type).orElseThrow();
    }

    private static OrderCancelRejectEvent awaitCancelReject(final ScriptedAmendAgent agent) {
        Awaitility.await("cancel reject delivered")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> !agent.cancelRejects().isEmpty());
        return agent.cancelRejects().get(0);
    }

    private static Optional<ExecutionReportEvent> firstReport(final ScriptedAmendAgent agent,
                                                              final ExecType type) {
        return agent.reports().stream().filter(r -> r.execType() == type).findFirst();
    }

    private static ArtioMarketConnector openConnector(final ArtioConnectorBootstrap b,
                                                      final AgentKernel kernelArg,
                                                      final String agentId,
                                                      final int oePort,
                                                      final int mdPort) {
        // AgentKernel implements both KernelHandle (for inbound timestamps)
        // and MailboxSink (for enqueueing inbound events into the agent's
        // mailbox), so it's passed twice.
        final ArtioMarketConnector c = b.createSplitConnector(
                new AgentId(agentId), kernelArg, kernelArg,
                new ArtioConnectorBootstrap.SessionEndpoint("127.0.0.1", oePort, MARKET_COMP_ID),
                new ArtioConnectorBootstrap.SessionEndpoint("127.0.0.1", mdPort, MARKET_COMP_ID));
        Awaitility.await("connector READY for " + agentId)
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> c.state() == MarketConnectorState.READY);
        return c;
    }

    private void stopAgent(final AgentId id) {
        try {
            if (kernel != null) {
                kernel.requestStop(id, "test-end");
            }
        } catch (final RuntimeException e) {
            LOG.warn("requestStop threw during teardown for {}", id, e);
        }
    }

    private static void disconnectQuietly(final @Nullable ArtioMarketConnector c) {
        if (c == null) {
            return;
        }
        try {
            c.disconnect();
        } catch (final RuntimeException e) {
            LOG.warn("connector.disconnect threw during teardown", e);
        }
    }

    private static boolean portIsOpen(final String host, final int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), 200);
            return true;
        } catch (final IOException ignored) {
            return false;
        }
    }
}

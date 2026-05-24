package com.soliscode.simulator.integration.test.topologya;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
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
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agents.core.NoiseAgent;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap;
import com.soliscode.simulator.connector.ArtioMarketConnector;
import com.soliscode.simulator.kernel.AgentKernel;
import com.soliscode.simulator.kernel.DefaultScheduler;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Topology A embedded-market smoke (F-004 / T-0018). First real
 * end-to-end FIX 4.4 round-trip between the simulator and the sibling
 * market — both running inside this JVM.
 *
 * <p>Steps:
 * <ol>
 *   <li>Allocate free TCP ports for the market's order-entry,
 *       market-data, and drop-copy acceptors.</li>
 *   <li>Start the market application via Spring with the
 *       {@code topology-a} profile.</li>
 *   <li>Boot the simulator's {@link ArtioConnectorBootstrap}; build a
 *       {@link ArtioMarketConnector} for one {@link NoiseAgent} that
 *       opens an OE+MD session pair over loopback.</li>
 *   <li>Run the kernel briefly; assert that at least one
 *       {@link com.soliscode.simulator.agent.api.ExecutionReportEvent}
 *       was delivered to the agent's mailbox.</li>
 * </ol>
 *
 * <p>Teardown order (per F-004 R-10): agent {@code requestStop} →
 * connector {@code disconnect} → market context close → bootstrap
 * close (FixLibrary, FixEngine, MediaDriver).
 */
final class TopologyAEmbeddedMarketSmokeTest {

    private static final Logger LOG = LoggerFactory.getLogger(TopologyAEmbeddedMarketSmokeTest.class);

    private static final String AGENT_ID = "SIM_AGENT1";
    private static final String MARKET_COMP_ID = "MARKET";
    private static final String INSTRUMENT = "AAPL";
    private static final long ORDER_QTY = 100L;
    /// AAPL `tick-size` is 1 in the fixture YAML, so `limitPriceTicks`
    /// is a raw integer price. 100 chosen to land mid-book; the
    /// matching engine accepts it whether or not it crosses.
    private static final long ORDER_PRICE_TICKS = 100L;

    @Nullable private ConfigurableApplicationContext marketContext;
    @Nullable private ArtioConnectorBootstrap bootstrap;
    @Nullable private DefaultScheduler scheduler;
    @Nullable private AgentKernel kernel;
    @Nullable private ForkJoinPool fjp;
    @Nullable private ArtioMarketConnector connector;
    @Nullable private NoiseAgent agent;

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

        final AgentId agentId = new AgentId(AGENT_ID);
        connector = bootstrap.createSplitConnector(
                agentId, kernel, kernel,
                new ArtioConnectorBootstrap.SessionEndpoint("127.0.0.1", oePort, MARKET_COMP_ID),
                new ArtioConnectorBootstrap.SessionEndpoint("127.0.0.1", mdPort, MARKET_COMP_ID));

        Awaitility.await("connector READY")
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> connector != null && connector.state() == MarketConnectorState.READY);

        agent = new NoiseAgent(
                agentId, connector,
                new Random(42L),
                /* arrivalRateHz */ 20.0,
                /* stopAfterWakeups */ 50L,
                INSTRUMENT, ORDER_QTY, ORDER_PRICE_TICKS);
        kernel.register(agent);
    }

    @Test
    void noiseAgentRoundTripsAtLeastOneExecutionReport() {
        // Drive simulated time forward — the scheduler's `runUntil`
        // dispatches each wakeup synchronously. We run for 2 s of
        // simulated time which, at the 20 Hz Poisson rate, yields ~40
        // wakeups; each surviving READY wakeup submits one NewOrderSingle.
        scheduler.runUntil(2_000_000_000L);

        final NoiseAgent a = agent;
        assertThat(a).as("agent registered").isNotNull();

        Awaitility.await("agent submitted at least one order")
                .atMost(10, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> a.submittedOrders() >= 1L);

        Awaitility.await("agent received at least one ExecutionReport")
                .atMost(10, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(() -> a.receivedReports() >= 1L);

        assertThat(a.submittedOrders())
                .as("submitted orders").isPositive();
        assertThat(a.receivedReports())
                .as("received execution reports").isPositive();
    }

    @AfterEach
    void teardown() {
        // Per F-004 R-10: agent → connector → market context → bootstrap.
        if (agent != null && kernel != null) {
            try {
                kernel.requestStop(agent.id(), "test-end");
            } catch (final RuntimeException e) {
                LOG.warn("requestStop threw during teardown", e);
            }
        }
        if (connector != null) {
            try {
                connector.disconnect();
            } catch (final RuntimeException e) {
                LOG.warn("connector.disconnect threw during teardown", e);
            }
        }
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

    private static boolean portIsOpen(final String host, final int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), 200);
            return true;
        } catch (final IOException ignored) {
            return false;
        }
    }
}

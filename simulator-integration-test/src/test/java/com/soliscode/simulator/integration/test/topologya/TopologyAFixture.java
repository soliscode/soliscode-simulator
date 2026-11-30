/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.config.MdArtioSessions;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.fixp.FixpAcceptor;
import com.soliscode.market.session.fixp.FixpSession;
import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.app.LocalScenario;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.config.ScenarioLoader;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap;
import com.soliscode.simulator.connector.ArtioMarketConnector;
import com.soliscode.simulator.connector.FixpCounters;
import com.soliscode.simulator.connector.FixpSettings;
import com.soliscode.simulator.connector.PriceGrid;
import com.soliscode.simulator.connector.TradingStatusRequests;
import com.soliscode.simulator.connector.VenueClock;
import com.soliscode.simulator.connector.WireProtocol;
import com.soliscode.simulator.controller.SimulationClock;
import com.soliscode.simulator.kernel.AgentKernel;
import com.soliscode.simulator.kernel.DefaultScheduler;
import com.soliscode.simulator.kernel.WallClockPacer;

/**
 * Topology A test fixture: the sibling market booted inside this JVM,
 * opened for trading, plus the simulator's Artio runtime, agent kernel,
 * and one {@code READY} split-mode connector for each of the two
 * simulator agents the fixture YAML registers.
 *
 * <p>Tests register the agents they need through {@link #register}.
 * {@link #close} tears down in the order F-004 R-10 requires: agents
 * {@code requestStop} → connectors {@code disconnect} → market context
 * close → bootstrap close (FixLibrary, FixEngine, MediaDriver).
 */
final class TopologyAFixture implements AutoCloseable {

    static final String AGENT1_ID = "SIM_AGENT1";
    static final String AGENT2_ID = "SIM_AGENT2";
    static final String AGENT3_ID = "SIM_AGENT3";
    static final String INSTRUMENT = "AAPL";
    /** The fixture YAML's second instrument, for tests that trade more than one. */
    static final String SECOND_INSTRUMENT = "MSFT";
    /** Id of the firm that owns {@code SIM_AGENT1}'s order-entry session in the fixture YAML. */
    static final int AGENT1_FIRM_ID = 10;
    /** The fixture YAML's instrument on a tick of 0.05. */
    static final String NICKEL_INSTRUMENT = "NICKEL";
    /** The fixture YAML's instrument on a tick of 1/256. */
    static final String BOND_INSTRUMENT = "BOND";
    /** The fixture YAML's security traded by RFQ alone, on a tick of 1/256 (T-0087). */
    static final String RFQ_INSTRUMENT = "UST10Y";
    /** Two more securities traded by RFQ alone, for lists (T-0119). */
    static final String RFQ_SECOND_INSTRUMENT = "UST2Y";
    static final String RFQ_THIRD_INSTRUMENT = "UST30Y";
    /**
     * Each instrument's tick, as the fixture YAML gives the market, by which the fixture's connectors
     * send and read prices as decimals (T-0086), unless a test's bootstrap configuration gives its own.
     */
    static final PriceGrid PRICES = PriceGrid.of(Map.of(
            INSTRUMENT, new BigDecimal("0.01"),
            SECOND_INSTRUMENT, new BigDecimal("0.01"),
            NICKEL_INSTRUMENT, new BigDecimal("0.05"),
            BOND_INSTRUMENT, new BigDecimal("0.00390625"),
            RFQ_INSTRUMENT, new BigDecimal("0.00390625"),
            RFQ_SECOND_INSTRUMENT, new BigDecimal("0.00390625"),
            RFQ_THIRD_INSTRUMENT, new BigDecimal("0.00390625")));

    /// The agents whose order entry is FIXP under the profile topology-a-fixp (`application-topology-a-fixp.yml`).
    static final Set<String> FIXP_AGENTS = Set.of(AGENT2_ID, AGENT3_ID);
    /// The application schema the market's binary order entry speaks.
    static final String FIXP_APPLICATION = "oe-sbe-v1";

    private static final Logger LOG = LoggerFactory.getLogger(TopologyAFixture.class);
    /// What the embedded market's clock reads when the market starts: a Monday, mid-session
    /// in UTC and hours from every boundary of the market's default trading schedule. The same
    /// moment the market's own `VenueTestClock` uses.
    private static final String MARKET_CLOCK_START = "2026-01-05T12:00:00Z";
    private static final String CLOCK_START_ARG = "--market.clock.start=";
    private static final String MARKET_COMP_ID = "MARKET";
    private static final long LOGOUT_WAIT_NANOS = 6_000_000_000L;
    private static final String LOOPBACK = "127.0.0.1";
    /// The file the market writes once it takes logons (`market.readiness-file`, release 1.0.4).
    private static final String READY_FILE = "market.ready";
    /// The profile laid over `topology-a` that turns binary order entry on (T-0138).
    private static final String FIXP_PROFILE = "topology-a-fixp";

    private final ConfigurableApplicationContext marketContext;
    private final ArtioConnectorBootstrap bootstrap;
    private final DefaultScheduler scheduler;
    private final ForkJoinPool fjp;
    private final AgentKernel kernel;
    private final int oePort;
    private final int mdPort;
    /** The market's binary order-entry port, or 0 when binary order entry is off. */
    private final int fixpPort;
    /** The agents whose order-entry session the fixture opens on FIXP (T-0138). */
    private final Set<String> fixpAgents;
    /** The market's clock against this machine's: its start setting at the moment it started. */
    private final VenueClock marketClock;
    private final Path venueDirectory;
    @Nullable private ArtioMarketConnector connector1;
    @Nullable private ArtioMarketConnector connector2;
    @Nullable private ArtioMarketConnector connector3;
    /** Agents 4 and up, by number: the RFQ tests' sessions in application-topology-a.yml (T-0087). */
    private final Map<Integer, ArtioMarketConnector> more = new TreeMap<>();
    private final FillLedger ledger;
    /** What connectors and observations deliver to: the ledger, or something a test put in front of it. */
    private volatile MailboxSink front;
    private final List<Agent> registered = new ArrayList<>();
    /** The market-data protocol of each agent the fixture opens a connector for, if not FIX 4.4 (T-0136). */
    private final Map<String, WireProtocol> marketDataProtocols = new HashMap<>();

    private TopologyAFixture(final ConfigurableApplicationContext marketContextArg,
                             final ArtioConnectorBootstrap bootstrapArg,
                             final int oePortArg,
                             final int mdPortArg,
                             final int fixpPortArg,
                             final Set<String> fixpAgentsArg,
                             final VenueClock marketClockArg,
                             final Path venueDirectoryArg) {
        this.marketContext = marketContextArg;
        this.bootstrap = bootstrapArg;
        this.scheduler = new DefaultScheduler();
        this.fjp = new ForkJoinPool(2);
        this.kernel = new AgentKernel(scheduler, fjp);
        this.ledger = new FillLedger(kernel);
        this.front = ledger;
        this.oePort = oePortArg;
        this.mdPort = mdPortArg;
        this.fixpPort = fixpPortArg;
        this.fixpAgents = Set.copyOf(fixpAgentsArg);
        this.marketClock = marketClockArg;
        this.venueDirectory = venueDirectoryArg;
    }

    /**
     * Boot the market on free ports, open it, and bring both connectors
     * to {@code READY}.
     *
     * @param extraMarketArgs additional Spring command-line arguments
     *                        for the market, e.g. logging levels
     */
    static TopologyAFixture start(final String... extraMarketArgs) {
        return start(ArtioConnectorBootstrap.BootstrapConfig.defaults(), extraMarketArgs);
    }

    /**
     * As {@link #start(String...)}, with an explicit Artio bootstrap
     * configuration, e.g. a faster reconnect policy.
     */
    static TopologyAFixture start(final ArtioConnectorBootstrap.BootstrapConfig bootstrapConfig,
                                  final String... extraMarketArgs) {
        final TopologyAFixture fixture = startWithoutConnectors(bootstrapConfig, extraMarketArgs);
        try {
            fixture.connector1();
            fixture.connector2();
            return fixture;
        } catch (final RuntimeException e) {
            fixture.close();
            throw e;
        }
    }

    /**
     * Boot and open the market and create the Artio bootstrap, but log
     * no agent on. A connector is opened the first time it is asked
     * for, so a test can act in the instant after its logon completes.
     */
    static TopologyAFixture startWithoutConnectors(final ArtioConnectorBootstrap.BootstrapConfig bootstrapConfig,
                                                   final String... extraMarketArgs) {
        return startWithoutConnectors(bootstrapConfig, false, extraMarketArgs);
    }

    /**
     * As {@link #start(ArtioConnectorBootstrap.BootstrapConfig, String...)}, with binary order entry on
     * (T-0138): the market also takes FIXP 1.1 on a port of its own, and {@code SIM_AGENT2.OE} and {@code
     * SIM_AGENT3.OE} are FIXP sessions ({@link #FIXP_AGENTS}), which the fixture's connectors for those
     * agents open there. Requests for trading status go on the market-data sessions, as a FIXP session
     * cannot carry them, unless the configuration says none.
     */
    static TopologyAFixture startFixp(final ArtioConnectorBootstrap.BootstrapConfig bootstrapConfig,
                                      final String... extraMarketArgs) {
        final TopologyAFixture fixture = startFixpWithoutConnectors(bootstrapConfig, extraMarketArgs);
        try {
            fixture.connector1();
            fixture.connector2();
            return fixture;
        } catch (final RuntimeException e) {
            fixture.close();
            throw e;
        }
    }

    /** As {@link #startFixp}, opening no connector until one is asked for. */
    static TopologyAFixture startFixpWithoutConnectors(final ArtioConnectorBootstrap.BootstrapConfig bootstrapConfig,
                                                       final String... extraMarketArgs) {
        return startWithoutConnectors(bootstrapConfig.tradingStatusRequests() == TradingStatusRequests.ORDER_ENTRY
                ? bootstrapConfig.withTradingStatusRequests(TradingStatusRequests.MARKET_DATA) : bootstrapConfig,
                true, extraMarketArgs);
    }

    private static TopologyAFixture startWithoutConnectors(
            final ArtioConnectorBootstrap.BootstrapConfig bootstrapConfig, final boolean fixp,
            final String... extraMarketArgs) {

        // application-topology-a.yml lives at the root of this module's
        // test classpath; Spring loads it automatically on top of the
        // market-app jar's own application.yml when the topology-a
        // profile group is active. Port overrides go in via command-
        // line args because profile-YAML properties outrank
        // SpringApplicationBuilder.properties(Map) (DefaultProperties).
        final Path venue = createVenueDirectory();
        final Instant anchor = Instant.now();
        final ConfigurableApplicationContext market;
        try {
            market = new SpringApplicationBuilder(MarketApplication.class)
                    .profiles(fixp ? new String[] {"topology-a", FIXP_PROFILE} : new String[] {"topology-a"})
                    .web(WebApplicationType.NONE)
                    .run(marketArgs(venue, anchor, extraMarketArgs));
        } catch (final RuntimeException e) {
            deleteQuietly(venue);
            throw e;
        }

        final Map<String, String> ready;
        try {
            // Open the market so submitted orders book / match instead of
            // rejecting with "Market not open for trading".
            market.getBean(MarketStateManager.class).open();
            ready = awaitReady(venue.resolve(READY_FILE));
        } catch (final RuntimeException e) {
            closeQuietly("market context", market::close);
            deleteQuietly(venue);
            throw e;
        }

        final int oePort = Integer.parseInt(ready.get("order-entry-port"));
        final int mdPort = Integer.parseInt(ready.get("market-data-port"));
        // Given only when binary order entry is on: with the FIXP profile, or a test's own configuration.
        final String fixpPortText = ready.get("fixp-port");
        final int fixpPort = fixpPortText == null ? 0 : Integer.parseInt(fixpPortText);
        LOG.info("Topology A fixture: OE port={} MD port={} DC port={} FIXP port={}", oePort, mdPort,
                ready.get("drop-copy-port"), fixpPort);
        final ArtioConnectorBootstrap.BootstrapConfig priced =
                bootstrapConfig.prices().size() == 0 ? bootstrapConfig.withPrices(PRICES) : bootstrapConfig;
        // The connectors stamp their messages in the market's time, as up's do (F-010): its clock started at its
        // start setting at the anchor and runs at real speed. A request's ExpireTime is read on it (T-0129).
        final VenueClock marketClock = new VenueClock(anchor, clockStart(extraMarketArgs), 1.0);
        final ArtioConnectorBootstrap bootstrap = new ArtioConnectorBootstrap(
                priced.venueClock().equals(VenueClock.MACHINE) ? priced.withVenueClock(marketClock) : priced);
        try {
            return new TopologyAFixture(market, bootstrap, oePort, mdPort, fixpPort,
                    fixp ? FIXP_AGENTS : Set.of(), marketClock, venue);
        } catch (final RuntimeException e) {
            closeQuietly("bootstrap", bootstrap::close);
            closeQuietly("market context", market::close);
            deleteQuietly(venue);
            throw e;
        }
    }

    /**
     * The command-line arguments for the market. Its working files, its
     * readiness file, its end-of-day output, and its drop-copy store go
     * under {@code venue},
     * which the fixture removes when it closes (releases 1.0.4, 1.0.7).
     */
    private static String[] marketArgs(final Path venue, final Instant anchor, final String... extra) {
        final List<String> args = new ArrayList<>(List.of(
                "--spring.main.banner-mode=off",
                // Port 0: the market binds free ports and gives them in its readiness file. A port found free
                // beforehand can be taken before the market binds it, as one was under load (T-0077).
                "--market.order-entry.port=0",
                "--market.market-data.port=0",
                "--market.drop-copy.port=0",
                "--market.readiness-file=" + venue.resolve(READY_FILE),
                "--market.work-dir=" + venue.resolve("work"),
                "--market.eod.output-dir=" + venue.resolve("eod"),
                "--market.drop-copy.store-path=" + venue.resolve("drop-copy"),
                // The market acts by the time of day: started outside its trading hours it closes
                // every instrument and runs the end of day, and every order is refused. So it is
                // given a clock that reads a fixed moment inside a trading day when it starts and
                // runs at real speed from there, as the market's own system tests are.
                "--market.clock.anchor=" + anchor));
        // A test may start the clock elsewhere: given twice, Spring would join the two values.
        if (Stream.of(extra).noneMatch(arg -> arg.startsWith(CLOCK_START_ARG))) {
            args.add(CLOCK_START_ARG + MARKET_CLOCK_START);
        }
        args.addAll(List.of(extra));
        return args.toArray(String[]::new);
    }

    /** What the market's clock reads at its anchor: a test's own start, or the fixture's. */
    private static Instant clockStart(final String... extra) {
        return Instant.parse(Stream.of(extra).filter(arg -> arg.startsWith(CLOCK_START_ARG))
                .map(arg -> arg.substring(CLOCK_START_ARG.length())).reduce((_, b) -> b).orElse(MARKET_CLOCK_START));
    }

    DefaultScheduler scheduler() {
        return scheduler;
    }

    /** The controller's clock in a single process: the kernel's scheduler. */
    SimulationClock clock() {
        return new SimulationClock() {
            @Override
            public long currentTime() {
                return scheduler.currentTime();
            }

            @Override
            public void scheduleAt(final long whenNanos, final Runnable task) {
                scheduler.scheduleAt(whenNanos, task);
            }
        };
    }

    /** Agent 1's connector, opened and brought to {@code READY} on first use. */
    ArtioMarketConnector connector1() {
        ArtioMarketConnector c = connector1;
        if (c == null) {
            c = openConnector(AGENT1_ID);
            connector1 = c;
        }
        return c;
    }

    /** Agent 2's connector, opened and brought to {@code READY} on first use. */
    ArtioMarketConnector connector2() {
        ArtioMarketConnector c = connector2;
        if (c == null) {
            c = openConnector(AGENT2_ID);
            connector2 = c;
        }
        return c;
    }

    /** Agent 3's connector, opened and brought to {@code READY} on first use. */
    ArtioMarketConnector connector3() {
        ArtioMarketConnector c = connector3;
        if (c == null) {
            c = openConnector(AGENT3_ID);
            connector3 = c;
        }
        return c;
    }

    /**
     * Agent {@code n}'s connector, {@code SIM_AGENTn}, opened and brought to
     * {@code READY} on first use. Agents 1 to 3 are the fixture YAML's;
     * the three beyond are there for the RFQ tests (T-0087).
     */
    ArtioMarketConnector connector(final int n) {
        return switch (n) {
            case 1 -> connector1();
            case 2 -> connector2();
            case 3 -> connector3();
            default -> more.computeIfAbsent(n, k -> openConnector("SIM_AGENT" + k));
        };
    }

    /**
     * Load a scenario from this module's test resources and assemble it
     * on the fixture: its fundamental engine on the fixture's clock and
     * mailboxes, and its agents on the fixture's connectors. The first
     * agent in the file gets {@code SIM_AGENT1}'s connector, the second
     * {@code SIM_AGENT2}'s, the third {@code SIM_AGENT3}'s, and so on; the
     * fixture market knows six, three of them for the RFQ tests (T-0087).
     * Nothing is registered or started.
     *
     * @param resource classpath name of the scenario file, e.g.
     *                 {@code scenarios/price-discovery.yaml}
     */
    LocalScenario assemble(final String resource) {
        return assemble(resource, (_, connector) -> connector);
    }

    /**
     * As {@link #assemble(String)}, with each agent's connector passed
     * through {@code wrap} first, as a run wraps it to record what the
     * agent sends (#116).
     */
    LocalScenario assemble(final String resource,
                           final BiFunction<Scenario.PopulationSpec, MarketConnector, MarketConnector> wrap) {
        final String yaml;
        try (InputStream in = TopologyAFixture.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalArgumentException("no scenario resource " + resource);
            }
            yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        final Scenario scenario = ScenarioLoader.parse(resource, yaml);
        // Each agent's party id is its firm's in the fixture: SIM_AGENTn's firm is 9 + n (T-0122).
        final List<@Nullable String> parties = new ArrayList<>();
        for (final Scenario.PopulationSpec population : scenario.populations()) {
            for (int index = 0; index < population.count(); index++) {
                parties.add(Integer.toString(firmOf(parties.size() + 1)));
            }
        }
        final int[] next = {0};
        return LocalScenario.assemble(scenario, clock(), front,
                (population, _) -> wrap.apply(population, connector(++next[0])), parties);
    }

    /** The id of the firm that owns {@code SIM_AGENTn}'s order-entry session in the fixture YAML. */
    static int firmOf(final int n) {
        return AGENT1_FIRM_ID + n - 1;
    }

    /**
     * Put a sink in front of the ledger, such as a market tape, so that it
     * sees every event connectors and observations deliver from now on.
     * Call it before the first connector opens and before {@link #assemble}.
     */
    void tap(final UnaryOperator<MailboxSink> wrap) {
        front = wrap.apply(ledger);
    }

    /** Every fill the market has reported to any agent, totalled independently of the agents. */
    FillLedger ledger() {
        return ledger;
    }

    /**
     * Run simulated time forward in step with the wall clock, as a
     * real run does ({@link WallClockPacer}).
     *
     * @param durationNanos simulated time to cover, from the scheduler's current time
     * @param stepNanos     simulated time per step
     */
    void runPaced(final long durationNanos, final long stepNanos) {
        runPaced(durationNanos, stepNanos, () -> false);
    }

    /**
     * As {@link #runPaced(long, long)}, ending early once {@code stop} says so,
     * as a test that drives the run from another thread does (T-0131).
     */
    void runPaced(final long durationNanos, final long stepNanos, final BooleanSupplier stop) {
        new WallClockPacer(scheduler, stepNanos).run(durationNanos, stop);
    }

    /** The port the market accepts order-entry sessions on. */
    int orderEntryPort() {
        return oePort;
    }

    /** The port the market accepts market-data sessions on. */
    int marketDataPort() {
        return mdPort;
    }

    /** The market's binary order-entry port, from its readiness file; 0 when binary order entry is off. */
    int fixpPort() {
        return fixpPort;
    }

    /**
     * The market's clock against this machine's, as the fixture's connectors stamp their messages: what
     * another bootstrap on this market gives its connectors, so that a FIXP session's {@code Negotiate}
     * and {@code Establish} fall within the market's window (T-0138).
     */
    VenueClock marketClock() {
        return marketClock;
    }

    /** The bootstrap's counters of its FIXP sessions (T-0138). */
    FixpCounters fixpCounters() {
        return bootstrap.fixpCounters();
    }

    /** How many binary order-entry connections the market holds open, without disturbing them. */
    int marketFixpConnections() {
        return marketContext.getBean(FixpAcceptor.class).connectionCount();
    }

    /**
     * Whether the market's FIXP session of the given client has a connection
     * attached, negotiated or established on it.
     *
     * @param clientCompId the session's name, e.g. {@code SIM_AGENT2.OE}
     */
    boolean marketHasFixpConnection(final String clientCompId) {
        final FixpSession session = marketContext.getBean(FixpAcceptor.class).session(clientCompId);
        return session != null && session.isConnected();
    }

    /**
     * The highest number the market's FIXP session of the given client has
     * taken in from it, 0 if none or no such session: whether orders came
     * over FIXP on it, without disturbing it.
     *
     * @param clientCompId the session's name, e.g. {@code SIM_AGENT2.OE}
     */
    long marketFixpMessagesTaken(final String clientCompId) {
        final FixpSession session = marketContext.getBean(FixpAcceptor.class).session(clientCompId);
        return session == null ? 0L : session.highestAccepted();
    }

    /** Wait, up to 5 s, for the market to hold no binary order-entry connection. */
    void awaitNoFixpConnection() {
        Awaitility.await("the market's FIXP connections closed")
                .pollDelay(Duration.ZERO)
                .atMost(5, TimeUnit.SECONDS)
                .pollInterval(10, TimeUnit.MILLISECONDS)
                .until(() -> marketFixpConnections() == 0);
    }

    /**
     * Wait for every session of a connector that was asked to disconnect to close.
     *
     * @return {@code true} if all closed within the time
     */
    boolean awaitLogouts(final long timeoutNanos) {
        return bootstrap.awaitLogouts(timeoutNanos);
    }

    /**
     * Have an agent's market-data session, when the fixture opens its
     * connector, speak another protocol (T-0136, F-003 R-32). The market
     * must be told to take it so, with {@code
     * --market.md-fix.dialects.[<agent>.MD]=<dialect>}.
     */
    TopologyAFixture speakMarketData(final String agentId, final WireProtocol protocol) {
        marketDataProtocols.put(agentId, protocol);
        return this;
    }

    /** The {@code BeginString} (8) the session of that name speaks now, after any reconnect. */
    String beginStringOf(final String clientCompId) {
        return bootstrap.beginStringOf(clientCompId).orElseThrow();
    }

    /**
     * Have the market log out and disconnect one of the simulator's
     * order-entry sessions, as a venue dropping a client would.
     *
     * @param clientCompId the simulator-side CompID, e.g. {@code SIM_AGENT1.OE}
     * @return {@code true} if the market had an active session to drop
     */
    boolean dropSessionFromMarket(final String clientCompId) {
        return marketContext.getBean(ArtioMarketAcceptor.class)
                .disconnectSession(MARKET_COMP_ID, clientCompId, "simulator reconnect smoke");
    }

    /**
     * Have the market log out and disconnect one of the simulator's
     * market-data sessions. Market-data sessions belong to a separate
     * Artio library in the market, with its own registry.
     *
     * @param clientCompId the simulator-side CompID, e.g. {@code SIM_AGENT1.MD}
     * @return {@code true} if the market had an active session to drop
     */
    boolean dropMarketDataSessionFromMarket(final String clientCompId) {
        return marketContext.getBean(MdArtioSessions.class)
                .disconnectSession(MARKET_COMP_ID, clientCompId, "simulator reconnect smoke");
    }

    /**
     * Whether the market holds a registered order-entry session of the
     * given client that is still connected, without disturbing it. The
     * market can register a session whose connection has already closed,
     * and keep it registered (M-18, T-0077): registered alone, it is
     * not one the simulator left open.
     *
     * @param clientCompId the simulator-side CompID, e.g. {@code SIM_AGENT1.OE}
     */
    boolean marketHasOrderEntrySession(final String clientCompId) {
        final ArtioMarketAcceptor acceptor = marketContext.getBean(ArtioMarketAcceptor.class);
        return acceptor.isSessionRegistered(MARKET_COMP_ID, clientCompId)
                && acceptor.idToSessionMap().values().stream().anyMatch(session ->
                        clientCompId.equals(session.compositeKey().remoteCompId()) && session.isConnected());
    }

    /**
     * Wait, up to 5 s, for the market to hold no registered order-entry
     * session of the given client, without disturbing one it holds: the
     * registration is what {@link #dropSessionFromMarket} finds. On a
     * client's logout Artio marks the session disconnected as it asks for
     * the disconnect, and the market unregisters it only when the
     * disconnect reaches it, a library poll later, so a check made the
     * moment a run ends can still find it. A session the simulator left
     * open stays registered, and the wait fails.
     *
     * @param clientCompId the simulator-side CompID, e.g. {@code SIM_AGENT1.OE}
     */
    void awaitNoOrderEntrySession(final String clientCompId) {
        final ArtioMarketAcceptor acceptor = marketContext.getBean(ArtioMarketAcceptor.class);
        Awaitility.await("the market's order-entry session of " + clientCompId + " unregistered")
                .pollDelay(Duration.ZERO)
                .atMost(5, TimeUnit.SECONDS)
                .pollInterval(10, TimeUnit.MILLISECONDS)
                .until(() -> !acceptor.isSessionRegistered(MARKET_COMP_ID, clientCompId));
    }

    /**
     * The {@code MsgSeqNum} of the last message the market sent on the
     * given client's connected order-entry session, or -1 if it holds
     * none: how the market numbers the session, without disturbing it.
     *
     * @param clientCompId the simulator-side CompID, e.g. {@code SIM_AGENT1.OE}
     */
    int marketLastSentSeqNum(final String clientCompId) {
        return marketContext.getBean(ArtioMarketAcceptor.class).idToSessionMap().values().stream()
                .filter(session -> clientCompId.equals(session.compositeKey().remoteCompId())
                        && session.isConnected())
                .mapToInt(session -> session.lastSentMsgSeqNum())
                .findFirst().orElse(-1);
    }

    /**
     * Whether the market holds an active market-data session of the
     * given client, without disturbing it.
     *
     * @param clientCompId the simulator-side CompID, e.g. {@code SIM_AGENT1.MD}
     */
    boolean marketHasMarketDataSession(final String clientCompId) {
        return marketContext.getBean(MdArtioSessions.class).isAcquired(MARKET_COMP_ID, clientCompId);
    }

    /**
     * Create a split connector on the fixture's bootstrap with the
     * market-data session sent to the given port, and inbound events to
     * the given mailbox; the caller owns what comes back.
     */
    ArtioMarketConnector createSplitConnector(final String agentId, final int mdPortArg, final MailboxSink mailbox) {
        final AgentId id = new AgentId(agentId);
        return bootstrap.createSplitConnector(id, kernel.handleFor(id), mailbox,
                new ArtioConnectorBootstrap.SessionEndpoint(LOOPBACK, oePort, MARKET_COMP_ID),
                new ArtioConnectorBootstrap.SessionEndpoint(LOOPBACK, mdPortArg, MARKET_COMP_ID));
    }

    /**
     * Create a shared connector on the fixture's bootstrap, its one
     * session sent to the given port as {@code agentId}.
     */
    ArtioMarketConnector createSharedConnector(final String agentId, final int port, final MailboxSink mailbox) {
        final AgentId id = new AgentId(agentId);
        return bootstrap.createSharedConnector(id, kernel.handleFor(id), mailbox,
                new ArtioConnectorBootstrap.SessionEndpoint(LOOPBACK, port, MARKET_COMP_ID));
    }

    /**
     * Register a trading account with the market under one of the
     * fixture's firms. Orders that carry the account's name in FIX
     * {@code Account} (tag 1) are then attributed to it.
     *
     * @param accountId market-wide account id, positive
     * @param firmId    id of the owning firm, as in the fixture YAML
     * @param name      the name agents put on their orders
     */
    void createAccount(final int accountId, final int firmId, final String name) {
        marketContext.getBean(MembershipService.class)
                .createAccount(NewAccountRequest.of(accountId, firmId, name), Principal.SYSTEM, "simulator smoke")
                .join();
    }

    /** Inbound messages the simulator dropped because it could not decode them. */
    /** Which of the Artio runtime's libraries the agent's sessions belong to (T-0062). */
    int libraryOf(final String agentId) {
        return bootstrap.libraryOf(new AgentId(agentId)).orElseThrow();
    }

    /** Messages the market resent that a session had already taken in, and that no agent was given again. */
    long inboundDuplicates() {
        return bootstrap.inboundDuplicates();
    }

    long inboundDecodeFailures() {
        return bootstrap.inboundDecodeFailures();
    }

    /** Prices read back that were not on their instrument's tick (T-0086). */
    long inboundOffTickPrices() {
        return bootstrap.inboundOffTickPrices();
    }

    /** Register an agent with the kernel; it is stopped again by {@link #close}. */
    void register(final Agent agent) {
        kernel.register(agent);
        registered.add(agent);
    }

    @Override
    public void close() {
        for (final Agent agent : registered) {
            closeQuietly("requestStop " + agent.id(), () -> kernel.requestStop(agent.id(), "test-end"));
        }
        final ArtioMarketConnector c1 = connector1;
        if (c1 != null) {
            closeQuietly("connector1 disconnect", c1::disconnect);
        }
        final ArtioMarketConnector c2 = connector2;
        if (c2 != null) {
            closeQuietly("connector2 disconnect", c2::disconnect);
        }
        final ArtioMarketConnector c3 = connector3;
        if (c3 != null) {
            closeQuietly("connector3 disconnect", c3::disconnect);
        }
        for (final Map.Entry<Integer, ArtioMarketConnector> c : more.entrySet()) {
            closeQuietly("connector" + c.getKey() + " disconnect", c.getValue()::disconnect);
        }
        // Each connector has sent its Logouts; let the market answer them before it is closed.
        closeQuietly("await logouts", () -> {
            final boolean unused = bootstrap.awaitLogouts(LOGOUT_WAIT_NANOS);
        });
        closeQuietly("market context", marketContext::close);
        closeQuietly("bootstrap", bootstrap::close);
        fjp.shutdownNow();
        deleteQuietly(venueDirectory);
    }

    private ArtioMarketConnector openConnector(final String agentId) {
        // The connector takes the agent's own kernel handle, for inbound
        // timestamps. Inbound events go to the kernel's mailboxes through the
        // ledger, which totals the fills on the way past.
        final AgentId id = new AgentId(agentId);
        final ArtioMarketConnector c = bootstrap.createSplitConnector(
                id, kernel.handleFor(id), front,
                fixpAgents.contains(agentId)
                        ? ArtioConnectorBootstrap.SessionEndpoint.fixp(LOOPBACK, fixpPort,
                                new FixpSettings(FIXP_APPLICATION))
                        : new ArtioConnectorBootstrap.SessionEndpoint(LOOPBACK, oePort, MARKET_COMP_ID),
                new ArtioConnectorBootstrap.SessionEndpoint(LOOPBACK, mdPort, MARKET_COMP_ID,
                        marketDataProtocols.getOrDefault(agentId, WireProtocol.FIX_4_4)));
        // createSplitConnector returns once both logons are complete. Checked
        // at once, with no initial delay: a caller may want to act in the
        // instant after logon.
        Awaitility.await("connector READY for " + agentId)
                .pollDelay(Duration.ZERO)
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> c.state() == MarketConnectorState.READY);
        return c;
    }

    private static Path createVenueDirectory() {
        try {
            return Files.createTempDirectory("simulator-venue-");
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Wait for the market to say it takes logons: its readiness file, not its ports opening. */
    /** The readiness file's lines, by key, once it says the market is ready and gives the ports it bound. */
    private static Map<String, String> awaitReady(final Path readyFile) {
        return Awaitility.await("market ready (" + readyFile + ")")
                .atMost(30, TimeUnit.SECONDS)
                .pollInterval(50, TimeUnit.MILLISECONDS)
                .until(() -> readiness(readyFile), ready -> "true".equals(ready.get("ready"))
                        && ready.containsKey("order-entry-port") && ready.containsKey("market-data-port"));
    }

    private static Map<String, String> readiness(final Path readyFile) {
        final Map<String, String> values = new HashMap<>();
        try {
            if (Files.isRegularFile(readyFile)) {
                for (final String line : Files.readAllLines(readyFile, StandardCharsets.UTF_8)) {
                    final int equals = line.indexOf('=');
                    if (equals > 0) {
                        values.put(line.substring(0, equals).trim(), line.substring(equals + 1).trim());
                    }
                }
            }
        } catch (final IOException _) {
            // Being written: read it again on the next poll.
            values.clear();
        }
        return values;
    }

    private static void deleteQuietly(final Path directory) {
        if (!Files.exists(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (final IOException e) {
            LOG.warn("could not remove the venue directory {}", directory, e);
        }
    }

    private static void closeQuietly(final String what, final Runnable action) {
        try {
            action.run();
        } catch (final RuntimeException e) {
            LOG.warn("{} threw during teardown", what, e);
        }
    }
}

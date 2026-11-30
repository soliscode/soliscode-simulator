/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.SessionMode;
import com.soliscode.simulator.config.Deployment;
import com.soliscode.simulator.config.Scenario;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap;
import com.soliscode.simulator.connector.ArtioConnectorBootstrap.SessionEndpoint;
import com.soliscode.simulator.connector.ArtioMarketConnector;
import com.soliscode.simulator.connector.PriceGrid;
import com.soliscode.simulator.connector.SubscriptionRequestMode;
import com.soliscode.simulator.connector.TradingStatusRequestType;
import com.soliscode.simulator.connector.TradingStatusRequests;
import com.soliscode.simulator.connector.VenueClock;

/**
 * A {@link MarketLink} over FIX to a market that is already running.
 * In split mode (ADR-003) each agent gets an order-entry session and a
 * market-data session, named {@code <agent id>.OE} and {@code <agent
 * id>.MD}; in shared mode one session, named by the agent id, carries
 * both. The Artio runtime starts with the first agent.
 */
public final class ArtioMarketLink implements MarketLink {

    private static final int PROBE_TIMEOUT_MILLIS = 2_000;
    private static final long READY_TIMEOUT_NANOS = 15_000_000_000L;
    private static final long READY_POLL_NANOS = 20_000_000L;

    private final Address address;
    private final ArtioConnectorBootstrap.BootstrapConfig config;
    private final ArtioConnectorBootstrap bootstrap;
    /** Each connector this link opened, by its agent, for the drops a scenario asks for (T-0131). */
    private final Map<AgentId, ArtioMarketConnector> connectors = new ConcurrentHashMap<>();

    private ArtioMarketLink(final Address addressArg) {
        this.address = addressArg;
        this.config = ArtioConnectorBootstrap.BootstrapConfig.defaults()
                .withSubscriptionRequestMode(addressArg.subscriptionRequests())
                .withTradingStatusRequests(addressArg.statusRequests())
                .withTradingStatusRequestType(addressArg.statusRequestType())
                .withHeartbeatIntervalSeconds(addressArg.heartbeatIntervalSeconds())
                .withVenueClock(addressArg.venueClock())
                .withPrices(addressArg.prices());
        this.bootstrap = new ArtioConnectorBootstrap(config);
    }

    /**
     * Check the market is listening and prepare to open sessions on it.
     *
     * @param address where the market is, and how its sessions are set up
     * @return a link that opens sessions on the market, none open yet
     * @throws ScenarioRunException if either port does not accept a
     *                              connection
     */
    public static ArtioMarketLink connect(final Address address) {
        Objects.requireNonNull(address, "address");
        if (address.sessionMode() == SessionMode.SHARED) {
            probe("FIX", address.host(), address.orderEntryPort());
        } else {
            probe("order-entry", address.host(), address.orderEntryPort());
            probe("market-data", address.host(), address.marketDataPort());
        }
        if (address.fixpPort() != 0) {
            probe("binary order-entry", address.host(), address.fixpPort());
        }
        return new ArtioMarketLink(address);
    }

    @Override
    public MarketConnector open(final AgentId agent, final KernelHandle kernel, final MailboxSink mailbox) {
        return open(agent, Deployment.AgentProtocols.FIX_4_4, kernel, mailbox);
    }

    /** The agent's sessions, each in the protocol its deployment gives it (T-0136, F-003 R-32). */
    @Override
    public MarketConnector open(final AgentId agent, final Deployment.AgentProtocols protocols,
                                final KernelHandle kernel, final MailboxSink mailbox) {
        final boolean shared = address.sessionMode() == SessionMode.SHARED;
        final SessionEndpoint orderEntry = orderEntry(agent, protocols.orderEntry());
        final ArtioMarketConnector connector;
        try {
            connector = shared
                    ? bootstrap.createSharedConnector(agent, kernel, mailbox, orderEntry)
                    : bootstrap.createSplitConnector(agent, kernel, mailbox, orderEntry,
                            new SessionEndpoint(address.host(), address.marketDataPort(), address.marketCompId(),
                                    BuiltProtocols.of(protocols.marketData())));
        } catch (final RuntimeException e) {
            final String sessions = shared
                    ? "session " + agent.value()
                    : "sessions of " + agent.value() + " (" + agent.value() + ".OE and " + agent.value() + ".MD)";
            throw new ScenarioRunException("could not log on the " + sessions + " to " + address.marketCompId()
                    + " at " + address.host() + ": " + e.getMessage(), e);
        }
        // The population's market-data requests, if it says (F-009 R-11); else the deployment's.
        connector.setSubscriptionRequestMode(requestMode(protocols.marketData(), address.subscriptionRequests()));
        final long deadline = System.nanoTime() + READY_TIMEOUT_NANOS;
        while (connector.state() != MarketConnectorState.READY) {
            if (System.nanoTime() - deadline > 0L) {
                throw new ScenarioRunException("the sessions of " + agent.value() + " logged on but the connector is "
                        + connector.state() + ", not READY");
            }
            LockSupport.parkNanos(READY_POLL_NANOS);
        }
        connectors.put(agent, connector);
        return connector;
    }

    @Override
    public boolean drop(final AgentId agent) {
        final ArtioMarketConnector connector = connectors.get(agent);
        return connector != null && connector.dropConnection();
    }

    /** Reconnect is on unless the bootstrap's configuration has no reconnect policy (F-003 R-10). */
    @Override
    public boolean reconnects() {
        return config.reconnectPolicy() != null;
    }

    @Override
    public void onLost(final Consumer<String> listener) {
        bootstrap.onRuntimeLost(listener);
    }

    @Override
    public boolean awaitDisconnected() {
        return bootstrap.awaitLogouts();
    }

    @Override
    public void close() {
        bootstrap.close();
    }

    /**
     * The agent's order-entry endpoint: the FIX port, or for a FIXP protocol (T-0138, F-003 R-33) the market's
     * binary order-entry port, with the protocol's settings.
     */
    private SessionEndpoint orderEntry(final AgentId agent, final Deployment.Protocol protocol) {
        if (!BuiltProtocols.of(protocol).isFixp()) {
            return new SessionEndpoint(address.host(), address.orderEntryPort(), address.marketCompId(),
                    BuiltProtocols.of(protocol));
        }
        if (address.fixpPort() == 0) {
            throw new ScenarioRunException("the order entry of " + agent.value() + " is " + protocol.name()
                    + ", but the market's binary order-entry port is not known; give connect_to.port_fixp");
        }
        return SessionEndpoint.fixp(address.host(), address.fixpPort(), BuiltProtocols.fixpSettings(protocol));
    }

    /** A market-data protocol's {@code requests}, or {@code otherwise} when it gives none. */
    static SubscriptionRequestMode requestMode(final Deployment.Protocol marketData,
                                               final SubscriptionRequestMode otherwise) {
        final String given = marketData.settings().get(Deployment.Protocol.REQUESTS);
        if (given == null) {
            return otherwise;
        }
        return marketData.requests(Deployment.MarketDataRequests.PER_INSTRUMENT)
                == Deployment.MarketDataRequests.COMBINED
                ? SubscriptionRequestMode.COMBINED : SubscriptionRequestMode.PER_INSTRUMENT;
    }

    private static void probe(final String what, final String host, final int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), PROBE_TIMEOUT_MILLIS);
        } catch (final IOException e) {
            throw new ScenarioRunException("cannot reach the market's " + what + " port at " + host + ":" + port
                    + " (" + e.getMessage() + "); is the market running?", e);
        }
    }

    /**
     * Where the market is.
     *
     * @param host           host name or address
     * @param orderEntryPort its FIX order-entry port; in shared mode,
     *                       the one port
     * @param marketDataPort its FIX market-data port; unused in shared
     *                       mode
     * @param fixpPort       its binary order-entry port, FIXP 1.1, which
     *                       an agent on {@code fixp-1.1} dials (T-0138);
     *                       0 for none
     * @param marketCompId   the CompID the market answers to
     * @param subscriptionRequests whether it is sent one market-data
     *                       request per instrument or one for all
     * @param statusRequests which session carries the requests for
     *                       instruments' trading status, or none
     * @param statusRequestType whether those requests subscribe to changes
     *                       or ask only where each instrument stands
     * @param sessionMode    whether each agent has two sessions or one
     * @param heartbeatIntervalSeconds the FIX heartbeat interval each
     *                       session proposes at logon
     * @param venueClock     the market's clock against this machine's: the
     *                       machine's, unless the simulator set it to
     *                       another time (T-0080) or rate (T-0081) when
     *                       it started the market. Orders are stamped in
     *                       its time.
     * @param prices         each instrument's tick, by which prices go to
     *                       the market as decimals and are read back
     *                       (T-0086): the scenario's
     */
    public record Address(String host, int orderEntryPort, int marketDataPort, int fixpPort, String marketCompId,
                          SubscriptionRequestMode subscriptionRequests, TradingStatusRequests statusRequests,
                          TradingStatusRequestType statusRequestType, SessionMode sessionMode,
                          int heartbeatIntervalSeconds, VenueClock venueClock, PriceGrid prices) {

        /**
         * Checks that none of the address's parts is missing.
         *
         * @param host           host name or address
         * @param orderEntryPort its FIX order-entry port; in shared mode, the one port
         * @param marketDataPort its FIX market-data port; unused in shared mode
         * @param fixpPort       its binary order-entry port; 0 for none
         * @param marketCompId   the CompID the market answers to
         * @param subscriptionRequests whether it is sent one market-data request per instrument or one for all
         * @param statusRequests which session carries the requests for instruments' trading status, or none
         * @param statusRequestType whether those requests subscribe to changes or ask only where each
         *                       instrument stands
         * @param sessionMode    whether each agent has two sessions or one
         * @param heartbeatIntervalSeconds the FIX heartbeat interval each session proposes at logon
         * @param venueClock     the market's clock against this machine's
         * @param prices         each instrument's tick, by which prices go to the market as decimals
         */
        public Address {
            Objects.requireNonNull(host, "host");
            Objects.requireNonNull(marketCompId, "marketCompId");
            Objects.requireNonNull(subscriptionRequests, "subscriptionRequests");
            Objects.requireNonNull(statusRequests, "statusRequests");
            Objects.requireNonNull(statusRequestType, "statusRequestType");
            Objects.requireNonNull(sessionMode, "sessionMode");
            Objects.requireNonNull(venueClock, "venueClock");
            Objects.requireNonNull(prices, "prices");
        }

        /**
         * An address of a market on this machine's time, with no instruments
         * priced, subscribed to trading status on order entry.
         *
         * @param hostArg                     host name or address
         * @param orderEntryPortArg           its FIX order-entry port; in shared mode, the one port
         * @param marketDataPortArg           its FIX market-data port; unused in shared mode
         * @param marketCompIdArg             the CompID the market answers to
         * @param subscriptionRequestsArg     whether it is sent one market-data request per instrument or one
         *                                    for all
         * @param sessionModeArg              whether each agent has two sessions or one
         * @param heartbeatIntervalSecondsArg the FIX heartbeat interval each session proposes at logon
         */
        public Address(final String hostArg, final int orderEntryPortArg, final int marketDataPortArg,
                       final String marketCompIdArg, final SubscriptionRequestMode subscriptionRequestsArg,
                       final SessionMode sessionModeArg, final int heartbeatIntervalSecondsArg) {
            this(hostArg, orderEntryPortArg, marketDataPortArg, 0, marketCompIdArg, subscriptionRequestsArg,
                    TradingStatusRequests.ORDER_ENTRY, TradingStatusRequestType.SUBSCRIBE, sessionModeArg,
                    heartbeatIntervalSecondsArg,
                    VenueClock.MACHINE, PriceGrid.NONE);
        }

        /**
         * An address with the default heartbeat interval, on this machine's
         * time, with no instruments priced, subscribed to trading status on
         * order entry.
         *
         * @param hostArg                 host name or address
         * @param orderEntryPortArg       its FIX order-entry port; in shared mode, the one port
         * @param marketDataPortArg       its FIX market-data port; unused in shared mode
         * @param marketCompIdArg         the CompID the market answers to
         * @param subscriptionRequestsArg whether it is sent one market-data request per instrument or one for all
         * @param sessionModeArg          whether each agent has two sessions or one
         */
        public Address(final String hostArg, final int orderEntryPortArg, final int marketDataPortArg,
                       final String marketCompIdArg, final SubscriptionRequestMode subscriptionRequestsArg,
                       final SessionMode sessionModeArg) {
            this(hostArg, orderEntryPortArg, marketDataPortArg, marketCompIdArg, subscriptionRequestsArg,
                    sessionModeArg, Deployment.DEFAULT_HEARTBEAT_INTERVAL_SECONDS);
        }

        /**
         * The address a deployment gives, for the scenario's instruments.
         *
         * @param deployment where the market is and how the sessions are set up
         * @param scenario   the scenario, for its instruments' ticks
         * @return the address, on this machine's time
         */
        public static Address of(final Deployment deployment, final Scenario scenario) {
            final Deployment.MarketAddress market = deployment.market();
            // The binary port only if some agent uses it: none is probed for no one (T-0138).
            final int fixpPort = deployment.dialsFixpPort(scenario) ? market.fixpPort() : 0;
            return new Address(market.host(), market.orderEntryPort(), market.marketDataPort(), fixpPort,
                    market.compId(),
                    deployment.marketDataRequests() == Deployment.MarketDataRequests.COMBINED
                            ? SubscriptionRequestMode.COMBINED : SubscriptionRequestMode.PER_INSTRUMENT,
                    statusRequests(deployment.statusRequests()),
                    deployment.statusRequestType() == Deployment.StatusRequestType.SNAPSHOT
                            ? TradingStatusRequestType.SNAPSHOT : TradingStatusRequestType.SUBSCRIBE,
                    deployment.sessionMode(),
                    deployment.heartbeatIntervalSeconds(), VenueClock.MACHINE, prices(scenario));
        }

        /** The connector's name for a deployment's {@code sessions.status_requests}. */
        static TradingStatusRequests statusRequests(final Deployment.StatusRequests requests) {
            return switch (requests) {
                case ORDER_ENTRY -> TradingStatusRequests.ORDER_ENTRY;
                case MARKET_DATA -> TradingStatusRequests.MARKET_DATA;
                case NONE -> TradingStatusRequests.NONE;
            };
        }

        /**
         * Each of the scenario's instruments at its tick, as written: the
         * tick is read as a number, and its shortest decimal is taken. The
         * prices are positive, since a scenario's instruments start at
         * positive prices: a market the simulator starts is given a lowest
         * price of one tick for each, and one already running is taken to
         * list none whose prices may be zero or below (F-003 R-11).
         *
         * @param scenario the scenario
         * @return each instrument's tick, by its id
         */
        public static PriceGrid prices(final Scenario scenario) {
            final Map<String, BigDecimal> ticks = new LinkedHashMap<>();
            for (final Scenario.InstrumentSpec instrument : scenario.instruments()) {
                ticks.put(instrument.id(), BigDecimal.valueOf(instrument.tickSize()));
            }
            return PriceGrid.positive(ticks);
        }

        /**
         * This address, for a market whose clock reads as {@code clock} says.
         *
         * @param clock the market's clock against this machine's
         * @return a copy of this address with that clock
         */
        public Address withVenueClock(final VenueClock clock) {
            return new Address(host, orderEntryPort, marketDataPort, fixpPort, marketCompId, subscriptionRequests,
                    statusRequests, statusRequestType, sessionMode, heartbeatIntervalSeconds, clock, prices);
        }
    }
}

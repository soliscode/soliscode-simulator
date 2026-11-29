/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.SessionMode;
import com.soliscode.simulator.config.Scenario.PopulationSpec;
import com.soliscode.simulator.config.ScenarioException.Problem;

/**
 * Where a scenario runs (ADR-009): the market to connect to, how
 * sessions to it are made, and what each agent's sessions are called.
 * The same scenario runs under any deployment that names enough
 * sessions for it. Loaded from a {@code deployment.yaml} by {@link
 * DeploymentLoader}, or built with {@link #local} from a few values.
 *
 * @param source             what to call this deployment in messages:
 *                           its file name, or a description
 * @param sessionMode        whether an agent has separate order-entry
 *                           and market-data sessions or one for both
 * @param heartbeatIntervalSeconds the FIX heartbeat interval every
 *                           session proposes at logon, in seconds
 * @param unreachableLimitNanos how long a run goes on with no agent
 *                           holding its sessions with the market before
 *                           it fails ({@code market.unreachable_limit})
 * @param market             the market's address. For a market the
 *                           simulator starts, the loopback address and
 *                           the CompID it gives the market, with the
 *                           ports the deployment fixes or zero where the
 *                           market chooses them when it is started
 * @param marketDataRequests how a subscription to several instruments
 *                           is requested
 * @param statusRequests     which session carries the requests for
 *                           instruments' trading status, or none
 *                           ({@code sessions.status_requests}, F-003 R-22)
 * @param statusRequestType  whether those requests subscribe to each
 *                           instrument's changes or ask only where it
 *                           stands ({@code sessions.status_request_type})
 * @param naming             what each agent's sessions are called
 * @param launch             how to start the market, when the simulator
 *                           starts it ({@code market.launch}, F-010 R-05);
 *                           {@code null} when it connects to a market
 *                           already running ({@code market.connect_to})
 * @param protocols          what each population's sessions speak
 *                           ({@code protocols}, T-0136, F-009 R-11)
 */
public record Deployment(
        String source,
        SessionMode sessionMode,
        int heartbeatIntervalSeconds,
        long unreachableLimitNanos,
        MarketAddress market,
        MarketDataRequests marketDataRequests,
        StatusRequests statusRequests,
        StatusRequestType statusRequestType,
        SessionNaming naming,
        @Nullable MarketLaunch launch,
        Protocols protocols) {

    /** The pattern used when a deployment gives none: {@code SIM_AGENT1}, {@code SIM_AGENT2}, ... */
    public static final String DEFAULT_NAME_PATTERN = "SIM_AGENT{n}";
    /** The heartbeat interval used when a deployment gives none: the FIX 4.4 convention. */
    public static final int DEFAULT_HEARTBEAT_INTERVAL_SECONDS = 30;
    /** The longest heartbeat interval a deployment may ask for. */
    public static final int MAX_HEARTBEAT_INTERVAL_SECONDS = 3_600;
    /** How long a run goes on with no agent connected when a deployment gives no limit: 60 s. */
    public static final long DEFAULT_UNREACHABLE_LIMIT_NANOS = 60_000_000_000L;
    /** The CompID assumed for the market when a deployment gives none. */
    public static final String DEFAULT_MARKET_COMP_ID = "MARKET";
    /** The address of a market the simulator starts: this machine. */
    public static final String LAUNCHED_MARKET_HOST = "127.0.0.1";

    /**
     * Checks the deployment is complete and its heartbeat and unreachable limit in range.
     *
     * @param source                   what to call this deployment in messages
     * @param sessionMode              separate order-entry and market-data sessions, or one for both
     * @param heartbeatIntervalSeconds the FIX heartbeat interval, from 1 to {@value #MAX_HEARTBEAT_INTERVAL_SECONDS}
     * @param unreachableLimitNanos    how long a run goes on with no agent connected; positive
     * @param market                   the market's address
     * @param marketDataRequests       how a subscription to several instruments is requested
     * @param statusRequests           which session carries the requests for trading status, or none
     * @param statusRequestType        whether those requests subscribe or ask once
     * @param naming                   what each agent's sessions are called
     * @param launch                   how to start the market, or {@code null} to connect to one running
     * @param protocols                what each population's sessions speak
     * @throws IllegalArgumentException if the heartbeat or the unreachable limit is out of range
     */
    public Deployment {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(sessionMode, "sessionMode");
        Objects.requireNonNull(market, "market");
        Objects.requireNonNull(marketDataRequests, "marketDataRequests");
        Objects.requireNonNull(statusRequests, "statusRequests");
        Objects.requireNonNull(statusRequestType, "statusRequestType");
        Objects.requireNonNull(naming, "naming");
        Objects.requireNonNull(protocols, "protocols");
        if (heartbeatIntervalSeconds < 1 || heartbeatIntervalSeconds > MAX_HEARTBEAT_INTERVAL_SECONDS) {
            throw new IllegalArgumentException("heartbeatIntervalSeconds must be between 1 and "
                    + MAX_HEARTBEAT_INTERVAL_SECONDS + ", was: " + heartbeatIntervalSeconds);
        }
        if (unreachableLimitNanos <= 0L) {
            throw new IllegalArgumentException("unreachableLimitNanos must be positive, was: "
                    + unreachableLimitNanos);
        }
    }

    /**
     * A deployment without a file: split sessions to a market at the
     * given address, agents named by a prefix and a running number,
     * the default heartbeat interval and unreachable limit, status
     * requests on the order-entry session that subscribe to changes.
     *
     * @param market             the market's address
     * @param marketDataRequests how a subscription to several instruments is requested
     * @param sessionPrefix      the start of every agent's session name, before its number
     * @param firstNumber        the first agent's number
     * @return the deployment
     */
    public static Deployment local(final MarketAddress market,
                                   final MarketDataRequests marketDataRequests,
                                   final String sessionPrefix,
                                   final int firstNumber) {
        return new Deployment("command line", SessionMode.SPLIT, DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                DEFAULT_UNREACHABLE_LIMIT_NANOS, market, marketDataRequests, StatusRequests.ORDER_ENTRY,
                StatusRequestType.SUBSCRIBE, new SessionNaming(sessionPrefix + "{n}", firstNumber, List.of()), null,
                Protocols.DEFAULT);
    }

    /**
     * This deployment with the market at another address: a launched market, once its ports are chosen.
     *
     * @param address the market's address
     * @return the deployment, otherwise the same
     */
    public Deployment withMarket(final MarketAddress address) {
        return new Deployment(source, sessionMode, heartbeatIntervalSeconds, unreachableLimitNanos, address,
                marketDataRequests, statusRequests, statusRequestType, naming, launch, protocols);
    }

    /**
     * The name of every agent the scenario asks for, in the scenario's
     * order: populations in file order, each population by index. An
     * agent's name is its id and the stem of its FIX sessions.
     *
     * @param scenario the scenario to run
     * @return each agent's name, in the scenario's order
     * @throws DeploymentException if the deployment does not fit the
     *                             scenario: it names a population or an
     *                             agent the scenario does not have, or
     *                             leaves two agents with one name
     */
    public List<String> sessionNames(final Scenario scenario) {
        Objects.requireNonNull(scenario, "scenario");
        final List<Problem> problems = new ArrayList<>();
        final Map<String, String> explicit = new LinkedHashMap<>();
        for (int i = 0; i < naming.names().size(); i++) {
            final SessionName given = naming.names().get(i);
            final String at = "deployment.sessions.names[" + i + "]";
            final PopulationSpec population = populationOrNull(scenario, given.population());
            if (population == null) {
                problems.add(new Problem(at + ".population", "scenario " + scenario.id() + " has no population "
                        + given.population()));
            } else if (given.index() >= population.count()) {
                problems.add(new Problem(at + ".index", "population " + given.population() + " has "
                        + population.count() + " agent(s), so no index " + given.index()));
            } else if (explicit.putIfAbsent(key(given.population(), given.index()), given.name()) != null) {
                problems.add(new Problem(at, "agent " + given.population() + "[" + given.index()
                        + "] is named twice"));
            }
        }
        final List<String> names = new ArrayList<>();
        final Map<String, String> owners = new LinkedHashMap<>();
        int ordinal = 0;
        for (final PopulationSpec population : scenario.populations()) {
            for (int index = 0; index < population.count(); index++) {
                final String agent = population.name() + "[" + index + "]";
                final String given = explicit.get(key(population.name(), index));
                final String name = given != null ? given : naming.patternName(population.name(), index, ordinal);
                final String other = owners.putIfAbsent(name, agent);
                if (other != null) {
                    problems.add(new Problem("deployment.sessions", "agents " + other + " and " + agent
                            + " would both use the session name " + name));
                }
                names.add(name);
                ordinal++;
            }
        }
        partyProblems(scenario, problems);
        protocolProblems(scenario, problems);
        if (!problems.isEmpty()) {
            throw new DeploymentException(source, problems);
        }
        return names;
    }

    /**
     * The firm id the simulator gives an agent in the configuration of a
     * market it launches: its position in the scenario's order, from 1
     * (F-010 R-06). It is the agent's party id there (F-009 R-10).
     *
     * @param ordinal the agent's position in the scenario's order, from 0
     * @return the firm id, from 1
     */
    public static int launchedFirmId(final int ordinal) {
        return ordinal + 1;
    }

    /**
     * Every agent's party id, in the scenario's order (T-0122, F-009
     * R-10): its {@code party_id} where given; else, for a launched
     * market, its firm id there ({@link #launchedFirmId}); else null.
     * The deployment is checked against the scenario by {@link
     * #sessionNames} first.
     *
     * @param scenario the scenario to run
     * @return each agent's party id, or {@code null} where it has none
     */
    public List<@Nullable String> partyIds(final Scenario scenario) {
        Objects.requireNonNull(scenario, "scenario");
        final Map<String, String> explicit = new LinkedHashMap<>();
        for (final SessionName given : naming.names()) {
            final String id = given.partyId();
            if (id != null) {
                explicit.put(key(given.population(), given.index()), id);
            }
        }
        final List<@Nullable String> ids = new ArrayList<>();
        int ordinal = 0;
        for (final PopulationSpec population : scenario.populations()) {
            for (int index = 0; index < population.count(); index++) {
                final String given = explicit.get(key(population.name(), index));
                ids.add(given != null ? given : launch != null ? Integer.toString(launchedFirmId(ordinal)) : null);
                ordinal++;
            }
        }
        return ids;
    }

    /**
     * Every agent's protocols, in the scenario's order (T-0136, F-009
     * R-11): its population's, for each role it gives, else the default
     * for the role. The deployment is checked against the scenario by
     * {@link #sessionNames} first.
     *
     * @param scenario the scenario to run
     * @return each agent's protocols
     */
    public List<AgentProtocols> protocols(final Scenario scenario) {
        Objects.requireNonNull(scenario, "scenario");
        final Map<String, PopulationProtocols> byPopulation = new LinkedHashMap<>();
        for (final PopulationProtocols given : protocols.populations()) {
            byPopulation.putIfAbsent(given.population(), given);
        }
        final List<AgentProtocols> each = new ArrayList<>();
        for (final PopulationSpec population : scenario.populations()) {
            final PopulationProtocols given = byPopulation.get(population.name());
            final AgentProtocols agent = protocols.of(given);
            for (int index = 0; index < population.count(); index++) {
                each.add(agent);
            }
        }
        return each;
    }

    /** A population named twice or not in the scenario; in shared mode, two protocols for one session. */
    private void protocolProblems(final Scenario scenario, final List<Problem> problems) {
        final Map<String, Integer> seen = new LinkedHashMap<>();
        for (int i = 0; i < protocols.populations().size(); i++) {
            final PopulationProtocols given = protocols.populations().get(i);
            final String at = "deployment.protocols.populations[" + i + "]";
            if (populationOrNull(scenario, given.population()) == null) {
                problems.add(new Problem(at + ".population", "scenario " + scenario.id() + " has no population "
                        + given.population()));
            } else if (seen.putIfAbsent(given.population(), i) != null) {
                problems.add(new Problem(at + ".population", "population " + given.population()
                        + " is listed twice, also at deployment.protocols.populations[" + seen.get(given.population())
                        + "]"));
            }
        }
        if (sessionMode != SessionMode.SHARED) {
            return;
        }
        for (final PopulationSpec population : scenario.populations()) {
            PopulationProtocols given = null;
            for (final PopulationProtocols p : protocols.populations()) {
                if (p.population().equals(population.name())) {
                    given = p;
                    break;
                }
            }
            final AgentProtocols agent = protocols.of(given);
            if (!agent.orderEntry().name().equals(agent.marketData().name())) {
                problems.add(new Problem("deployment.protocols", "population " + population.name() + " would speak "
                        + agent.orderEntry().name() + " for order entry and " + agent.marketData().name()
                        + " for market data, but in shared mode one session carries both"));
            }
        }
    }

    /** Two agents with one party id; a dealer without one where the scenario's requesters choose dealers. */
    private void partyProblems(final Scenario scenario, final List<Problem> problems) {
        final List<@Nullable String> ids = partyIds(scenario);
        final Map<String, String> owners = new LinkedHashMap<>();
        final boolean choosing = scenario.choosesDealers();
        int ordinal = 0;
        for (final PopulationSpec population : scenario.populations()) {
            for (int index = 0; index < population.count(); index++) {
                final String agent = population.name() + "[" + index + "]";
                final String id = ids.get(ordinal++);
                if (id == null) {
                    if (choosing && population.kind() == AgentKind.RFQ_DEALER) {
                        problems.add(new Problem("deployment.sessions.names", "dealer " + agent
                                + " has no party_id, which the scenario's requesters name it by (panel_size);"
                                + " give it one, or launch the market"));
                    }
                    continue;
                }
                final String other = owners.putIfAbsent(id, agent);
                if (other != null) {
                    problems.add(new Problem("deployment.sessions.names", "agents " + other + " and " + agent
                            + " would both have the party id " + id));
                }
            }
        }
    }

    private static @Nullable PopulationSpec populationOrNull(final Scenario scenario, final String name) {
        for (final PopulationSpec population : scenario.populations()) {
            if (population.name().equals(name)) {
                return population;
            }
        }
        return null;
    }

    private static String key(final String population, final int index) {
        return population + "\u0000" + index;
    }

    /** The two kinds of session a protocol is given for (T-0136, F-009 R-11). */
    public enum Role {
        /** The order-entry session, or in shared mode the one session. */
        ORDER_ENTRY("order-entry"),
        /** The market-data session. */
        MARKET_DATA("market-data");

        private final String description;

        Role(final String descriptionArg) {
            this.description = descriptionArg;
        }

        /**
         * How messages name it: {@code order-entry}, {@code market-data}.
         *
         * @return the role's name in messages
         */
        public String description() {
            return description;
        }
    }

    /**
     * A protocol as the deployment gives it: its name, and the settings
     * given for it, by key, as text. The loader has checked both against
     * the build's {@link ProtocolCatalog}.
     *
     * @param name     the protocol's name, such as {@code fix-4.4}
     * @param settings the settings given, by key
     */
    public record Protocol(String name, Map<String, String> settings) {

        /** What every session spoke before T-0136, and speaks unless the deployment says otherwise. */
        public static final Protocol FIX_4_4 = new Protocol("fix-4.4", Map.of());
        /** The market-data setting for one request per instrument or one for all. */
        public static final String REQUESTS = "requests";

        /**
         * Checks the protocol is named, and copies its settings.
         *
         * @param name     the protocol's name
         * @param settings the settings given, by key
         */
        public Protocol {
            Objects.requireNonNull(name, "name");
            settings = Map.copyOf(settings);
        }

        /**
         * The market-data request mode this protocol's {@value #REQUESTS} gives, or {@code otherwise}.
         *
         * @param otherwise the mode when the protocol sets none
         * @return the mode
         */
        public MarketDataRequests requests(final MarketDataRequests otherwise) {
            final String given = settings.get(REQUESTS);
            if (given == null) {
                return otherwise;
            }
            return "combined".equals(given) ? MarketDataRequests.COMBINED : MarketDataRequests.PER_INSTRUMENT;
        }
    }

    /**
     * One population's own protocols, for either role or both.
     *
     * @param population the population's name
     * @param orderEntry its order-entry protocol, or none for the default
     * @param marketData its market-data protocol, or none for the default
     */
    public record PopulationProtocols(String population, @Nullable Protocol orderEntry,
                                      @Nullable Protocol marketData) {

        /**
         * Checks the population is named.
         *
         * @param population the population's name
         * @param orderEntry its order-entry protocol, or {@code null} for the default
         * @param marketData its market-data protocol, or {@code null} for the default
         */
        public PopulationProtocols {
            Objects.requireNonNull(population, "population");
        }
    }

    /**
     * {@code deployment.protocols}: the default for each role, and the
     * populations' exceptions in file order.
     *
     * @param orderEntry  every population's order-entry protocol unless it says otherwise
     * @param marketData  every population's market-data protocol unless it says otherwise
     * @param populations the populations that say otherwise
     */
    public record Protocols(Protocol orderEntry, Protocol marketData, List<PopulationProtocols> populations) {

        /** No {@code protocols} block: FIX 4.4 for both roles. */
        public static final Protocols DEFAULT = new Protocols(Protocol.FIX_4_4, Protocol.FIX_4_4, List.of());

        /**
         * Checks both defaults are given, and copies the exceptions.
         *
         * @param orderEntry  the default order-entry protocol
         * @param marketData  the default market-data protocol
         * @param populations the populations that say otherwise
         */
        public Protocols {
            Objects.requireNonNull(orderEntry, "orderEntry");
            Objects.requireNonNull(marketData, "marketData");
            populations = List.copyOf(populations);
        }

        /** A population's protocols: each role it gives replaces the default for the role whole. */
        AgentProtocols of(final @Nullable PopulationProtocols given) {
            if (given == null) {
                return new AgentProtocols(orderEntry, marketData);
            }
            final Protocol oe = given.orderEntry();
            final Protocol md = given.marketData();
            return new AgentProtocols(oe != null ? oe : orderEntry, md != null ? md : marketData);
        }
    }

    /**
     * What one agent's sessions speak.
     *
     * @param orderEntry its order-entry session's protocol, or in shared mode the one session's
     * @param marketData its market-data session's protocol
     */
    public record AgentProtocols(Protocol orderEntry, Protocol marketData) {

        /** FIX 4.4 for both. */
        public static final AgentProtocols FIX_4_4 = new AgentProtocols(Protocol.FIX_4_4, Protocol.FIX_4_4);

        /**
         * Checks both protocols are given.
         *
         * @param orderEntry the order-entry session's protocol
         * @param marketData the market-data session's protocol
         */
        public AgentProtocols {
            Objects.requireNonNull(orderEntry, "orderEntry");
            Objects.requireNonNull(marketData, "marketData");
        }
    }

    /** How a market-data subscription to several instruments is requested (F-003 R-07). */
    public enum MarketDataRequests {
        /** One request for each instrument. */
        PER_INSTRUMENT,
        /** One request naming every instrument. */
        COMBINED
    }

    /**
     * Which of an agent's sessions carries the connector's requests for
     * instruments' trading status ({@code SecurityStatusRequest}, F-003
     * R-22), or none. A venue may take them on order entry or with market
     * data; in shared mode the one session carries them unless none.
     */
    public enum StatusRequests {
        /** On the order-entry session: the default. */
        ORDER_ENTRY,
        /** On the market-data session. */
        MARKET_DATA,
        /** None: agents hear only what the market sends unasked. */
        NONE
    }

    /**
     * What the requests for trading status ask for, as FIX's {@code
     * SubscriptionRequestType} (263) on them says (F-003 R-22).
     */
    public enum StatusRequestType {
        /** {@code 263=1}: where each instrument stands and every change after. The default. */
        SUBSCRIBE,
        /**
         * {@code 263=0}: where each stands only, for a venue that refuses a
         * subscription; changes are what it sends unasked.
         */
        SNAPSHOT
    }

    /**
     * Where the market is.
     *
     * @param host           host name or address
     * @param orderEntryPort its FIX order-entry port; in shared mode,
     *                       the one port
     * @param marketDataPort its FIX market-data port; zero in shared mode
     * @param compId         the CompID the market answers to
     */
    public record MarketAddress(String host, int orderEntryPort, int marketDataPort, String compId) {

        /**
         * Checks the host and CompID are given.
         *
         * @param host           host name or address
         * @param orderEntryPort its FIX order-entry port
         * @param marketDataPort its FIX market-data port; zero in shared mode
         * @param compId         the CompID the market answers to
         */
        public MarketAddress {
            Objects.requireNonNull(host, "host");
            Objects.requireNonNull(compId, "compId");
        }
    }

    /**
     * What each agent's sessions are called.
     *
     * @param pattern     the rule for an agent with no name of its own:
     *                    text in which {@code {n}} stands for a running
     *                    number across all agents, {@code {population}}
     *                    for the agent's population, and {@code {index}}
     *                    for its index in it
     * @param firstNumber the first agent's {@code {n}}
     * @param names       names given to individual agents, which take
     *                    precedence over the pattern
     */
    public record SessionNaming(String pattern, int firstNumber, List<SessionName> names) {

        /**
         * Checks the pattern is given, and copies the names.
         *
         * @param pattern     the rule for an agent with no name of its own
         * @param firstNumber the first agent's {@code {n}}
         * @param names       names given to individual agents
         */
        public SessionNaming {
            Objects.requireNonNull(pattern, "pattern");
            names = List.copyOf(names);
        }

        String patternName(final String population, final int index, final int ordinal) {
            return pattern.replace("{n}", Integer.toString(firstNumber + ordinal))
                    .replace("{population}", population)
                    .replace("{index}", Integer.toString(index));
        }
    }

    /**
     * How the simulator starts the market (F-010 R-05): as a separate
     * process, from the market's executable jar. Relative paths are
     * relative to the directory of the deployment file.
     *
     * @param jar                the jar, or {@code null} when {@code
     *                           release} names it
     * @param release            a release of the market whose jar is
     *                           taken from the local Maven repository,
     *                           {@code com.soliscode:market-app:<release>:jar:boot},
     *                           or {@code null} when {@code jar} names it
     * @param settings           the market's own settings, passed through
     *                           ({@code market.yaml})
     * @param readyTimeoutNanos  how long the market has to become ready
     * @param stopTimeoutNanos   how long the market has to exit once asked
     *                           to stop, before it is killed
     * @param heap               the market's maximum heap, as the JVM's
     *                           {@code -Xmx} takes it: {@code 1g}, {@code 512m}
     */
    public record MarketLaunch(@Nullable Path jar, @Nullable String release, Path settings,
                               long readyTimeoutNanos, long stopTimeoutNanos, String heap) {

        /** The settings file when a deployment names none. */
        public static final String DEFAULT_SETTINGS = "market.yaml";
        /** How long the market has to become ready when a deployment gives no limit: 60 s. */
        public static final long DEFAULT_READY_TIMEOUT_NANOS = 60_000_000_000L;
        /** How long the market has to exit when a deployment gives no limit: 30 s. */
        public static final long DEFAULT_STOP_TIMEOUT_NANOS = 30_000_000_000L;
        /** The market's maximum heap when a deployment gives none. */
        public static final String DEFAULT_HEAP = "1g";

        /**
         * Checks exactly one of the jar and the release is given, and the timeouts are positive.
         *
         * @param jar               the jar, or {@code null} when {@code release} names it
         * @param release           a release of the market, or {@code null} when {@code jar} names it
         * @param settings          the market's own settings
         * @param readyTimeoutNanos how long the market has to become ready; positive
         * @param stopTimeoutNanos  how long the market has to exit once asked to stop; positive
         * @param heap              the market's maximum heap, as {@code -Xmx} takes it
         * @throws IllegalArgumentException if both or neither of the jar and release is given, or a timeout
         *                                  is not positive
         */
        public MarketLaunch {
            if ((jar == null) == (release == null)) {
                throw new IllegalArgumentException("exactly one of jar and release must be given");
            }
            Objects.requireNonNull(settings, "settings");
            Objects.requireNonNull(heap, "heap");
            if (readyTimeoutNanos <= 0L || stopTimeoutNanos <= 0L) {
                throw new IllegalArgumentException("timeouts must be positive");
            }
        }
    }

    /**
     * A name given to one agent.
     *
     * @param population the agent's population
     * @param index      its index in that population
     * @param name       its name
     * @param partyId    the id the market knows its firm by (T-0122, F-009 R-10); null for none
     */
    public record SessionName(String population, int index, String name, @Nullable String partyId) {

        /**
         * Checks the population and name are given.
         *
         * @param population the agent's population
         * @param index      its index in that population
         * @param name       its name
         * @param partyId    the id the market knows its firm by, or {@code null} for none
         */
        public SessionName {
            Objects.requireNonNull(population, "population");
            Objects.requireNonNull(name, "name");
        }

        /**
         * A name with no party id.
         *
         * @param populationArg the agent's population
         * @param indexArg      its index in that population
         * @param nameArg       its name
         */
        public SessionName(final String populationArg, final int indexArg, final String nameArg) {
            this(populationArg, indexArg, nameArg, null);
        }
    }
}

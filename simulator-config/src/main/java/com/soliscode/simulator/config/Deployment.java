/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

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
        orderEntryProblems(scenario, problems);
        fixpPortProblems(scenario, problems);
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
            final AgentProtocols agent = protocols.of(ownProtocols(population.name()));
            if (!agent.orderEntry().name().equals(agent.marketData().name())) {
                problems.add(new Problem("deployment.protocols", "population " + population.name() + " would speak "
                        + agent.orderEntry().name() + " for order entry and " + agent.marketData().name()
                        + " for market data, but in shared mode one session carries both"));
            }
        }
    }

    /**
     * What a population's order-entry protocol cannot carry or hold (T-0138, F-009 R-11): an RFQ kind on a
     * protocol without RFQ; requests for trading status on order entry beside one without them; and, for a
     * market already running, a symbol longer than the protocol holds and a tick with more decimals than its
     * prices. A launched market's instruments are checked by its configuration, every one of them.
     */
    private void orderEntryProblems(final Scenario scenario, final List<Problem> problems) {
        for (final PopulationSpec population : scenario.populations()) {
            final int own = ownOrderEntry(population.name());
            final String at = own < 0 ? "deployment.protocols.order_entry"
                    : "deployment.protocols.populations[" + own + "].order_entry";
            final Protocol orderEntry = protocols.of(ownProtocols(population.name())).orderEntry();
            final Traits traits = orderEntry.traits();
            final String spoken = "its order entry, " + orderEntry.name();
            if (!traits.carriesRfq()
                    && (population.kind() == AgentKind.RFQ_REQUESTER || population.kind() == AgentKind.RFQ_DEALER)) {
                problems.add(new Problem(at, "population " + population.name() + " is "
                        + population.kind().scenarioName() + ", which trades by RFQ, and " + spoken
                        + ", cannot carry RFQ"));
            }
            if (!traits.carriesTradingStatus() && statusRequests == StatusRequests.ORDER_ENTRY) {
                problems.add(new Problem("deployment.sessions.status_requests", "population " + population.name()
                        + "'s order entry, " + orderEntry.name() + ", cannot carry requests for trading status; "
                        + "give market_data or none"));
            }
            asciiProblems(population, at, spoken, traits, problems);
            reservedProblems(scenario, at, "the order entry of population " + population.name() + ", "
                    + orderEntry.name(), traits.checkSymbol(), problems);
            if (launch == null) {
                instrumentProblems(scenario, population, at, spoken, traits, problems);
            }
        }
    }

    /**
     * An instrument of the scenario, whoever trades it, named as the symbol of a population's check of order
     * entry (F-003 R-18): it would be priced at the check's tick, and the check would trade. Said once for
     * each place and symbol.
     */
    private static void reservedProblems(final Scenario scenario, final String at, final String spoken,
                                         final String checkSymbol, final List<Problem> problems) {
        if (checkSymbol.isEmpty()) {
            return;
        }
        for (final Scenario.InstrumentSpec instrument : scenario.instruments()) {
            final Problem problem = new Problem(at, "the scenario lists " + checkSymbol + ", the symbol the "
                    + "connector's check of order entry on " + spoken + ", is sent with; it is reserved, and no "
                    + "instrument may take it");
            if (instrument.id().equals(checkSymbol) && !problems.contains(problem)) {
                problems.add(problem);
            }
        }
    }

    /**
     * A population's symbols with a character its order entry cannot carry (T-0138): for a launched market and
     * a running one alike, since an SBE encoder writes such a character as another.
     */
    private static void asciiProblems(final PopulationSpec population, final String at, final String spoken,
                                      final Traits traits, final List<Problem> problems) {
        if (!traits.asciiSymbols()) {
            return;
        }
        for (final String id : population.instruments()) {
            if (!id.chars().allMatch(c -> c >= ' ' && c <= '~')) {
                problems.add(new Problem(at, "population " + population.name() + " trades " + id
                        + ", which has a character other than printable US-ASCII, and " + spoken
                        + ", holds only those in a symbol"));
            }
        }
    }

    /**
     * Whether some agent of the scenario has order entry on the market's binary order-entry port (T-0138): a
     * population's own protocol, or the default for one that names none.
     *
     * @param scenario the scenario
     * @return true if some population's order entry dials the binary port
     */
    public boolean dialsFixpPort(final Scenario scenario) {
        for (final PopulationSpec population : scenario.populations()) {
            if (protocols.of(ownProtocols(population.name())).orderEntry().traits().dialsFixpPort()) {
                return true;
            }
        }
        return false;
    }

    /**
     * The binary order-entry port against the scenario (T-0138, F-009 R-02): a market already running must
     * give {@code port_fixp} when some population's order entry goes to it, and neither form may give one
     * when none does, so that nothing is probed or set up for no agent.
     */
    private void fixpPortProblems(final Scenario scenario, final List<Problem> problems) {
        final boolean needed = dialsFixpPort(scenario);
        final String why = "no population's order entry is a protocol on the market's binary order-entry port, "
                + "such as fixp-1.1, so there is none to give; remove it";
        if (launch != null) {
            if (!needed && market.fixpPort() != 0) {
                problems.add(new Problem("deployment.market.launch.ports.fixp", why));
            }
        } else if (needed && market.fixpPort() == 0) {
            problems.add(new Problem("deployment.market.connect_to", "a population's order entry is fixp-1.1, so "
                    + "give port_fixp, the market's binary order-entry port, as well as port_a"));
        } else if (!needed && market.fixpPort() != 0) {
            problems.add(new Problem("deployment.market.connect_to.port_fixp", why));
        }
    }

    /** A population's symbols longer than its order entry holds, and ticks finer than its prices. */
    private static void instrumentProblems(final Scenario scenario, final PopulationSpec population,
                                           final String at, final String spoken, final Traits traits,
                                           final List<Problem> problems) {
        for (final String id : population.instruments()) {
            if (traits.symbolLength() > 0 && id.length() > traits.symbolLength()) {
                problems.add(new Problem(at, "population " + population.name() + " trades " + id + ", of "
                        + id.length() + " characters, and " + spoken + ", holds a symbol of at most "
                        + traits.symbolLength()));
            }
            final BigDecimal tick = BigDecimal.valueOf(scenario.instrument(id).tickSize()).stripTrailingZeros();
            if (traits.priceDecimals() > 0 && tick.scale() > traits.priceDecimals()) {
                problems.add(new Problem(at, "population " + population.name() + " trades " + id
                        + ", whose tick_size, " + tick.toPlainString() + ", has more than the "
                        + traits.priceDecimals() + " decimals " + spoken + ", holds a price to"));
            }
        }
    }

    /** The population's own entry under {@code protocols.populations}, the first if it has two; null for none. */
    private @Nullable PopulationProtocols ownProtocols(final String population) {
        for (final PopulationProtocols given : protocols.populations()) {
            if (given.population().equals(population)) {
                return given;
            }
        }
        return null;
    }

    /** Where the population's own order-entry protocol is under {@code protocols.populations}; -1 for none. */
    private int ownOrderEntry(final String population) {
        final List<PopulationProtocols> given = protocols.populations();
        for (int i = 0; i < given.size(); i++) {
            if (given.get(i).population().equals(population)) {
                return given.get(i).orderEntry() != null ? i : -1;
            }
        }
        return -1;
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
     * A protocol as the deployment gives it: its name, the settings
     * given for it, by key, as text, and what it carries and holds. The
     * loader has checked the name and settings against the build's
     * {@link ProtocolCatalog}, and taken the traits from it.
     *
     * @param name     the protocol's name, such as {@code fix-4.4}
     * @param settings the settings given, by key
     * @param traits   what it carries and holds in its role (T-0138)
     */
    public record Protocol(String name, Map<String, String> settings, Traits traits) {

        /** What every session spoke before T-0136, and speaks unless the deployment says otherwise. */
        public static final Protocol FIX_4_4 = new Protocol("fix-4.4", Map.of());
        /** The market-data setting for one request per instrument or one for all. */
        public static final String REQUESTS = "requests";
        /** The {@code fixp-1.1} setting that names the application schema (T-0138). */
        public static final String APPLICATION = "application";
        /** The {@code fixp-1.1} setting that gives the keepalive interval the session asks for (T-0138). */
        public static final String KEEPALIVE_INTERVAL = "keepalive_interval";
        /** The shortest {@value #KEEPALIVE_INTERVAL}, in milliseconds: the connector's (F-003 R-33). */
        public static final long MIN_KEEPALIVE_MILLIS = 100L;
        /** The longest {@value #KEEPALIVE_INTERVAL}, in milliseconds: an hour, the connector's (F-003 R-33). */
        public static final long MAX_KEEPALIVE_MILLIS = 3_600_000L;

        /**
         * Checks the protocol is named and has its traits, and copies its settings.
         *
         * @param name     the protocol's name
         * @param settings the settings given, by key
         * @param traits   what it carries and holds
         */
        public Protocol {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(traits, "traits");
            settings = Map.copyOf(settings);
        }

        /**
         * A protocol with FIX's traits: one that carries everything and holds any symbol and price.
         *
         * @param nameArg     the protocol's name
         * @param settingsArg the settings given, by key
         */
        public Protocol(final String nameArg, final Map<String, String> settingsArg) {
            this(nameArg, settingsArg, Traits.FIX);
        }

        /**
         * Equal to another protocol of the same name and settings: its traits follow from those, as the
         * build's catalog gives them, so a {@code fix-4.4} the loader made is {@link #FIX_4_4}.
         *
         * @param other the other object
         * @return whether it is a protocol of the same name and settings
         */
        @Override
        public boolean equals(final @Nullable Object other) {
            return other instanceof Protocol that && name.equals(that.name) && settings.equals(that.settings);
        }

        /**
         * A hash of the name and the settings, as {@link #equals} compares.
         *
         * @return the hash
         */
        @Override
        public int hashCode() {
            return Objects.hash(name, settings);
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

        /**
         * The keepalive interval its {@value #KEEPALIVE_INTERVAL} gives, in nanoseconds, or {@code otherwise}.
         *
         * @param otherwise the interval when the protocol gives none, in nanoseconds
         * @return the interval, in nanoseconds
         */
        public long keepaliveNanos(final long otherwise) {
            final String given = settings.get(KEEPALIVE_INTERVAL);
            return given == null ? otherwise : Durations.parseNanos(given);
        }
    }

    /**
     * What a protocol carries and holds in a role (T-0138, F-009 R-11),
     * as the build's {@link ProtocolCatalog} says, for the checks of a
     * deployment against a scenario.
     *
     * @param carriesRfq           whether its order entry carries requests for quotes and quotes
     * @param carriesTradingStatus whether its order entry carries requests for trading status
     * @param symbolLength         the longest symbol it holds; 0 for no limit
     * @param priceDecimals        the most decimals its prices hold; 0 for no limit
     * @param dialsFixpPort        whether its sessions go to the market's binary order-entry port, {@code
     *                             connect_to.port_fixp}, not the FIX one
     * @param requiredSettings     the settings it must be given
     * @param checkSymbol          the symbol of the connector's check of order entry on it (F-003 R-18), which
     *                             no scenario instrument may take; empty if not known
     * @param asciiSymbols         whether its symbols hold printable US-ASCII only
     */
    public record Traits(boolean carriesRfq, boolean carriesTradingStatus, int symbolLength, int priceDecimals,
                         boolean dialsFixpPort, Set<String> requiredSettings, String checkSymbol,
                         boolean asciiSymbols) {

        /** FIX's: it carries everything, holds any symbol and price, and needs no setting. */
        public static final Traits FIX = new Traits(true, true, 0, 0, false, Set.of());

        /**
         * Checks the limits are not negative, and copies the required settings.
         *
         * @param carriesRfq           whether its order entry carries RFQ
         * @param carriesTradingStatus whether its order entry carries requests for trading status
         * @param symbolLength         the longest symbol it holds; 0 for no limit
         * @param priceDecimals        the most decimals its prices hold; 0 for no limit
         * @param dialsFixpPort        whether its sessions go to the market's binary order-entry port
         * @param requiredSettings     the settings it must be given
         * @param checkSymbol          the symbol of the check of order entry on it; empty if not known
         * @param asciiSymbols         whether its symbols hold printable US-ASCII only
         * @throws IllegalArgumentException if a limit is negative
         */
        public Traits {
            if (symbolLength < 0 || priceDecimals < 0) {
                throw new IllegalArgumentException("limits are 0 for none or positive, were: " + symbolLength
                        + " and " + priceDecimals);
            }
            requiredSettings = Set.copyOf(requiredSettings);
            Objects.requireNonNull(checkSymbol, "checkSymbol");
        }

        /**
         * Traits whose check of order entry is not known.
         *
         * @param carriesRfqArg           whether its order entry carries RFQ
         * @param carriesTradingStatusArg whether its order entry carries requests for trading status
         * @param symbolLengthArg         the longest symbol it holds; 0 for no limit
         * @param priceDecimalsArg        the most decimals its prices hold; 0 for no limit
         * @param dialsFixpPortArg        whether its sessions go to the market's binary order-entry port
         * @param requiredSettingsArg     the settings it must be given
         */
        public Traits(final boolean carriesRfqArg, final boolean carriesTradingStatusArg, final int symbolLengthArg,
                      final int priceDecimalsArg, final boolean dialsFixpPortArg,
                      final Set<String> requiredSettingsArg) {
            this(carriesRfqArg, carriesTradingStatusArg, symbolLengthArg, priceDecimalsArg, dialsFixpPortArg,
                    requiredSettingsArg, "", false);
        }

        /**
         * Traits whose symbols hold any character.
         *
         * @param carriesRfqArg           whether its order entry carries RFQ
         * @param carriesTradingStatusArg whether its order entry carries requests for trading status
         * @param symbolLengthArg         the longest symbol it holds; 0 for no limit
         * @param priceDecimalsArg        the most decimals its prices hold; 0 for no limit
         * @param dialsFixpPortArg        whether its sessions go to the market's binary order-entry port
         * @param requiredSettingsArg     the settings it must be given
         * @param checkSymbolArg          the symbol of the check of order entry on it; empty if not known
         */
        public Traits(final boolean carriesRfqArg, final boolean carriesTradingStatusArg, final int symbolLengthArg,
                      final int priceDecimalsArg, final boolean dialsFixpPortArg,
                      final Set<String> requiredSettingsArg, final String checkSymbolArg) {
            this(carriesRfqArg, carriesTradingStatusArg, symbolLengthArg, priceDecimalsArg, dialsFixpPortArg,
                    requiredSettingsArg, checkSymbolArg, false);
        }

        /**
         * These traits with the symbol of the check of order entry.
         *
         * @param symbol the check's symbol
         * @return a copy with it
         */
        public Traits withCheckSymbol(final String symbol) {
            return new Traits(carriesRfq, carriesTradingStatus, symbolLength, priceDecimals, dialsFixpPort,
                    requiredSettings, symbol, asciiSymbols);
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
     * @param fixpPort       its binary order-entry port, FIXP 1.1
     *                       (T-0138); zero for none, or for a launched
     *                       market that chooses it
     * @param compId         the CompID the market answers to
     */
    public record MarketAddress(String host, int orderEntryPort, int marketDataPort, int fixpPort, String compId) {

        /**
         * Checks the host and CompID are given.
         *
         * @param host           host name or address
         * @param orderEntryPort its FIX order-entry port
         * @param marketDataPort its FIX market-data port; zero in shared mode
         * @param fixpPort       its binary order-entry port; zero for none
         * @param compId         the CompID the market answers to
         */
        public MarketAddress {
            Objects.requireNonNull(host, "host");
            Objects.requireNonNull(compId, "compId");
        }

        /**
         * A market without binary order entry.
         *
         * @param hostArg           host name or address
         * @param orderEntryPortArg its FIX order-entry port
         * @param marketDataPortArg its FIX market-data port; zero in shared mode
         * @param compIdArg         the CompID the market answers to
         */
        public MarketAddress(final String hostArg, final int orderEntryPortArg, final int marketDataPortArg,
                             final String compIdArg) {
            this(hostArg, orderEntryPortArg, marketDataPortArg, 0, compIdArg);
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

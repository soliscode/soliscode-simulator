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
        @Nullable MarketLaunch launch) {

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

    public Deployment {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(sessionMode, "sessionMode");
        Objects.requireNonNull(market, "market");
        Objects.requireNonNull(marketDataRequests, "marketDataRequests");
        Objects.requireNonNull(statusRequests, "statusRequests");
        Objects.requireNonNull(statusRequestType, "statusRequestType");
        Objects.requireNonNull(naming, "naming");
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
     */
    public static Deployment local(final MarketAddress market,
                                   final MarketDataRequests marketDataRequests,
                                   final String sessionPrefix,
                                   final int firstNumber) {
        return new Deployment("command line", SessionMode.SPLIT, DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                DEFAULT_UNREACHABLE_LIMIT_NANOS, market, marketDataRequests, StatusRequests.ORDER_ENTRY,
                StatusRequestType.SUBSCRIBE, new SessionNaming(sessionPrefix + "{n}", firstNumber, List.of()), null);
    }

    /** This deployment with the market at another address: a launched market, once its ports are chosen. */
    public Deployment withMarket(final MarketAddress address) {
        return new Deployment(source, sessionMode, heartbeatIntervalSeconds, unreachableLimitNanos, address,
                marketDataRequests, statusRequests, statusRequestType, naming, launch);
    }

    /**
     * The name of every agent the scenario asks for, in the scenario's
     * order: populations in file order, each population by index. An
     * agent's name is its id and the stem of its FIX sessions.
     *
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
        if (!problems.isEmpty()) {
            throw new DeploymentException(source, problems);
        }
        return names;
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
        public static final long DEFAULT_READY_TIMEOUT_NANOS = 60_000_000_000L;
        public static final long DEFAULT_STOP_TIMEOUT_NANOS = 30_000_000_000L;
        public static final String DEFAULT_HEAP = "1g";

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
     */
    public record SessionName(String population, int index, String name) {

        public SessionName {
            Objects.requireNonNull(population, "population");
            Objects.requireNonNull(name, "name");
        }
    }
}

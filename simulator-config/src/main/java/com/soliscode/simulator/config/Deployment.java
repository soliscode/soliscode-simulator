package com.soliscode.simulator.config;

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
 * @param market             the market's address
 * @param marketDataRequests how a subscription to several instruments
 *                           is requested
 * @param naming             what each agent's sessions are called
 */
public record Deployment(
        String source,
        SessionMode sessionMode,
        int heartbeatIntervalSeconds,
        MarketAddress market,
        MarketDataRequests marketDataRequests,
        SessionNaming naming) {

    /** The pattern used when a deployment gives none: {@code SIM_AGENT1}, {@code SIM_AGENT2}, ... */
    public static final String DEFAULT_NAME_PATTERN = "SIM_AGENT{n}";
    /** The heartbeat interval used when a deployment gives none: the FIX 4.4 convention. */
    public static final int DEFAULT_HEARTBEAT_INTERVAL_SECONDS = 30;
    /** The longest heartbeat interval a deployment may ask for. */
    public static final int MAX_HEARTBEAT_INTERVAL_SECONDS = 3_600;
    /** The CompID assumed for the market when a deployment gives none. */
    public static final String DEFAULT_MARKET_COMP_ID = "MARKET";

    public Deployment {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(sessionMode, "sessionMode");
        Objects.requireNonNull(market, "market");
        Objects.requireNonNull(marketDataRequests, "marketDataRequests");
        Objects.requireNonNull(naming, "naming");
        if (heartbeatIntervalSeconds < 1 || heartbeatIntervalSeconds > MAX_HEARTBEAT_INTERVAL_SECONDS) {
            throw new IllegalArgumentException("heartbeatIntervalSeconds must be between 1 and "
                    + MAX_HEARTBEAT_INTERVAL_SECONDS + ", was: " + heartbeatIntervalSeconds);
        }
    }

    /**
     * A deployment without a file: split sessions to a market at the
     * given address, agents named by a prefix and a running number,
     * the default heartbeat interval.
     */
    public static Deployment local(final MarketAddress market,
                                   final MarketDataRequests marketDataRequests,
                                   final String sessionPrefix,
                                   final int firstNumber) {
        return new Deployment("command line", SessionMode.SPLIT, DEFAULT_HEARTBEAT_INTERVAL_SECONDS, market,
                marketDataRequests,
                new SessionNaming(sessionPrefix + "{n}", firstNumber, List.of()));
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

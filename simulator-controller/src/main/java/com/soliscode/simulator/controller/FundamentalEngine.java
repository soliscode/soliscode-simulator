/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.controller;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.PrivateSignal;

/**
 * The controller's model of what each instrument is worth (ADR-006,
 * F-006): an Ornstein-Uhlenbeck process per instrument, which
 * exogenous events can move by a jump, and of which chosen agents
 * receive private noisy observations.
 *
 * <p>Instruments may also load on common factors (T-0081): each factor
 * is one random walk, a standard Brownian motion in seconds, shared by
 * every instrument that loads on it. An instrument's value is its own
 * process plus, for each factor, its loading times the factor, so two
 * instruments loading on a factor with the same sign move together. A
 * factor is advanced, exactly, to the latest time any instrument is
 * read at; it does not run backwards.
 *
 * <p>The process is the controller's and stays here. An agent never
 * holds a reference to the engine; all it ever receives is a {@link
 * PrivateSignal} in its mailbox carrying an observation — the value
 * plus that agent's own noise. Even an agent configured with no noise
 * gets an observation, not the state. {@link #value} is for the
 * controller's own use: reporting, and tests.
 *
 * <p>Nothing here ticks. A process is brought up to date only when
 * something needs its value — an observation falling due, a jump, a
 * read — and is drawn exactly over whatever time has passed, so the
 * cost follows the number of observations and not the passage of
 * simulated time.
 *
 * <p>Observations are produced on the thread that advances the {@link
 * SimulationClock}. Methods are synchronised so that the controller
 * may configure and read the engine from another thread.
 */
public final class FundamentalEngine {

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final SimulationClock clock;
    private final MailboxSink mailbox;
    private final Random seeds;
    private final Map<String, FundamentalProcess> processes = new HashMap<>();
    private final Map<String, Map<String, Double>> loadings = new HashMap<>();
    private final Map<String, Factor> factors = new HashMap<>();
    private final List<Subscription> subscriptions = new ArrayList<>();
    private boolean stopped;
    private long observationsDelivered;

    /**
     * An engine with no instruments yet.
     *
     * @param clockArg   simulated time and scheduling
     * @param mailboxArg where observations are delivered
     * @param seedsArg   source of the seeds for each instrument's
     *                   shocks and each subscription's noise
     */
    public FundamentalEngine(final SimulationClock clockArg, final MailboxSink mailboxArg, final Random seedsArg) {
        this.clock = Objects.requireNonNull(clockArg, "clock");
        this.mailbox = Objects.requireNonNull(mailboxArg, "mailbox");
        this.seeds = Objects.requireNonNull(seedsArg, "seeds");
    }

    /**
     * Start an instrument's process at the current simulated time, loading on no common factor.
     *
     * @param instrument the instrument, which must not have a process yet
     * @param parameters its process
     */
    public synchronized void addInstrument(final String instrument, final FundamentalParameters parameters) {
        addInstrument(instrument, parameters, Map.of());
    }

    /**
     * Start an instrument's process at the current simulated time.
     *
     * @param instrument     the instrument, which must not have a process yet
     * @param parameters     its own process
     * @param factorLoadings its loading on each common factor, by name:
     *                       how far its value moves, in its own units, for
     *                       a move of the factor of one standard deviation
     *                       over a second; signed. A factor first named
     *                       here starts now, at zero
     */
    public synchronized void addInstrument(final String instrument, final FundamentalParameters parameters,
                                           final Map<String, Double> factorLoadings) {
        Objects.requireNonNull(instrument, "instrument");
        Objects.requireNonNull(parameters, "parameters");
        Objects.requireNonNull(factorLoadings, "factorLoadings");
        if (processes.containsKey(instrument)) {
            throw new IllegalArgumentException("instrument already has a fundamental process: " + instrument);
        }
        for (final Map.Entry<String, Double> loading : factorLoadings.entrySet()) {
            final double value = loading.getValue();
            if (Double.isNaN(value) || Double.isInfinite(value)) {
                throw new IllegalArgumentException("the loading of " + instrument + " on " + loading.getKey()
                        + " must be finite, was: " + value);
            }
        }
        processes.put(instrument, new FundamentalProcess(
                parameters, new Random(seeds.nextLong()), clock.currentTime()));
        for (final String factor : factorLoadings.keySet()) {
            factors.computeIfAbsent(factor, name -> new Factor(new Random(seeds.nextLong()), clock.currentTime()));
        }
        loadings.put(instrument, Map.copyOf(factorLoadings));
    }

    /**
     * The instrument's fundamental value at the current simulated time.
     * For the controller only: agents are not given this.
     *
     * @param instrument an instrument with a process
     * @return its value now, in ticks
     */
    public synchronized double value(final String instrument) {
        return valueAt(instrument, clock.currentTime());
    }

    /**
     * The instrument's fundamental value as the engine last computed it,
     * at an observation or a call of {@link #value} (#116). It draws no
     * random number and moves nothing, so asking for it, however often and
     * whenever, leaves every path as the seed makes it; {@link #value}
     * would advance the process to the moment asked. As old as the last
     * computation: here, the instrument's last observation. For the
     * report only: agents are not given this.
     *
     * @param instrument an instrument with a process
     * @return its value as last computed, in ticks
     */
    public synchronized double lastValue(final String instrument) {
        // Neither the process nor a factor moves for a time not after the one it has reached.
        return valueAt(instrument, Long.MIN_VALUE);
    }

    /**
     * Move the instrument's value by {@code amount} at the current
     * simulated time, as a news event with a fundamental impact does.
     * The process continues from the new value.
     *
     * @param instrument an instrument with a process
     * @param amount     how far to move it, in ticks; finite
     * @return the value after the jump
     */
    public synchronized double applyJump(final String instrument, final double amount) {
        if (Double.isNaN(amount) || Double.isInfinite(amount)) {
            throw new IllegalArgumentException("jump must be finite, was: " + amount);
        }
        final long now = clock.currentTime();
        return process(instrument).jump(now, amount) + shared(instrument, now);
    }

    /**
     * Give an agent private observations of an instrument's value: the
     * value plus Gaussian noise of the given standard deviation, at
     * the given rate in simulated time. The first arrives one interval
     * from now.
     *
     * @param agent              the agent to deliver the observations to
     * @param instrument         an instrument with a process
     * @param noiseStdDev        the agent's observation noise; zero
     *                           means it observes the value itself
     * @param observationsPerSecond how often it observes; positive
     */
    public synchronized void subscribe(final AgentId agent,
                                       final String instrument,
                                       final double noiseStdDev,
                                       final double observationsPerSecond) {
        Objects.requireNonNull(agent, "agent");
        process(instrument);
        if (!(noiseStdDev >= 0.0) || Double.isInfinite(noiseStdDev)) {
            throw new IllegalArgumentException("noiseStdDev must be zero or positive, was: " + noiseStdDev);
        }
        if (!(observationsPerSecond > 0.0) || Double.isInfinite(observationsPerSecond)) {
            throw new IllegalArgumentException(
                    "observationsPerSecond must be positive, was: " + observationsPerSecond);
        }
        final long intervalNanos = Math.max(1L, Math.round(NANOS_PER_SECOND / observationsPerSecond));
        final Subscription subscription = new Subscription(
                agent, instrument, noiseStdDev, intervalNanos, new Random(seeds.nextLong()));
        subscriptions.add(subscription);
        scheduleNext(subscription, clock.currentTime());
    }

    /** Stop producing observations. Processes can still be read. */
    public synchronized void stop() {
        stopped = true;
    }

    /**
     * Number of observations delivered so far, across all subscriptions.
     *
     * @return the count of observations delivered
     */
    public synchronized long observationsDelivered() {
        return observationsDelivered;
    }

    private void scheduleNext(final Subscription subscription, final long fromNanos) {
        final long due = fromNanos + subscription.intervalNanos();
        clock.scheduleAt(due, () -> observe(subscription, due));
    }

    private synchronized void observe(final Subscription subscription, final long dueNanos) {
        if (stopped) {
            return;
        }
        // Stamped with the time it fell due, which is what the cadence promises,
        // even if the clock ran the task a little later.
        final double value = valueAt(subscription.instrument(), dueNanos);
        final double noise = subscription.noiseStdDev() == 0.0
                ? 0.0 : subscription.noiseStdDev() * subscription.rng().nextGaussian();
        mailbox.enqueue(subscription.agent(), new PrivateSignal(
                dueNanos, PrivateSignal.FUNDAMENTAL_OBSERVATION, subscription.instrument(), value + noise));
        observationsDelivered++;
        scheduleNext(subscription, dueNanos);
    }

    /** The instrument's own process at {@code nowNanos}, plus what the common factors give it. */
    private double valueAt(final String instrument, final long nowNanos) {
        return process(instrument).advanceTo(nowNanos) + shared(instrument, nowNanos);
    }

    /** The sum of the instrument's loadings times its factors, each brought to {@code nowNanos}. */
    private double shared(final String instrument, final long nowNanos) {
        final Map<String, Double> loaded = loadings.get(instrument);
        if (loaded == null || loaded.isEmpty()) {
            return 0.0;
        }
        double total = 0.0;
        for (final Map.Entry<String, Double> loading : loaded.entrySet()) {
            total += loading.getValue() * Objects.requireNonNull(factors.get(loading.getKey())).advanceTo(nowNanos);
        }
        return total;
    }

    private FundamentalProcess process(final String instrument) {
        final FundamentalProcess process = processes.get(Objects.requireNonNull(instrument, "instrument"));
        if (process == null) {
            throw new IllegalArgumentException("no fundamental process for instrument: " + instrument);
        }
        return process;
    }

    /**
     * A common factor: a standard Brownian motion in seconds of simulated
     * time, from zero when it starts, drawn exactly over each gap.
     */
    private static final class Factor {

        private final Random rng;
        private long asOfNanos;
        private double value;

        Factor(final Random rngArg, final long startNanos) {
            this.rng = rngArg;
            this.asOfNanos = startNanos;
        }

        /** The factor at {@code nowNanos}; at or before the last time computed, the value then. */
        double advanceTo(final long nowNanos) {
            if (nowNanos > asOfNanos) {
                value += Math.sqrt((nowNanos - asOfNanos) / NANOS_PER_SECOND) * rng.nextGaussian();
                asOfNanos = nowNanos;
            }
            return value;
        }
    }

    /** One agent's stream of observations of one instrument. */
    private record Subscription(
            AgentId agent, String instrument, double noiseStdDev, long intervalNanos, Random rng) { }
}

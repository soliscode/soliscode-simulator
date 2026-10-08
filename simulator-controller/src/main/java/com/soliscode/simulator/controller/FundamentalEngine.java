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
 * F-006): an independent Ornstein-Uhlenbeck process per instrument,
 * which exogenous events can move by a jump, and of which chosen
 * agents receive private noisy observations.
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
    private final Map<String, OrnsteinUhlenbeckProcess> processes = new HashMap<>();
    private final List<Subscription> subscriptions = new ArrayList<>();
    private boolean stopped;
    private long observationsDelivered;

    /**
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

    /** Start an instrument's process at the current simulated time. */
    public synchronized void addInstrument(final String instrument, final FundamentalParameters parameters) {
        Objects.requireNonNull(instrument, "instrument");
        Objects.requireNonNull(parameters, "parameters");
        if (processes.containsKey(instrument)) {
            throw new IllegalArgumentException("instrument already has a fundamental process: " + instrument);
        }
        processes.put(instrument, new OrnsteinUhlenbeckProcess(
                parameters, new Random(seeds.nextLong()), clock.currentTime()));
    }

    /**
     * The instrument's fundamental value at the current simulated time.
     * For the controller only: agents are not given this.
     */
    public synchronized double value(final String instrument) {
        return process(instrument).advanceTo(clock.currentTime());
    }

    /**
     * Move the instrument's value by {@code amount} at the current
     * simulated time, as a news event with a fundamental impact does.
     * The process continues from the new value.
     *
     * @return the value after the jump
     */
    public synchronized double applyJump(final String instrument, final double amount) {
        if (Double.isNaN(amount) || Double.isInfinite(amount)) {
            throw new IllegalArgumentException("jump must be finite, was: " + amount);
        }
        return process(instrument).jump(clock.currentTime(), amount);
    }

    /**
     * Give an agent private observations of an instrument's value: the
     * value plus Gaussian noise of the given standard deviation, at
     * the given rate in simulated time. The first arrives one interval
     * from now.
     *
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

    /** Number of observations delivered so far, across all subscriptions. */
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
        final double value = process(subscription.instrument()).advanceTo(dueNanos);
        final double noise = subscription.noiseStdDev() == 0.0
                ? 0.0 : subscription.noiseStdDev() * subscription.rng().nextGaussian();
        mailbox.enqueue(subscription.agent(), new PrivateSignal(
                dueNanos, PrivateSignal.FUNDAMENTAL_OBSERVATION, subscription.instrument(), value + noise));
        observationsDelivered++;
        scheduleNext(subscription, dueNanos);
    }

    private OrnsteinUhlenbeckProcess process(final String instrument) {
        final OrnsteinUhlenbeckProcess process = processes.get(Objects.requireNonNull(instrument, "instrument"));
        if (process == null) {
            throw new IllegalArgumentException("no fundamental process for instrument: " + instrument);
        }
        return process;
    }

    /** One agent's stream of observations of one instrument. */
    private record Subscription(
            AgentId agent, String instrument, double noiseStdDev, long intervalNanos, Random rng) { }
}

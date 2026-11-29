/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.kernel;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;

import org.jctools.queues.MpscArrayQueue;
import org.jctools.queues.MpscUnboundedArrayQueue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.InitContext;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.LifecycleState;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.StopEvent;
import com.soliscode.simulator.agent.api.WakeupEvent;

/**
 * Per-agent-process kernel: orchestrates the {@link Scheduler}, per-agent
 * mailboxes, and the {@link ForkJoinPool}-based drain dispatch with the
 * per-agent {@link AtomicBoolean} guard described in ADR-004.
 *
 * <p>Each agent has two lanes, and a drain empties the must-deliver
 * lane before it takes from the best-effort lane. The best-effort lane
 * is a bounded {@link MpscArrayQueue}: when it is full its oldest
 * event is dropped and counted. The must-deliver lane is an {@link
 * MpscUnboundedArrayQueue}: an event offered to it is never dropped
 * and never blocks its producer, and an agent whose backlog passes a
 * ceiling is failed (F-002 R-04). The {@code LatencyApplier} of
 * ADR-008 is not built.
 */
public final class AgentKernel implements MailboxSink {

    /** Default mailbox capacity per lane. Total per-agent capacity is 2x this. */
    public static final int DEFAULT_LANE_CAPACITY = 1024;
    /** Default window within which a second handler error fails an agent: 10 simulated seconds (F-002 R-08). */
    public static final long DEFAULT_ERROR_WINDOW_NANOS = 10_000_000_000L;
    /** Default must-deliver backlog past which an agent is failed as not draining (F-002 R-04). */
    public static final int DEFAULT_MUST_DELIVER_CEILING = 100_000;

    private static final String FAILURE_STOP_REASON = "failed";
    /** An agent's end, not yet claimed (T-0155). */
    private static final int LIVE = 0;
    /** A producer has failed the agent for its backlog: its stop is owed, to be given under its guard. */
    private static final int STOP_OWED = 1;
    /** The agent's last stop has been claimed, by its stopping or by its failing, never both. */
    private static final int ENDED = 2;

    private static final Logger LOG = LoggerFactory.getLogger(AgentKernel.class);

    private final Scheduler scheduler;
    private final ForkJoinPool fjp;
    private final Map<AgentId, AgentSlot> agents = new ConcurrentHashMap<>();
    /** Agents announced by {@link #expect} and not yet registered, with what has been sent to them meanwhile. */
    private final Map<AgentId, Held> expected = new ConcurrentHashMap<>();
    /** Agents the kernel has never heard of that something sent an event to; each is logged once. */
    private final Set<AgentId> reportedUnknown = ConcurrentHashMap.newKeySet();
    private final LongAdder droppedForUnknown = new LongAdder();
    private final int mustDeliverCapacity;
    private final int bestEffortCapacity;
    private final long errorWindowNanos;
    private final int mustDeliverCeiling;

    /**
     * A kernel with the default lane capacities, error window and backlog ceiling.
     *
     * @param schedulerArg the scheduler that owns simulated time and fires wakeups
     * @param fjpArg       the pool the agents' drains run on
     */
    public AgentKernel(final Scheduler schedulerArg, final ForkJoinPool fjpArg) {
        this(schedulerArg, fjpArg, DEFAULT_LANE_CAPACITY, DEFAULT_LANE_CAPACITY);
    }

    /**
     * A kernel with the given lane capacities, and the default error window and backlog ceiling.
     *
     * @param schedulerArg           the scheduler that owns simulated time and fires wakeups
     * @param fjpArg                 the pool the agents' drains run on
     * @param mustDeliverCapacityArg the must-deliver lane's nominal capacity
     * @param bestEffortCapacityArg  the best-effort lane's capacity
     */
    public AgentKernel(final Scheduler schedulerArg,
                       final ForkJoinPool fjpArg,
                       final int mustDeliverCapacityArg,
                       final int bestEffortCapacityArg) {
        this(schedulerArg, fjpArg, mustDeliverCapacityArg, bestEffortCapacityArg, DEFAULT_ERROR_WINDOW_NANOS);
    }

    /**
     * A kernel with the given lane capacities and error window, and a backlog ceiling of the
     * default or the must-deliver capacity, whichever is larger.
     *
     * @param schedulerArg           the scheduler that owns simulated time and fires wakeups
     * @param fjpArg                 the pool the agents' drains run on
     * @param mustDeliverCapacityArg the must-deliver lane's nominal capacity
     * @param bestEffortCapacityArg  the best-effort lane's capacity
     * @param errorWindowNanosArg simulated time within which a second
     *                            error thrown from an agent's handlers
     *                            fails the agent (F-002 R-08); zero
     *                            means only two errors at the same
     *                            instant do
     */
    public AgentKernel(final Scheduler schedulerArg,
                       final ForkJoinPool fjpArg,
                       final int mustDeliverCapacityArg,
                       final int bestEffortCapacityArg,
                       final long errorWindowNanosArg) {
        this(schedulerArg, fjpArg, mustDeliverCapacityArg, bestEffortCapacityArg, errorWindowNanosArg,
                Math.max(DEFAULT_MUST_DELIVER_CEILING, mustDeliverCapacityArg));
    }

    /**
     * A kernel with every setting given.
     *
     * @param schedulerArg           the scheduler that owns simulated time and fires wakeups
     * @param fjpArg                 the pool the agents' drains run on
     * @param mustDeliverCapacityArg the must-deliver lane's nominal
     *                            capacity: it grows past this without
     *                            dropping or blocking, and a backlog
     *                            beyond it is warned of once per agent
     * @param bestEffortCapacityArg  the best-effort lane's capacity; a
     *                            full lane drops its oldest event
     * @param errorWindowNanosArg see the five-argument constructor
     * @param mustDeliverCeilingArg must-deliver backlog past which an
     *                            agent is failed as not draining; at
     *                            least the nominal capacity
     * @throws IllegalArgumentException if the error window is negative, or the ceiling is below the
     *                                  must-deliver capacity
     */
    public AgentKernel(final Scheduler schedulerArg,
                       final ForkJoinPool fjpArg,
                       final int mustDeliverCapacityArg,
                       final int bestEffortCapacityArg,
                       final long errorWindowNanosArg,
                       final int mustDeliverCeilingArg) {
        this.scheduler = Objects.requireNonNull(schedulerArg, "scheduler");
        this.fjp = Objects.requireNonNull(fjpArg, "fjp");
        this.mustDeliverCapacity = mustDeliverCapacityArg;
        this.bestEffortCapacity = bestEffortCapacityArg;
        if (errorWindowNanosArg < 0L) {
            throw new IllegalArgumentException("errorWindowNanos must not be negative, was: " + errorWindowNanosArg);
        }
        this.errorWindowNanos = errorWindowNanosArg;
        if (mustDeliverCeilingArg < mustDeliverCapacityArg) {
            throw new IllegalArgumentException("mustDeliverCeiling must be at least the must-deliver capacity ("
                    + mustDeliverCapacityArg + "), was: " + mustDeliverCeilingArg);
        }
        this.mustDeliverCeiling = mustDeliverCeilingArg;
    }

    // ---- Time and wakeups -------------------------------------------------

    /**
     * Current simulated nanosecond timestamp.
     *
     * @return the scheduler's simulated time now
     */
    public long currentTime() {
        return scheduler.currentTime();
    }

    /**
     * The handle through which the agent {@code agent} reaches the
     * kernel: the time, and wakeups for that agent and no other. An
     * agent is given its own when it is registered. A connector made
     * for an agent before the agent is registered takes the same
     * handle, for the time.
     *
     * @param agent the agent the handle is for
     * @return a handle that wakes that agent alone
     */
    public KernelHandle handleFor(final AgentId agent) {
        Objects.requireNonNull(agent, "agent");
        return new AgentHandle(agent);
    }

    /**
     * Schedule a {@link WakeupEvent} for any agent. This is the
     * kernel's own method, for whoever runs the kernel. It is not on
     * {@link KernelHandle}, and agent code, which holds only its own
     * handle and never the kernel, cannot reach it (F-002 R-10).
     *
     * @param target     the agent to wake
     * @param delayNanos simulated nanoseconds from now to the wakeup
     * @param reasonTag  the tag handed back on the wakeup
     */
    public void scheduleWakeup(final AgentId target, final long delayNanos, final String reasonTag) {
        final long when = scheduler.currentTime() + delayNanos;
        // Scheduled wakeups dispatch *synchronously on the scheduler
        // thread* — DES semantics require simulated time to advance
        // event-by-event with each handler completing before the next
        // event fires. The FJP path is reserved for asynchronous
        // sources (connector, control plane) that arrive between
        // simulated-time advances.
        scheduler.scheduleAt(when, () -> deliverInline(target, new WakeupEvent(when, reasonTag)));
    }

    // ---- Agent registration + lifecycle ----------------------------------

    /**
     * Register an agent. The kernel wires its handle and runs the
     * {@code NEW → INITIALIZING → ... → READY} subset of the lifecycle
     * for this walking-skeleton v1 (no real connector, no real
     * subscription phase). {@code onInit} and {@code onStart} fire
     * synchronously here for simplicity; in later sessions the connector
     * phase will be asynchronous.
     *
     * @param agent the agent to register
     */
    public void register(final Agent agent) {
        Objects.requireNonNull(agent, "agent");
        final KernelHandle handle = handleFor(agent.id());
        AgentDriver.wireKernel(agent, handle);
        final AgentSlot slot = new AgentSlot(
                agent,
                new MpscUnboundedArrayQueue<>(mustDeliverCapacity),
                new MpscArrayQueue<>(bestEffortCapacity));
        // onInit and onStart are handlers like any other, so the agent's guard is held through
        // them: an event or wakeup that arrives meanwhile waits in the mailbox, and is handled
        // once onStart has returned (T-0061). Taken before the agent can be found.
        slot.running.set(true);
        if (agents.containsKey(agent.id())) {
            throw new IllegalStateException("Agent already registered: " + agent.id());
        }
        // What was sent to it while it was expected joins its mailbox before the agent can be found, so
        // that it comes ahead of anything later; it is handled once onStart has returned (T-0067).
        final Held held = expected.get(agent.id());
        if (held != null) {
            held.handOver(slot, this::offer);
        }
        if (agents.putIfAbsent(agent.id(), slot) != null) {
            throw new IllegalStateException("Agent already registered: " + agent.id());
        }
        expected.remove(agent.id());
        try {
            start(slot, handle);
        } finally {
            release(slot);
        }
    }

    /**
     * The {@code NEW → INITIALIZING → ... → READY} lifecycle drive,
     * synchronous for v1. Holds the guard. An agent failed for its
     * backlog meanwhile is left {@code FAILED} and goes no further: it
     * is given the stop it is owed when the guard is let go (T-0155).
     */
    private void start(final AgentSlot slot, final KernelHandle handle) {
        assert slot.running.get() : "an agent's start handlers run only under its guard";
        if (!advanceStart(slot, LifecycleState.INITIALIZING)) {
            return;
        }
        try {
            slot.agent.onInit(new InitContext(handle));
        } catch (final Throwable t) {
            handleErrorDuringStartup(slot, "onInit", t);
            return;
        }
        // Skip CONNECTING / SUBSCRIBING in v1 — there's no real
        // connector. Move directly to READY so the smoke test sees the
        // agent process wakeups.
        if (!advanceStart(slot, LifecycleState.CONNECTING) || !advanceStart(slot, LifecycleState.SUBSCRIBING)
                || !advanceStart(slot, LifecycleState.READY)) {
            return;
        }
        try {
            slot.agent.onStart(new StartContext(handle));
        } catch (final Throwable t) {
            handleErrorDuringStartup(slot, "onStart", t);
        }
    }

    /**
     * Announce an agent that will be registered, so that what is sent to
     * it before then is held and not dropped (T-0067). A run opens every
     * agent's connector before it registers any agent, and a connector
     * reports its state as it opens: those reports, and anything else
     * sent meanwhile, reach the agent after its {@code onStart}, in the
     * order they were sent. Does nothing for an agent already registered.
     *
     * @param id the agent that will be registered
     */
    public void expect(final AgentId id) {
        Objects.requireNonNull(id, "id");
        if (!agents.containsKey(id)) {
            final Held _ = expected.putIfAbsent(id, new Held());
        }
    }

    /**
     * Events dropped because they were addressed to an agent the kernel
     * had neither registered nor been told to {@link #expect}.
     *
     * @return the count, over every agent
     */
    public long droppedForUnknownAgents() {
        return droppedForUnknown.sum();
    }

    /**
     * Request graceful shutdown of an agent. Enqueues a {@link StopEvent}
     * which the drain task will deliver to {@code onStop}. After the
     * stop event is processed the agent transitions to {@code STOPPED}.
     *
     * @param target the agent to stop
     * @param reason why, handed to {@code onStop}; may be null
     */
    public void requestStop(final AgentId target, final @Nullable String reason) {
        final AgentSlot slot = agents.get(target);
        if (slot == null || slot.failed) {
            // A failed agent has had its stop already and takes no further events.
            return;
        }
        if (!slot.stopRequested.compareAndSet(false, true)) {
            // Asked already: one stop, one onStop.
            return;
        }
        // A failure published since the check above is kept: the stop is then dropped, as the agent has had
        // its one, or is owed it.
        final boolean _ = advance(slot, LifecycleState.STOPPING);
        enqueue(target, new StopEvent(scheduler.currentTime(), reason));
    }

    // ---- Event delivery ---------------------------------------------------

    /**
     * Enqueue an event for an agent and conditionally submit a drain
     * task. If a drain is already in progress, the in-flight drain
     * picks up the new event via the post-release re-check.
     */
    @Override
    public void enqueue(final AgentId target, final Event event) {
        AgentSlot slot = agents.get(target);
        if (slot == null) {
            final Held held = expected.get(target);
            if (held != null) {
                // Held until registration, or, once its events are handed over, sent on behind them.
                slot = held.holdOrRoute(event);
                if (slot == null) {
                    return;
                }
            } else {
                // Registered between the two looks, or never announced.
                slot = agents.get(target);
                if (slot == null) {
                    dropForUnknown(target, event);
                    return;
                }
            }
        }
        if (slot.failed) {
            slot.droppedAfterFailure.incrementAndGet();
            return;
        }
        if (isWithheld(slot, event)) {
            slot.droppedAfterStop.incrementAndGet();
            return;
        }
        offer(slot, event);
        final AgentSlot ready = slot;
        if (ready.running.compareAndSet(false, true)) {
            fjp.execute(() -> drain(ready));
        }
    }

    /** Put an event in the agent's lane for it. */
    private void offer(final AgentSlot slot, final Event event) {
        if (event.isMustDeliver()) {
            // Never dropped, and never blocks its producer: the lane grows. See F-002 R-04.
            slot.mustDeliverLane.offer(event);
            noteBacklog(slot, slot.mustDeliverLane.size());
        } else if (!slot.bestEffortLane.offer(event)) {
            // drop_oldest: poll the head and offer the new event.
            slot.bestEffortLane.poll();
            slot.overflowCount.incrementAndGet();
            if (!slot.bestEffortLane.offer(event)) {
                LOG.warn("Best-effort lane still full after drop for agent {}", slot.agent.id());
            }
        }
    }

    /** Count an event for an agent the kernel does not know, and log the first for each such agent. */
    private void dropForUnknown(final AgentId target, final Event event) {
        droppedForUnknown.increment();
        if (reportedUnknown.add(target)) {
            LOG.warn("Dropping events for unknown agent {}, the first a {}; later ones are counted, not logged",
                    target, event.getClass().getSimpleName());
        }
    }

    /**
     * Keep track of how far behind an agent is on must-deliver events.
     * Past the lane's nominal capacity it is warned of once. Past the
     * ceiling the agent is not draining and its backlog would otherwise
     * grow without limit, so it is failed: what is queued and what
     * arrives later is dropped and counted. This runs on a producer's
     * thread while the agent may be inside a handler: it is {@code
     * FAILED} at once, so that the handler sends nothing more, but its
     * stop is owed until it comes back, and only then is it {@link
     * #isDone} (T-0155). Failing and stopping claim the agent's end in
     * one word, so an agent that has had its stop is never failed after
     * it, and one failed in its stop handler gets no second stop.
     */
    private void noteBacklog(final AgentSlot slot, final int backlog) {
        if (backlog <= mustDeliverCapacity) {
            return;
        }
        slot.backlogHighWater.accumulateAndGet(backlog, Math::max);
        if (backlog > mustDeliverCeiling) {
            if (!slot.failed && slot.ending.compareAndSet(LIVE, STOP_OWED)) {
                slot.failed = true;
                LOG.error("Agent {} failed: {} must-deliver events are waiting for it, past the ceiling of {}. "
                                + "It is not draining its mailbox. Events for it are dropped from here on.",
                        slot.agent.id(), backlog, mustDeliverCeiling);
                transition(slot, LifecycleState.FAILED);
            }
        } else if (slot.backlogWarned.compareAndSet(false, true)) {
            LOG.warn("Agent {} is falling behind: {} must-deliver events are waiting for it, past the lane's "
                            + "nominal capacity of {}. None is dropped. It is failed if the backlog passes {}.",
                    slot.agent.id(), backlog, mustDeliverCapacity, mustDeliverCeiling);
        }
    }

    /**
     * The largest number of must-deliver events that have been waiting
     * for the agent at once, or zero if its backlog never passed the
     * lane's nominal capacity.
     *
     * @param target the agent
     * @return the high-water mark; zero for an agent not registered
     */
    public long mustDeliverBacklogHighWater(final AgentId target) {
        final AgentSlot slot = agents.get(target);
        return slot == null ? 0L : slot.backlogHighWater.get();
    }

    /**
     * Number of errors the agent's handlers have thrown (test/observability use).
     *
     * @param target the agent
     * @return the count; zero for an agent not registered
     */
    public long errorCount(final AgentId target) {
        final AgentSlot slot = agents.get(target);
        return slot == null ? 0L : slot.errorCount.get();
    }

    /**
     * Whether a stop keeps this event from the agent (F-002 R-05). Once
     * a stop has been requested only the market's reports on the agent's
     * own orders still reach it, so that fills are counted up to the
     * moment it stops, along with the stop itself. Once its stop handler
     * has run, nothing does.
     */
    private static boolean isWithheld(final AgentSlot slot, final Event event) {
        if (slot.stopped) {
            return true;
        }
        if (!slot.stopRequested.get()) {
            return false;
        }
        return !(event instanceof ExecutionReportEvent
                || event instanceof OrderCancelRejectEvent
                || event instanceof StopEvent);
    }

    /**
     * Number of events kept from the agent because a stop had been
     * requested or it had stopped. They are dropped without a log line
     * each.
     *
     * @param target the agent
     * @return the count; zero for an agent not registered
     */
    public long droppedAfterStop(final AgentId target) {
        final AgentSlot slot = agents.get(target);
        return slot == null ? 0L : slot.droppedAfterStop.get();
    }

    /**
     * Whether the agent's handlers are done for good: its stop handler
     * has run, or it has failed and had the stop a failing agent gets,
     * or it failed starting and was owed no stop (T-0155). It is set
     * once the agent's state is final, so the state read after it is the
     * one the agent ended in. Only then may another thread read
     * what the agent keeps for its handlers alone, such as a trading
     * agent's working orders. Its state does not say so on its own: an
     * agent failed for its backlog is {@code FAILED} while it may still
     * be inside a handler, with its stop to come.
     *
     * @param target the agent
     * @return true once the agent's handlers will not run again; false for an agent not registered
     */
    public boolean isDone(final AgentId target) {
        final AgentSlot slot = agents.get(target);
        return slot != null && slot.done;
    }

    /**
     * Number of events dropped because they were addressed to the agent after it failed.
     *
     * @param target the agent
     * @return the count; zero for an agent not registered
     */
    public long droppedAfterFailure(final AgentId target) {
        final AgentSlot slot = agents.get(target);
        return slot == null ? 0L : slot.droppedAfterFailure.get();
    }

    /**
     * Returns the current per-agent overflow counter value (test/observability use).
     *
     * @param target the agent
     * @return the count; zero for an agent not registered
     */
    public long overflowCount(final AgentId target) {
        final AgentSlot slot = agents.get(target);
        return slot == null ? 0L : slot.overflowCount.get();
    }

    /**
     * Deliver an event to an agent synchronously on the calling thread.
     * Used by the scheduler when firing wakeups under DES semantics; the
     * per-agent guard is still acquired so concurrent async delivery via
     * {@link #enqueue} is correctly serialised.
     *
     * <p>If the guard is already held (an async drain is in flight), the
     * event is added to the mailbox and the in-flight drain picks it up.
     */
    private void deliverInline(final AgentId target, final Event event) {
        final AgentSlot slot = agents.get(target);
        if (slot == null) {
            dropForUnknown(target, event);
            return;
        }
        if (slot.running.compareAndSet(false, true)) {
            try {
                dispatch(slot, event);
                // After the inline dispatch, drain any events that
                // arrived while we held the guard (e.g. async producers
                // racing with the scheduler).
                while (true) {
                    final Event next = poll(slot);
                    if (next == null) {
                        break;
                    }
                    dispatch(slot, next);
                }
            } finally {
                release(slot);
            }
        } else {
            // Async drain in flight; fall back to mailbox + post-release re-check.
            enqueue(target, event);
        }
    }

    // ---- Drain loop -------------------------------------------------------

    private void drain(final AgentSlot slot) {
        try {
            while (true) {
                final Event event = poll(slot);
                if (event == null) {
                    break;
                }
                dispatch(slot, event);
            }
        } finally {
            release(slot);
        }
    }

    /**
     * Give up the agent's guard. Post-release race re-check: a producer
     * may have enqueued while the guard was held, and found it taken.
     * Re-acquire and drain if so.
     */
    private void release(final AgentSlot slot) {
        // A producer can fail the agent for its backlog after the drain took the last event: the stop it is
        // owed is given all the same, with no event to give it on. A failure after this look is caught below.
        finishOwedStop(slot);
        slot.running.set(false);
        if (!slot.mustDeliverLane.isEmpty() || !slot.bestEffortLane.isEmpty() || slot.ending.get() == STOP_OWED) {
            if (slot.running.compareAndSet(false, true)) {
                fjp.execute(() -> drain(slot));
            }
        }
    }

    /**
     * Hand one event to the agent's handler. Called only while holding
     * the agent's guard. An error the handler throws is caught and
     * counted, and may fail the agent (F-002 R-08); an event for an
     * agent that has already failed is dropped.
     */
    private void dispatch(final AgentSlot slot, final Event event) {
        assert slot.running.get() : "an agent's handlers run only under its guard";
        if (slot.failed) {
            slot.droppedAfterFailure.incrementAndGet();
            finishOwedStop(slot);
            return;
        }
        // Checked again here: the event may have been queued, or scheduled, before the stop was asked for.
        if (isWithheld(slot, event)) {
            slot.droppedAfterStop.incrementAndGet();
            return;
        }
        try {
            AgentDriver.dispatch(slot.agent, event);
            // Lifecycle housekeeping: after a StopEvent is processed, transition to STOPPED.
            if (event instanceof StopEvent) {
                stopHandled(slot);
            }
        } catch (final Throwable t) {
            if (event instanceof StopEvent) {
                // Shutdown is not held up by a stop handler that throws: the agent is stopped all the same.
                slot.errorCount.incrementAndGet();
                LOG.error("Agent {} threw from its stop handler; stopped regardless", slot.agent.id(), t);
                stopHandled(slot);
            } else {
                handleHandlerError(slot, event, t);
            }
        }
    }

    @Nullable
    private Event poll(final AgentSlot slot) {
        final Event m = slot.mustDeliverLane.poll();
        if (m != null) {
            return m;
        }
        return slot.bestEffortLane.poll();
    }

    // ---- Lifecycle + error helpers ---------------------------------------

    /**
     * The agent's stop handler has run: it is {@code STOPPED}, and done.
     * If a producer failed it for its backlog while it was in that
     * handler, the stop it has just had is the one it was owed: it is
     * {@code FAILED} and is given no second stop (T-0155).
     */
    private void stopHandled(final AgentSlot slot) {
        slot.stopped = true;
        if (slot.ending.compareAndSet(LIVE, ENDED)) {
            transition(slot, LifecycleState.STOPPED);
        } else if (slot.ending.compareAndSet(STOP_OWED, ENDED)) {
            // The producer that claimed the end may not yet have said so: said here, before the agent is done.
            slot.failed = true;
            transition(slot, LifecycleState.FAILED);
        }
        // Done once the state is final, so that whoever finds it done reads the state it ended in.
        slot.done = true;
    }

    /**
     * Failed from a producer's thread for its backlog, which could not
     * run a handler: now that the agent has come back, under its guard,
     * it gets the stop every failing agent gets, once, and is done.
     */
    private void finishOwedStop(final AgentSlot slot) {
        if (slot.ending.compareAndSet(STOP_OWED, ENDED)) {
            // The producer that claimed the end may not yet have marked the agent failed: marked here, before
            // its stop, nothing more is delivered to it and the handler it is given sends nothing new.
            slot.failed = true;
            transition(slot, LifecycleState.FAILED);
            stopFailedAgent(slot);
            slot.done = true;
        }
    }

    /**
     * Move the agent to a state from one that is not final, by
     * compare-and-set, so that a failure a producer has published
     * meanwhile is never overwritten and whoever finds the agent done
     * reads {@code FAILED} (T-0155). False if the state was final.
     */
    private boolean advance(final AgentSlot slot, final LifecycleState newState) {
        while (true) {
            final LifecycleState from = slot.agent.state();
            if (from == LifecycleState.FAILED || from == LifecycleState.STOPPED) {
                return false;
            }
            if (AgentDriver.compareAndSetLifecycleState(slot.agent, from, newState)) {
                LOG.debug("Agent {} → {}", slot.agent.id(), newState);
                return true;
            }
        }
    }

    /**
     * A step of the start drive: taken only while no producer has
     * claimed the agent's end for its backlog. The claim comes before
     * the producer publishes {@code FAILED}, so the state alone could
     * let an agent failed a moment ago be started (T-0155).
     */
    private boolean advanceStart(final AgentSlot slot, final LifecycleState newState) {
        return slot.ending.get() == LIVE && advance(slot, newState);
    }

    private void transition(final AgentSlot slot, final LifecycleState newState) {
        AgentDriver.setLifecycleState(slot.agent, newState);
        LOG.debug("Agent {} → {}", slot.agent.id(), newState);
    }

    /**
     * The agent threw starting: it is {@code FAILED}. It is done at once,
     * unless a producer failed it for its backlog while it was starting:
     * then the stop it is owed is given when the guard is let go, and it
     * is done after that (T-0155).
     */
    private void handleErrorDuringStartup(final AgentSlot slot, final String phase, final Throwable t) {
        LOG.error("Agent {} threw during {}; transitioning to FAILED", slot.agent.id(), phase, t);
        slot.failed = true;
        transition(slot, LifecycleState.FAILED);
        if (slot.ending.compareAndSet(LIVE, ENDED)) {
            slot.done = true;
        }
    }

    /**
     * F-002 R-08. One error is logged and the agent carries on. A second
     * within the window of the one before it, whatever the agent handled
     * successfully in between, fails the agent. Called only while
     * holding the agent's guard, so the slot's error fields need no
     * synchronisation of their own.
     */
    private void handleHandlerError(final AgentSlot slot, final Event event, final Throwable t) {
        final long now = scheduler.currentTime();
        final String what = event.getClass().getSimpleName() + " at " + now + " ns (" + t + ")";
        final String previous = slot.lastError;
        final boolean secondWithinWindow = previous != null && now - slot.lastErrorAt <= errorWindowNanos;
        slot.errorCount.incrementAndGet();
        slot.lastError = what;
        slot.lastErrorAt = now;
        if (!secondWithinWindow) {
            LOG.error("Agent {} threw handling {}; continuing", slot.agent.id(), event.getClass().getSimpleName(), t);
            return;
        }
        LOG.error("Agent {} failed: two handler errors within {} ns of simulated time. First: {}. Second: {}. "
                        + "It receives no further events.",
                slot.agent.id(), errorWindowNanos, previous, what, t);
        fail(slot);
    }

    /**
     * Take a running agent out of service. It is given its stop handler
     * once, so that it can release what it holds in the world outside —
     * a trading agent cancels its working orders — and is then {@code
     * FAILED}: nothing more is delivered to it.
     */
    private void fail(final AgentSlot slot) {
        slot.failed = true;
        // Its one stop: unless it was failed for its backlog meanwhile and has had it already.
        if (slot.ending.getAndSet(ENDED) != ENDED) {
            stopFailedAgent(slot);
        }
        slot.mustDeliverLane.clear();
        slot.bestEffortLane.clear();
        transition(slot, LifecycleState.FAILED);
        slot.done = true;
    }

    private void stopFailedAgent(final AgentSlot slot) {
        try {
            AgentDriver.dispatch(slot.agent, new StopEvent(scheduler.currentTime(), FAILURE_STOP_REASON));
        } catch (final Throwable t) {
            LOG.error("Agent {} threw from its stop handler while failing; ignored", slot.agent.id(), t);
        }
    }

    // ---- Per-agent state record ------------------------------------------

    /** One agent's view of the kernel: the time, and wakeups for itself. */
    private final class AgentHandle implements KernelHandle {
        private final AgentId owner;

        AgentHandle(final AgentId ownerArg) {
            this.owner = ownerArg;
        }

        @Override
        public long currentTime() {
            return scheduler.currentTime();
        }

        @Override
        public void scheduleWakeup(final long delayNanos, final String reasonTag) {
            AgentKernel.this.scheduleWakeup(owner, delayNanos, reasonTag);
        }
    }

    /**
     * What was sent to an expected agent before it was registered. Handed
     * over once, at registration, before the agent can be found; a
     * producer that comes after is sent on to the agent, behind what was
     * handed over.
     */
    private static final class Held {
        private final List<Event> events = new ArrayList<>();
        @Nullable private AgentSlot slot;

        /** Hold the event and return {@code null}, or, once handed over, return the agent to send it to. */
        synchronized @Nullable AgentSlot holdOrRoute(final Event event) {
            if (slot == null) {
                events.add(event);
            }
            return slot;
        }

        synchronized void handOver(final AgentSlot slotArg, final BiConsumer<AgentSlot, Event> offer) {
            for (final Event event : events) {
                offer.accept(slotArg, event);
            }
            events.clear();
            this.slot = slotArg;
        }
    }

    private static final class AgentSlot {
        final Agent agent;
        final MpscUnboundedArrayQueue<Event> mustDeliverLane;
        final MpscArrayQueue<Event> bestEffortLane;
        final AtomicBoolean running = new AtomicBoolean();
        final AtomicLong errorCount = new AtomicLong();
        final AtomicLong overflowCount = new AtomicLong();
        final AtomicLong droppedAfterFailure = new AtomicLong();
        final AtomicLong droppedAfterStop = new AtomicLong();
        /** Set by the first request to stop; later requests do nothing. */
        final AtomicBoolean stopRequested = new AtomicBoolean();
        /** Set, under the guard, when the agent's stop handler has run; read by producers on any thread. */
        volatile boolean stopped;
        final AtomicLong backlogHighWater = new AtomicLong();
        final AtomicBoolean backlogWarned = new AtomicBoolean();
        /** How the agent's life ends: {@link #LIVE}, {@link #STOP_OWED} or {@link #ENDED}, claimed once. */
        final AtomicInteger ending = new AtomicInteger(LIVE);
        /** Set, under the guard, once the agent's last handler has run; read on any thread (T-0155). */
        volatile boolean done;
        /** Set once when the agent fails, under the guard or by a producer for its backlog; read on any thread. */
        volatile boolean failed;
        /** The latest handler error and its simulated time; touched only under the guard. */
        @Nullable String lastError;
        long lastErrorAt;

        AgentSlot(final Agent agentArg,
                  final MpscUnboundedArrayQueue<Event> mustDeliverLaneArg,
                  final MpscArrayQueue<Event> bestEffortLaneArg) {
            this.agent = agentArg;
            this.mustDeliverLane = mustDeliverLaneArg;
            this.bestEffortLane = bestEffortLaneArg;
        }
    }
}

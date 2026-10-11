package com.soliscode.simulator.kernel;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.jctools.queues.MpscArrayQueue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentDriver;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.Event;
import com.soliscode.simulator.agent.api.InitContext;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.LifecycleState;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.StartContext;
import com.soliscode.simulator.agent.api.StopEvent;
import com.soliscode.simulator.agent.api.WakeupEvent;

/**
 * Per-agent-process kernel: orchestrates the {@link Scheduler}, per-agent
 * mailboxes, and the {@link ForkJoinPool}-based drain dispatch with the
 * per-agent {@link AtomicBoolean} guard described in ADR-004.
 *
 * <p>v1 walking-skeleton: the must-deliver and best-effort lanes are
 * two separate {@link MpscArrayQueue}s; the drain polls must-deliver
 * first, then best-effort. Real {@code LatencyApplier} integration
 * (ADR-008) lands in a later session.
 */
public final class AgentKernel implements KernelHandle, MailboxSink {

    /** Default mailbox capacity per lane. Total per-agent capacity is 2x this. */
    public static final int DEFAULT_LANE_CAPACITY = 1024;
    /** Default window within which a second handler error fails an agent: 10 simulated seconds (F-002 R-08). */
    public static final long DEFAULT_ERROR_WINDOW_NANOS = 10_000_000_000L;

    private static final String FAILURE_STOP_REASON = "failed";

    private static final Logger LOG = LoggerFactory.getLogger(AgentKernel.class);

    private final Scheduler scheduler;
    private final ForkJoinPool fjp;
    private final Map<AgentId, AgentSlot> agents = new ConcurrentHashMap<>();
    private final int mustDeliverCapacity;
    private final int bestEffortCapacity;
    private final long errorWindowNanos;

    public AgentKernel(final Scheduler schedulerArg, final ForkJoinPool fjpArg) {
        this(schedulerArg, fjpArg, DEFAULT_LANE_CAPACITY, DEFAULT_LANE_CAPACITY);
    }

    public AgentKernel(final Scheduler schedulerArg,
                       final ForkJoinPool fjpArg,
                       final int mustDeliverCapacityArg,
                       final int bestEffortCapacityArg) {
        this(schedulerArg, fjpArg, mustDeliverCapacityArg, bestEffortCapacityArg, DEFAULT_ERROR_WINDOW_NANOS);
    }

    /**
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
        this.scheduler = Objects.requireNonNull(schedulerArg, "scheduler");
        this.fjp = Objects.requireNonNull(fjpArg, "fjp");
        this.mustDeliverCapacity = mustDeliverCapacityArg;
        this.bestEffortCapacity = bestEffortCapacityArg;
        if (errorWindowNanosArg < 0L) {
            throw new IllegalArgumentException("errorWindowNanos must not be negative, was: " + errorWindowNanosArg);
        }
        this.errorWindowNanos = errorWindowNanosArg;
    }

    // ---- KernelHandle (agent-facing API) ----------------------------------

    @Override
    public long currentTime() {
        return scheduler.currentTime();
    }

    @Override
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
     */
    public void register(final Agent agent) {
        Objects.requireNonNull(agent, "agent");
        AgentDriver.wireKernel(agent, this);
        final AgentSlot slot = new AgentSlot(
                agent,
                new MpscArrayQueue<>(mustDeliverCapacity),
                new MpscArrayQueue<>(bestEffortCapacity));
        if (agents.putIfAbsent(agent.id(), slot) != null) {
            throw new IllegalStateException("Agent already registered: " + agent.id());
        }

        // Walking-skeleton lifecycle drive — synchronous for v1.
        transition(slot, LifecycleState.INITIALIZING);
        try {
            agent.onInit(new InitContext(this));
        } catch (final Throwable t) {
            handleErrorDuringStartup(slot, "onInit", t);
            return;
        }
        // Skip CONNECTING / SUBSCRIBING in v1 — there's no real
        // connector. Move directly to READY so the smoke test sees the
        // agent process wakeups.
        transition(slot, LifecycleState.CONNECTING);
        transition(slot, LifecycleState.SUBSCRIBING);
        transition(slot, LifecycleState.READY);
        try {
            agent.onStart(new StartContext(this));
        } catch (final Throwable t) {
            handleErrorDuringStartup(slot, "onStart", t);
        }
    }

    /**
     * Request graceful shutdown of an agent. Enqueues a {@link StopEvent}
     * which the drain task will deliver to {@code onStop}. After the
     * stop event is processed the agent transitions to {@code STOPPED}.
     */
    public void requestStop(final AgentId target, final @Nullable String reason) {
        final AgentSlot slot = agents.get(target);
        if (slot == null || slot.failed) {
            // A failed agent has had its stop already and takes no further events.
            return;
        }
        transition(slot, LifecycleState.STOPPING);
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
        final AgentSlot slot = agents.get(target);
        if (slot == null) {
            LOG.warn("Dropping event for unknown agent {}: {}", target, event.getClass().getSimpleName());
            return;
        }
        if (slot.failed) {
            slot.droppedAfterFailure.incrementAndGet();
            return;
        }
        final MpscArrayQueue<Event> lane =
                event.isMustDeliver() ? slot.mustDeliverLane : slot.bestEffortLane;
        boolean accepted = lane.offer(event);
        if (!accepted) {
            if (event.isMustDeliver()) {
                // Must-deliver back-pressure: spin briefly. In v1 we
                // don't model this fully — log and drop with a warning.
                LOG.warn("Must-deliver lane full for agent {}, dropping {} (v1)",
                        target, event.getClass().getSimpleName());
            } else {
                // drop_oldest: poll the head and offer the new event.
                lane.poll();
                slot.overflowCount.incrementAndGet();
                accepted = lane.offer(event);
                if (!accepted) {
                    LOG.warn("Best-effort lane still full after drop for agent {}", target);
                }
            }
        }
        if (slot.running.compareAndSet(false, true)) {
            fjp.execute(() -> drain(slot));
        }
    }

    /** Number of errors the agent's handlers have thrown (test/observability use). */
    public long errorCount(final AgentId target) {
        final AgentSlot slot = agents.get(target);
        return slot == null ? 0L : slot.errorCount.get();
    }

    /** Number of events dropped because they were addressed to the agent after it failed. */
    public long droppedAfterFailure(final AgentId target) {
        final AgentSlot slot = agents.get(target);
        return slot == null ? 0L : slot.droppedAfterFailure.get();
    }

    /** Returns the current per-agent overflow counter value (test/observability use). */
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
            LOG.warn("Dropping inline event for unknown agent {}: {}", target, event.getClass().getSimpleName());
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
                slot.running.set(false);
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
            slot.running.set(false);
            // Post-release race re-check: a producer may have enqueued
            // while we held the guard. Re-acquire and continue if so.
            if (!slot.mustDeliverLane.isEmpty() || !slot.bestEffortLane.isEmpty()) {
                if (slot.running.compareAndSet(false, true)) {
                    fjp.execute(() -> drain(slot));
                }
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
        if (slot.failed) {
            slot.droppedAfterFailure.incrementAndGet();
            return;
        }
        try {
            AgentDriver.dispatch(slot.agent, event);
            // Lifecycle housekeeping: after a StopEvent is processed, transition to STOPPED.
            if (event instanceof StopEvent) {
                transition(slot, LifecycleState.STOPPED);
            }
        } catch (final Throwable t) {
            if (event instanceof StopEvent) {
                // Shutdown is not held up by a stop handler that throws: the agent is stopped all the same.
                slot.errorCount.incrementAndGet();
                LOG.error("Agent {} threw from its stop handler; stopped regardless", slot.agent.id(), t);
                transition(slot, LifecycleState.STOPPED);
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

    private void transition(final AgentSlot slot, final LifecycleState newState) {
        AgentDriver.setLifecycleState(slot.agent, newState);
        LOG.debug("Agent {} → {}", slot.agent.id(), newState);
    }

    private void handleErrorDuringStartup(final AgentSlot slot, final String phase, final Throwable t) {
        LOG.error("Agent {} threw during {}; transitioning to FAILED", slot.agent.id(), phase, t);
        slot.failed = true;
        transition(slot, LifecycleState.FAILED);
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
        try {
            AgentDriver.dispatch(slot.agent, new StopEvent(scheduler.currentTime(), FAILURE_STOP_REASON));
        } catch (final Throwable t) {
            LOG.error("Agent {} threw from its stop handler while failing; ignored", slot.agent.id(), t);
        }
        slot.mustDeliverLane.clear();
        slot.bestEffortLane.clear();
        transition(slot, LifecycleState.FAILED);
    }

    // ---- Per-agent state record ------------------------------------------

    private static final class AgentSlot {
        final Agent agent;
        final MpscArrayQueue<Event> mustDeliverLane;
        final MpscArrayQueue<Event> bestEffortLane;
        final AtomicBoolean running = new AtomicBoolean();
        final AtomicLong errorCount = new AtomicLong();
        final AtomicLong overflowCount = new AtomicLong();
        final AtomicLong droppedAfterFailure = new AtomicLong();
        /** Set once, under the guard, when the agent fails; read by producers on any thread. */
        volatile boolean failed;
        /** The latest handler error and its simulated time; touched only under the guard. */
        @Nullable String lastError;
        long lastErrorAt;

        AgentSlot(final Agent agentArg,
                  final MpscArrayQueue<Event> mustDeliverLaneArg,
                  final MpscArrayQueue<Event> bestEffortLaneArg) {
            this.agent = agentArg;
            this.mustDeliverLane = mustDeliverLaneArg;
            this.bestEffortLane = bestEffortLaneArg;
        }
    }
}

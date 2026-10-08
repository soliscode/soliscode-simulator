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

    private static final Logger LOG = LoggerFactory.getLogger(AgentKernel.class);

    private final Scheduler scheduler;
    private final ForkJoinPool fjp;
    private final Map<AgentId, AgentSlot> agents = new ConcurrentHashMap<>();
    private final int mustDeliverCapacity;
    private final int bestEffortCapacity;

    public AgentKernel(final Scheduler schedulerArg, final ForkJoinPool fjpArg) {
        this(schedulerArg, fjpArg, DEFAULT_LANE_CAPACITY, DEFAULT_LANE_CAPACITY);
    }

    public AgentKernel(final Scheduler schedulerArg,
                       final ForkJoinPool fjpArg,
                       final int mustDeliverCapacityArg,
                       final int bestEffortCapacityArg) {
        this.scheduler = Objects.requireNonNull(schedulerArg, "scheduler");
        this.fjp = Objects.requireNonNull(fjpArg, "fjp");
        this.mustDeliverCapacity = mustDeliverCapacityArg;
        this.bestEffortCapacity = bestEffortCapacityArg;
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
        if (slot == null) {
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
                AgentDriver.dispatch(slot.agent, event);
                if (event instanceof StopEvent) {
                    transition(slot, LifecycleState.STOPPED);
                }
                // After the inline dispatch, drain any events that
                // arrived while we held the guard (e.g. async producers
                // racing with the scheduler).
                while (true) {
                    final Event next = poll(slot);
                    if (next == null) {
                        break;
                    }
                    try {
                        AgentDriver.dispatch(slot.agent, next);
                        if (next instanceof StopEvent) {
                            transition(slot, LifecycleState.STOPPED);
                        }
                    } catch (final Throwable t) {
                        handleHandlerError(slot, next, t);
                    }
                }
            } catch (final Throwable t) {
                handleHandlerError(slot, event, t);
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
                try {
                    AgentDriver.dispatch(slot.agent, event);
                    // Lifecycle housekeeping: after a StopEvent is processed,
                    // transition to STOPPED.
                    if (event instanceof StopEvent) {
                        transition(slot, LifecycleState.STOPPED);
                    }
                } catch (final Throwable t) {
                    handleHandlerError(slot, event, t);
                }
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
        transition(slot, LifecycleState.FAILED);
    }

    private void handleHandlerError(final AgentSlot slot, final Event event, final Throwable t) {
        LOG.error("Agent {} threw handling {}; continuing",
                slot.agent.id(), event.getClass().getSimpleName(), t);
        // v1 walking-skeleton does not yet implement the "two-strikes"
        // FAILED transition from ADR-004 R-08 — the error counter is
        // collected but the threshold check lands in a later session.
        slot.errorCount.incrementAndGet();
    }

    // ---- Per-agent state record ------------------------------------------

    private static final class AgentSlot {
        final Agent agent;
        final MpscArrayQueue<Event> mustDeliverLane;
        final MpscArrayQueue<Event> bestEffortLane;
        final AtomicBoolean running = new AtomicBoolean();
        final AtomicLong errorCount = new AtomicLong();
        final AtomicLong overflowCount = new AtomicLong();

        AgentSlot(final Agent agentArg,
                  final MpscArrayQueue<Event> mustDeliverLaneArg,
                  final MpscArrayQueue<Event> bestEffortLaneArg) {
            this.agent = agentArg;
            this.mustDeliverLane = mustDeliverLaneArg;
            this.bestEffortLane = bestEffortLaneArg;
        }
    }
}

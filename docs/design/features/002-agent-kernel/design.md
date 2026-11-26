# Feature 002 — Agent Kernel: Design

## Summary

Wraps the F-001 scheduler with per-agent mailboxes (JCTools `MpscArrayQueue`), per-agent `AtomicBoolean` guards, and `ForkJoinPool` drain tasks. Implements the agent lifecycle state machine from ADR-004 and the 10-handler dispatch (`onInit` through `onStop` plus `onPrivateSignal` from ADR-006). Default `Agent` base class is annotation-free Java and lives in `simulator-agent-api`; the kernel implementation lives in `simulator-kernel`.

## Scope

**In scope:**
- `Agent` abstract class with ten overridable handlers (lives in `simulator-agent-api`)
- `Mailbox` interface + two-tier ring-buffer implementation
- Per-agent `AtomicBoolean` running guard
- `AgentKernel` class: orchestrates `Scheduler`, mailbox routing, FJP drain submission, lifecycle transitions
- Agent lifecycle state machine
- Default `onStop` cancel-all behaviour (when the concrete agent extends `TradingAgent`)

**Out of scope:**
- The `TradingAgent` base and the concrete `NoiseAgent` etc. (they live in `simulator-agents-core`; F-002 only requires their interface)
- `MarketConnector` integration (F-003, later session)
- `LatencyApplier` per-parity-group delivery (F-008, later session)
- Controller-side `PrivateSignal` and `MarketEvent` injection (controller-side features)

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| MPSC or SPSC mailbox? | MPSC (`MpscArrayQueue` from JCTools) | ADR-004 mentioned SPSC, but the real producer set is the Disruptor handler *plus* any code path that delivers `MarketEvent`/`PrivateSignal`/`ControlEvent` *plus* the agent's own self-scheduling wakeup. Multiple producers are realistic; the single-consumer property comes from the per-agent guard, not from a structural SPSC constraint. The `MpscArrayQueue` is the right choice. |
| How are the two tiers implemented? | Two separate JCTools queues per agent — one MPSC for must-deliver, one MPSC for best-effort | Implementing a two-tier policy on a single ring buffer is doable but complex; two queues with a reserved-capacity check at the must-deliver insertion site is much simpler and the per-event overhead is negligible. Trade-off: two queue.poll() calls per drained event (must-deliver first, then best-effort if empty). |
| What's the drain order across tiers? | Must-deliver first, then best-effort, repeated until both empty | Ensures fills, session state changes, and market events are not starved by a flood of market-data updates. |
| How is per-event dispatch wired? | Sealed `Event` interface with concrete subclasses; agent's `accept(Event)` does an `instanceof` dispatch to the right handler | Sealed types + pattern matching in Java 25 give compile-time exhaustiveness. Avoids reflection. |
| Where does `currentTime()` come from inside a handler? | A `KernelHandle` passed as part of each event's context, or callable from the agent base class. Each agent has its own handle (`AgentKernel.handleFor`), a small object holding the agent's id, so that a wakeup scheduled through it can only be that agent's (R-09) | The agent should not statically depend on the kernel; the context-passing keeps the test harness clean. |
| How is the smoke test (session 1) wired without a real connector? | A `SyntheticEventSource` test helper schedules synthetic wakeups into the kernel + delivers synthetic events into the mailbox directly | Bypasses the Disruptor + connector for v1. The session-1 smoke test uses this; later sessions replace with the real connector. |

## Implementation Approach

Public API (in `simulator-agent-api`):

```java
public abstract class Agent {
    public void onInit(InitContext ctx) { }
    public void onStart(StartContext ctx) { }
    public void onWakeup(WakeupContext ctx) { }
    public void onMarketData(MarketDataEvent e) { }
    public void onExecutionReport(ExecutionReportEvent e) { }
    public void onSessionState(SessionStateEvent e) { }
    public void onMarketEvent(MarketEvent e) { }
    public void onRfq(RfqEvent e) { }                       // T-0087
    public void onBusinessReject(BusinessRejectEvent e) { } // T-0087
    public void onPrivateSignal(PrivateSignal s) { }
    public void onControl(ControlEvent e) { }
    public void onStop(StopContext ctx) { }

    public final AgentId id() { return this.id; }
    public final LifecycleState state() { return this.state.get(); }

    // package-private setters used by the kernel
}
```

Event hierarchy (sealed, in `simulator-agent-api`):

```java
public sealed interface Event
        permits WakeupEvent, MarketDataEvent, ExecutionReportEvent,
                SessionStateEvent, MarketEvent, PrivateSignal,
                ControlEvent, StopEvent, TradingStatusEvent,
                RfqEvent, BusinessRejectEvent {   // and the others listed in Event.java; RfqEvent is sealed, five records (T-0087)
    long deliveredAt();   // simulated time of mailbox arrival
    boolean isMustDeliver();
}
```

Implementation (in `simulator-kernel`):

```java
final class AgentSlot {
    final Agent agent;
    final MpscArrayQueue<Event> mustDeliverLane;
    final MpscArrayQueue<Event> bestEffortLane;
    final AtomicBoolean running = new AtomicBoolean(false);
    final AtomicLong errorCount = new AtomicLong();
    volatile LifecycleState state = LifecycleState.NEW;
}

public final class AgentKernel {
    private final Scheduler scheduler;       // F-001
    private final ForkJoinPool fjp;
    private final Map<AgentId, AgentSlot> agents;

    public void register(Agent a) { ... }

    public void enqueue(AgentId target, Event e) {
        var slot = agents.get(target);
        var lane = e.isMustDeliver() ? slot.mustDeliverLane : slot.bestEffortLane;
        boolean accepted = lane.offer(e);
        if (!accepted) onOverflow(slot, e);
        if (slot.running.compareAndSet(false, true)) {
            fjp.execute(() -> drain(slot));
        }
    }

    // The kernel's own method. Agent code reaches it only through its own handle,
    // AgentHandle.scheduleWakeup(delay, reasonTag), which supplies the agent's id (R-09).
    public void scheduleWakeup(AgentId target, long delay, String reasonTag) {
        long when = scheduler.currentTime() + delay;
        scheduler.scheduleAt(when, () -> enqueue(target, new WakeupEvent(when, reasonTag)));
    }

    private void drain(AgentSlot slot) {
        try {
            while (true) {
                Event e = poll(slot);
                if (e == null) break;
                try {
                    slot.agent.accept(e);   // dispatches to onX handler
                } catch (Throwable t) {
                    recordError(slot, e, t);
                }
            }
        } finally {
            slot.running.set(false);
            // re-check race: producer might have enqueued while we held the guard
            if (!slot.mustDeliverLane.isEmpty() || !slot.bestEffortLane.isEmpty()) {
                if (slot.running.compareAndSet(false, true)) {
                    fjp.execute(() -> drain(slot));
                }
            }
        }
    }

    private Event poll(AgentSlot slot) {
        Event e = slot.mustDeliverLane.poll();
        return e != null ? e : slot.bestEffortLane.poll();
    }
}
```

The `Agent.accept(Event)` method is a package-private final dispatcher in the base class (not overridable):

```java
final void accept(Event e) {
    switch (e) {
        case WakeupEvent w -> onWakeup(WakeupContext.from(w));
        case MarketDataEvent m -> onMarketData(m);
        case ExecutionReportEvent r -> onExecutionReport(r);
        case SessionStateEvent s -> onSessionState(s);
        case TradingStatusEvent ts -> onTradingStatus(ts);   // T-0088
        case MarketEvent me -> onMarketEvent(me);
        case RfqEvent q -> onRfq(q);                         // T-0087
        case BusinessRejectEvent b -> onBusinessReject(b);   // T-0087
        case PrivateSignal ps -> onPrivateSignal(ps);
        case ControlEvent c -> onControl(c);
        case StopEvent st -> onStop(StopContext.from(st));
    }
}
```

(Java 25 sealed types make this dispatch compile-time exhaustive.)

## Data Flow

```mermaid
sequenceDiagram
    participant P as Producer (Disruptor / scheduler)
    participant M as Mailbox (MPSC ring)
    participant G as Running Guard
    participant FJP as ForkJoinPool
    participant A as Agent

    P->>M: offer(event)
    P->>G: compareAndSet(false, true)
    alt CAS won
        P->>FJP: execute(drainTask)
        FJP->>M: poll()
        M-->>FJP: event
        FJP->>A: accept(event)
        Note over FJP: loop until both lanes empty
        FJP->>G: set(false)
        FJP->>M: re-check
        Note over FJP: if non-empty, re-acquire and continue
    else CAS lost (drain in progress)
        Note over P: in-flight drain will see the new event
    end
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Handler throws `Throwable` | Logged at ERROR with agent id + event; `errorCount` incremented; drain continues with next event | R-08; one bad event must not poison the kernel. |
| Two errors within `error.window` | The agent's `onStop` is invoked once, its mailbox is emptied, and it transitions to `FAILED`; no more events are delivered | R-08; pattern of failures indicates a bug worth halting that agent for, and a halted trading agent must not leave orders working. |
| Event addressed to a `FAILED` agent | Dropped and counted (`AgentKernel.droppedAfterFailure`), with no log line | A failed agent in a busy market would otherwise log thousands of lines. |
| `onStop` throws | Logged; lifecycle still transitions to `STOPPED` | Shutdown is not blocked by a buggy stop handler. |
| Must-deliver backlog past the lane's nominal capacity | The lane grows; a warning is logged once per agent | R-04; dropping a fill is never the right choice, and blocking the producer deadlocks (see the note below). |
| Must-deliver backlog past the ceiling | The agent is failed from the producer's thread; queued and later events are dropped and counted; logged once; it is done (`isDone`) once its `onStop` has run | An agent that far behind is not draining, and memory must be bounded. |
| Producer-consumer race on guard release | Drain re-acquires and continues | R-03; standard MPSC-with-async-handoff pattern. |
| Event for an expected agent that is not yet registered | Held, in order; handed to its mailbox at registration, before it can be found, and handled after `onStart` | T-0067: a run opens connectors before registering agents, and the connector reports its state as it opens. |
| Event for an agent neither registered nor expected | Dropped and counted; the first for each such agent logged at WARN | A misrouting is seen once without a line per event. |
| Event or wakeup arrives while `onInit` or `onStart` runs | Queued; handled after `onStart` returns, by a drain started when `register` releases the guard | R-03; the start handlers are handlers, and agent state has no locks (T-0061). |

## Why a full must-deliver lane grows instead of blocking

ADR-004 and the first wording of R-04 had a producer wait when the must-deliver lane was full. The first implementation dropped the event with a warning instead, which loses fills. Neither is right here, and waiting is not safe:

- The producer of an execution report is the Artio poll thread. It delivers from inside `FixLibrary.poll`, holding its library's lock (F-003); there is one poll thread per library.
- The agent's handler, on a pool worker or the scheduler thread, takes the same lock to send an order, a cancel, or a replace.
- So if the poll thread waited for room in an agent's mailbox while that agent's handler was waiting for the lock to send, neither could proceed. The handler that would make room is the one blocked.
- Even without that cycle, a poll thread that waits stops FIX traffic for every agent in the process, not only the slow one.

A bounded wait would avoid the permanent deadlock but would time out in exactly the case that matters, a busy agent sending while reports arrive, and would then have to drop the event after all. Delivering outside the lock, by collecting events during a poll and handing them over afterwards, would make waiting safe for senders but would still stall every agent's inbound traffic behind one slow agent.

So the lane is an `MpscUnboundedArrayQueue`: `offer` always succeeds and never waits. It allocates a new chunk of the nominal capacity each time it grows, which is the cost: an agent that keeps pace allocates nothing, and one that falls behind allocates in proportion to how far. Memory is bounded by the ceiling. `enqueue` reads the queue's size after each must-deliver offer to keep the high-water mark and to apply the warning and the ceiling.

Failing an agent for its backlog happens on the producer's thread, which cannot run the agent's handlers: the agent may be inside one. The kernel therefore marks the agent failed, sets it `FAILED` so that the handler it is in sends nothing more, and records that a stop is owed. If the agent's handler returns, the drain finds the agent failed, drops what is queued, and runs `onStop` once. Since T-0155:

- **One word claims the agent's end.** It moves from live to stop owed, by the producer, or to ended, by the agent's own stop completing, and from stop owed to ended when the owed stop is given. So an agent that has had its stop is never failed after it, and one failed while in its `onStop` takes that stop as the owed one: it stays `FAILED` and gets no second stop.
- **The owed stop is given even with nothing left to deliver.** Releasing the guard gives it, and the release looks again after letting go. A producer can fail the agent after the drain has taken the last event, and the producer writes the word before it tries for the guard, so either the producer takes the guard and drains, or the release sees the stop owed and drains again.
- **`isDone` says when the agent's handlers are done for good.** It is set on the guard after the last handler, once the state is final, so that whoever finds an agent done reads the state it ended in: once the stop has run, once a failing agent has had its stop, or once an agent has failed starting. An agent failed for its backlog while starting, and then failing to start, is still given the stop it is owed, and is done after it. `requestStop` moves an agent to `STOPPING`, and the start drive moves it through its starting states, by compare-and-set, only from a state that is not final, so that neither overwrites a failure. An agent failed for its backlog while initialising goes no further: it is not started, and is given the stop it is owed. One failed before `onInit`, for events held for it before it was registered (more than the ceiling), is given that `onStop` without having had `onInit`; the agents here touch in `onStop` only what their constructors set. `ScenarioRunner` reads an agent's working orders only then. Before T-0155 it took `FAILED` to mean that, which an agent failed for its backlog while inside a handler is not.

The decision was put to the user on 2026-10-11 before T-0042 started, with the two alternatives above.

## Open Questions

- **Should `onStart` errors be allowed once before `FAILED`?** Resolved in the code as the refinement proposed here: an error thrown from `onInit` or `onStart` transitions the agent to `FAILED` at once (`AgentKernel.handleErrorDuringStartup`). A startup failure is not one strike of two.
- **Should `errorCount` reset on successful handler returns or use a sliding window only?** Resolved: a window only, with no reset. `AgentKernel.handleHandlerError` keeps the simulated time of the agent's latest error; an error within the window of it fails the agent, and a successful handler in between changes nothing. Resetting on success would let an agent with one broken handler run for ever so long as its other handlers were called in between, which in a market with steady market data they always are. The window is in simulated time, read from the scheduler, so it means the same under accelerated time.
- **A failed agent's orders.** The kernel gives a failing agent its `onStop`, and `TradingAgent.onStop` sends a cancel for each working order. The agent is then deaf, so it never sees the cancels confirmed, and an order the market refuses to cancel stays in the book. Nothing outside the agent cancels on its behalf.
- **One error can still silence an agent.** An agent that drives itself by wakeups and throws before scheduling the next one has no later event to throw on, so it is never failed, only quiet. The built-in kinds now schedule their next wakeup in a `finally` (F-005). A custom agent must do the same, or the kernel could own periodic timers.

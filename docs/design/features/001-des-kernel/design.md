# Feature 001 — DES Kernel: Design

## Summary

A discrete-event scheduler that exposes `scheduleAt(when, runnable)` and a pair of drivers (`runUntil(deadline)` for bounded scenarios, `runForever()` with `requestStop()` for ongoing scenarios). Single-threaded execution: the runnables are invoked from one driver thread; `scheduleAt` is callable from any thread. Implementation: a min-heap by `(when, sequence)` with a thread-safe insertion path. Per ADR-001.

## Scope

**In scope:**
- The `Scheduler` interface and a default in-memory implementation
- `currentTime()` advance semantics
- `scheduleAt(...)` and `ScheduleHandle.cancel()`
- `runUntil(deadline)` and `runForever()` / `requestStop()`
- FIFO tie-break for events at the same `when`

**Out of scope:**
- Wall-clock anchoring (deferred — see Open Questions)
- Per-event priority lanes
- Persistent scheduling
- Driving the scheduler from the controller's accelerated-mode clock signal (deferred)

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| What backs the priority queue? | `PriorityBlockingQueue<ScheduledTask>` with `(when, sequence)` ordering | Standard JDK; thread-safe insertion; FIFO tie-break via monotonically-increasing sequence number assigned at insert; sufficient for v1. Replace with a lock-free structure (e.g. over `ConcurrentSkipListMap`) if profiling shows contention. |
| How is `currentTime()` made monotonic and visible? | `volatile long currentTime` updated by the driver thread on each fired event | The driver is the sole writer; readers see at-least-the-most-recently-fired-event time. The volatile read is cheap on x86 and ARM. |
| How does cancellation work without a removeAt? | `ScheduledTask.cancelled` flag, checked at fire time | Removing from a `PriorityBlockingQueue` is O(n) and we want O(1) cancel; the flag is set by `cancel()` and tested at the dequeue site. |
| What thread fires events? | The thread that called `runUntil` / `runForever` | One driver thread per kernel; agents schedule but do not drive. Avoids spawning a thread for the kernel itself. |
| Why a single-event-at-a-time loop, not batched firing? | Reentrant scheduling requires that the next event sees `currentTime()` reflect the firing time of the most-recently-fired event | Batched firing complicates R-02's "in non-decreasing time order" guarantee when a fired runnable schedules a new event with `when < (next batch entry's when)`. Single-event-at-a-time is simpler and correct. |
| How does `runForever()` know to exit? | `volatile boolean stopRequested`, checked between events | Same pattern as the canonical actor mailbox-drain loop; no need for an explicit shutdown event in the queue. |

## Implementation Approach

The scheduler is a single class plus a small handle interface:

```java
public interface Scheduler {
    long currentTime();
    ScheduleHandle scheduleAt(long when, Runnable task);
    void runUntil(long deadline);
    void runForever();
    void requestStop();
}

public interface ScheduleHandle {
    void cancel();
}
```

The default implementation:

- `PriorityBlockingQueue<ScheduledTask>` ordered by `(when ASC, sequence ASC)`. `sequence` is an `AtomicLong` incremented on each `scheduleAt`.
- `ScheduledTask` is an immutable record holding `(long when, long sequence, Runnable task, AtomicBoolean cancelled)`.
- `currentTime` is a `volatile long` written only by the driver thread.
- `stopRequested` is a `volatile boolean` written by any thread, read by the driver.

The driver loop, simplified:

```java
public void runUntil(long deadline) {
    while (true) {
        ScheduledTask head = queue.peek();
        if (head == null || head.when() > deadline) {
            currentTime = deadline;
            return;
        }
        queue.poll();  // remove head
        if (head.cancelled().get()) continue;
        currentTime = head.when();
        try {
            head.task().run();
        } catch (Throwable t) {
            log.error("Scheduler task threw", t);  // do not propagate; the kernel survives task failures
        }
    }
}
```

`runForever()` is identical except the deadline is `Long.MAX_VALUE` and the loop also checks `stopRequested` on each iteration.

## Data Flow

```mermaid
sequenceDiagram
    participant Agent as Agent thread
    participant Scheduler as Scheduler
    participant Driver as Driver thread

    Agent->>Scheduler: scheduleAt(when, task)
    Note over Scheduler: enqueue (when, seq, task)
    Driver->>Scheduler: runUntil(deadline)
    loop until queue empty or head past deadline
        Scheduler->>Scheduler: poll head
        Scheduler->>Scheduler: advance currentTime to head.when
        Scheduler->>Driver: run task
        Note over Driver: task may scheduleAt(future, anotherTask)
    end
    Scheduler->>Driver: return
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Task throws `Throwable` | Logged at ERROR; the driver continues with the next task | A poison task should not take down the kernel; agent-level error policies (ADR-004) are applied at a higher tier. |
| `scheduleAt(when, null)` | NPE at call site | Standard JDK convention. |
| `cancel()` on never-fired, already-cancelled handle | No-op | Idempotent cancellation. |
| Reentrant `scheduleAt` from inside a task | Inserted into the same queue; obeys R-02 ordering | The queue is thread-safe and the driver re-polls on the next iteration. |
| `runUntil` called concurrently from two threads | Behaviour undefined — the contract is single-driver-thread | Documented at the interface; enforce with an assertion in v2 if needed. |

## Open Questions

- **Wall-clock anchoring** — should this scheduler also expose a "sleep to wall-clock" hook so the driver can throttle to real time in `WALL_CLOCK` mode, or should that throttle live in the agent-process outer loop? Deferred to F-003 (agent-process bootstrap, later session).
- **Lock-free priority queue** — under what scenario size does `PriorityBlockingQueue` become a bottleneck? Deferred to performance characterisation; replace if needed.

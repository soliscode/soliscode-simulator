# Feature 001 — DES Kernel: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Rules

### R-01 — Simulated time is a monotonic non-negative `long` nanoseconds

The kernel exposes a `currentTime()` accessor returning a `long` representing nanoseconds since scenario start. The value is monotonically non-decreasing across the lifetime of the kernel. It is *not* wall-clock time; it is simulated time per ADR-001. A scenario running in `WALL_CLOCK` mode advances simulated time at the same rate as the OS clock; in `ACCELERATED` mode it advances faster (per ADR-001).

### R-02 — Events are scheduled to a future simulated time and fired in non-decreasing time order

`scheduleAt(when, runnable)` enqueues a runnable to fire when `currentTime()` reaches `when`. The kernel guarantees that all runnables fire in non-decreasing `when` order. For two events scheduled at the same `when`, the firing order matches insertion order (FIFO tie-break). A runnable that schedules another runnable while firing inserts into the same queue and is subject to the same ordering rules.

### R-03 — Scheduling a past or current time fires the runnable on the next drain pass

`scheduleAt(when, runnable)` with `when ≤ currentTime()` is valid; the runnable is treated as due now and fires on the next drain pass. The kernel never silently drops or reorders such entries.

### R-04 — A `runUntil(deadline)` API drives the kernel until simulated time reaches the deadline

`runUntil(deadline)` advances simulated time from `currentTime()` to `deadline`, firing all events whose `when ≤ deadline` in order, advancing `currentTime()` to the firing time of each event before invoking its runnable. After all such events have fired, `currentTime()` is set to `deadline` and the method returns. The kernel does *not* fire any event with `when > deadline`.

### R-05 — The kernel supports bounded and ongoing modes

In bounded mode, `runUntil(scenarioEnd)` is the terminal driver. In ongoing mode, `runForever()` runs until externally signalled to stop via `requestStop()`. After `requestStop()` is observed, the kernel completes the current event then returns. Per ADR-001 and the T-0009 amendment to ADR-009.

### R-06 — Cancellation: a scheduled handle may be cancelled before it fires

`scheduleAt(...)` returns a `ScheduleHandle`. Calling `handle.cancel()` before the runnable has fired prevents the runnable from being invoked. Calling `cancel()` on an already-fired or already-cancelled handle is a no-op. Cancellation is best-effort under contention but never causes a fired runnable to fire twice.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|--------------|
| AC-01 | A freshly constructed scheduler returns `currentTime() == 0`. | Unit |
| AC-02 | Scheduling five events at strictly-increasing times and calling `runUntil(t5)` fires them in scheduled-time order. | Unit |
| AC-03 | Scheduling three events at the same time and calling `runUntil(t)` fires them in insertion order. | Unit |
| AC-04 | Scheduling an event at `t = currentTime() - 1` and calling `runUntil(t)` fires it (no silent drop). | Unit |
| AC-05 | `runUntil(t)` advances `currentTime()` to exactly `t`. | Unit |
| AC-06 | A runnable that schedules another event with `when = currentTime() + 1` during execution sees that event fired in the same `runUntil(...)` call when `t > currentTime() + 1`. | Unit |
| AC-07 | `cancel()` before firing prevents the runnable from running. | Unit |
| AC-08 | `cancel()` after firing returns without error and does not affect already-completed work. | Unit |
| AC-09 | `runForever()` returns within one event of `requestStop()` being observed. | Unit |
| AC-10 | The scheduler is safe to call `scheduleAt(...)` from any thread; the kernel serialises insertion internally. | Unit (multi-threaded) |

## Configuration

None at the feature level — the scheduler's behaviour is governed entirely by the scenario `duration` and `time_mode` from ADR-009, consumed by upstream code.

## Edge Cases

- **Scheduling at `Long.MAX_VALUE`** — accepted but never fired (the scenario will run out of time first); not treated specially.
- **`runUntil` past the same deadline twice** — second call is a no-op (no events to fire, `currentTime()` stays at `deadline`).
- **Reentrant scheduling during firing** — supported by R-02; the newly-scheduled event is in the same queue and obeys the same ordering rules.
- **Concurrent `scheduleAt` from multiple threads** — supported per AC-10; the scheduler's internal data structure handles concurrent insertion.
- **`requestStop()` while no events are queued** — `runForever()` returns immediately on the next loop check; no busy-wait.

## Out of Scope (v1)

- **Wall-clock anchoring throttle** — the scheduler itself advances simulated time as fast as the host can. Keeping step with real time is done around it by `WallClockPacer`, in the same module, delivered with [F-008](../008-running-a-scenario/requirements.md).
- **Accelerated-time clock-broadcast integration** — driving the scheduler from the controller's clock signal in `ACCELERATED` mode is part of the controller integration (deferred). `ACCELERATED` runs at a fixed rate instead: `WallClockPacer` paces simulated time at the scenario's `time_rate` times the wall clock (T-0081).
- **Persistent scheduling** — events do not survive process restart; the kernel is in-memory only.
- **Priority lanes** — all scheduled tasks share a single FIFO-tie-break ordering. Per-task priority is not modelled. (The two delivery lanes of an agent's mailbox, F-002 R-04, are a separate thing.)

## Dependencies

| Feature | Relationship |
|---------|--------------|
| [002 — Agent kernel](../002-agent-kernel/requirements.md) | Wraps this scheduler with per-agent mailboxes, FJP execution, and lifecycle. |

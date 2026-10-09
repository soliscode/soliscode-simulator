# Feature 002 — Agent Kernel: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Rules

### R-01 — Each agent owns a bounded mailbox; one consumer drains it

Each registered agent has its own bounded mailbox (default capacity 1024 entries, configurable per scenario). The mailbox accepts events from any thread (multi-producer) but is drained by exactly one ForkJoinPool worker thread at a time (single-consumer). Per-agent serialisation is enforced by an `AtomicBoolean` guard, not by per-agent threads.

### R-02 — Producers enqueue, then conditionally submit a drain task to the FJP

When an event is enqueued for agent `a`, the producer checks `a.running.compareAndSet(false, true)`. On success, it submits a drain task to the FJP. On failure (drain already in progress), no submission happens — the in-flight drain will pick up the new event before releasing the guard.

### R-03 — The drain task processes events to completion then releases the guard

A drain task drains the agent's mailbox until empty, then sets `running := false`. After releasing, it re-checks the mailbox; if non-empty (race against a producer), it re-acquires the guard and continues. This avoids lost wakeups under producer-consumer race.

### R-04 — Mailbox overflow defaults to `drop_oldest` with two-tier protection

The default overflow policy is `drop_oldest`: when the mailbox is full, the oldest unread event is discarded and a `queue.overflow` counter increments. The mailbox is logically two-tier: a *must-deliver* lane (`ExecutionReportEvent`, `SessionStateEvent`, `ControlEvent`, `MarketEvent`, `PrivateSignal`, `StopEvent`) and a *best-effort* lane (`MarketDataEvent`, `WakeupEvent`). `drop_oldest` only drops from the best-effort lane; the must-deliver lane reserves a configurable fraction (default 25%) of the mailbox and back-pressures producers (`block_producer` fallback) rather than dropping. Per ADR-004 (and the T-0009/T-0011 refinements aren't needed here — this is the core mailbox contract).

### R-05 — Agents have a fixed lifecycle owned by the kernel

Lifecycle states (kernel-driven): `NEW → INITIALIZING → CONNECTING → SUBSCRIBING → READY ↔ DEGRADED → STOPPING → STOPPED`, plus terminal `FAILED`. Transitions are not callable from agent code; the kernel transitions in response to connector state, scenario lifecycle, and error policy.

### R-06 — Ten overridable handlers; default implementations are no-ops

The `Agent` abstract class exposes ten `onX` handlers per ADR-004 and ADR-006: `onInit`, `onStart`, `onWakeup`, `onMarketData`, `onExecutionReport`, `onSessionState`, `onMarketEvent`, `onPrivateSignal`, `onControl`, `onStop`. Each default implementation is empty (no-op) so a minimal agent overrides only what it needs.

### R-07 — Handler invocation order is mailbox-arrival order

Within a single drain pass, events are delivered to handlers in arrival order regardless of event kind. There is no per-kind queue, no priority lane *within* a tier (the two tiers in R-04 are size partitions, not priority partitions — both are drained in arrival order from a unified `head` pointer).

### R-08 — Uncaught handler exceptions are caught, logged, and counted; two consecutive errors transition to FAILED

The kernel catches every `Throwable` thrown from a handler. It logs at ERROR with the agent id and the event being processed, increments a per-agent `errors` counter, and continues with the next event. Two consecutive errors within a configurable window (default 10 simulated seconds) transition the agent to `FAILED`; the agent receives no further events; the controller is notified.

### R-09 — Wakeup self-scheduling: the agent's primary mechanism for proactive action

The kernel provides `kernel.scheduleWakeup(agentId, delay, reasonTag)` to agent code. This enqueues a `WakeupEvent` into the agent's mailbox at `currentTime() + delay`. Agents that follow Poisson arrival patterns (e.g. `NoiseAgent`) self-schedule by drawing the next inter-arrival from an exponential distribution and calling `scheduleWakeup`.

### R-10 — `onStop` cancels resting orders by default

The default `onStop` implementation invokes `TradingAgent.cancelAllOpenOrders()` (when the concrete agent extends `TradingAgent`) before returning. Agents may override `onStop` to add custom shutdown logic, but the default cancel-all keeps the book clean on scenario teardown.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|--------------|
| AC-01 | A `NoiseAgent` registered with the kernel transitions `NEW → INITIALIZING → CONNECTING → SUBSCRIBING → READY → STOPPING → STOPPED` over a smoke run. | Unit |
| AC-02 | An agent that overrides `onWakeup` to count invocations and self-schedules `delay = 1ms` 5 times will see exactly 5 invocations after `runUntil(t = 6ms)`. | Unit |
| AC-03 | Enqueueing 1500 events for an agent with mailbox capacity 1024 causes 476 `queue.overflow` increments (drop_oldest) and the most-recent 1024 events to be delivered. | Unit |
| AC-04 | An `ExecutionReportEvent` arriving when the best-effort lane is full and the must-deliver lane has space is delivered (not dropped). | Unit |
| AC-05 | A handler throwing once is logged but the agent continues; throwing twice within 10s of simulated time transitions to `FAILED`. | Unit |
| AC-06 | Multiple producer threads enqueueing to the same agent see exactly-once-or-not-at-all delivery (no lost or duplicated events). | Unit (multi-threaded) |
| AC-07 | When the kernel is `STOPPING`, no `onWakeup`/`onMarketData`/`onExecutionReport` is invoked; `onStop` is invoked exactly once. | Unit |
| AC-08 | The default `onStop` of a `TradingAgent` invokes `cancelAllOpenOrders()` exactly once. | Unit (with mock connector) |
| AC-09 | The 10 handlers are public/protected methods on `Agent` with the documented signatures from ADR-004 + ADR-006. | Compile-time + Unit |
| AC-10 | A drain task that finds the mailbox empty releases the guard; a producer arriving after release atomically re-arms the guard and submits a new drain task. | Unit (multi-threaded) |

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `simulator.agent.mailbox.capacity` | int ≥ 64 | 1024 | Total mailbox capacity per agent. |
| `simulator.agent.mailbox.overflow_policy` | `drop_oldest` / `block_producer` | `drop_oldest` | Best-effort-lane overflow handling. Must-deliver lane always blocks. |
| `simulator.agent.mailbox.must_deliver_reserve_fraction` | float ∈ [0.0, 0.5] | 0.25 | Fraction of mailbox capacity reserved for must-deliver events. |
| `simulator.agent.error.window` | duration | `10s` | Window for the "two consecutive errors → FAILED" rule. |

## Edge Cases

- **Producer enqueues, sees guard already taken, but drain releases the guard before checking the mailbox post-release** — R-03 handles this via the post-release re-check. The drain task re-acquires the guard and continues.
- **An agent's `onStart` itself throws** — handled by R-08; agent transitions to `FAILED` (one error in `onStart` is sufficient because the agent never reached `READY`).
- **Mailbox is full with all-must-deliver events** — fallback to `block_producer` for must-deliver per R-04; the kernel logs a sustained-back-pressure warning.
- **`onStop` throws** — logged but does not block the lifecycle transition to `STOPPED`. The error contributes to the `errors` counter but does not change the lifecycle outcome.
- **Reentrant `scheduleWakeup` from inside `onWakeup`** — fully supported; the new wakeup enters the F-001 scheduler queue and fires later.

## Out of Scope (v1)

- **`onMarketData` / `onExecutionReport` wiring to the FIX connector** — delivered by [F-003](../003-market-connector/requirements.md), which also added `onOrderCancelReject`, `onMarketDataSubscriptionFailed`, and `onSessionState`.
- **`LatencyApplier` per-channel + per-parity-group delivery timing** — ADR-008; not built and not yet a numbered feature. Events are delivered when they are enqueued.
- **`onPrivateSignal` wiring to the controller's `FundamentalEngine`** — delivered by [F-006](../006-fundamental-value/requirements.md) for a single process. Delivery to agents in another process is still to come.
- **`onControl` and the controller admin API** — ADR-009's control events; not built and not yet a numbered feature. `onControl` exists as a no-op handler and nothing produces a `ControlEvent`. A run is stopped through `AgentKernel.requestStop` (F-008).
- **The `FAILED` transition of R-08 for handler errors** — not implemented. The kernel catches, logs, and counts an error thrown from a handler, and the agent carries on however many it throws; there is no window and no threshold, and AC-05's second half is not met. An error thrown from `onInit` or `onStart` does fail the agent at once.

## Dependencies

| Feature | Relationship |
|---------|--------------|
| [001 — DES kernel](../001-des-kernel/requirements.md) | The agent kernel uses the DES scheduler to drive simulated-time wakeups; this feature consumes F-001's `Scheduler` API. |

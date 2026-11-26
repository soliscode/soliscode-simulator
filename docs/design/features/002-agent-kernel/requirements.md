# Feature 002 — Agent Kernel: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Rules

### R-01 — Each agent owns a mailbox of two lanes; one consumer drains it

Each registered agent has its own mailbox, made of two lanes (R-04): a must-deliver lane with a nominal capacity of 1024 entries, which grows past it, and a best-effort lane bounded at 1024. The capacities are the same for every agent and are set when the kernel is constructed; no scenario or deployment key sets them. The mailbox accepts events from any thread (multi-producer) but is drained by exactly one thread at a time (single-consumer): a ForkJoinPool worker, or the scheduler thread for a wakeup. Per-agent serialisation is enforced by an `AtomicBoolean` guard, not by per-agent threads.

### R-02 — Producers enqueue, then conditionally submit a drain task to the FJP

When an event is enqueued for agent `a`, the producer checks `a.running.compareAndSet(false, true)`. On success, it submits a drain task to the FJP. On failure (drain already in progress), no submission happens — the in-flight drain will pick up the new event before releasing the guard.

### R-03 — The drain task processes events to completion then releases the guard

A drain task drains the agent's mailbox until empty, then sets `running := false`. After releasing, it re-checks the mailbox; if non-empty (race against a producer), it re-acquires the guard and continues. This avoids lost wakeups under producer-consumer race.

Every handler runs under the guard, `onInit` and `onStart` included. `register` takes the guard before the agent can be found by a producer and holds it through both, so an event or wakeup that arrives while the agent starts waits in its mailbox and is handled once `onStart` has returned, by a drain started on release. Until T-0061 the two start handlers ran without the guard: a market maker that subscribed in `onStart` had the snapshots handled on a pool thread while `onStart` was still adding its first quotes to the order tracker, and the reader found an empty slot. The same re-check follows a wakeup dispatched inline. A handler entered without the guard trips an assertion, which is on in every test run and costs nothing in production.

An agent can be announced before it is registered (`AgentKernel.expect`), as a run does for each agent before opening its connector (T-0067). What is sent to an expected agent meanwhile, its connector's first `CONNECTING` and `READY` among it, is held, in the order sent, and handed to the agent's mailbox when it is registered, before the agent can be found by a producer, so that it comes ahead of anything sent later. It is handled after `onStart`. An event addressed to an agent the kernel has neither registered nor been told to expect is dropped and counted (`droppedForUnknownAgents`); the first for each such agent is logged at WARN, and the rest are not, so that a real misrouting is seen without a line per event.

### R-04 — A full best-effort lane drops its oldest event, a must-deliver event is never dropped

The mailbox has two lanes. The *must-deliver* lane takes `ExecutionReportEvent`, `OrderCancelRejectEvent`, `MarketDataSubscriptionFailedEvent`, `SessionStateEvent`, `TradingStatusEvent` (T-0088), the five `RfqEvent`s and `BusinessRejectEvent` (T-0087), `ControlEvent`, `MarketEvent`, `PrivateSignal`, and `StopEvent`. The *best-effort* lane takes `MarketDataEvent` and `WakeupEvent`.

- **Best-effort.** The lane is bounded (default 1024). When it is full, the oldest unread event in it is discarded and a per-agent overflow counter increments.
- **Must-deliver.** An event is never dropped to make room, and its producer is never made to wait. The lane has a nominal capacity (default 1024) and grows past it as it must. The first time an agent's backlog passes the nominal capacity a warning is logged, once per agent. The largest backlog an agent has had is kept.
- **The ceiling.** An agent whose must-deliver backlog passes a ceiling (default 100,000) is not draining its mailbox, and letting the lane grow further would only take memory. The agent is failed: what is queued for it and what arrives later is dropped and counted, and this is logged once. The agent is marked `FAILED` at once, so that the handler it is in sends nothing more. If its handler ever returns, it is given its `onStop` once, as any failing agent is (R-08), even if its mailbox is empty by then. If the handler it was in was its `onStop`, that counts as the one. Failing and stopping claim an agent's end once between them, so an agent that has had its stop is never failed after it. `AgentKernel.isDone` says when an agent's handlers are done for good: its stop has run, or it has failed and had its stop, or it failed starting (after the stop it is owed, if it was failed for its backlog while starting). Only then may another thread read what the agent keeps for its handlers alone (T-0155).

The producer does not block because the producer is usually a FIX poll thread, which holds its library's lock while it delivers, and the agent whose mailbox is full needs that lock to send from the handler that would make room. Blocking would deadlock the two, and would stop FIX traffic for every agent meanwhile. ADR-004 and the first wording of this rule had the producer block; see the design for the reasoning.

### R-05 — Agents have a fixed lifecycle owned by the kernel

Lifecycle states (kernel-driven): `NEW → INITIALIZING → CONNECTING → SUBSCRIBING → READY ↔ DEGRADED → STOPPING → STOPPED`, plus terminal `FAILED`. Transitions are not callable from agent code; the kernel transitions in response to connector state, scenario lifecycle, and error policy.

**Stopping.** A stop is requested once; later requests do nothing, so `onStop` runs exactly once. From the moment a stop is requested the agent is no longer driven:

- The stop travels through the mailbox, behind whatever is already queued.
- Of what is queued ahead of it, only reports on the agent's own orders are still delivered: `ExecutionReportEvent` and `OrderCancelRejectEvent`. A fill that reached the agent's mailbox before the stop is therefore counted in its position.
- Everything else is withheld: market data, wakeups (including ones the agent scheduled earlier that fall due later), private signals, session-state events, subscription failures, market events, and control events. Nothing of these kinds is accepted after the request either.
- Once `onStop` has run the agent is `STOPPED` and receives nothing at all. A report on one of its orders that arrives after that, such as the confirmation of a cancel it sent in `onStop`, is not delivered.
- Withheld events are counted per agent and not logged one by one.

A `TradingAgent` also refuses to send a new order or a replace once it is stopping, stopped, or failed, so a fill delivered in that window cannot make a strategy put new orders into the market. It can still cancel. Decided with the user on 2026-10-11 (T-0043).

### R-06 — Thirteen overridable handlers; default implementations are no-ops

The `Agent` abstract class exposes fifteen `onX` handlers: the ten of ADR-004 and ADR-006 (`onInit`, `onStart`, `onWakeup`, `onMarketData`, `onExecutionReport`, `onSessionState`, `onMarketEvent`, `onPrivateSignal`, `onControl`, `onStop`), two added with the connector's cancel, replace, and subscription work, `onOrderCancelReject` (F-003 R-12) and `onMarketDataSubscriptionFailed` (F-003 R-14), `onTradingStatus`, added with the market's trading status (F-003 R-22, T-0088), and `onRfq` and `onBusinessReject`, added with RFQ (F-003 R-23, T-0087). Each default implementation is empty (no-op) so a minimal agent overrides only what it needs.

### R-07 — Must-deliver events are handled first; within a lane, in arrival order

Each lane is delivered in the order its events arrived. Across the lanes, a drain takes from the must-deliver lane whenever it holds anything and from the best-effort lane only when the must-deliver lane is empty. So an execution report can be handled before market data that arrived ahead of it, and a flood of market data cannot hold back a fill, a session change, or a stop. There is no ordering by event kind within a lane.

A wakeup is the exception to the mailbox altogether: it is dispatched inline on the scheduler thread under the agent's guard, and goes to the best-effort lane only if the guard is held at that moment.

ADR-004, and the first wording of this rule, had one queue delivered in arrival order across kinds.

### R-08 — Uncaught handler exceptions are caught, logged, and counted; two errors within a window transition to FAILED

The kernel catches every `Throwable` thrown from a handler. It logs at ERROR with the agent id and the event being processed, increments a per-agent `errors` counter, and continues with the next event. A second error within a configurable window of the one before it (default 10 simulated seconds) transitions the agent to `FAILED`.

- The two errors need not be adjacent. Events the agent handled successfully in between do not reset anything: an agent with one broken handler among several working ones is still broken.
- The window runs from the latest error, so errors that keep arriving further apart than the window never fail the agent, and each is logged.
- On failing, the agent's `onStop` is invoked once, with the reason `failed`, so that it can release what it holds outside the simulator; a `TradingAgent` cancels its working orders. An error thrown there is logged and ignored.
- A `FAILED` agent receives no further events. Events addressed to it, its own pending wakeups included, are dropped and counted, without a log line each. A later request to stop it does nothing.
- The failure is logged once, at ERROR, naming the agent, both errors, and the window.
- An error thrown from `onInit` or `onStart` fails the agent at once, without its `onStop`: it never started.
- An error thrown from `onStop` during an ordinary stop is logged, and the agent is still `STOPPED`.

Notifying the controller of a failure is not implemented; there is no controller process yet. The run summary of [F-008](../008-running-a-scenario/requirements.md) marks failed agents.

### R-09 — Wakeup self-scheduling: the agent's primary mechanism for proactive action

The kernel provides `kernel().scheduleWakeup(delay, reasonTag)` to agent code. The agent receives a `WakeupEvent` at `currentTime() + delay` (R-07 says how it is delivered). Agents that follow Poisson arrival patterns (e.g. `NoiseAgent`) self-schedule by drawing the next inter-arrival from an exponential distribution and calling `scheduleWakeup`.

**A wakeup is self-only.** An agent can schedule a wakeup for itself and for no other agent. Agents are meant to affect each other only through the market, and a wakeup aimed at another agent would be a second way. It is made impossible, not merely refused:

- Each agent is given a `KernelHandle` of its own when it is registered: the one `kernel()` returns and the one in every context. The handle knows whose it is.
- `KernelHandle.scheduleWakeup` takes a delay and a tag and no agent, so there is nothing to pass that could name another agent. No method of `KernelHandle` takes an agent id.
- The agent never holds the `AgentKernel` itself, which is not a `KernelHandle`. The kernel has its own `scheduleWakeup(target, delay, reasonTag)`, for whoever runs the kernel, and agent code cannot reach it.

Until T-0049 there was one handle, the kernel itself, shared by every agent, and its `scheduleWakeup` took any agent's id. The other way considered was to keep that signature and have the kernel refuse a wakeup whose target is not the agent whose handler is running. It was not taken: the kernel cannot always tell who is calling (a wakeup may be scheduled from a thread that is in no handler), the mistake would be found only at run time, and an API that asks for a target invites one.

### R-10 — `onStop` cancels resting orders by default

The default `onStop` implementation invokes `TradingAgent.cancelAllOpenOrders()` (when the concrete agent extends `TradingAgent`) before returning. Agents may override `onStop` to add custom shutdown logic, but the default cancel-all keeps the book clean on scenario teardown.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|--------------|
| AC-01 | A `NoiseAgent` registered with the kernel transitions `NEW → INITIALIZING → CONNECTING → SUBSCRIBING → READY → STOPPING → STOPPED` over a smoke run. | Unit |
| AC-02 | An agent that overrides `onWakeup` to count invocations and self-schedules `delay = 1ms` 5 times will see exactly 5 invocations after `runUntil(t = 6ms)`. | Unit |
| AC-03 | Enqueueing 1500 events for an agent with mailbox capacity 1024 causes 476 `queue.overflow` increments (drop_oldest) and the most-recent 1024 events to be delivered. | Unit |
| AC-04 | A must-deliver event is delivered, in order, however many are already waiting: past the lane's nominal capacity nothing is dropped and no producer waits, with one producer or several. A full best-effort lane drops its oldest event and counts it. An agent whose must-deliver backlog passes the ceiling is failed, takes no more memory, and gets its `onStop` once when its handler returns. A flood of execution reports faster than the agent drains them all arrives. | Unit (`AgentKernelBacklogTest`) |
| AC-05 | A handler throwing once is logged but the agent continues; throwing twice within 10s of simulated time transitions to `FAILED`, whichever handler it is and whatever succeeded in between; twice further apart does not. A failed agent gets its `onStop` once and then nothing: later events, its own wakeups, and a stop request are dropped. | Unit (`AgentKernelFailureTest`) |
| AC-06 | Multiple producer threads enqueueing to the same agent see exactly-once-or-not-at-all delivery (no lost or duplicated events). | Unit (multi-threaded) |
| AC-07 | Once a stop is requested, of what is queued ahead of it only execution reports and cancel rejects reach the agent; events of every other kind, whether queued before the request or arriving after it, and wakeups already scheduled, are withheld and counted. After `onStop` nothing is delivered, order reports included. `onStop` runs exactly once however often a stop is requested. | Unit (`AgentKernelStopTest`) |
| AC-08 | The default `onStop` of a `TradingAgent` invokes `cancelAllOpenOrders()` exactly once. | Unit (with mock connector) |
| AC-09 | The 13 handlers of R-06 are public methods on `Agent` with no-op defaults. | Compile-time + Unit |
| AC-10 | A drain task that finds the mailbox empty releases the guard; a producer arriving after release atomically re-arms the guard and submits a new drain task. | Unit (multi-threaded) |
| AC-11 | A wakeup an agent schedules reaches that agent and no other; every handle an agent is given, in each context and from the base class, is one and the same and is not another agent's; no method of `KernelHandle` takes an agent id and the kernel is not a `KernelHandle`; the kernel's own method can still wake any agent. | Unit (`AgentKernelWakeupTest`) |
| AC-12 | An event and a wakeup that arrive while an agent's `onStart` is running are handled after it returns, in order, and never beside it; an agent whose `onStart` throws has later events dropped, not handled. | Unit (`AgentKernelStartTest`) |
| AC-13 | What is sent to an expected agent before it is registered is handled after its `onStart`, each event once and in the order sent, including events sent while it is being registered; events for an agent neither registered nor expected are dropped and counted; a run delivers an event its connector sends as it opens. A run where every agent connects logs no warning or error from the kernel or the connector. | Unit (`AgentKernelExpectTest`, `ScenarioRunnerTest`), Integration (`CommandLineOutputTest`) |

## Configuration

None of these is bound to a file or a command-line option. The names are labels for constructor defaults, as in [architecture.md, section 8.5](../../system/architecture.md#85-settings-that-are-not-in-any-file). `ScenarioRunner` constructs the kernel with the defaults.

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `simulator.agent.mailbox.capacity` | int ≥ 1 | 1024 | Capacity of each lane: the bound of the best-effort lane and the nominal size of the must-deliver lane, which may be given separately. Set through `AgentKernel`'s constructor; not bound to a configuration file. |
| `simulator.agent.mailbox.must-deliver-ceiling` | int ≥ lane capacity | 100000 | Must-deliver backlog past which an agent is failed as not draining (R-04). Set through `AgentKernel`'s constructor; not bound to a configuration file. |
| `simulator.agent.error.window` | duration | `10s` | Window for the "two errors → FAILED" rule of R-08, in simulated time. Set through `AgentKernel`'s constructor; not yet bound to a configuration file. |

## Edge Cases

- **Producer enqueues, sees guard already taken, but drain releases the guard before checking the mailbox post-release** — R-03 handles this via the post-release re-check. The drain task re-acquires the guard and continues.
- **An agent's `onStart` itself throws** — handled by R-08; agent transitions to `FAILED` (one error in `onStart` is sufficient because the agent never reached `READY`).
- **Must-deliver events arriving faster than the agent handles them** — the lane grows and nothing is dropped; a warning is logged the first time the backlog passes the lane's nominal capacity (R-04).
- **An agent stuck in a handler** — its must-deliver lane grows to the ceiling, the agent is failed, and later events for it are dropped and counted. Its stop handler cannot run while it is stuck, so its working orders are not cancelled unless the handler returns.
- **`onStop` throws** — logged but does not block the lifecycle transition to `STOPPED`. The error contributes to the `errors` counter but does not change the lifecycle outcome.
- **Reentrant `scheduleWakeup` from inside `onWakeup`** — fully supported; the new wakeup enters the F-001 scheduler queue and fires later.

## Out of Scope (v1)

- **`onMarketData` / `onExecutionReport` wiring to the FIX connector** — delivered by [F-003](../003-market-connector/requirements.md), which also added `onOrderCancelReject`, `onMarketDataSubscriptionFailed`, and `onSessionState`.
- **`LatencyApplier` per-channel + per-parity-group delivery timing** — ADR-008; not built and not yet a numbered feature. Events are delivered when they are enqueued.
- **`onPrivateSignal` wiring to the controller's `FundamentalEngine`** — delivered by [F-006](../006-fundamental-value/requirements.md) for a single process. Delivery to agents in another process is still to come.
- **`onControl` and the controller admin API** — ADR-009's control events; not built and not yet a numbered feature. `onControl` exists as a no-op handler and nothing produces a `ControlEvent`. A run is stopped through `AgentKernel.requestStop` (F-008).
- **Telling the controller that an agent failed** — R-08 as first written had the controller notified. There is no controller process to tell; a failure is logged and shown in the run summary.

## Dependencies

| Feature | Relationship |
|---------|--------------|
| [001 — DES kernel](../001-des-kernel/requirements.md) | The agent kernel uses the DES scheduler to drive simulated-time wakeups; this feature consumes F-001's `Scheduler` API. |

ADR-004: Agent Architecture
Status: Proposed
Deciders: TBD
Date: 2026-05-22
Depends on: ADR-001 (DES time model), ADR-002 (multi-process concurrency, ForkJoinPool actor isolation), ADR-003 (MarketConnector surface)

Context
ADR-002 fixed the macro structure of an agent process: Artio for FIX, Disruptor for inbound event routing, ForkJoinPool for agent decision logic, an actor-style guarantee that each agent owns its state exclusively. ADR-003 fixed the surface the agent talks to the market through. This ADR fills the gap between those two: what is an agent, internally, in this simulator? What does its code look like? What lifecycle does it go through, what events does it receive, what state does it own, and what is the contract for adding a new kind of agent?

Three constraints from the handoff prompt and prior ADRs bound the design space:

1. **No agent-to-agent communication.** All inter-agent interaction flows through the market. An agent has no API for sending a message to another agent or for reading another agent's state. This is a hard isolation constraint, not a guideline.
2. **Multi-instrument.** A single agent may operate on more than one instrument simultaneously. The model must not assume one-agent-one-instrument.
3. **Java only; no Loom virtual threads.** ADR-002 explicitly removed virtual threads from the design. Agent code runs on `ForkJoinPool` worker threads, on top of which the actor invariant must be preserved by a per-agent guard rather than by a thread per agent.

The agent abstraction is also the primary extensibility surface of the simulator. ADR-005 will enumerate the specific agent kinds we ship, but new agent kinds must be addable in user code without modification of the kernel — this ADR sets the contract that makes that possible.

Survey of Existing Simulators

ABIDES (JPM, 2019) — Each agent extends a Python `Agent` base class and overrides a small set of lifecycle hooks: `kernelInitializing`, `kernelStarting`, `wakeup(currentTime)`, `receiveMessage(currentTime, msg)`, `kernelStopping`, `kernelTerminating`. The kernel calls these four lifecycle hooks in fixed order around the simulation; in between, agents are driven entirely by the two event handlers. Agents schedule their own next wakeup with `setWakeup(time)` typically drawn from an exponential distribution for Poisson arrivals. Agent state is plain instance fields, accessed only on the kernel thread that delivers events to that agent — single-threaded by construction because the entire simulation runs on one thread. Helper methods on the base class wrap order submission (`placeLimitOrder`, `placeMarketOrder`, `cancelAllOrders`). Internal strategy state is typically a small string-tagged state machine (`AWAITING_SPREAD`, `ACTIVE`, etc.) implemented in the subclass's handlers. This is the dominant academic agent shape. [GitHub](https://github.com/abides-sim/abides/blob/master/agent/ZeroIntelligenceAgent.py), [ExperimentalAgents wiki](https://github.com/abides-sim/abides/wiki/ExperimentalAgents)

MAXE (Oxford-Man) — Every entity in the simulator — exchange, trader, news outlet, social-media feed — is an agent subclassing a common C++ base. Agents are dormant unless delivered a message. There is no separate "wakeup" hook; future wakeups are modelled as a message an agent sends to itself with a future timestamp. This collapses ABIDES's two event handlers into one. XML configuration assembles the agent population per scenario. [MAXE DeepWiki](https://deepwiki.com/maxe-team/maxe/1-maxe-overview), [GitHub](https://github.com/maxe-team/maxe)

Stockyard (INFORMS WSC 2017) — Discrete-event kernel with an explicit latency matrix. Agents are sketched in the paper as objects with an `act()` method invoked from a global event queue; the framework around them is closer to ABIDES than to MAXE. [INFORMS PDF](https://www.informs-sim.org/wsc17papers/includes/files/092.pdf)

SHIFT (Stevens Institute) — Each trader is its own OS process with its own threading and lifecycle. There is no shared simulator kernel; the kernel role is played by the matching engine and brokerage center, against which trader processes act as ordinary FIX clients. Inside a trader process, the architecture is whatever the user writes — there is no enforced agent shape. This is at one extreme of the design space: maximum freedom, no contract. [Stevens FSC](https://fsc.stevens.edu/high-frequency-trading-simulation-system/), [arXiv](https://arxiv.org/abs/2002.11158)

Erlang/Akka actor-based ABM (Pereira et al., 2021) — A reactive-actor implementation of an economic ABM using Erlang processes — one Erlang process per agent, mailbox per agent, asynchronous message passing. Successfully ran 1400+ economic agents in 2–6 seconds, demonstrating that the actor model scales naturally to ABM. [ResearchGate](https://www.researchgate.net/publication/350217974_From_agent-based_modeling_to_actor-based_reactive_systems_in_the_analysis_of_financial_networks)

Coroutine/continuation approaches (Kotlin actors, fintech-kMC) — Some simulators model an agent as a single linear coroutine that yields back to the scheduler at decision points, restoring its continuation when the next event arrives. Elegant when the host language supports cheap continuations (Kotlin, Go, Erlang, post-Loom Java); awkward otherwise. [fintech-kMC](https://arxiv.org/pdf/2301.01807), [Kotlin actor](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines.channels/actor.html)

Options Considered

Option A: Event-handler base class (Recommended)
An abstract `Agent` base class exposes a fixed set of overridable handler methods: `onInit`, `onStart`, `onWakeup`, `onMarketData`, `onExecutionReport`, `onSessionState`, `onControl`, `onStop`. The kernel delivers one event at a time to one agent at a time (per-agent serialisation); the agent's handlers run to completion on a `ForkJoinPool` worker thread. Agent state is private instance fields, never accessed concurrently because the per-agent guard ensures only one handler runs at a time for a given agent. New agent kinds extend this base class and override what they need. This is the ABIDES shape, transcribed into Java and made multi-threaded by per-agent serialisation rather than by single-threaded global execution.

Pros: Mechanically simple. Familiar to anyone who has worked with ABIDES, Akka, or Spring's event publisher. Maps directly onto the Disruptor + ForkJoinPool primitives from ADR-002 — the Disruptor handler enqueues an event onto the target agent's mailbox and submits a "drain mailbox" task to the FJP if the agent is not already running. The per-agent guard is a single `AtomicBoolean` (or equivalent). No continuations, no virtual threads, no coroutine library. Stack traces are intelligible: each invocation is a normal Java call stack. Testable: an agent is just a class; tests deliver a sequence of synthetic events and assert on outbound calls.
Cons: Strategy state machines must be encoded explicitly as instance fields (`enum State`, `int waitingForReplyTo`, etc.). Long sequential workflows ("send order, wait for fill, send next order, wait again") become awkward because each "wait" must be expressed as a state transition. Most trading strategies tolerate this fine — they are reactive by nature — but the simulator's testing harness benefits from sequential clarity, addressed in Consequences.

Option B: One self-message handler (MAXE shape)
Collapse the multiple handlers into a single `onMessage(event)` that receives all events regardless of kind, with the agent's wakeups modelled as messages the agent sends to itself with future timestamps. Just one virtual method to override.
Pros: One handler is even simpler than several. No conceptual distinction between "the clock tapped me" and "the market sent me a fill" — they are both inbound events.
Cons: Loses the type clarity that comes from dispatching on event kind in the kernel rather than in the agent. Every agent must repeat the same dispatch logic (`if event is WakeupEvent ...`), or share a base class that does it, in which case Option A is recovered indirectly. Java's type system rewards the multi-handler form: each handler is statically typed for its event class. The MAXE shape is a better fit in C++ with templates than in Java.

Option C: Coroutine / linear-flow agent
Each agent is a `Runnable` or `Callable` whose body is a linear narrative; "wait for the next fill" is expressed as a blocking call on a per-agent channel, the kernel scheduling the agent forward only when the next event for it is available. Either requires Loom virtual threads (rejected in ADR-002) or a coroutine framework (Quasar, Kotlin coroutines) layered on top of Java.
Pros: Strategy code reads top-to-bottom; multi-step workflows are obvious.
Cons: Requires either a coroutine library (dependency, runtime cost, stack-trace obfuscation) or Loom virtual threads (rejected). Per-agent scheduling state lives in continuation frames rather than instance fields, which complicates checkpointing and observability. Doesn't compose cleanly with Disruptor fanout — every agent needs a yieldable mailbox, not a callback. Rejected on the ADR-002 constraint alone.

Option D: Externalised state-machine DSL
Author each agent as a declarative state-machine specification (YAML, Java DSL, etc.) that the kernel interprets. Strategy logic becomes data; the kernel becomes a state-machine interpreter.
Pros: Scenarios become declarative end-to-end. Editable without recompilation.
Cons: Drastically narrows the expressible strategies — anything with non-trivial valuation logic (Bayesian updates, Hawkes processes, RL policies) is unrepresentable in a state-machine DSL. Pushes complexity into a DSL that has to grow into a programming language as soon as the strategies become interesting. Rejected as overconstraining the agent design space.

Decision
Adopt Option A: an event-handler base class with per-agent serialisation via a mailbox guard.

Base class
A concrete agent extends an abstract `Agent` class located in the `simulator-agent-api` module. The class is annotation-free Java with no Spring dependencies. The complete set of overridable methods is:

| Method | Called when | Default |
|--------|-------------|---------|
| `onInit(InitContext)` | Once, immediately after construction, before any connector activity. Receives scenario configuration (immutable) and a reference to the agent's `MarketConnector`. | No-op |
| `onStart(StartContext)` | Once, after the agent's `MarketConnector` reaches `READY` and any initial subscriptions are confirmed. The first opportunity for strategy work. | No-op |
| `onWakeup(WakeupContext)` | When a previously scheduled wakeup fires. The context carries the simulated time and the reason tag the agent supplied when scheduling. | No-op |
| `onMarketData(MarketDataEvent)` | When market data arrives on a subscribed instrument. | No-op |
| `onExecutionReport(ExecutionReportEvent)` | When an `ExecutionReport` arrives for one of the agent's orders. | No-op |
| `onOrderCancelReject(OrderCancelRejectEvent)` | When the market refuses one of the agent's cancel or cancel-replace requests (FIX `OrderCancelReject`). The targeted order keeps working under its previous terms. Must-deliver, like execution reports. Added with F-003 R-12. | No-op |
| `onMarketDataSubscriptionFailed(MarketDataSubscriptionFailedEvent)` | When a market-data subscription the agent asked for could not be established: the market rejected it, or no market data arrived after every request the connector is allowed. Must-deliver. Added with F-003 R-14. | No-op |
| `onSessionState(SessionStateEvent)` | When the connector's aggregate session state changes (`READY` / `DEGRADED` / `RECONNECTING` / `DISCONNECTED`). | No-op |
| `onMarketEvent(MarketEvent)` | When an exogenous event is delivered for an instrument or instrument set the agent is sensitive to: news, earnings, economic indicators, regime changes, halts. The event carries the instrument scope and a category tag. See "Market events" below and ADR-007 for the full event taxonomy. | No-op |
| `onControl(ControlEvent)` | When the simulation controller delivers a kernel-level control message (halt, clock advance, configuration reload). Not for semantic exogenous events — those use `onMarketEvent`. See ADR-009. | No-op |
| `onStop(StopContext)` | Once, when the agent is being torn down (scenario end or controller-initiated). The agent's last opportunity to cancel resting orders, flush metrics, etc. | Default cancel-all on the agent's outstanding orders, then no-op |

Default implementations are intentionally empty so a minimal agent (e.g. a noise trader) overrides only `onStart` and `onWakeup`. The simulator-provided agent kinds (ADR-005) extend `Agent` directly; user-supplied agent kinds do the same.

Market events
A `MarketEvent` carries three fields the agent can dispatch on: a `category` (`NEWS`, `EARNINGS`, `MACRO_INDICATOR`, `REGIME_CHANGE`, `HALT`, ... — extensible per ADR-007), an `InstrumentScope`, and a `payload` whose shape depends on the category. The scope is one of:

- `INSTRUMENTS(set)` — applies only to a specific set of instruments (e.g. an earnings event for `AAPL`, a halt on `TSLA`)
- `SECTOR(name)` or `INDEX(name)` — applies to instruments belonging to a sector or index (resolved by the controller against scenario configuration)
- `BROAD` — applies to every instrument in the scenario (e.g. a Fed rate decision, a country-level macro indicator)

Each agent declares a `MarketEventSubscription` in scenario configuration that selects which scopes it receives. The default subscription is the union of (a) the agent's traded instrument set and (b) `BROAD`. An agent can opt in to wider scopes — for example, a sector-rotation agent might subscribe to `SECTOR(*)` events even on sectors it does not currently trade. The kernel performs scope filtering before enqueueing; an agent never receives an event outside its declared subscription, and the handler is not called.

This is the agent-side surface only; the controller-side mechanism for generating, scheduling, and broadcasting market events is ADR-007's concern, and the subscription/routing model layered on top of the connector is ADR-008's. ADR-004 commits the contract: there is a distinct event channel for exogenous semantic events; it is scoped by instrument; and the agent handler receives only events that match its declared subscription.

Lifecycle state machine
Every agent goes through a fixed lifecycle independent of any strategy state the agent may maintain internally. The kernel owns this state machine and transitions are not subject to agent code.

```
NEW
 │  (constructor returns)
 ▼
INITIALIZING ─── onInit ───┐
 │                          │
 │                          ▼
CONNECTING (MarketConnector logon in flight)
 │
 ▼
SUBSCRIBING (initial market-data subscriptions in flight, if any)
 │
 ▼
READY ──── onStart, then steady-state event delivery ────┐
 │                                                        │
 │ session degraded                                       │
 │   ▼                                                    │
 │ DEGRADED (event delivery paused except onSessionState) │
 │   │ session restored                                   │
 │   └──────────────────────►───────────────────────────► │
 │                                                        │
 │ scenario stop or controller halt                       │
 │   ▼                                                    │
STOPPING ─── onStop ───────────────────────────────────► STOPPED
 │
 │ unrecoverable error (uncaught exception in any handler twice
 │ in a row, or connector FAILED)
 ▼
FAILED ─────────────────────────────────────────────────► STOPPED
```

The kernel guarantees: `onInit` is called exactly once before any other handler; `onStart` is called exactly once and only after `READY`; `onStop` is called exactly once and only from `STOPPING`; `onWakeup`/`onMarketData`/`onExecutionReport` are called only between `READY` and `STOPPING`, and never while `DEGRADED`. `onSessionState` is called whenever the aggregate session state changes (including transitions into and out of `DEGRADED`). `onMarketEvent` and `onControl` may be called in any state from `READY` onwards, *including* `DEGRADED` — an agent that cannot trade while its FIX session is down can still meaningfully update internal beliefs in response to an earnings event or a halt notification.

Mailbox contract
Each agent owns a bounded mailbox — concretely an SPSC ring buffer (JCTools `SpscArrayQueue`) per agent, sized by configuration (default 1024 entries). The Disruptor handler running the inbound FIX event stream is the sole producer to each mailbox; the FJP worker that drains the agent is the sole consumer. Events are delivered in arrival order across event kinds; there is no per-kind queue and no priority lane.

If the mailbox fills, the default overflow policy is `drop_oldest` with a hard alarm: the oldest event in the mailbox is discarded, the per-agent `queue.overflow` counter is incremented, and an alarm is raised to the controller (severity escalates with sustained overflow). The rationale is asymmetric: for market data, coalescing is an expected production behaviour — a real subscriber that falls behind eventually sees fresh snapshots and skips stale deltas, and the agent's logic must already tolerate gaps in market-data sequence numbers (ADR-008 will document the contract). Blocking the FIX intake on a slow agent, by contrast, propagates back-pressure to the market itself and corrupts the latency profile of every other agent sharing the same agent process. `block_producer` remains available as an opt-in for scenarios that explicitly value lossless delivery over latency fidelity (e.g. correctness regression tests against the market's session-layer state machine), set per-agent or per-scenario in configuration. The choice of policy is observable: agents under `drop_oldest` emit the `queue.overflow` counter and an `agent.overflow_alarm` event on every overflow burst; the controller surfaces these in scenario reports.

A subtlety: under `drop_oldest`, `ExecutionReport` events and `SessionStateEvent` events are *not* eligible for drop — losing an execution report would desync the agent's view of its own position. The mailbox is logically two-tier: a "must-deliver" lane (execution reports, session state, control, market events, stop) that the kernel will block to deliver, and a "best-effort" lane (market data, wakeup) that participates in `drop_oldest`. In practice this is implemented as two regions of the same ring buffer with separate head pointers; the kernel reserves a configurable fraction (default 25%) of the mailbox for must-deliver events. If the must-deliver region itself fills, the kernel falls back to `block_producer` regardless of the configured policy, since dropping a fill is never the right choice.

Per-agent serialisation guard
Per-agent execution is single-threaded by construction: a per-agent `AtomicBoolean` `running` is set true when the kernel submits a "drain mailbox" task to the FJP, and false again when the drain completes. Producers (the Disruptor handler) only enqueue and conditionally submit; they never invoke handlers. The drain task processes events until the mailbox is empty, then releases the guard. If an event arrives during a drain, the drain sees it and processes it without releasing the guard. This is the LMAX Disruptor consumer-with-async-handoff pattern adapted to per-agent fanout. There is no `synchronized`, no `ReentrantLock`, no `volatile` on agent state — the guard alone is sufficient because exactly one FJP thread holds the right to invoke the agent at any time.

Outbound surface
The agent calls into its `MarketConnector` (ADR-003) for all outbound trading actions. The connector's API is synchronous from the agent's perspective but non-blocking in implementation (orders are encoded into Artio's flyweight encoders and enqueued for the NIO thread). The agent receives delivery and execution acknowledgement asynchronously via `onExecutionReport`. The agent schedules future wakeups by calling `kernel.scheduleWakeup(delay, reasonTag)`; the kernel enqueues a `WakeupEvent` into the agent's mailbox at the appropriate simulated time. The agent never directly accesses other agents, the controller, or the market — its only outbound surfaces are `MarketConnector` and `kernel`.

Multi-instrument
An agent's instrument set is declared in scenario configuration and resolved into a set of subscriptions at `SUBSCRIBING` time. Inside the agent, market-data events and execution reports carry the instrument identifier explicitly; the agent dispatches internally. No assumption of one-agent-one-instrument lives anywhere in the kernel.

Extensibility
New agent kinds are added by writing a Java class that extends `Agent` and registering it via Java's `ServiceLoader` mechanism (a `META-INF/services/com.soliscode.simulator.agent.AgentFactory` entry, mirroring the same SPI pattern the market uses for its plugins). The scenario configuration refers to an agent kind by its registered name. The simulator-provided kinds (ADR-005) and any user-supplied kinds are equal-status; the kernel does not privilege built-ins.

Error handling
An uncaught exception in any handler is caught by the kernel, logged with the agent's id and the offending event, and counted on a per-agent `errors` counter. Two consecutive errors within a configurable window (default: any two within 10 simulated seconds) transition the agent to `FAILED`. A `FAILED` agent receives no further events; the scenario continues without it. The controller is notified so the scenario can decide whether the failure is fatal to the run as a whole — most stress scenarios want to record but not abort on individual failures, while reproducibility-style runs do want to abort.

Test harness convenience
The base class is testable without the full kernel: a test harness instantiates the agent, calls `onInit` and `onStart` directly with synthetic contexts, then delivers a scripted sequence of events via `deliver(event)` and asserts on calls made to a mock `MarketConnector`. The harness does not run the FJP, the Disruptor, or Artio. This is the standard table-driven test pattern from the market project's per-component tests, applied unchanged here.

Consequences

The `simulator-agent-api` module is the public extensibility surface and is the only module a user-supplied agent must depend on. It contains the `Agent` abstract class, the event types, the context types, and the `AgentFactory` SPI. It depends on the `simulator-connector` API (ADR-003) and nothing else. It is annotation-free Java.

The Disruptor handler topology in each agent process is: one Disruptor consuming Artio's inbound FIX event stream, one consumer per market-data fanout group, one consumer feeding agent mailboxes by routing each event to the target agent's `SpscArrayQueue`. The FJP drains agent mailboxes. This is consistent with ADR-002 but pinned down here: the Disruptor handlers do not invoke agent handlers; they only enqueue.

Strategy state machines are an agent-private concern. Subclasses encode their own state with an `enum` field or a small state object. The kernel offers no facility for declarative strategy state; introducing one would be Option D, rejected above. Some specific kinds will use the same internal pattern repeatedly; if a useful pattern emerges, it can be hoisted into a reusable base class layered on top of `Agent` (e.g. `MakerAgent`, `TakerAgent`) without changing the kernel contract. ADR-005 may do this for built-in kinds.

The control-plane event surface (`onControl`) is the agent's interface to kernel-level controller messages — clock advance in accelerated mode, halt, configuration reload — defined by ADR-009. Semantic exogenous events (news, earnings, macro indicators, regime changes, halts) take the separate `onMarketEvent` path with explicit instrument scope, defined by ADR-007. Both are delivered to the agent's mailbox like any other event and processed under the same per-agent guard; neither bypasses the mailbox. Keeping the two surfaces distinct lets the kernel route market events by instrument-scope filter (so an AAPL-only agent never sees a TSLA earnings event in its mailbox at all), while keeping control events as a broadcast channel to every live agent.

Per-agent metrics (queue depth, queue overflow count, handler error count, handler latency histogram) are emitted by the kernel without the agent's involvement. The agent can additionally publish its own counters; these are aggregated by the controller per ADR-010.

This decision constrains ADR-005 (Agent Taxonomy) to express each built-in kind as a subclass of `Agent` with its own state and overridden handlers. ADR-006 (Valuation Model) defines the inputs to whatever valuation calculation an agent performs in its handlers — typically inside `onMarketData`, `onMarketEvent`, and `onWakeup`. ADR-007 (Event Model) defines the `MarketEvent` taxonomy — categories, payloads, scoping rules, and the controller-side generation and injection mechanism. ADR-008 (Information Model) defines which market-data event variants are visible to which agent kinds, the per-instrument latency model on the data path, and how the `MarketEventSubscription` interacts with the FIX market-data subscription set. ADR-009 (Scenario Model) defines how agent kinds, parameters, instrument sets, and market-event subscriptions are expressed in scenario configuration, and how kernel-level `ControlEvent`s (clock, halt, reload) are issued by the controller.

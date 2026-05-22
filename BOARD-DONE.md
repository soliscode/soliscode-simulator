# Simulator BOARD — Done

Archive of completed tasks for the agent-based market simulator. Newest completion first. See [BOARD.md](BOARD.md) for active work and [CLAUDE.md](CLAUDE.md) for the task-tracking rules.

## Done

### T-0003

id: T-0003
feature: design
component: docs/design/system/decisions
tags: adr, agent-taxonomy, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-005: Agent Taxonomy**

Write [`docs/design/system/decisions/005-agent-taxonomy.md`](docs/design/system/decisions/005-agent-taxonomy.md) enumerating the agent kinds the simulator ships, their hierarchy, and the behavioural contract each kind commits to. Aligned with ADR-004's `Agent` base class and ADR-007's `MarketEvent` taxonomy (deferred — must not depend on the specific event categories).

Acceptance criteria:
- [x] ADR file exists at `docs/design/system/decisions/005-agent-taxonomy.md`
- [x] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [x] Survey section cites concrete sources (ABIDES, SHIFT, MAXE, Stockyard, plus the classical agent-zoo academic precedent — Santa Fe, Chiarella, Lux/Marchesi, etc.) for the agent kinds they ship
- [x] At least three options considered for the taxonomy structure (flat list vs. hierarchical class tree vs. behaviour-composition / mixin) with pros and cons
- [x] Decision enumerates a concrete starter set of agent kinds with one-line behavioural contracts each, organised as a hierarchy under `Agent` (ADR-004)
- [x] Consequences enumerate what the decision requires of ADR-006 (Valuation) and ADR-009 (Scenario config), and call out the extensibility surface for user-supplied agent kinds

Outcome: shallow hierarchy under ADR-004's `Agent`: `TradingAgent` (state-holding) → behavioural bases (`LiquidityProviderAgent`, `LiquidityTakerAgent`, `ExecutionAlgoAgent`) → eleven concrete starter kinds (`NoiseAgent`, `ZeroIntelligenceAgent`, `ValueAgent`, `MomentumAgent`, `MeanReversionAgent`, `InformedAgent`, `NewsTraderAgent`, `MarketMakerAgent`, `TwapAgent`, `VwapAgent`, `PovAgent`, `IcebergAgent`). First-class `InstrumentSelector` with `EXPLICIT(set)` / `ALL` / `MATCH(pattern)` forms; `ALL` is the canonical market-maker configuration. Multi-instrument supported and expected; cross-instrument strategies deferred. Switching agents (Lux-Marchesi) and component composition (Chiarella-Iori) listed as second-wave extensions the hierarchy already accommodates. See [005-agent-taxonomy.md](docs/design/system/decisions/005-agent-taxonomy.md).

### T-0002

id: T-0002
feature: design
component: docs/design/system/decisions
tags: adr, agent-architecture, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-004: Agent Architecture**

Write [`docs/design/system/decisions/004-agent-architecture.md`](docs/design/system/decisions/004-agent-architecture.md) defining the base agent model: the actor isolation contract, lifecycle / state machine, the inputs an agent receives (clock ticks, market data, execution reports, session-state changes), the surface for outbound actions (orders, cancels, market-data subscriptions), the extensibility model for new agent kinds, and the actor constraints (no agent-to-agent communication, single-owner state, mailbox semantics). Aligned with ADR-002 (ForkJoinPool actor model) and ADR-003 (MarketConnector surface).

Acceptance criteria:
- [x] ADR file exists at `docs/design/system/decisions/004-agent-architecture.md`
- [x] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [x] Survey section cites concrete sources (ABIDES, SHIFT, MAXE, Stockyard, plus any relevant academic ABM precedent) for how each models the base agent
- [x] At least three options considered for the agent execution model (event-handler vs. step-based vs. coroutine/continuation) with pros and cons
- [x] Decision defines a complete state machine for an agent (lifecycle states + transitions), the mailbox contract, and the agent extensibility model
- [x] Consequences enumerate what the decision requires of downstream ADRs (taxonomy, valuation, event model, information model, scenario model)

Outcome: an event-handler `Agent` base class with nine overridable handlers (onInit, onStart, onWakeup, onMarketData, onExecutionReport, onSessionState, onMarketEvent, onControl, onStop). Per-agent serialisation via an AtomicBoolean guard on FJP + a per-agent JCTools SpscArrayQueue mailbox. Lifecycle: NEW → INITIALIZING → CONNECTING → SUBSCRIBING → READY (↔ DEGRADED) → STOPPING → STOPPED, plus terminal FAILED. Mailbox overflow defaults to `drop_oldest` with a hard `queue.overflow` alarm, with a two-tier ring buffer protecting ExecutionReport / SessionState / Control / MarketEvent / Stop from being dropped. `MarketEvent` is a distinct exogenous-event channel with explicit `InstrumentScope` (specific instruments / sector / index / BROAD); the kernel filters by each agent's declared `MarketEventSubscription` before enqueueing. Extensibility via Java `ServiceLoader` and an `AgentFactory` SPI. See [004-agent-architecture.md](docs/design/system/decisions/004-agent-architecture.md).

### T-0001

id: T-0001
feature: design
component: docs/design/system/decisions
tags: adr, market-connectivity, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-003: Market Connectivity**

Write [`docs/design/system/decisions/003-market-connectivity.md`](docs/design/system/decisions/003-market-connectivity.md) describing how agents connect to the market under test: FIX session management at scale (Artio), SBE encoding, session lifecycle, and the in-process vs over-the-wire mode selection. Aligned with the market's transport-and-codec decision (market ADR-004) and session-layer decision (market ADR-008).

Acceptance criteria:
- [x] ADR file exists at `docs/design/system/decisions/003-market-connectivity.md`
- [x] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [x] Survey section cites concrete sources (ABIDES, SHIFT, MAXE, Stockyard, plus any relevant commercial systems) for how each handles FIX-style connectivity
- [x] At least three options considered for connectivity topology / FIX-session strategy with pros and cons
- [x] Decision is consistent with ADR-002 (Artio + multi-process) and with the market's existing Transport/Codec design
- [x] Consequences enumerate what the decision requires of downstream ADRs (agent process sizing, session pooling, codec selection, accelerated-time integration)

Outcome: one FIX-only connector across the market's three topologies (A/B/C), with session structure (`split` default / `shared` opt-in) as a second orthogonal config axis. SBE is reserved for the control plane (controller-to-agent over Aeron), not the trading path. Same scenario YAML runs unchanged across all six (3×2) deployment combinations. See [003-market-connectivity.md](docs/design/system/decisions/003-market-connectivity.md).


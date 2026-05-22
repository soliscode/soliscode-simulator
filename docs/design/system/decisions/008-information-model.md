ADR-008: Information Model
Status: Proposed
Deciders: TBD
Date: 2026-05-22
Depends on: ADR-001 (DES time), ADR-002 (multi-process topology), ADR-003 (FIX market-data connectivity), ADR-004 (`onMarketData`, `onMarketEvent`, `MarketEventSubscription`), ADR-006 (`onPrivateSignal`), ADR-007 (event taxonomy, three-timestamp delivery)

Context
Agents in this simulator receive information from three structurally distinct channels:

1. **Public market data** — order book updates, trades, depth-of-book — pushed from the market over FIX, identical content for all subscribers.
2. **`MarketEvent`** — exogenous controller-produced events (news, earnings, halts) scoped by instrument set, with a dual-delivery scheme that gives `InformedAgent` advance access.
3. **`PrivateSignal`** — controller-produced unicast signals to specific agents (noisy fundamental observations for `ValueAgent`, perfect-information observations for `InformedAgent`).

Each channel has its own producer, transport, subscription model, and visibility rules. ADRs 003, 004, 006, and 007 each pinned down a piece of this. This ADR is the consolidation: what does each channel actually deliver, who subscribes to it, what is the latency model on each path, and how does the routing layer fan events from one producer to many subscribers without leaking information through latency or scope bugs?

Three properties drive the design:

1. **Public-data parity must be enforced**, not just promised. ADR-005 said `InformedAgent`'s edge is information, not latency on the public feed; ADR-006 repeated this. The implementation must make accidental latency edges on the public path *impossible*, not just *discouraged*. A bug that delivers BBO updates a microsecond early to one agent corrupts every research result the simulator produces.
2. **Subscription must be scope-aware at every routing tier.** An `INSTRUMENTS({AAPL})` `MarketEvent` should never reach an agent process that hosts no AAPL-trading agents, let alone an agent inside that process that doesn't subscribe to AAPL events. This is a multi-tier scope filter: per-process at the network/transport layer, then per-agent at the in-process routing layer.
3. **The three channels are operationally distinct and must remain so.** Mixing market data, exogenous events, and private signals on a single transport tempts agent code to confuse them — exactly the failure mode that the separate `onMarketData` / `onMarketEvent` / `onPrivateSignal` handlers from ADRs 003, 004, and 006 were designed to prevent. The transport layer respects the same separation.

Survey of Existing Simulators

ABIDES (JPM, 2019) — Pairwise agent-to-agent latency matrix maintained by the simulation kernel, configurable as a per-pair scalar plus a per-message noise distribution. The kernel applies the matrix value plus a noise draw to every cross-agent message before scheduling its delivery event. The matrix is full N×N including every agent-exchange pair. Same mechanism handles "agent A to exchange order entry" and "exchange to agent A market data update." Realistic for studying per-agent latency arbitrage; configuration burden grows as O(N²) for N agents. [ABIDES — Byrd, Hybinette, Balch 2019](https://arxiv.org/pdf/1904.12066)

MAXE (Oxford-Man, 2020) — Single global processing delay `d` applied uniformly between every agent and the exchange. "The duration between the time the information about the state of the limit order book is produced for trading agents and the time when the exchange processes the agent's order." No per-agent variation, no jitter. Trades configuration simplicity for the inability to differentiate agent populations. [Belcak, Calliess, Roberts — MAXE](https://arxiv.org/pdf/2008.07871)

Stockyard (INFORMS WSC 2017) — Configurable network-latency matrix, similar to ABIDES but presented as topology-input that generates the matrix rather than direct matrix configuration. Software architecture explicitly accounts for the matrix in event scheduling.

SHIFT (Stevens Institute) — No artificial latency model. Trader processes connect via real TCP over real (or loopback) networks; the latency they experience is what the OS networking stack delivers. Faithful to production at the cost of being unable to model deliberate latency scenarios without real network infrastructure.

DBSE (Bristol, 2019) — Real network latency, scaled up by deploying processes in geographically separate cloud zones. Demonstrates that planet-scale latency arbitrage scenarios can be studied by physical placement rather than simulated injection. [Miles & Cliff DBSE](https://arxiv.org/pdf/1909.12926)

Real markets (NASDAQ ITCH/MDPL, CME MDP 3.0, ICE iMpact) — UDP multicast for market data. The packet is transmitted once by the exchange; all subscribers receive copies of the same packet at the time their physical network path delivers it. The exchange does not "send" different packets to different subscribers; physics delivers different copies to different places. The parity guarantee on real exchanges is therefore architectural: there is one packet, sent once, and subscribers receive the same content at times determined by their network distance. Colocation gets you the packet earlier; nothing else does. [ITCH protocol overview (Onixs)](https://www.onixs.biz/insights/itch-protocol-usage), [Databento ITCH explainer](https://databento.com/microstructure/itch)

Network simulators (TMnetSim, NetEm) — General-purpose tools for injecting latency, jitter, and packet loss. Configurable distributions (Fixed, Normal/Gaussian, Markovian). Used in research on latency-tolerant trading systems; not typically embedded in agent-based simulators.

Survey takeaway: the realistic models split between *per-pair matrix* (ABIDES, Stockyard) at the academic end and *real network delivery* (SHIFT, DBSE) at the production-realism end. The minimalist alternatives (single global delay, no delay) are deliberately impoverished and acknowledged as such in their respective papers. The matrix-based approaches model agent-to-agent latency, which is not relevant to our simulator because agents do not communicate with each other (ADR-002 isolation rule) — the only meaningful latency is agent-to-market and agent-from-controller.

Options Considered

Option A: No artificial latency (real network only)
The connector and the control-plane transport deliver events at whatever speed the underlying transport allows. Topology A: in-process, microsecond-level. Topology B: loopback TCP, low-microsecond. Topology C: real LAN/WAN, with whatever the network gives.
Pros: Simple. No per-agent latency configuration to manage. Topology C gives realistic latency for free.
Cons: Topology A and B have functionally zero latency — useless for studying any scenario where latency matters (HFT, execution algos, latency arbitrage). Forces users into Topology C just to study latency, which contradicts the design intent of Topology A as the inner-loop topology for *all* scenarios.

Option B: Single global latency (MAXE-style)
One configurable `simulator.public_data.latency_ns` and `simulator.market_event.latency_ns`, applied uniformly to every agent's delivery.
Pros: Trivial configuration. Topology A and B become useful for latency-aware scenarios.
Cons: Every agent has the same latency. Cannot differentiate colocated HFT from remote retail. The whole HFT-vs-retail research question is foreclosed.

Option C: Per-pair latency matrix (ABIDES-style)
Configurable per-pair latencies for every (agent, exchange) edge and every (controller, agent) edge.
Pros: Maximum flexibility.
Cons: O(N) configuration for N agents (agent-to-market and controller-to-agent are the only edges that matter — not full N×N — so it's O(N) not O(N²) here). But still verbose; most scenarios want per-population defaults with selective overrides, not per-agent entries.

Option D: Per-agent latency profile with optional jitter distribution + process baseline parity (Recommended)
Each agent has a `LatencyProfile` per channel: a base latency (additive over the process baseline, never below it) plus an optional jitter distribution. A scenario specifies population-level defaults (`market_makers: { latency: { base: 0us, jitter: NONE } }`, `retail: { latency: { base: 500us, jitter: { kind: NORMAL, stddev: 50us } } }`) with per-agent overrides where needed. The process-level baseline latency (driven by the actual transport — sub-microsecond for Topology A, network-realistic for Topology C) is the floor: per-agent `base` is *additive*, never subtractive. Two agents in the same process with identical `LatencyProfile`s observe identical delivery times for the same event.

Pros: Population-level configuration is concise. Per-agent overrides handle the few agents that need custom behaviour. Jitter distributions allow realistic noise without per-event scripting. The "additive over process baseline" rule makes public-data parity violation structurally impossible — an `InformedAgent` cannot have *less* latency than its peers; only equal-or-more. Maps to the ABIDES per-pair flexibility for the cases that matter (agent-to-market, controller-to-agent) without the O(N²) burden of full pairwise configuration.
Cons: Two layers (process baseline + per-agent additive) require care when authoring scenarios. Jitter introduces non-determinism that complicates per-run reproducibility; consistent with the user's no-reproducibility-mandate but worth surfacing in the configuration UX.

Decision
Adopt Option D: per-agent latency profile per channel, with optional jitter distribution, layered additively over a process-level baseline that the per-agent profile cannot subtract from.

The three channels and what each carries

| Channel | Producer | Transport | Encoding | Subscribers |
|---------|----------|-----------|----------|-------------|
| Public market data | Market under test | FIX 4.4 via Artio (ADR-003) | FIX tag=value | Every agent that has declared a market-data subscription |
| `MarketEvent` | Controller (ADR-007) | Aeron control plane | SBE | Agents whose `MarketEventSubscription` matches the event's scope |
| `PrivateSignal` | Controller (ADR-006) | Aeron control plane | SBE | The single addressee agent |

Public market data delivers per-instrument book updates, trades, and (where subscribed) depth-of-book. Content is identical across subscribers — there is exactly one publication of each market-data update by the market. The simulator's connector receives it once per process and fans out within the process. `MarketEvent` and `PrivateSignal` share a control-plane transport (Aeron) and an encoding (SBE) but are distinct schemas with distinct producers (always the controller) and distinct routing rules.

Subscription / visibility rules per agent kind

Public market data subscription is declared per agent in scenario configuration as a `MarketDataSubscription` block:

```yaml
market_data:
  instruments: ALL          # or EXPLICIT([AAPL, MSFT]) or MATCH(SPX_*)
  depth: 10                 # full depth, top-N, or BBO
  trades: true              # subscribe to trade prints
  incremental: true         # use FIX MarketDataIncrementalRefresh (else snapshot only)
```

Defaults per kind:

| Kind | Default market-data subscription |
|------|----------------------------------|
| `NoiseAgent`, `ZeroIntelligenceAgent` | BBO only (top-of-book), no depth, trades on |
| `ValueAgent` | BBO + trades, no depth |
| `MomentumAgent`, `MeanReversionAgent` | BBO + trades, no depth |
| `MarketMakerAgent` | Full configured depth (default 10), trades on, incremental |
| `InformedAgent` | BBO + trades, no depth — its edge is `MarketEvent` and `PrivateSignal`, not depth |
| `NewsTraderAgent` | BBO + trades, no depth |
| Execution algos (`TwapAgent` et al.) | BBO + trades, no depth by default (POV may need volume; the `PovAgent` default lifts to top-5 depth) |

Scenarios override these defaults per agent block. The `instruments` selector matches the agent's `InstrumentSelector` (ADR-005) by default; an agent may subscribe to a different set explicitly if a strategy needs visibility into instruments it does not trade.

`MarketEventSubscription` (ADR-004 extended by ADR-007): each agent declares scope + informed flag per scope. Defaults per kind:

| Kind | `MarketEventSubscription` |
|------|---------------------------|
| `NoiseAgent`, `ZeroIntelligenceAgent` | None (override available) |
| `ValueAgent` | `INSTRUMENTS(traded)` + `BROAD`, informed=false |
| `MomentumAgent`, `MeanReversionAgent` | None default (override available; momentum on news is a common config) |
| `MarketMakerAgent` | `INSTRUMENTS(traded)` + `BROAD`, informed=false (a maker may want to widen on news) |
| `InformedAgent` | `INSTRUMENTS(informed_set)`, informed=true; configured per-scenario which instruments the agent is informed on |
| `NewsTraderAgent` | All categories on `INSTRUMENTS(traded)` ∪ `SECTOR(traded.sectors)` ∪ `BROAD`, informed=false |
| Execution algos | None default (an execution algo on news is a candidate variant but not the starter behaviour) |

`PrivateSignal` subscription is per-instrument with a per-instrument observation rate and observation noise (ADR-006). Only `ValueAgent` and `InformedAgent` instances subscribe by default; other kinds may opt in via configuration.

Latency model

Each channel × agent has a `LatencyProfile`:

```
LatencyProfile {
  base_ns       : long                              // additive over process baseline; ≥ 0
  jitter        : optional JitterDistribution       // {kind: FIXED|NORMAL|UNIFORM|MARKOVIAN, params...}
  parity_group  : string                            // see below
}
```

The actual delivery time of an event at agent `a` is:

```
delivery_t(a, event) = arrival_t(process(a), event)
                     + base_latency_a
                     + jitter_draw_a()
```

`arrival_t(process(a), event)` is the moment the event arrives at the agent's process — for public market data, this is when the FIX message hits the process's Artio engine; for `MarketEvent` and `PrivateSignal`, this is when the SBE message hits the control-plane subscriber in the process. This is governed by the transport layer (Topology A: near-zero, in-process JCTools handoff; Topology B: loopback TCP/Aeron IPC; Topology C: real network).

`base_latency_a` is the additive per-agent latency declared in the agent's configuration. It is *zero* by default (the agent's effective latency is the process arrival time). It is non-zero in scenarios that want to model agent populations with different infrastructure: `latency.base_ns: 500_000` for a "retail" population means each retail agent sees market data 500 microseconds after the process receives it.

`jitter_draw_a()` is a sample from the configured jitter distribution, drawn fresh for each event. `FIXED` is a no-op; `NORMAL` is the standard parametric jitter; `UNIFORM` covers bounded random delays; `MARKOVIAN` (deferred to second-wave) provides correlated jitter for realistic burst behaviour.

Public-data parity: structurally enforced
The `parity_group` is the key mechanism. All agents in the same `parity_group` (default per kind, but overridable) are guaranteed identical delivery times for the same event by construction:

- For events in a `parity_group`, the controller (or the per-process delivery layer for market data) computes `base_latency + jitter_draw` *once for the group* and applies the same value to every group member.
- Different agents in the same group with different individual configurations effectively have their configurations overridden by the group's shared draw.
- An `InformedAgent` is *not* in the same `parity_group` as a `ValueAgent` for the `MarketEvent` channel — informed delivery happens at `informedReleaseTime` (ADR-007), which is unequal to the public release time by design. But for the *public market data* channel, every agent — informed or not — is in the same parity group by default. The `InformedAgent`'s public-data delivery happens at exactly the same time as a `ValueAgent`'s, and there is no configuration option that lets an `InformedAgent` get public data earlier.

The default `parity_group` for the public market data channel is the singleton group `"public-md"` covering every agent. Scenarios that explicitly want to model latency-differentiated populations move agents into named subgroups (`parity_group: "hft-colocated"`, `parity_group: "retail-east-coast"`); within each subgroup, parity is preserved. Across subgroups, latencies differ — colocated agents see ticks before retail agents — but this is by deliberate scenario configuration, not by accident.

The parity-group enforcement is implemented in two places: (a) the per-process market-data fanout, which uses the group's shared delivery time when fanning a single FIX message to multiple subscribers; (b) the controller's `MarketEvent` scheduler, which uses the group's shared delivery time when dispatching the public release of an event. This is the structural protection ADR-005 / ADR-006 promised against accidental `InformedAgent` latency edges on public data.

Routing and scope filtering

The routing layer is two-tier:

**Tier 1: process-level routing (controller, control plane)**. The controller maintains an `AgentRegistry` mapping each agent to its host process, populated at scenario startup. For each outbound event, the controller computes the union of subscribed agent processes and dispatches the event to those processes only.

- `MarketEvent` with `INSTRUMENTS({AAPL})` is dispatched only to processes that host at least one agent with AAPL in its `MarketEventSubscription` instrument set. Processes that host no such agent never receive the message — they are never even sent it.
- `MarketEvent` with `BROAD` scope is dispatched to every process hosting any agent with a `BROAD` subscription (typically every process).
- `PrivateSignal` is unicast to the specific addressee agent's process.
- Public market data does not go through the controller; it goes from the market to each process's connector via FIX. The connector subscribes to instruments based on the union of its hosted agents' `MarketDataSubscription` instrument sets.

**Tier 2: per-agent routing (within the agent process)**. When a `MarketEvent` arrives at a process, the process-local routing layer inspects each agent's `MarketEventSubscription` and enqueues the event to the agent's mailbox only if its subscription matches the event's scope. For public market data, the per-process connector handler maintains an in-memory `instrument → subscribed-agents` map and fans the FIX message to matching agents in parallel.

For both tiers, the scope check is fast — sets are precomputed at scenario load. The cost of routing an event with `INSTRUMENTS({i})` scope is `O(matching agents)`, not `O(total agents)`.

Cross-channel ordering

Each agent's mailbox preserves arrival order across event kinds (ADR-004). The simulator does *not* guarantee any particular ordering between channels at the source — a `MarketEvent` and a market-data tick produced at the same simulated time may arrive at the same agent in either order, depending on the transports' relative latency. Scenarios that need strict cross-channel ordering (e.g. "the news event must fire *before* the market data shows the price jump") must enforce it via the `informedLeadTime` / `publicReleaseTime` and `effectiveTime` choices in the event payload (ADR-007). The information model does not retrofit ordering at the transport layer.

The single exception: within the public market data channel, FIX delivers messages in sequence per session (Artio enforces this). The simulator preserves the FIX sequence on the in-process fanout. Two market-data messages on the same session arrive in their published order to every agent that sees both. Across sessions (e.g. the OE/MD split-session configuration of ADR-003), there is no cross-session ordering guarantee.

Multi-process / multi-machine considerations

For Topology C (multi-machine), the control-plane Aeron transport runs over UDP. The default Aeron configuration is reliable multicast/unicast with sequence numbers; messages are delivered in order per publisher and gaps are detected and retransmitted. The latency-floor per-process is the actual network distance between controller and agent process. Per-agent additive latency stacks on top.

For Topology A and B, the Aeron transport runs over IPC (shared memory). Per-process arrival is sub-microsecond. The full per-agent latency is whatever the scenario configures — Topology A and B can model arbitrary latency profiles by configuration alone.

This is the parity-preservation reason for the additive design: `base_latency_a` is independent of topology. A `latency.base_ns: 500_000` configuration produces a 500-microsecond agent delay in Topology A (in addition to the negligible IPC arrival), in Topology B (in addition to a few microseconds of loopback), and in Topology C (in addition to the real network delivery time). The same scenario produces consistent agent behaviours across topologies, with the absolute latencies shifted by the transport floor but the *relative* differences preserved.

Consequences

The agent process includes a `LatencyApplier` component that lives between the transport-layer arrival of an event and the in-process routing layer. For each event-agent pair, it computes `base_latency + jitter_draw`, schedules the per-agent enqueue at `arrival_t + computed_latency` against the local DES scheduler (ADR-001), and enqueues to the mailbox at that time. The DES scheduler is the same one used for agent wakeups, so latency injection is just another scheduled event in the queue.

The `LatencyApplier` honours the `parity_group` rule: for events whose subscribers are in the same group, it computes the latency once and applies it to all members of the group. The group's shared random state is held in the process; group draws are reproducible per process if and only if the process's RNG is seeded, consistent with the unseeded-by-default policy.

ADR-009 (Scenario Configuration) must surface:
- `MarketDataSubscription` per agent (instruments, depth, trades, incremental).
- `MarketEventSubscription` per agent (scope + informed flag per scope, per ADR-007 extension).
- `PrivateSignalSubscription` per agent (per-instrument observation rate and noise, per ADR-006).
- `LatencyProfile` per agent per channel (`base_ns`, `jitter` distribution, `parity_group`).
- Population-level defaults with per-agent overrides, so a scenario configures `retail_population: { latency: { base: 500us } }` once rather than per-agent.

ADR-010 (Observability) must emit:
- Per-channel delivery-latency histograms (50p, 99p, max) per parity group per channel, so operators can verify the actual latency distribution matches the configured profile.
- Drop counters per channel under `drop_oldest` (ADR-004) — particularly the public market data drop counter, which is the leading indicator of an under-sized agent mailbox.
- A parity-violation alarm: if two agents in the same `parity_group` receive the same event at different simulated times by more than a configured tolerance, emit a `parity_violation` alarm to the controller. This is a smoke test for implementation bugs in `LatencyApplier`; under correct operation it should never fire.
- Per-`MarketEvent` event-to-public-delivery latency, per-`MarketEvent` event-to-informed-delivery latency, and the difference between them per scenario (this validates that informed-vs-public timing was honoured).

The decision to use the same Aeron control-plane transport for `MarketEvent` and `PrivateSignal`, but with distinct SBE schemas, is consequential: a single Aeron channel per process handles both event kinds, demuxed by SBE template id at the agent-process subscriber. This keeps the operational footprint of the control plane small — one socket per process, not three. The schemas live alongside the controller's scenario / clock / control schemas in `simulator-control/src/main/resources/sbe/` (per ADR-009).

The market-data path goes through Artio, not Aeron. The market emits FIX market data; the simulator's Artio Library in each agent process subscribes to the relevant instruments based on the union of its hosted agents' subscriptions; the per-process fanout uses an in-memory `Instrument → SubscriberSet` index built at scenario load. There is no traffic on Aeron for market data, and no traffic on Artio for `MarketEvent` or `PrivateSignal`. The separation is operational as well as semantic.

Cross-instrument subscription patterns (e.g. an agent that subscribes to AAPL market data but only trades MSFT) are supported; the `MarketDataSubscription.instruments` selector is independent of the agent's trading `InstrumentSelector` (ADR-005). This permits market-data-driven strategies on instruments the agent does not trade — useful for sector-rotation and cross-instrument-research kinds added in second-wave.

The deliberate exclusion of pairwise agent-to-agent latency is preserved here: agents do not communicate with each other; no such latency exists. ABIDES's full N×N matrix is not implemented because the off-diagonal entries (agent-to-agent) would always be infinity. The agent-to-market and controller-to-agent edges are the only ones modelled, consistent with ADR-002's isolation rule.

The `parity_group` mechanism is the most load-bearing piece of this ADR. It is the structural protection against the entire class of bugs where an "informed" agent accidentally gets faster public-market-data delivery and the simulator silently produces incorrect research results. The mechanism's correctness must be verified by a parity-violation integration test that delivers a public-market-data event to a population of agents with mixed `parity_group` and asserts that within-group delivery times are identical down to the nanosecond. This test is a hard correctness gate, not a performance benchmark.

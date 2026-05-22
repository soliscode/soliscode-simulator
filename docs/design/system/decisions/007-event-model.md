ADR-007: Event Model
Status: Proposed
Deciders: TBD
Date: 2026-05-22
Depends on: ADR-002 (controller as sole exogenous-event producer), ADR-004 (`onMarketEvent` handler + `InstrumentScope`), ADR-005 (`NewsTraderAgent` and `InformedAgent` consumers), ADR-006 (`MarketEvent.fundamental_impact` jump semantics)

Context
ADRs 004, 005, and 006 each contributed pieces of the exogenous-event surface but stopped short of committing the full shape. This ADR consolidates: the complete `MarketEvent` category taxonomy, the per-category payload schema, the controller-side mechanism for generating and scheduling events, the advance-knowledge delivery model for `InformedAgent`, and the relationship between event arrival and the ADR-006 fundamental jump.

The model has four jobs:

1. **Define a useful palette of events**. News, earnings, macro indicators, regime changes, halts — the standard event categories that scenario authors will want to inject and that built-in agents (`NewsTraderAgent`, `InformedAgent`) can dispatch on. Without this, the event channel from ADR-004 is plumbing without semantics.
2. **Specify how events arise**. Some events are calendared and authored ("Apple earnings at 16:30:00"); others are stochastic ("random news arrivals at λ = 0.5 per hour, sentiment drawn from a configured distribution"). The model must support both naturally without forcing scenarios to choose one mode.
3. **Specify how `InformedAgent` gets its edge**. Per ADR-005 and ADR-006, the informed agent's advantage is *information* — it sees a `MarketEvent` ahead of public release — *not latency on public market data*. The mechanism by which the controller delivers the same event to different agents at different simulated times is committed here.
4. **Lock down the contract with ADR-006's fundamental-impact channel**. ADR-006 said "every event has a `fundamental_impact` payload"; this ADR pins down what that payload looks like per category and how the controller applies it.

Two structural constraints from prior ADRs:

- **The controller is the only producer of `MarketEvent`s** (ADR-002). No agent generates events; an agent has no API for creating a news shock. This is a hard isolation rule.
- **Scoping and filtering happen at delivery, not at production** (ADR-004 and ADR-008). The controller produces an event with a `InstrumentScope`; the agent-side delivery filters per agent's declared `MarketEventSubscription`.

Survey of Existing Simulators

ABIDES (JPM, 2019) — Events are not a first-class concept. The fundamental-value oracle's `r̄` (long-term mean) is fixed for the run; "news shocks" must be hand-coded by modifying the oracle or by emitting messages from a custom helper agent. The published ABIDES configurations (RMSC03/04) have no event injection — the fundamental is a stationary OU with no jumps. This is acknowledged in the ABIDES community as a gap; downstream forks add ad-hoc event helpers per experiment. [abides-jpmc-public](https://github.com/jpmorganchase/abides-jpmc-public)

CTMSTOU (Amrouni-Moulin-Balch, 2022) — Regime changes are intrinsic to the fundamental process via a continuous-time Markov chain over OU regimes. No separate "event" concept; the regime transition *is* the event. Calibrated for studying regime-aware trading policies. [arXiv](https://arxiv.org/pdf/2202.00941)

Jump-diffusion ABM (Hindawi Complexity 2017, multiple authors) — Augment the base diffusion with a compound Poisson jump process. Jumps arrive at constant rate `λ`; jump size drawn from a configured distribution (normal, Cauchy, double-exponential). Each jump is a "news event" in the model's terms. Simple, well-studied. [Hindawi Complexity 2017](https://www.hindawi.com/journals/complexity/2017/6752086/)

Hawkes-driven jump models (multiple) — Self-exciting jump intensity: `λ(t) = λ₀ + α · Σ exp(−β · (t − tᵢ))` where the sum runs over past jump times. Captures the empirical clustering of news (earnings seasons, post-shock news cascades). Higher fidelity, more parameters, harder to calibrate. Used in execution research and in volatility-clustering analyses. [Hawkes jump-diffusion intro](https://medium.com/@ibrahimlanre1890/capturing-volatility-clustering-using-hawkes-driven-jump-diffusion-models-8cf643e49d60), [Marked Hawkes for jump clustering](https://academic.oup.com/jfec/article/22/3/743/7082927)

EvoMarket (2026) — Explicit "intervention-ready" event model: scenarios generate a baseline series, then inject interventions (shocks, regime shifts) for comparison against the control. The event-injection mechanism is scriptable and the framework supports comparing intervention outcomes to baseline outcomes side-by-side. The closest published precedent to what we want here. [arXiv](https://arxiv.org/html/2604.18046)

Commercial market data + economic-calendar APIs (FMP, ForexFactory, Investing.com) — Real-world earnings and macro calendars list events with: event time (UTC), instrument or country, expected value, actual value, prior value, impact rating. The standard schema across vendors converges on these fields and serves as a reference for the payload of `EARNINGS` and `MACRO_INDICATOR` events in a simulator. [FMP earnings calendar](https://site.financialmodelingprep.com/developer/docs/stable/earnings-calendar), [FMP economic calendar](https://site.financialmodelingprep.com/developer/docs/stable/economics-calendar)

Stock-market simulators with native event support (e.g. Wozniak's `Stock-Market-Simulation`, Simudyne's commercial platform) — Treat news and earnings as scheduled events with per-event impact magnitudes; UI lets authors lay events on a calendar timeline. Simudyne specifically distinguishes "baseline run" from "intervention run" as a first-class workflow. [Wozniak stock-sim](https://github.com/Jackson-Wozniak/Stock-Market-Simulation), [Simudyne capital markets](https://simudyne.com/resources/agent-based-simulation-in-capital-markets/)

Survey takeaway: the published academic simulators either omit a first-class event concept (ABIDES, classical jump-diffusion uses Poisson but with no category structure) or unify events and regime transitions into one mechanism (CTMSTOU). Hawkes processes give more realism but more calibration burden. Commercial and recent academic work (EvoMarket, Simudyne) converges on a hybrid scripted + stochastic injection mechanism with categorised event payloads.

Options Considered

Option A: Pure scripted events
Every event is declared in scenario configuration with an explicit timestamp, category, scope, and payload. The controller plays back the script.
Pros: Maximally deterministic and reproducible per scenario. Easy to author a known sequence (earnings season + Fed day + crisis on day 3). Easy to test specific agent reactions.
Cons: Long-running scenarios become tedious to script. Cannot model "background news" — the constant trickle of low-impact news arrivals that gives intraday volatility its texture. Forces scenario authors into either dense scripting or zero-event environments, with nothing in between.

Option B: Pure stochastic generators
The controller runs a per-instrument or per-category stochastic process (Poisson or Hawkes); events arrive according to the process; payloads are sampled from configured distributions per category.
Pros: Natural background event flow with realistic clustering (if Hawkes). Long-running scenarios populate themselves with events. Calibratable to historical event-frequency data.
Cons: Cannot script a specific calendar (e.g. "Apple earnings at 16:30 on day 7"). Reproducibility-style experiments (where the event sequence is the controlled variable) are awkward. Calibration of Hawkes parameters is non-trivial.

Option C: Hybrid scripted + stochastic (Recommended)
The controller maintains an event schedule populated from two sources concurrently:
- A *script* declared in scenario configuration: a list of `(time, category, scope, payload)` tuples played back deterministically.
- A set of *stochastic generators*, one per category-and-scope combination, configured in scenario configuration: each generator emits events at its configured arrival process (Poisson or Hawkes) with payloads sampled from configured per-category distributions.

The script and the generators feed a single merged event timeline maintained in chronological order. The controller fires events from this timeline at their effective times. Both sources are first-class; scenarios choose to use one, the other, or both.

Pros: Supports the full spectrum from "no events" (no script, no generators) to "deterministic event drill" (full script, no generators) to "background flow only" (no script, Poisson generator on `NEWS`) to "realistic scenario" (Fed day in the script + low-rate Poisson background news). One mechanism; configuration picks the regime. Generators can be added per-category and per-scope, so a scenario can have Hawkes-clustered earnings during earnings season and Poisson-flat news the rest of the time. Calibrate complexity by use case.
Cons: Two concepts to maintain. Hawkes calibration burden remains but is opt-in. The controller's event-schedule data structure must merge two streams in order.

Option D: Endogenous events (CTMSTOU-style regime transitions intrinsic to the fundamental)
Regime changes happen by Markov transition inside the fundamental process; no separate event delivery is needed. Same idea extended to news (Markov state representing news sentiment).
Pros: Unified mathematical model.
Cons: No first-class event payload to deliver to `NewsTraderAgent` and `InformedAgent` — they can only observe the price change after the fact. The whole point of ADR-005's `NewsTraderAgent` is to demonstrate `onMarketEvent`; an endogenous-only model defeats that. CTMSTOU is preserved as a deferred backend for the OU evolution in ADR-006, not as the event model. Reject.

Decision
Adopt Option C: hybrid scripted + stochastic event generation, with a categorised payload schema, and a two-stage delivery model for advance knowledge.

The category taxonomy
The starter `MarketEvent.Category` enum is:

| Category | Semantics | Typical scope |
|----------|-----------|---------------|
| `NEWS` | A generic news headline. Sentiment is positive, neutral, or negative. Used for both scripted "story" events and stochastic background news. | `INSTRUMENTS(set)`, `SECTOR(name)`, or `BROAD` |
| `EARNINGS` | A per-instrument quarterly earnings release. Payload includes EPS actual vs expected (Δ% versus expectation drives the magnitude of `fundamental_impact`). | `INSTRUMENTS({i})` |
| `MACRO_INDICATOR` | An economic data release (CPI, NFP, GDP, PMI, etc.). Payload includes actual value, expected value, prior value, country/region. | `BROAD` (or sector for sector-specific indicators) |
| `REGIME_CHANGE` | A switch in the volatility or mean-reversion regime of one or more instruments. Payload swaps OU parameters (`r̄`, `κ`, `σ_s`) per affected instrument. | Any |
| `HALT` | A trading halt notification. Payload includes halt reason (LULD, news-pending, regulatory) and expected duration. | `INSTRUMENTS({i})` typically |
| `RESUME` | Counterpart to `HALT`. Indicates trading resumption. | `INSTRUMENTS({i})` |
| `DIVIDEND` | A per-instrument dividend declaration or ex-date event. Payload includes amount and ex-date. | `INSTRUMENTS({i})` |
| `CORPORATE_ACTION` | Stock splits, mergers, spin-offs. Payload describes the action; `fundamental_impact` carries the price adjustment. | `INSTRUMENTS({i})` and possibly affiliated instruments |
| `CUSTOM` | An escape hatch for user-defined event categories. The category subtype tag is a free string; downstream agent code can dispatch on it. The platform makes no claim about what the payload means. | Any |

The enum is open for extension via a registered enum-extension mechanism similar to the `AgentFactory` SPI: a user-supplied event category registers via `ServiceLoader` and may be referenced in scenario configuration. Built-in categories are equal-status with user-supplied ones; the platform treats `CUSTOM` (or a registered new category) the same way it treats `NEWS`.

The payload schema
Every `MarketEvent` has a common header:

```
struct MarketEvent {
  eventId                    : UUID
  category                   : Category
  subcategory                : optional string     // e.g. "guidance-down", "rate-decision"
  scope                      : InstrumentScope     // per ADR-004
  effectiveTime              : SimulatedTime       // when fundamental_impact is applied
  publicReleaseTime          : SimulatedTime       // when non-informed agents receive it
  informedLeadTime           : optional Duration   // how far before publicReleaseTime informed agents see it
  fundamental_impact         : map<InstrumentId, JumpSpec>
  volatility_regime_change   : optional map<InstrumentId, VolatilityRegime>
  ou_parameter_swap          : optional map<InstrumentId, OuParameters>  // for REGIME_CHANGE
  category_payload           : CategorySpecificPayload
}
```

`JumpSpec` carries the additive jump amount and an optional reflection flag (whether the jump may push the fundamental below zero — see ADR-006). `VolatilityRegime` carries a new `σ_s` value applicable from `effectiveTime` until reverted (typically by a subsequent `REGIME_CHANGE` event). `OuParameters` is the full `{r̄, κ, σ_s}` triple for full-regime swaps.

`category_payload` is a discriminated union by category. Per-category payloads:

| Category | Payload fields |
|----------|---------------|
| `NEWS` | `headline` (string), `sentiment` (`POSITIVE` / `NEUTRAL` / `NEGATIVE`), `magnitude` (continuous 0..1) |
| `EARNINGS` | `eps_actual` (decimal), `eps_expected` (decimal), `revenue_actual` (decimal), `revenue_expected` (decimal), `guidance` (`RAISED` / `MAINTAINED` / `LOWERED` / `NONE`) |
| `MACRO_INDICATOR` | `indicator_name` (string), `actual` (decimal), `expected` (decimal), `prior` (decimal), `country` (string) |
| `REGIME_CHANGE` | `regime_name` (string), `regime_description` (string); the parameter swap is in the header's `ou_parameter_swap` |
| `HALT` | `reason` (`LULD_LIMIT_UP` / `LULD_LIMIT_DOWN` / `NEWS_PENDING` / `REGULATORY` / `OTHER`), `expected_duration` (Duration) |
| `RESUME` | (no additional fields beyond header) |
| `DIVIDEND` | `amount` (decimal), `currency` (string), `ex_date` (SimulatedTime), `record_date` (SimulatedTime) |
| `CORPORATE_ACTION` | `action_type` (`SPLIT` / `MERGER` / `SPINOFF` / `OTHER`), `ratio` (decimal where applicable), `description` (string) |
| `CUSTOM` | `subcategory_payload` (opaque JSON/SBE blob; structure determined by the registered subcategory) |

For multi-instrument scope events, the `fundamental_impact` map carries one entry per instrument the event applies to. For `BROAD` scope events, the controller expands the map to cover every instrument in the scenario (typically with a uniform or factor-weighted impact, configured per event in the scenario script). The expansion is the controller's responsibility; agents see the already-expanded map.

Generation: the hybrid model
The controller maintains a single merged `EventTimeline` per simulation run. The timeline is populated from two concurrent sources:

**Scripted events.** A scenario declares a list of events in YAML:

```yaml
events:
  - at: "2026-06-01T09:30:00"
    category: EARNINGS
    instruments: [AAPL]
    payload:
      eps_actual: 1.45
      eps_expected: 1.30
      guidance: MAINTAINED
    fundamental_impact:
      AAPL: { jump: 2.50 }
    informed_lead_time: "5s"
```

The controller parses the script at scenario load, validates payloads against the per-category schema, and inserts the events into the timeline. Scripted events are deterministic; same scenario = same script-driven events.

**Stochastic generators.** A scenario may also declare one or more generators:

```yaml
event_generators:
  - category: NEWS
    scope: BROAD
    arrival_process:
      kind: POISSON
      rate_per_hour: 0.5
    payload_distribution:
      sentiment: { POSITIVE: 0.4, NEUTRAL: 0.4, NEGATIVE: 0.2 }
      magnitude: { kind: BETA, alpha: 2, beta: 5 }
    fundamental_impact:
      jump_distribution: { kind: NORMAL, mean: 0, stddev: 1.0 }
  - category: NEWS
    scope: INSTRUMENTS(*)
    arrival_process:
      kind: HAWKES
      baseline: 0.1
      excitation: 0.7
      decay: 0.001
```

Each generator runs independently per its arrival process (Poisson, Hawkes, or scenarios may register custom processes via SPI), drawing payload values from configured distributions per category field. Generators emit events into the timeline as they fire.

The two streams merge into a single chronologically-ordered timeline. The controller fires events from the head of the timeline at their `effectiveTime`. A scenario with neither script nor generators sees no `MarketEvent`s, which matches the baseline ABIDES behaviour and is a useful no-event control condition.

Implementation discipline: lazy / live EventTimeline
The `EventTimeline` must be implemented as a **lazy** data structure that holds, at any given moment, only the events whose `effectiveTime` lies within a bounded look-ahead window from the current simulated time (default: a configurable horizon, with `1h` as a starting value). Pre-resolving the full timeline at scenario load — collecting every scripted event plus a pre-sampled list of every stochastic generator's future arrivals — is incompatible with ADR-009's `duration: ongoing` mode (an ongoing scenario has no upper bound on the number of events to materialise) and unnecessarily wasteful even for long bounded scenarios. Concretely:

- **Scripted events** are inserted into the timeline at parse time with their resolved effective times. Relative timestamps (`at: "+1h"` per ADR-009) are resolved against scenario start. The number of scripted events is bounded by the script's length, so they may be materialised eagerly.
- **Stochastic generators** are *not* sampled at parse time. Each generator holds its arrival-process state (last fire time, current Hawkes excitation level, etc.) and is queried by the controller for "the next arrival after time `t`" as the timeline advances. The controller pulls one or a few future arrivals from each generator into the timeline's look-ahead window, processes them when they fire, and pulls more as the window advances. Generators are infinite event sources; the timeline holds a finite slice of them at any given moment.
- The timeline data structure is a min-heap by effective time, with generator handles registered as continuation sources. When the head of the heap fires, the controller asks the generator that produced it (if any) for its next sample and inserts that into the heap. This keeps the heap's size bounded by `O(scripted_events_remaining + active_generators)` rather than `O(total_events_ever)`.

This discipline is correctness-critical for `duration: ongoing`: a naive eager materialisation would either run out of memory or fail at parse time when trying to enumerate "all" arrivals of a Poisson process with no terminating bound. The same discipline serves long bounded scenarios well — a 30-day accelerated scenario at `speedup: 100x` with a low-rate Poisson news generator produces millions of events at parse time under eager materialisation but only tens within the look-ahead window under lazy.

Advance-knowledge delivery
Every `MarketEvent` has two delivery times:

- `publicReleaseTime` — when most agents see it. Default = `effectiveTime`.
- `informedReleaseTime = effectiveTime − informedLeadTime` (per-event lead time, configurable).

The fundamental jump (`fundamental_impact`) is applied at `effectiveTime`. Public delivery is at `publicReleaseTime`. Informed delivery is at `informedReleaseTime`. These three timestamps are decoupled and may all differ:

- An `EARNINGS` release might have `effectiveTime = 16:30:00`, `publicReleaseTime = 16:30:00`, `informedLeadTime = 5s` → informed agents see it at 16:29:55, fundamental jumps at 16:30:00, public agents see it at 16:30:00.
- A `MACRO_INDICATOR` event might have `effectiveTime = 08:30:00.001` (the moment the fundamental moves), `publicReleaseTime = 08:30:00.000` (a millisecond *before* the jump — agents see the release just before the price reacts, which is empirically realistic), `informedLeadTime = 30s`.
- A `REGIME_CHANGE` may have no advance delivery (`informedLeadTime = null`) — regime changes are not pre-announced.

The controller fires `informedReleaseTime` deliveries first, then the fundamental jump at `effectiveTime`, then `publicReleaseTime` deliveries. The same event payload is delivered to both informed and public agents; only the timing differs. The `MarketEvent.eventId` is the same across the two deliveries so agents that receive both (an InformedAgent that also has the broad subscription) can deduplicate.

Per-agent informed status is part of the agent's scenario configuration. Specifically, the `MarketEventSubscription` (per ADR-004) is extended with an `informed: bool` flag per subscribed scope, and `InformedAgent` instances declare `informed: true` for the scopes they have an edge on. A scenario with five `InformedAgent` instances, each informed on a different set of instruments, expresses this via per-instance subscription configuration.

A `NewsTraderAgent` declares `informed: false` (the default) and receives only the public-time delivery. A `ValueAgent` may have `informed: false` *and* still react to fundamental jumps via its `onPrivateSignal` channel from ADR-006 — that channel sees the post-jump fundamental state at the next observation.

Relationship to the ADR-006 fundamental-impact channel
Every `MarketEvent` with a non-null `fundamental_impact` map causes the controller's `FundamentalEngine` (ADR-006) to apply the per-instrument jumps at `effectiveTime`. Events with empty/null `fundamental_impact` are *information-only* — they affect agent behaviour (a `NewsTraderAgent` reacts to a `NEWS` event regardless of fundamental impact) but do not move the fundamental. This is useful for scenarios that want to test agent reactivity in isolation from price effects, and for `RESUME` events where the impact is procedural rather than price-driven.

`REGIME_CHANGE` events specifically use the header's `ou_parameter_swap` and/or `volatility_regime_change` fields rather than a `fundamental_impact` jump — the regime change is a parameter swap on the OU, not a discrete jump in `r(t)`. Both mechanisms may coexist (a regime change accompanied by an initial jump). The `FundamentalEngine` applies parameter swaps before applying jumps within a single `effectiveTime` tick.

Reproducibility note
The user has explicitly disclaimed a reproducibility mandate. Stochastic generators are not seeded by default. Scenarios that need a reproducible event sequence either use a pure-scripted approach (Option A regime) or explicitly seed the generators via configuration. The platform supports both; the default is unseeded.

Consequences

The controller process implements an `EventTimeline` component that merges scripted events with stochastic-generator outputs into a single chronological timeline. It is part of the `simulator-controller` module. The arrival processes (Poisson, Hawkes) are implementations of a `EventArrivalProcess` SPI; new processes (e.g. inhomogeneous Poisson, mark-modulated Markov) may be added by registering implementations via `ServiceLoader`. The `EventArrivalProcess` SPI exposes a `sampleNext(now)` method rather than a `sampleAll(start, end)` method, in keeping with the lazy-timeline discipline above — generator implementations must be incremental.

The `MarketEvent.Category` enum is open for extension via a registered category SPI mirroring the `AgentFactory` pattern. Built-in categories ship with documented payload schemas; user-supplied categories declare their schema as part of their registration. Scenarios validating against an unknown category at load time fail-fast with an explicit error.

ADR-008 (Information Model) must commit:
- The routing of `MarketEvent` deliveries from the controller to agent processes over the Aeron control plane in SBE.
- Scope filtering at the agent-process boundary: an event with `INSTRUMENTS(set)` scope is dispatched only to agent processes that host agents with overlapping `MarketEventSubscription` instrument sets, and within the process only to agents whose subscription matches.
- The dual-delivery scheme (informed time + public time) at the routing layer, so that informed and public deliveries are dispatched as two separate transmissions, each addressed to its appropriate population.

ADR-009 (Scenario Configuration) must commit:
- The YAML grammar for the `events:` block (scripted events).
- The YAML grammar for the `event_generators:` block (stochastic generators, including the `arrival_process` and `payload_distribution` sub-schemas).
- The per-category payload validation (a scenario referencing `EARNINGS` must declare `eps_actual`, `eps_expected`, etc.).
- The seeded vs unseeded distinction for stochastic generators.
- Per-instrument default OU parameters (already required by ADR-006) and how `REGIME_CHANGE` payloads override them.

ADR-010 (Observability) must add:
- A per-category event-arrival counter (`events.fired{category}`).
- Latency histograms for informed-vs-public delivery skew.
- A correlation view: for each `MarketEvent`, the price reaction observed in the public market data over a configurable window after `effectiveTime`. This is the headline diagnostic for "are scenarios producing the intended event-driven dynamics".
- Per-agent reaction metrics: how many orders did `NewsTraderAgent X` submit in the first N seconds after a `NEWS` event with sentiment `POSITIVE` versus `NEGATIVE`. The aggregate of these metrics across scenarios is what makes the simulator a useful execution-research environment.

The implementation does *not* try to model the *cause* of news — there is no upstream model of why earnings missed, why the Fed raised rates, why a stock got halted. Events are exogenous from the simulator's perspective; their `payload` carries the result, their `fundamental_impact` carries the price consequence, and that is the complete model. Modelling causality would require either real historical data (already a separate workflow — see `EvoMarket`'s "baseline + intervention" pattern) or a deeper macro model entirely outside the simulator's scope.

The choice of Poisson and Hawkes as the two stock arrival processes is pragmatic, not exhaustive. The arrival-process SPI lets second-wave additions (inhomogeneous Poisson with intraday seasonality, mark-modulated Markov, mixed-Hawkes-Poisson) plug in without changing the event timeline or the agent contract. Calibration of either Poisson rates or Hawkes parameters from real event-frequency data is scenario-author work, not platform work; the platform provides the mechanisms.

The advance-knowledge mechanism intentionally separates `informedLeadTime` from `publicReleaseTime` rather than letting an `InformedAgent` "peek" the timeline. Peeking would require a synchronous API call from agent code to controller state, violating the actor isolation rules (ADR-004) and the controller-not-on-trading-path rule (ADR-002). The dual-delivery model preserves both rules: informed agents receive a normal `MarketEvent` arriving in their mailbox via the normal channel, just earlier than other agents.

The `CUSTOM` category and the open-enum SPI are deliberate: the simulator's value depends on being usable for research questions we cannot anticipate. A research group studying alternative-data signals (satellite imagery, credit-card flow, ESG controversies) plugs in `CUSTOM_SATELLITE`, `CUSTOM_CC_FLOW`, `CUSTOM_ESG_NEWS` categories with their own payload schemas and an agent kind that dispatches on them. The platform makes no claim about what these categories mean; it just delivers them. This is the same extension philosophy as ADR-005's agent SPI and ADR-006's `PrivateSignal.category` extensibility.

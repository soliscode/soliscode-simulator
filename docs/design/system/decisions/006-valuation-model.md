ADR-006: Valuation Model
Status: Proposed
Deciders: TBD
Date: 2026-05-22
Depends on: ADR-002 (multi-process concurrency), ADR-004 (Agent base class), ADR-005 (Agent Taxonomy)

Context
ADR-005 commits the simulator to ship a `ValueAgent` that trades against an estimate of *fundamental value* and an `InformedAgent` that receives advance knowledge of imminent fundamental jumps. Both rely on a fundamental-value process that this ADR must commit to: a mathematical model of "what the asset is worth, independent of the market price the simulation produces", per instrument, evolving over the course of the run, occasionally moved by exogenous events.

The model has three jobs:

1. **Drive the value agents.** `ValueAgent` and `InformedAgent` need *something* to estimate and to trade against. Without a defined fundamental process, value-based agents have no behaviour to specify and the simulator collapses to noise + chartists.
2. **Provide a semantic anchor for `MarketEvent`s.** Per ADR-004 and ADR-005, news, earnings, and macro indicators are delivered to agents as exogenous events. For these events to *mean* something — to be traded against by the news trader, predicted by the informed agent, and to actually move prices in the long run — they must impact the fundamental process in a defined way. Otherwise news is just a categorical label with no statistical consequence.
3. **Stay out of the trading path.** The fundamental process is the *controller's* model of the world. Agents never observe `r_t` directly; they receive at most a private noisy signal, plus public market data. The controller's process state lives in the controller (ADR-002 Tier 2); the agent process gets only what's pushed to it.

Three further constraints from prior ADRs and the handoff:

- **Multi-instrument**: the model must support an independent fundamental per instrument. Cross-instrument structure (factor models, sector betas) is out of scope per ADR-005.
- **No reproducibility requirement**: the user has explicitly disclaimed a seeded-RNG mandate. The fundamental process need not be deterministic across runs; what matters is that it is *parameterised* — same parameters yield comparable statistical behaviour even with different random draws.
- **Wall-clock or accelerated time**: the process advances on simulated time (ADR-001), whether that ticks at wall-clock cadence or the market's accelerated clock.

Survey of Existing Simulators

ABIDES MeanRevertingOracle (JPM, 2019) — A discrete-time mean-reverting (Ornstein-Uhlenbeck) process per symbol:
`r[t] = max(0, κ·r̄ + (1 − κ)·r[t-1] + shock[t])`
with `r̄` the long-term mean, `κ` the mean-reversion rate, and `shock[t]` a zero-mean Gaussian with variance `σ_s²`. Each agent obtains a private noisy observation: `obs = N(r[t], σ_n²)` where `σ_n` is the agent's observation-noise parameter. Setting `σ_n = 0` yields perfect information (an informed agent). The oracle is a shared object queried synchronously by every agent that needs an observation. Reproducibility is achieved by passing the agent's own `RandomState` into the oracle — same agent across runs sees the same noisy series given the same seed. This is the dominant academic baseline and is the model used in every ABIDES-published experiment. [ABIDES MeanRevertingOracle source](https://github.com/abides-sim/abides/blob/master/util/oracle/MeanRevertingOracle.py)

CTMSTOU (J.P. Morgan AI Research, Amrouni-Moulin-Balch 2022) — Continuous-Time Markov Switching Trending Ornstein-Uhlenbeck. Several OU regimes, each with its own mean and reversion parameters and a deterministic linear trend; transitions between regimes governed by a continuous-time Markov chain. Generalises ABIDES's single-OU oracle to a regime-switching world, explicitly to study trading policies that adapt to regime changes. Each regime change is itself the "event" — it does not require an external event-injection mechanism. [arXiv](https://arxiv.org/pdf/2202.00941), [IDEAS-RePEc](https://ideas.repec.org/p/arx/papers/2202.00941.html)

Chiarella-Iori model (2002, 2009) — Fundamentalists trade against an exogenous fundamental value that follows a generic stochastic process (typically random walk with drift, or AR(1)). The model's contribution is in *agent heterogeneity* (mixture weights over fundamentalist/chartist/noise components), not in the fundamental process itself. The fundamental in Chiarella-Iori is whatever the experimenter plugs in. [Chiarella-Iori paper](https://arxiv.org/pdf/0711.3581)

Lux-Marchesi switching model (1999, 2000) — Fundamental is a geometric random walk with drift. Agents switch between fundamentalist and chartist roles based on relative profitability. The fundamental process is intentionally simple; the model's interesting dynamics come from the switching, not the fundamental.

Jump-diffusion ABM (Yan-Streimikiene 2017, multiple authors 2018–2024) — Augment a base diffusion (OU or geometric Brownian) with a compound Poisson jump process. Jumps model discrete news events. Each jump has a size (typically normally distributed or fat-tailed) and a time (Poisson arrivals). The jump-diffusion combination gives both continuous diffusion-driven variation and discrete event-driven shocks. [Hindawi Complexity 2017](https://www.hindawi.com/journals/complexity/2017/6752086/)

Hawkes-process variants — Self-exciting jump processes where the arrival rate of jumps depends on the recent jump history. Captures the empirical clustering of news/volatility. High realism, more parameters, harder to calibrate. Used in execution-research simulators that need realistic intraday volatility patterns.

Pure geometric Brownian motion (GBM) — Standard Black-Scholes process. `dS = μ·S·dt + σ·S·dW`. No mean reversion; price drifts arbitrarily. Used in most option-pricing simulators but rarely in agent-based market simulators because fundamentalist agents need an anchor to trade against; with GBM the "fundamental" wanders without bound.

Survey takeaway: the academic consensus is that an OU-style mean-reverting process is the right *baseline*, often augmented with discrete event-driven jumps or regime switches to capture news and structural changes. ABIDES adopts the simplest form (single-OU per symbol, no jumps); CTMSTOU is the published evolution path; the broader jump-diffusion literature is the cross-cutting augmentation.

Options Considered

Option A: Pure Ornstein-Uhlenbeck (ABIDES baseline)
A single mean-reverting OU process per instrument, evolved by the controller on simulated time. Parameters per instrument: `r̄` (mean), `κ` (reversion rate), `σ_s` (instantaneous shock standard deviation).
Pros: Simplest possible. Well-understood statistical properties. ABIDES has years of published results using exactly this. Implementation is a few lines of code.
Cons: News and earnings, in this model, must be encoded as one-off changes to `r̄` (the mean) or as out-of-band shocks to `r[t]` — there is no first-class "jump" concept. `NewsTraderAgent` and `InformedAgent` would have to either (a) trade against parameter changes (clumsy) or (b) sidechannel events that the OU doesn't see. The model and the event channel become disconnected.

Option B: Ornstein-Uhlenbeck + event-driven jumps (Recommended)
The OU process from Option A, augmented with discrete jumps applied at `MarketEvent` times. Each `MarketEvent` of category `NEWS`, `EARNINGS`, `MACRO_INDICATOR`, etc. carries a `fundamental_impact` payload: a per-instrument additive jump (positive or negative, possibly zero), optionally with a multiplicative volatility-regime change. The controller advances the OU between events and applies the jumps on event arrival. The fundamental-value process is then the unique sum of (a) the continuous OU diffusion and (b) the cumulative jump path.
Pros: Aligns the value model with the event model committed in ADR-004/005. `NewsTraderAgent` reacts to events that *actually move prices in the long run*; `InformedAgent` sees the jump payload ahead of public release; `ValueAgent` adjusts its estimate as both the OU drifts and the jumps land. Implementation is OU + a discrete event-application layer — modest complexity. Backward-compatible with Option A (a scenario with no `MarketEvent`s is exactly Option A). Calibration is parameters-per-instrument plus per-event-category jump distributions.
Cons: More moving parts than pure OU. Two parameter sets to validate. Doesn't natively model regime changes (those require either an event with a category like `REGIME_CHANGE` carrying a parameter swap, which works, or Option C).

Option C: CTMSTOU (regime-switching OU)
Multiple OU regimes per instrument, each with its own `(r̄, κ, σ_s, trend)`. Regime transitions follow a continuous-time Markov chain. Regime changes are intrinsic to the process; events are not needed to model regime shifts.
Pros: Native regime structure. Empirically richer dynamics. Published as a successor to ABIDES's single-OU.
Cons: Substantially more parameters: per-regime parameters plus the Markov transition matrix. Calibration is harder. Most "regime change" events the simulator wants to inject are exogenous (Fed rate decision, geopolitical shock), not endogenous Markov transitions — and these are better modelled as `MarketEvent`s with a `REGIME_CHANGE` category that swaps the OU parameters. CTMSTOU's intrinsic regime transitions duplicate that mechanism. Reject as v1; treat as a second-wave extension that can replace the OU evolution inside Option B without changing the agent contract.

Option D: Geometric Brownian motion (GBM)
Standard log-normal price process with drift and volatility. Used in derivatives-pricing simulators.
Pros: Familiar from option pricing.
Cons: No mean reversion. Fundamentalist agents have nothing fixed to trade against; "the fundamental drifted up so far that even a perfect-information value agent loses" is a routine outcome. Doesn't match what value agents are *for* in this simulator. Reject.

Decision
Adopt Option B: per-instrument Ornstein-Uhlenbeck process augmented with event-driven jumps applied at `MarketEvent` times.

The fundamental-value process
For each instrument `i` in the scenario, the controller maintains a continuous-time OU process:

`dr_i(t) = κ_i · (r̄_i − r_i(t)) · dt + σ_{s,i} · dW_i(t)`

with `r̄_i` the long-term mean, `κ_i` the mean-reversion rate, `σ_{s,i}` the instantaneous shock standard deviation, and `W_i(t)` an independent standard Brownian motion per instrument. The processes are independent across instruments — no cross-instrument correlation in the starter set (cross-instrument structure is a deferred second-wave extension, consistent with ADR-005's multi-instrument-not-cross-instrument rule).

At every `MarketEvent` with a non-null `fundamental_impact` payload for instrument `i`, the controller applies an additive jump to the OU state at the event's effective time `t_e`:

`r_i(t_e^+) = r_i(t_e^-) + jump_i`

The jump magnitude is carried by the `MarketEvent`'s payload (specified by ADR-007). The OU process resumes from the post-jump state. Negative jumps are permitted; the process is reflected at zero only if the scenario configures the instrument as a price (which most do) — for instruments configured to permit negative fundamentals (rates, basis points), no reflection.

The discrete-time numerical update on a step `Δt` is the standard Euler-Maruyama discretisation:

`r_i(t + Δt) = r_i(t) + κ_i · (r̄_i − r_i(t)) · Δt + σ_{s,i} · √Δt · Z`

with `Z ~ N(0, 1)`. Step size is configured per scenario; default 1 millisecond of simulated time. The controller does not advance the process in lockstep with every market data tick — it is advanced lazily: the OU has a closed-form distribution over arbitrary time gaps, so an agent's observation at time `t` is generated from the OU state at the previous compute time plus the closed-form transition over the gap, without intermediate steps. This makes the cost of advancing the fundamental process independent of the simulator's event rate.

Private signal model
The controller delivers private noisy observations to subscribed agents:

`obs_i(t) = r_i(t) + N(0, σ_{n,i,agent}²)`

where `σ_{n,i,agent}` is configured per `(instrument, agent)` pair. The agent's observation-noise parameter is set in scenario configuration:

- `ValueAgent` instances have a non-zero `σ_n` configured per instrument — these are noisy fundamentalists.
- `InformedAgent` instances have `σ_n = 0` for the instruments they are "informed" on — perfect-information observations. The `InformedAgent`'s additional edge is *advance* knowledge: it receives the `MarketEvent` for an upcoming fundamental jump *before* other agents see the public event (the event arrives in `InformedAgent`'s mailbox with a configurable lead time; see ADR-007 for the controller-side delivery mechanism).
- Other kinds (`NoiseAgent`, `MomentumAgent`, `MeanReversionAgent`, etc.) do not subscribe to fundamental observations and never see `obs_i(t)` at all.

The signal channel
Agents that subscribe to private observations receive them via a new tenth handler on the `Agent` base class introduced by ADR-004:

`onPrivateSignal(PrivateSignal signal)`

The signal carries `(instrument, category, payload, observedAt)`. Categories include `FUNDAMENTAL_OBSERVATION` (the noisy `obs_i(t)` defined above) and is extensible for future kinds (private order-flow signals, private alpha feeds). The default implementation is a no-op; `ValueAgent` and `InformedAgent` override it to update their internal fair-value estimates.

This extends the ADR-004 handler set. The rationale for a distinct handler rather than overloading `onMarketEvent`: `MarketEvent` is for *exogenous* public events visible (with category-appropriate scope) to many agents; `PrivateSignal` is for agent-specific signals visible only to the recipient. Conflating them blurs the broadcast-vs-unicast distinction and risks future agent code accidentally treating a private observation as a public signal it can act on without leaking. Keeping the channels distinct makes the leak impossible by construction.

Delivery cadence
Each subscribing agent declares a per-instrument observation rate (`observation_rate_hz`, default 1 Hz of simulated time). The controller pushes `PrivateSignal` events at the declared rate into the agent's mailbox, generated from the OU's closed-form transition over the inter-observation gap. Higher rates increase mailbox load proportionally; the mailbox overflow policy from ADR-004 (`drop_oldest` with `PrivateSignal` in the *must-deliver* lane) applies.

`PrivateSignal` is *must-deliver*: it joins `ExecutionReport`, `SessionState`, `Control`, `MarketEvent`, and `Stop` in the reserved mailbox region. Losing a fundamental observation would silently desync a `ValueAgent`'s estimate, indistinguishable from a bug. Producers block before they drop a private signal.

Ownership split
The controller owns the fundamental-value process. It maintains the OU state, applies jumps from `MarketEvent`s, and generates private observations for subscribed agents. The state is not visible to agent code; an agent that wants `r_t` directly cannot get it, regardless of agent kind. Even `InformedAgent` does not see `r_t` — it sees `obs_t` with `σ_n = 0`, which is *operationally* equal to `r_t` but is structurally a noisy observation with the noise turned off. This keeps the agent contract uniform and prevents an "informed" agent from peeking into controller state through a side channel.

In the multi-process deployment (Topology B/C, ADR-003), the controller process generates `PrivateSignal` events and broadcasts them over the same Aeron control-plane channel that carries `MarketEvent`s. The signals are encoded in SBE (ADR-009 will define the schema) and delivered to the destination agent process for routing to the addressee agent's mailbox. The cost of the private-signal channel scales with the number of subscribing agents × their observation rates — typically modest, since only `ValueAgent` and `InformedAgent` populations subscribe, and observation rates are slow (Hz, not kHz).

Multi-instrument
Each instrument owns its OU parameters independently. A scenario with 500 instruments configured for `MarketMakerAgent: ALL` (ADR-005) requires 500 independent OU processes maintained by the controller. The processes are inexpensive in isolation (a few floats per instrument); the controller's per-step cost is `O(|active_subscribers|)` rather than `O(|instruments|)` because of lazy advancement.

Scenario configuration
Per-instrument OU parameters (`r̄, κ, σ_s`, optional reflection floor) are part of the instrument's scenario definition. Per-agent observation parameters (`σ_n`, `observation_rate_hz`, instrument subset to subscribe to) are part of the agent block. ADR-009 commits the YAML schema.

Consequences

The controller process implements a `FundamentalEngine` component that maintains the OU state per instrument, applies jumps on `MarketEvent` arrival, and emits `PrivateSignal` events on each subscribing agent's cadence. The implementation lives in `simulator-controller`. It is single-threaded per instrument; cross-instrument parallelism is by sharding across worker threads if needed. The engine's lazy-advance pattern means it does not need to tick on every simulated nanosecond.

The `Agent` base class gains a tenth overridable handler: `onPrivateSignal(PrivateSignal)`. ADR-004's handler table is extended by this ADR. The default implementation is a no-op so existing agent kinds are unaffected. The `simulator-agent-api` module's published API changes to include `PrivateSignal` and the handler.

The `PrivateSignal` event type joins the *must-deliver* lane of the per-agent mailbox (ADR-004). The reserved-fraction calculation must account for `PrivateSignal` load — at high observation rates (1 kHz, an upper bound for tests) the reserved region needs to be sized larger than the default 25% to avoid spilling into block_producer fallback on `MarketEvent` delivery.

ADR-007 (Event Model) must define the `MarketEvent.fundamental_impact` payload precisely: at minimum an additive jump amount per affected instrument, with an optional volatility-regime field. The simulator's news/earnings categories must specify which payload variants they emit and how those variants relate to category semantics. Without this commitment, `NewsTraderAgent` and `InformedAgent` have nothing concrete to dispatch on.

ADR-008 (Information Model) must guarantee public-data latency parity across agents: an `InformedAgent`'s edge is *information* (advance `MarketEvent` delivery, configurable lead time per scenario) and is *not* latency on the public market-data path. The implementation must make this hard to violate accidentally. ADR-008 must also commit the routing of `PrivateSignal` from the controller to the destination agent process, which is the agent-data-plane counterpart to ADR-003's connector for trading data.

ADR-009 (Scenario Configuration) must surface: (a) per-instrument OU parameters as part of the instrument catalogue; (b) per-agent observation parameters (`σ_n`, `observation_rate_hz`, subscribed instruments) for `ValueAgent` and `InformedAgent`; (c) per-event-category default jump-size distributions, overridable per event in a scenario script. Sensible default values for `r̄, κ, σ_s` per asset class (equities, futures, FX) ship as scenario templates.

ADR-010 (Observability) must add observability of the fundamental process: a per-instrument time series of `r_i(t)`, jump events, and a derived `price_vs_fundamental` deviation metric per instrument. These are controller-side metrics; agents do not emit fundamental-process metrics because they do not see the process. The controller's metrics layer correlates `MarketEvent` deliveries with their fundamental-impact and downstream price movements, surfacing whether scenarios are producing the intended event-driven price dynamics.

The choice of pure OU + event jumps (Option B) over CTMSTOU (Option C) is reversible: a scenario can swap the `FundamentalEngine` for a CTMSTOU implementation behind the same `PrivateSignal` channel and the same `MarketEvent.fundamental_impact` semantics. The agent-side contract — `onPrivateSignal` and `onMarketEvent` — does not change. CTMSTOU is treated as a deferred extension that the chosen interface accommodates.

The deliberate exclusion of cross-instrument fundamental correlation (factor models, sector betas) is preserved here for the same reason ADR-005 excluded cross-instrument agents: it dramatically expands the calibration burden without serving the simulator's primary uses. Cross-instrument structure is a future ADR. The current model is per-instrument-independent and adequate for the stylised-fact reproduction and execution-research target use cases.

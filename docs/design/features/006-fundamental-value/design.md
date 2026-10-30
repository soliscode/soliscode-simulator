# Feature 006 — Fundamental value process: Design

## Summary

`FundamentalEngine`, in `simulator-controller`, keeps an Ornstein-Uhlenbeck process per instrument, with jumps at random and a varying volatility where the scenario asks for them (T-0073), and delivers private noisy observations of it to subscribed agents as `PrivateSignal`s. `ValueAgent`, in `simulator-agents-core`, turns those observations into an estimate with a Kalman filter and trades the market toward it. A smoke shows the result end to end: a market that opens far from the fundamental value is traded to it and held there.

## Scope

**In scope (this slice):**
- `FundamentalEngine`, `FundamentalParameters`, `FundamentalProcess` (until T-0073 `OrnsteinUhlenbeckProcess`), and the `SimulationClock` the engine runs on
- Jumps at random and a varying volatility (T-0073, R-09 to R-11)
- The `FUNDAMENTAL_OBSERVATION` category of `PrivateSignal`
- `ValueAgent`
- Unit tests for both; a Topology A smoke

**Out of scope:** see requirements.md. In short: event-driven jumps beyond the operation itself, `InformedAgent`, cross-process delivery, scenario configuration, and metrics.

## Derivation Notes

| Question | Decision | Why |
|----------|----------|-----|
| Step the process, or draw it exactly? | Draw it exactly over each gap. | ADR-006 offers an Euler step and a lazy closed form. The closed form is exact at any gap, so there is no step size to choose and no error to bound, and it is what makes laziness possible. |
| When is a process computed? | Only when an observation falls due, a jump is applied, or its value is read. | The cost should follow the number of subscribers and their rates, not simulated time (ADR-006). |
| How does the engine tell the time? | Through a `SimulationClock` interface of its own: the current time, and "call me at". | The controller is a separate process in other topologies and must not depend on `simulator-kernel`. In a single process the kernel's scheduler is adapted to it. |
| How do observations reach an agent? | The engine enqueues a `PrivateSignal` on a `MailboxSink`. | That is the kernel's existing way in, with the must-deliver lane ADR-006 asks for. In a single process the sink is the kernel. |
| How is the process kept from agents? | By the module graph. | Agents live in `simulator-agents-core`, which does not depend on `simulator-controller`, so no agent can be handed an engine. A test checks the dependency stays absent. |
| How does `ValueAgent` estimate? | A Kalman filter with the process's own dynamics. | The process is linear and Gaussian and so is the noise, so the Kalman filter is the best possible estimate and is two lines of arithmetic. ABIDES's value agent does the equivalent Bayesian update. |
| What does `ValueAgent` trade against? | The best quote on the other side, when it is beyond a threshold from the estimate. | The agent takes liquidity; it trades only when the market is wrong by more than its own uncertainty and costs make worthwhile, and the threshold is that margin. |
| How are fat tails and clustering made? (T-0073) | Jumps at random (compound Poisson) and a log-normal volatility whose logarithm is an Ornstein-Uhlenbeck process. | T-0059 measured NASDAQ Mini's returns as nearly Gaussian, with clustering gone within 30 minutes, and found the agents add no movement of their own, so the user chose on 2026-10-22 to put both into the fundamental. Jumps give the tails at short horizons and a varying volatility the clustering over hours; each alone does only one. Both are standard (Merton's and Kou's jump diffusions, log-normal stochastic volatility), and Hawkes jumps (ADR-006) were not needed for either. |
| Why log-normal and not Heston's square-root variance? | The logarithm of the volatility is an Ornstein-Uhlenbeck process. | It can be sampled exactly at any step, as a Gaussian; the square-root process needs a non-central chi-squared draw. It cannot reach zero, and its spread is one number with a plain meaning. |
| How is the volatility kept at the table's figure? | Jumps take part of the variance, and the varying volatility is scaled to average it. | The table's volatility is what the bundle must get right (F-010). With `volatility` the whole, a scenario can add either without re-tuning, and `ValueAgent`'s belief, which knows only `volatility`, stays right on average. |
| How does a varying volatility stay exact and lazy? | It is held on a grid of fixed steps, a fiftieth of its half life and at most 10 s, starting when the process does. | The value over a gap at a varying volatility has no closed form. With the volatility constant within a step the draw is exact there, and a fixed grid makes the model the same however often the value is asked for. Walking a gap step by step makes the cost follow simulated time again, but at 10 s steps a 3-hour run takes about a thousand steps an instrument. |
| Where does randomness come from? | One seed source given to the engine; each instrument and each subscription gets its own generator from it. | Instruments and subscribers stay independent, and a seeded run is repeatable, which the statistical tests rely on. ADR-006 does not require reproducibility, but nothing is lost by having it. |
| How do instruments move together? (T-0081) | Common factors: named random walks shared by the instruments that load on them, each loading signed; the factors are part of each instrument's volatility (R-12) | The user chose a curve factor for the Treasury bundle on 2026-10-27, after declining a common factor for the equity bundles (T-0073). A loading in the volatility's own units, as a part of the daily volatility, lets a table give it per instrument and keeps the table's volatility the whole. Factors as random walks, not mean-reverting, keep each one a single exact Gaussian draw per gap; with the bundles' reversion of hours the difference does not show in a day. Shared by name in the engine, they need no new scenario section: an instrument names the factors it loads on. |

## Implementation Approach

### The process

`FundamentalProcess` (named `OrnsteinUhlenbeckProcess` until T-0073) holds a value and the simulated time it is valid at. `advanceTo(now)` with `d` seconds since then draws the new value from a normal distribution with

- mean `mean + (value − mean) · e^(−k·d)`
- variance `volatility² · (1 − e^(−2·k·d)) / (2·k)`

where `k` is the reversion rate. With `k = 0` the mean is the current value and the variance is `volatility² · d`: a random walk. If the instrument is floored, a negative result is reflected. A time at or before the one already computed returns the value unchanged.

`jump(now, amount)` advances to `now`, adds the amount, reflects if floored, and leaves the process to continue from there.

**Jumps at random** (T-0073). Within a gap of `d` seconds the arrivals are drawn one after another, by exponential gaps at the rate, until they pass `d`, so the cost follows the number of jumps. A jump arriving `u` seconds into the gap adds its size times `e^(−k·(d − u))`, the reversion it has had since; the process is linear, so the result is exact. A Laplace size of standard deviation `s` is an exponential of mean `s / √2` with a random sign. The continuous part's volatility is `sqrt(volatility² − rate × size²)` (`FundamentalParameters.diffusionVolatility`); a remainder within rounding of zero is taken as zero, so a process can be all jumps.

**A varying volatility** (T-0073). The process keeps `x`, the logarithm of the volatility's departure from its level, and the index of the step of the grid it is in. The volatility in a step is `diffusion × e^(x − s²)`, with `s` the volatility of volatility: `x` is normal with spread `s` over a long run, so `e^(2x − 2s²)` averages 1 and the variance averages `diffusion²`. `x` starts as a draw from that long-run distribution, and at each step's end becomes `x·a + s·sqrt(1 − a²)·z` with `a = 2^(−step / half_life)`, the exact transition. `advanceTo` walks a gap step by step: to the end of the current step, or to `now` if sooner, drawing the value exactly at that step's volatility, with any jumps, and moving `x` on at each step's end.

**Without either**, `advanceTo` takes one segment over the whole gap and makes exactly the draws it made before T-0073, so a seeded run without them follows the same paths (AC-17). The random-walk branch keeps its old arithmetic, `sqrt(volatility² × d)`, for that reason.

### The engine

`FundamentalEngine` maps each instrument to its process and holds the list of subscriptions. `subscribe(agent, instrument, noise, rate)` computes the interval from the rate and schedules the first observation one interval ahead. When an observation falls due the engine advances the instrument's process to that time, adds the subscription's noise, enqueues the `PrivateSignal`, and schedules the next. The signal is stamped with the time it fell due.

`value(instrument)` advances the process to the clock's current time and returns it. It is public because the controller needs it — for reporting, and for tests — and it is unreachable from agent code.

All methods are synchronised: observations are produced on the thread that advances the clock, while configuration and reads may come from another.

**Common factors** (T-0081, R-12). `addInstrument(instrument, parameters, factorLoadings)` gives an instrument loadings on named factors; a factor first named starts then, at zero, with its own random stream from the engine's seeds. A factor is a `Factor`: a value and the time it was drawn to, advanced by one Gaussian draw of variance `gap` seconds when an instrument is read later than that, and left alone when read at or before it. An instrument's value is its process at the time plus the sum of its loadings times its factors at the time. Because observations and reads come in time order, every instrument sees each factor's one path. `ScenarioFundamentals` gives the process the volatility the factors leave, `sqrt(volatility² − Σ loading²)`, so the instrument's whole volatility is the scenario's.

### The agent's belief

`ValueAgent` keeps, per instrument, an estimate `m`, a variance `P`, and the time of its last observation. It starts with `m` at the process mean and `P` at the stationary variance `volatility² / (2·k)`. The process parameters and the observation noise are that instrument's own `ValueAgent.Parameters`, held in an array beside the estimates (F-005, per-instrument settings).

On an observation `y` at a time `d` seconds after the last:

1. **Predict.** `m ← mean + (m − mean)·e^(−k·d)` and `P ← P·e^(−2·k·d) + volatility²·(1 − e^(−2·k·d)) / (2·k)`.
2. **Update.** With `R` the observation noise variance and `K = P / (P + R)`: `m ← m + K·(y − m)` and `P ← (1 − K)·P`.

With no noise `K` is 1: the agent believes the observation and its uncertainty is zero until time passes.

The estimate used for trading is the one from the last observation; it is not carried forward to the moment of the trade. At the rates in use the difference is small.

### The agent's trading

On each arrival, for each instrument observed at least once: buy if `bestAsk < m − threshold`, sell if `bestBid > m + threshold`. The order is `LiquidityTakerAgent.take`, immediate-or-cancel at the opposite best. `withinPositionLimit`, moved into `LiquidityTakerAgent` so that `MomentumAgent` and `ValueAgent` share it, counts working orders as well as the position.

### The smoke

`FundamentalValueSmokeTest` assembles `scenarios/price-discovery.yaml` (F-007) on the fixture's scheduler and mailbox: `AAPL` has a fundamental around 130, and a market maker whose reference price is the instrument's starting price of 100. Two value agents, with observation noise of 2 and 4 ticks, are subscribed at five observations a second. Simulated time is run paced to the wall clock for twelve seconds, sampling the market mid and the fundamental every half second.

In practice the market reaches the fundamental within about a second and then sits within a few ticks of it. The test asserts that the first sample is well below the fundamental, that every sample from the seventh second on is within eight ticks, and the usual book checks against the `FillLedger`.

Running this smoke repeatedly exposed a market defect and a simulator weakness, both recorded in F-005. In about one run in four, the market stopped accepting replaces for one of the maker's quotes, answering "order already terminal" for an order still resting in its book. The trigger is the maker's own behaviour: after a partial fill it restores its quote's size with a replace that raises the order's total quantity, and the market's session layer does not raise its own count of the order's remaining quantity to match, so once the fills exceed the original quantity it believes the order finished. The simulator now recognises such an order as stranded, has the maker quote afresh past it, and keeps the maker from mistaking its own stranded order for another participant's.

`TwoInstrumentSmokeTest` is the same experiment over two instruments at once. The fixture's market lists `AAPL` and `MSFT`. `AAPL` has a fundamental around 130 and opens at 100, `MSFT` a fundamental around 370 and opens at 400, so the value agents must buy one and sell the other. One market maker quotes both, and the same two value agents trade both, each with a belief per instrument. The test asserts for each instrument that the first sample is well away from the fundamental, on the side it opened, and that the market then settles: over the samples from the seventh second on, the median distance from the fundamental is at most eight ticks and no sample is more than sixteen away. It asks this of the median so that one sample cannot decide the test; a market that leaves and stays away still fails, as does one that runs away. It checks positions against the `FillLedger` instrument by instrument, and checks that the two markets end more than 200 ticks apart.

Until T-0047 the test required every settled sample to be within eight ticks, and failed in about one full build in three, with `MSFT` ten to twelve ticks low for a single sample. The cause was the market maker reading its own shaded trades as fair value (F-005, "Reading its own trades"): long several hundred `MSFT`, it lowered its quotes each time a value trader bought from it, just as the fundamental rose. With that fixed the worst settled sample over the measured runs was under four ticks.

`TopologyAFixture.runPaced` was changed for this smoke to pace against wall-clock deadlines. It used to wait a full step after each step's work, which made twelve simulated seconds take thirty-seven.

## Data Flow

```mermaid
sequenceDiagram
    participant CL as SimulationClock
    participant E as FundamentalEngine
    participant P as OU process
    participant K as Kernel mailbox
    participant V as ValueAgent
    participant C as MarketConnector

    E->>CL: scheduleAt(next due)
    CL->>E: observation due
    E->>P: advanceTo(due)
    P-->>E: value
    E->>K: enqueue PrivateSignal(value + noise)
    E->>CL: scheduleAt(next due)
    K->>V: onPrivateSignal
    V->>V: predict, update estimate
    CL->>V: onWakeup (arrival)
    V->>V: compare best quotes with estimate
    V->>C: take(side, size)
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Unknown instrument on `value`, `applyJump`, or `subscribe` | `IllegalArgumentException` | A configuration error; better found at once than as a silent absence of observations. |
| Instrument added twice | `IllegalArgumentException` | Replacing a running process would discard its path. |
| Negative reversion, volatility, noise, or a non-positive rate; non-finite mean, start, or jump | `IllegalArgumentException` | None has a meaning in the model. |
| Jumps carrying more variance than the volatility; a negative jump rate or size; a non-positive half life or a negative volatility of volatility | `IllegalArgumentException` (the loader refuses the scenario first, naming the instrument) | The jumps' variance is part of the volatility (R-09). |
| Signal of another category, or for an instrument the agent does not trade | Ignored by `ValueAgent` | `PrivateSignal` is a general channel. |
| No observation yet | `ValueAgent` does not trade the instrument | Its estimate would be the bare process mean, which every such agent shares. |
| Connector not ready | `ValueAgent` does not attempt to trade | As the other kinds. |

## Open Questions

- **Who subscribes an agent?** `ScenarioFundamentals.subscribe`, from the population's `private_signal` block (F-007). In one process the caller decides when, through `LocalScenario.startObservations`.
- **Should the estimate be carried forward to the time of the trade?** It would matter at low observation rates.
- **Observation timing under back-pressure.** Observations are stamped with the time due. If the clock runs late they are still produced one by one, in order; nothing is skipped or merged.
- **A market maker that knows nothing of the fundamental is run over.** In the smoke it ends short several hundred shares and losing. That is the adverse selection the model is meant to produce, but it means a realistic scenario needs a maker that protects itself, or many more uninformed takers.

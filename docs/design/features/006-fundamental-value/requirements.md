# Feature 006 — Fundamental value process: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Purpose

Agents that trade only on the market's own prices — a market maker, a momentum trader, noise — have nothing to anchor the price to, and it drifts. ADR-006 gives each instrument a fundamental value: a process the controller owns, which exogenous events can move, and which chosen agents observe privately and imperfectly. This feature builds that process, the channel that carries the observations, and the first agent that trades on them. It is delivered in slices; this document covers the first.

## Rules

### R-01 — One independent process per instrument

The `FundamentalEngine` keeps, for each instrument it is given, an Ornstein-Uhlenbeck process:

`dr = reversion · (mean − r) · dt + volatility · dW`

configured with a long-term mean, a mean-reversion rate, a volatility, and a starting value. Values are prices in ticks; time is seconds of simulated time. Instruments do not influence one another, except through the common factors they load on (R-12).

### R-02 — The process advances on simulated time, lazily and exactly

The engine does not tick. A process is brought up to date only when its value is needed, and is drawn from the process's exact distribution over the simulated time that has passed since it was last computed. The value at a given time therefore does not depend on how often, or whether, it was asked for in between, and the cost of the process follows the number of times it is needed, not the passage of time.

At any one simulated time a process has one value: asking twice gives the same answer.

### R-03 — A price cannot go below zero

An instrument can be configured with a floor at zero, in which case a value that would be negative is reflected back above it. An instrument without the floor — a rate, a spread — may go negative.

### R-04 — A jump moves the value at once

A jump of a given amount can be applied to an instrument at the current simulated time. The value moves by that amount and the process continues from there; with mean reversion, the effect of a jump fades.

### R-05 — Chosen agents receive private noisy observations

An agent can be subscribed to an instrument with an observation noise and a rate. From then on it receives, at that rate in simulated time, a `PrivateSignal` of category `FUNDAMENTAL_OBSERVATION` carrying the instrument's value plus Gaussian noise of that standard deviation. The noise is the agent's own: two agents observing the same value at the same time see different things. An agent subscribed with no noise observes the value itself.

Observations are must-deliver. Each is stamped with the simulated time it fell due.

### R-06 — The process stays with the controller

No agent holds the engine or can ask it anything. The only thing that passes from the engine to an agent is the `PrivateSignal`. This holds for an agent with no observation noise too: it is told the value, on the engine's schedule; it cannot look.

### R-07 — `ValueAgent` forms a belief from its observations

A `ValueAgent` knows the kind of process fundamental value follows — its mean, reversion, and volatility — and its own observation noise. It knows these for each instrument it trades separately, since each instrument has its own process (R-01) and the agent may see one more clearly than another. From these and its observations it maintains, per instrument, an estimate of the value and a measure of its uncertainty:

- before any observation, the estimate is the process mean and the uncertainty is the process's long-run spread;
- between observations the estimate drifts toward the mean and the uncertainty grows, as the process itself would;
- each observation moves the estimate toward what was observed, by more the less sure the agent was and the more precise its observations are.

### R-08 — `ValueAgent` trades the market toward its estimate

On each arrival, for each instrument it has observed: if the best ask is below its estimate by more than a configured threshold, it buys; if the best bid is above its estimate by more than the threshold, it sells; otherwise it does nothing. Each trade is one order of a fixed size against the best opposite quote, within a position limit that counts orders still in flight. Threshold, order size, and limit are that instrument's own.

### R-09 — The value can jump at random

An instrument's process can have jumps arriving as a Poisson process at a given rate, each moving the value by a size drawn independently from a distribution centred on zero, normal or Laplace, with a given standard deviation (T-0073). Like a jump applied by R-04, each fades with the reversion. The jumps' variance is part of the process's volatility, not added to it: the continuous part carries `volatility² − rate × size²` a second, so the variance accumulated per second is still `volatility²`. Jumps carrying more than that are refused. They give returns over intervals short against the time between jumps fat tails: an excess kurtosis of `rate × E[size⁴] / (volatility⁴ × interval)`.

### R-10 — The volatility can vary over time

An instrument's process can have a volatility that varies (T-0073): its logarithm is an Ornstein-Uhlenbeck process reverting to a level with a given half life, and straying from it by a given long-run standard deviation, the volatility of volatility. The level is set so that the variance averages `volatility²` (less the jumps'), so an instrument's volatility over a long run is the same as with a constant one. The volatility starts from its long-run distribution, not at its level. It is held constant over steps of a fiftieth of the half life, at most 10 s, on a grid starting when the process does; within a step the value is drawn exactly, as R-02 says, so a value's distribution still does not depend on how often it is asked for. A varying volatility clusters: large moves follow large moves, for about as long as the half life.

### R-11 — Jumps and a varying volatility are off unless asked for

A process without them is the Ornstein-Uhlenbeck process of R-01, drawing exactly the same values from the same seed as before they existed. The scenario keys are in [F-007](../007-scenario-configuration/requirements.md) R-06 and [api-contracts](../../system/api-contracts.md) 4.3; a key the code does not implement is refused.

### R-12 — Instruments can move together through common factors

Added by T-0081, as the user chose (2026-10-27) for the Treasury bundle, whose securities move together along the yield curve. A scenario can name common factors, such as a curve's level and slope. Each factor is one random walk, a standard Brownian motion in seconds of simulated time, shared by every instrument that loads on it. An instrument's value is its own process (R-01, with R-09 and R-10 if asked for) plus, for each factor, its loading times the factor.

- **A loading is signed.** Two instruments loading with the same sign move together, with opposite signs apart. The covariance of two instruments' moves over a second is the sum, over the factors, of the products of their loadings.
- **The factors are part of the volatility**, not added to it, as jumps are (R-09). The instrument's own process carries `volatility² − Σ loading²` a second, so the variance accumulated per second is still `volatility²`. Factors (with any jumps) carrying more than that are refused.
- **A factor does not revert.** Only the instrument's own part reverts to its mean. With the slow reversion the bundles use, two to three hours, the difference does not show within a day.
- **A factor is drawn exactly** over each gap, to the latest time any instrument is read at. Like a process (R-02), it does not run backwards, and the engine reads in time order.
- **Without factors** a process is R-01's, and draws exactly the same values from the same seed as before they existed.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|--------------|
| AC-01 | With no volatility a process follows the exact deterministic pull to its mean. | Unit (`FundamentalEngineTest`) |
| AC-02 | Over a long run the process's mean and spread match the mean and `volatility / sqrt(2 · reversion)`. | Unit (`FundamentalEngineTest`) |
| AC-03 | The distribution of the value after a fixed time is the same whether it is asked for once or two hundred times on the way. | Unit (`FundamentalEngineTest`) |
| AC-04 | With no reversion the process is a random walk. | Unit (`FundamentalEngineTest`) |
| AC-05 | A jump moves the value by its amount at the time it is made, and the process continues from there. | Unit (`FundamentalEngineTest`) |
| AC-06 | A floored process never goes negative; the same process without a floor does. | Unit (`FundamentalEngineTest`) |
| AC-07 | Observations arrive at the subscribed rate, stamped with the time due, on the must-deliver lane; with no noise they equal the value; with noise their spread matches the configured noise; two subscribers get independent noise. | Unit (`FundamentalEngineTest`) |
| AC-08 | The agent modules do not depend on the controller module. | Unit (`FundamentalEngineTest`) |
| AC-09 | `ValueAgent`'s estimate and uncertainty follow R-07 for a first observation, for the passage of time, and for an agent with no noise. | Unit (`ValueAgentTest`) |
| AC-10 | `ValueAgent` buys, sells, or holds as R-08 says, does not trade before its first observation, and respects its position limit. | Unit (`ValueAgentTest`) |
| AC-11 | With the market opening far below the fundamental value, value agents and a market maker bring the market price to the fundamental value and keep it near, and every agent's position matches the fill ledger, with positions netting to zero. | Integration (`FundamentalValueSmokeTest`) |

| AC-12 | A `ValueAgent` trading two instruments at very different levels starts each estimate from that instrument's own mean and spread, weighs each instrument's observations by that instrument's noise, reverts each toward its own mean, and trades each against its own estimate, threshold, and size. | Unit (`MultiInstrumentAgentsTest`) |
| AC-13 | With two instruments whose fundamentals sit at different levels, one market opening below its fundamental and one above, the same value agents and market maker bring each market to its own fundamental and keep it near, and every agent's position in each instrument matches the fill ledger. | Integration (`TwoInstrumentSmokeTest`) |
| AC-14 | Jumps arrive at their rate, and their sizes have the configured standard deviation, mean zero, and the excess kurtosis of their distribution (0 normal, 3 Laplace). | Unit (`FundamentalProcessTest`) |
| AC-15 | With jumps carrying a share of the variance, the variance per second is still `volatility²`, and short returns have the excess kurtosis R-09 gives; jumps carrying more than the volatility are refused; a jump fades with the reversion. | Unit (`FundamentalProcessTest`) |
| AC-16 | With a varying volatility the variance per second averages `volatility²`, returns have the excess kurtosis of a Gaussian at a log-normal volatility, `3 (e^(4 s²) − 1)`, and the autocorrelation of absolute returns follows the closed form for the half life and `s` at a tenth, one, and five half lives, and is gone after twenty. | Unit (`FundamentalProcessTest`) |
| AC-17 | With jumps and a varying volatility, the distribution of the value after a fixed time is the same whether it is asked for once or every 0.7 s on the way; without either the process draws the same values as the plain Ornstein-Uhlenbeck process from the same seed. | Unit (`FundamentalProcessTest`) |
| AC-18 | A scenario's `jumps` and `stochastic_volatility` blocks reach the engine in its units, from absolute and table forms; jumps beyond the volatility, a share outside 0 to 1 or with no rate, a half life that is not a duration, and unknown keys are refused; `validate --expand` writes them out and they load back equal. | Unit (`ScenarioFundamentalsTest`, `ScenarioFormsTest`) |
| AC-19 | Instruments loading only on one factor move in proportion to their loadings, and the opposite way for a negative loading; with an instrument's own volatility and two factors, its variance a second is its own plus its loadings squared, and the correlation of two instruments is their loadings' covariance over their volatilities; a loading that is not finite is refused. | Unit (`FundamentalEngineTest`) |
| AC-20 | A scenario's `factors` reach the engine as loadings in ticks, signed, from `daily_volatility_pct` (table and `per_instrument` forms) and `sigma_s`; the instrument's own volatility is what they leave of the whole; factors carrying more than the volatility, a factor with no loading, and a name not in lower case are refused; `validate --expand` writes them out and they load back equal. | Unit (`ScenarioFormsTest`, `ScenarioFundamentalsTest`) |

## Configuration

The Java shapes. [F-007](../007-scenario-configuration/requirements.md) fills them from a scenario file's `fundamental` and `private_signal` blocks.

| Where | Parameter | Meaning |
|-------|-----------|---------|
| Instrument (`FundamentalParameters`) | `mean` | Long-term mean the value reverts to, in ticks. |
| | `reversionPerSecond` | Mean-reversion rate; zero makes a random walk. |
| | `volatility` | Standard deviation of the shock accumulated over one second, before reversion. |
| | `initialValue` | Value when the instrument is added. |
| | `floorAtZero` | Whether the value is reflected at zero. |
| | `jumps` | `ratePerSecond`, `sizeStdDev`, and `sizes` (`NORMAL` or `LAPLACE`), or none (R-09). |
| | `stochasticVolatility` | `halfLifeSeconds` and `volatilityOfVolatility`, or none (R-10). |
| Instrument (`FundamentalEngine.addInstrument`) | `factorLoadings` | Its loading on each common factor, by name, in ticks per square root of a second, signed (R-12). `FundamentalParameters.volatility` is then the instrument's own part only; `ScenarioFundamentals` takes it from the whole. |
| Subscription | `noiseStdDev` | The agent's observation noise, in ticks. |
| | `observationsPerSecond` | How often the agent observes, in simulated time. |
| `ValueAgent.Parameters`, one per instrument | `mean`, `reversionPerSecond`, `volatility` | That instrument's process as the agent understands it. |
| | `observationNoise` | The noise the agent assumes on its observations of that instrument. |
| | `thresholdTicks` | How far the market must be from the estimate before it trades. |
| | `orderSize`, `maxPosition` | Size of each order and the largest position to build. |

## Edge Cases

- **A value asked for at a time already passed** — returns the value last computed; the process has one path and does not run backwards.
- **A jump through the floor** — reflected, like any other move.
- **Random jumps or a varying volatility with a `ValueAgent`** — the agent's belief (R-07) still assumes a Gaussian process at the instrument's `volatility`, which is right on average. After a jump its estimate catches up at the pace of its observations, so a large jump is a chance for the agents that observe often.
- **An agent whose beliefs about the process are wrong** — the engine does not check. The agent's estimate is then biased; with a mean it believes in more than it should, it leans toward that mean.
- **A value far from the process mean** — a correctly informed agent still leans toward the mean, because it believes the value will revert. It never quite credits a level many standard deviations out.
- **Unknown or duplicate instrument, or invalid parameters** — rejected with `IllegalArgumentException` when the engine is configured.
- **A `ValueAgent` given no parameters for one of its instruments** — rejected at construction, naming the instrument ([F-005 R-02a](../005-agent-behaviours/requirements.md)).
- **Engine stopped** — no further observations are produced or scheduled; values can still be read.

## Out of Scope (this slice)

- **Jumps driven by market events** — the jump operation exists, and jumps can arrive at random (R-09), but nothing ties a jump to an event, because the event timeline of ADR-007 does not exist yet. Jumps arrive independently of one another: there is no self-exciting (Hawkes) clustering of them.
- **`InformedAgent`** — an agent with no observation noise already works; the informed agent's edge is advance delivery of events, which needs that timeline.
- **Delivery to agents in another process** — the engine delivers through a `MailboxSink` in its own process. Carrying observations over the control plane is part of ADR-002 / ADR-008.
- **Scenario configuration** — delivered in [F-007](../007-scenario-configuration/requirements.md).
- **Metrics of the process** (the value over time, price against fundamental) — ADR-010. `FundamentalEngine.value` is the hook they will read.
- **Regime switching** — deferred by ADR-006 itself. Cross-instrument structure is the common factors of R-12 (T-0081): constant loadings, factors without jumps, a varying volatility or reversion of their own, and no correlation between the factors.

## Dependencies

| Feature | Relationship |
|---------|--------------|
| [F-002 — Agent kernel](../002-agent-kernel/requirements.md) | Observations are delivered to the kernel's per-agent mailboxes, on its must-deliver lane; in a single process the engine's clock is the kernel's scheduler. |
| [F-005 — Agent behaviours](../005-agent-behaviours/requirements.md) | `ValueAgent` is a `LiquidityTakerAgent` and uses `TradingAgent`'s order, position, and market tracking. |
| [F-004 — Topology A smoke](../004-topology-a-smoke/requirements.md) | The integration smoke runs on the Topology A fixture. |

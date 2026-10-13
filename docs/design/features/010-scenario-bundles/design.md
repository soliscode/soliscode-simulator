# Feature 010 — Scenario bundles and orchestration: Design

**Status: Designed.** Nothing here is built. See [requirements.md](requirements.md) for the rules and [market-requests.md](market-requests.md) for the market's side.

## Summary

A scenario becomes a directory of data, a **bundle**, that one command can start: `up <bundle>` validates it, expands it, starts the market it describes as a separate process, runs the agents, reports on each instrument, and stops everything it started. The first bundle is NASDAQ Mini, 100 symbols at realistic price levels, spreads, and volatilities on fewer than 100 agents.

## Scope

In: the bundle's files and their validation; an instrument table; parameters relative to price and taken from the table; a deployment that launches the market; deriving the market's instrument and session lists; the `up` command; a per-instrument report; the NASDAQ Mini bundle.

Out: see [requirements.md, Out of Scope](requirements.md#out-of-scope-this-feature).

## Derivation Notes

Decisions made with the user on 2026-10-13, in the order they were taken.

| Question | Decision | Why |
|----------|----------|-----|
| What is NASDAQ Mini for? | Realistic market behaviour, not load, a demo, or coverage of the trading day | It sets what must be right: the books, not the message rate |
| How much of the trading day? | Continuous trading only | No agent knows about phases or auctions; the smallest gap to close |
| How many agents? | Fewer than 100 | Enough for a live book on every symbol; cheap to run and to configure |
| Where do the figures come from? | A static snapshot assembled by hand | No network dependency and no provider's terms. Approximate, dated, and to be reviewed |
| Which realism must be right? | Price levels and spreads per symbol, and per-symbol volatility | Relative activity and co-movement need only be plausible |
| How long is a run? | Open-ended | A standing market, which `run` already supports |
| How is a run judged? | A per-instrument report from the run | Nothing measures the market today |
| Is there code per scenario? | No. An orchestrator loads the configuration of any scenario and starts it | The user's requirement, and the reason for the bundle |
| How is the market started? | As a child process from its jar | Keeps the market reached only over FIX, with none of its classes in the simulator |
| What is a bundle? | Self-describing files, expanded when loaded | No generated copy to go stale; the bundle stays small enough to read |
| Where does the orchestrator live? | In the simulator's command line | It reuses the loaders and the runner; this is where ADR-003's market launcher was meant to go |
| Fat tails and volatility clustering? | Deferred. Matching each symbol's volatility is enough at first | They cannot be judged until the report exists |

Two earlier answers were superseded by the "no code per scenario" requirement: a generator writing both sides' files ahead of time became expansion at load, and the market's configuration became derived at start.

## Implementation Approach

### Where things go

| Piece | Module | Notes |
|-------|--------|-------|
| Bundle loading, the instrument table, parameter forms, expansion | `simulator-config` | Extends `ScenarioLoader` and `DeploymentLoader`. A new `Bundle` and `BundleLoader`. The expanded result is an ordinary `Scenario`, so nothing downstream changes |
| Deriving the market's configuration | `simulator-app` | One class that knows the market's configuration format, and the only one |
| Starting and stopping the market process | `simulator-app` | A `MarketLink` that owns a process as well as a connection. The architecture document placed a market launcher in `simulator-controller`; it belongs with the code that runs a scenario in one process, and the controller module must stay free of anything agents could reach |
| The market tape and the report | `simulator-report` | The module is reserved for ADR-010's report and empty. This is its first content, and far smaller than ADR-010's |
| The `up` command, and bundles for `validate` | `simulator-cli` | Beside `validate` and `run` |
| The NASDAQ Mini bundle | A top-level `scenarios/nasdaq-mini/` directory | Data, outside every module's sources |

### Expansion

Loading a scenario gains a step between parsing and resolving. The table is read into rows. Each population's parameters are resolved once per instrument the population trades: an absolute form is copied, a relative form is computed from the instrument's price, a table form reads the row. The result is the per-instrument parameter map the agent kinds already take: `ScenarioAgents` builds a `Map` of symbol to `Parameters` today, filled with one value repeated. So the agents do not change.

Rounding is the one place expansion can surprise. Prices round to the nearest tick and sizes to the nearest lot, and neither goes below one. The expanded scenario is printable for that reason.

### Volatility

The fundamental value of an instrument follows a mean-reverting process with volatility `sigma_s` in ticks per square root of a second ([F-006](../006-fundamental-value/design.md)). A daily volatility of `v` percent on a price of `P` ticks, over a session of `T` seconds, is converted as

```
sigma_s = P × (v / 100) / sqrt(T)
```

with `T` the 23,400 seconds of a regular NASDAQ session unless the scenario says otherwise. This is exact for a process that does not revert and close for one that reverts slowly, so the bundle uses a small reversion rate. With any reversion the value stays near its mean, which for a standing market is what is wanted: a price that wanders off without limit over days would stop resembling the symbol. What the market's prices then do, as opposed to the fundamental, depends on the agents, and is what the report measures.

### The market's configuration

The orchestrator writes one file into the run directory and starts the market with it. It holds, in the market's format:

- the pass-through settings of the bundle's `market.yaml`;
- an instrument entry per scenario instrument: symbol, an id, a tick size of 1 (prices are in ticks on the wire), price and quantity limits wide enough for the scenario, a lot size;
- a firm and an order-entry session per agent, and a market-data session per agent, named as the deployment names them.

The integration tests' `application-topology-a.yml` is this file written by hand for three agents and two instruments, and shows the shape. Two things are not known and are asked of the market ([market-requests.md](market-requests.md)): how a standalone market is given such a file, and which settings it needs beyond those the tests use.

### Starting and stopping

The market is started with `ProcessBuilder`: the `java` that runs the simulator, the jar, the configuration, and the ports. Its output goes to a file in the run directory. It is ready when both ports accept a connection, which `ArtioMarketLink` already probes for. It is stopped by asking the process to terminate and waiting, then forcibly if it does not go. The orchestrator's existing shutdown hook, which today stops the run, is extended to cover the market.

### The tape and the report

Every market-data event an agent receives passes through a `MailboxSink` on its way to the kernel; `FillTally` already sits there to count fills. A **market tape** in the same position records, for each instrument, the best bid and offer and the last trade from the first agent subscribed to that instrument, and ignores the same instrument's data arriving for other agents. It needs no extra session at the market. It does depend on some agent subscribing to every instrument, which a market maker quoting every symbol does; an instrument nobody subscribes to is reported as unobserved.

The alternative is an observer with a market-data session of its own that trades nothing. It is cleaner and independent of the agents, and costs a session in the market's configuration and a non-agent client in the connector. It is the fallback if the tap proves unreliable.

From the tape the report computes the figures of R-08 over fixed intervals and over the run. Time-weighted figures use simulated time.

### NASDAQ Mini, as first sketched

To be settled by measurement (T-0054) and by the first reports. As a starting point:

| Population | Kind | Count | Trades | Parameters, in relative terms |
|------------|------|-------|--------|-------------------------------|
| Makers | `MarketMakerAgent` | 4 | Every symbol | Half spread from the table's `spread_bps`; quote size a notional amount; inventory limit a notional amount |
| Value traders | `ValueAgent` | about 40 | 10 symbols each, overlapping so that every symbol has several | Threshold in basis points; observation noise in basis points |
| Momentum traders | `MomentumAgent` | about 20 | 10 symbols each | Sizes as notional |
| Noise traders | `NoiseAgent` | about 20 | 10 symbols each | Sizes as notional |

About 85 agents, so about 170 FIX sessions. Assigning agents to overlapping subsets of the table needs a way to say so in the scenario; today a population trades `ALL` or a written-out list. That is part of T-0055.

### Scale

Nothing has been run past three agents and two instruments. The known pressure points:

- **A maker quoting 100 symbols.** At today's requote interval of 100 ms it may send up to 2,000 messages a second, most of them replaces that change nothing. The maker already skips a quote that is where it should be, so the real rate depends on how much prices move.
- **Market data.** Each agent receives data for each instrument it subscribes to. Four makers on 100 symbols and 80 traders on 10 each is 1,200 subscriptions.
- **One Artio library and one poll thread** for every session, with every send and every poll under one lock.
- **Two kernel threads**, set in `ScenarioRunner.Options` with no command-line option.
- **The market's limits**: resting orders per session, rate limits, price levels per instrument, order-state pool.

T-0054 measures these before the bundle's numbers are fixed.

## Data Flow

```mermaid
sequenceDiagram
    participant U as User
    participant O as up command
    participant B as Bundle loader
    participant M as Market process
    participant R as Scenario runner
    participant T as Tape and report

    U->>O: up scenarios/nasdaq-mini
    O->>B: load and validate
    B-->>O: expanded scenario, deployment, market settings
    O->>O: derive market configuration
    O->>M: start from jar
    O->>M: probe ports until ready
    O->>R: run against the market
    R->>M: FIX logons, orders, subscriptions
    M-->>R: reports, market data
    R->>T: market data and fills
    T-->>U: report, every interval
    U->>O: stop signal
    O->>R: stop agents, log out
    O->>T: final report
    O->>M: terminate and wait
```

## Error Handling

| Condition | Behaviour |
|-----------|-----------|
| A bundle file is missing, stray, or invalid, or two files do not fit | Refused with every problem found. Nothing is started |
| The market's jar is not found, or `java` cannot start it | Failure naming the path. Nothing else is started |
| The market is not ready within `ready_timeout` | The market process is stopped, and the failure shows the end of its log |
| A session cannot log on | As `run` today: no agent starts. Then the market is stopped |
| The market process exits during the run | The run ends at once with a failure naming the exit code, the report so far is written, and the end of the market's log is shown |
| The market stops accepting orders but stays up (for example its trading day ends) | The agents carry on and are refused. The report shows trading stopped. See [market-requests.md](market-requests.md), M-1 |
| The report cannot be written | Logged. The run continues: a full disk must not stop a market |
| The market does not exit when asked | Terminated forcibly after a timeout, and that is logged |

## Open Questions

| Question | Who answers | Blocks |
|----------|-------------|--------|
| Can the market trade continuously without a daily schedule, or must a run end at the close? | The market project (M-1) | An open-ended NASDAQ Mini |
| How is a standalone market given an external configuration, and under which profile? | The market project (M-2) | The launcher (T-0057) |
| How many agents and instruments do one simulator process and one market sustain? | Measurement (T-0054) | NASDAQ Mini's numbers (T-0056) |
| How is a population assigned to overlapping subsets of the table? | T-0055 | NASDAQ Mini's traders |
| Tape by tapping the agents' market data, or by an observer session? | T-0058, starting with the tap | The report |
| Is Gaussian, independent volatility close enough? | The user, with the first reports (T-0059) | Nothing at first |

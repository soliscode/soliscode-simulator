# Feature 010 — Scenario bundles and orchestration: Design

**Status: Partly built.** Bundles, the instrument table, the parameter forms, and dividing instruments between agents are built (T-0055); see "What T-0055 built" below. Starting the market, the report, and NASDAQ Mini are designed. See [requirements.md](requirements.md) for the rules and [market-requests.md](market-requests.md) for the market's side.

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
| How is a population divided between overlapping subsets of the table? (2026-10-14) | `instruments_per_agent: k`: even, consecutive windows that wrap round | Deterministic, readable in the expansion, and every symbol gets the same number of traders. A seeded sample is uneven and can leave a symbol untraded; groups by column give no overlap within a population |
| How does a scenario written out in full give per-instrument values? (2026-10-14) | `{ per_instrument: { SYMBOL: value } }` on any key that takes the forms | Unambiguous beside `{ column: ... }`, and what `validate --expand` prints, so that its output loads back as the same scenario |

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

### What T-0055 built

| Piece | Where | Notes |
|-------|-------|-------|
| The table | `InstrumentTable` (package-private) | Parses CSV with quoted fields and `#` comments, checks the header, field counts, and repeated symbols. Figures stay text until a parameter reads one |
| The forms | `Forms` (package-private), used by `ScenarioLoader` | One method per kind of value: whole ticks, fractional ticks, a price, a size. Each picks the one key given, reads its number, `per_instrument`, or `column`, converts, rounds, and applies the minimum |
| The model | `Scenario`, `KindParameters` | A kind's settings now hold one record per instrument (`MarketMaker.Quoting`, `Sizing`, `Noise.Orders`, `Value.Trading`) beside the settings of the agent as a whole. `InstrumentSpec` gained `lotSize`, `PopulationSpec` gained `instrumentsPerAgent` and `instrumentsOf(index)` |
| Writing out | `ScenarioWriter` | Loading what it writes gives an equal `Scenario`, which the tests check for every test scenario |
| Bundles | `Bundle`, `BundleLoader`, `BundleException` | All of a bundle's problems in one exception, each with its file |
| The command | `SimulatorCli` | `validate <directory>`, and `--expand` |

The agents did not change: they already took settings per instrument. `ScenarioAgents` and `ScenarioFundamentals.subscribe` now take each agent's window.

**Exact decimals.** For the expansion to load back equal, a price written out must divide back into exactly the same number of ticks. The YAML reader keeps numbers with a fraction as `BigDecimal`, and a price is divided by the tick size in decimal; the writer multiplies in decimal. Dividing in binary, as the loader did before, is off in the last digit for some prices: `0.07 / 0.01` gives 7.000000000000001 and `0.29 / 0.01` gives 28.999999999999996. Prices that must be whole ticks were rounded and were not affected; a fractional figure such as a volatility could have been. No existing test scenario changed.

### Volatility

The fundamental value of an instrument follows a mean-reverting process with volatility `sigma_s` in ticks per square root of a second ([F-006](../006-fundamental-value/design.md)). A daily volatility of `v` percent on a price of `P` ticks, over a session of `T` seconds, is converted as

```
sigma_s = P × (v / 100) / sqrt(T)
```

with `T` the 23,400 seconds of a regular NASDAQ session unless the scenario says otherwise. This is exact for a process that does not revert and close for one that reverts slowly, so the bundle uses a small reversion rate. With any reversion the value stays near its mean, which for a standing market is what is wanted: a price that wanders off without limit over days would stop resembling the symbol. What the market's prices then do, as opposed to the fundamental, depends on the agents, and is what the report measures.

### The market's configuration

The orchestrator writes one file into the run directory and starts the market with it. It holds, in the market's format:

- the pass-through settings of the bundle's `market.yaml`;
- an instrument entry per scenario instrument: symbol, an id, a `tick-size` of 10000, price and quantity limits wide enough for the scenario, a lot size. The simulator sends prices in ticks on the wire, and the market's price settings are in its internal unit, the wire price × 10,000 (release 1.0.3), so 10000 is one tick. Every string is quoted (see below);
- a firm and an order-entry session per agent, and a market-data session per agent, named as the deployment names them.

The integration tests' `application-topology-a.yml` is this file written by hand for three agents and two instruments, and shows the shape. How a standalone market is given such a file, and which settings it needs, the market answered in its release 1.0.4 with a HOWTO, `docs/tech-design/reference/standalone-venue.md` in the market project ([market-requests.md](market-requests.md), M-2). It also needs `market.trading-schedule.mode: CONTINUOUS` (release 1.0.5), so that the market trades from start to stop with no daily cycle (M-1), and `market.work-dir` and `market.readiness-file` in the run directory.

### Starting and stopping

The market is started with `ProcessBuilder`: the `java` that runs the simulator, the jar, the configuration, and the ports. Its output goes to a file in the run directory. It is ready when it writes its readiness file (`market.readiness-file`, release 1.0.4), which the integration tests' fixture already waits for; a port that accepts connections is not a readiness signal, since the market binds its acceptors before its recovery is done. Its working files go under `market.work-dir` in the run directory, which is deleted before a start in case a previous market was killed. It is stopped by asking the process to terminate and waiting, then forcibly if it does not go. The orchestrator's existing shutdown hook, which today stops the run, is extended to cover the market.

### The tape and the report

Every market-data event an agent receives passes through a `MailboxSink` on its way to the kernel; `FillTally` already sits there to count fills. A **market tape** in the same position records, for each instrument, the best bid and offer and the last trade from the first agent subscribed to that instrument, and ignores the same instrument's data arriving for other agents. It needs no extra session at the market. It does depend on some agent subscribing to every instrument, which a market maker quoting every symbol does; an instrument nobody subscribes to is reported as unobserved.

The alternative is an observer with a market-data session of its own that trades nothing. It is cleaner and independent of the agents, and costs a session in the market's configuration and a non-agent client in the connector. It is the fallback if the tap proves unreliable.

From the tape the report computes the figures of R-08 over fixed intervals and over the run. Time-weighted figures use simulated time.

### NASDAQ Mini, as built (T-0056)

The bundle is in `scenarios/nasdaq-mini/`: the instrument table, a scenario that names no symbol, a deployment, and `market.yaml`. Its population, chosen by the user on 2026-10-14, is 4 market makers on every symbol and 50 value and 30 momentum traders on ten symbols each, through `instruments_per_agent`: 84 agents, eight takers on every symbol. No noise traders: a `NoiseAgent` trades one symbol, so 20 of them would favour 20 symbols. The symbols are 100 NASDAQ-100 members (GOOG left out for GOOGL), with figures from memory as of about mid-2025, marked approximate in the file; the user reviewed and approved the table on 2026-10-15. `BundlesNotNamedInCodeTest` checks that no production source or schema names the bundle or a symbol, and no test names the bundle (AC-11).

Until T-0057 the bundle runs through the T-0054 harness: `-Dscale.bundle=<directory>` takes the scenario and session names from the bundle and the market's settings from its `market.yaml`, adds the instruments, firms, and sessions, and writes per-instrument price, spread, top-of-book size, trades, volatility, and book changes to `target/scale/instruments-*.csv`, beside the table's figures (`InstrumentTape`, a stand-in for T-0058). The integration tests run against a release of the market, not its snapshot: 1.0.2 from T-0056, 1.0.10 from T-0064.

**Tuning.** A maker's fair value is the middle of the other makers' quotes, so four makers hold each other still, and only inventory skew moves the price: a maker that is long shades its quotes down, the others' fair values follow, and the price drifts for as long as makers hold inventory. With the default skew (one tick a lot, at most the half spread) the price could not move and the value traders used up their positions within a minute. Three settings were measured, with every other parameter as in the bundle:

| Skew | Spread / table, median | Volatility / table, median | |
|------|------------------------|----------------------------|---|
| 2.5% of daily volatility per $50,000 held | 2.65 | 2.39 | 660 s. The makers' quotes scattered: AAPL's skew was 8 ticks a fill against a one-tick spread |
| 0.25% per $50,000 | 1.08 | 0.95 | 180 s. But for 29 low-priced or calm symbols the skew rounded to 0 ticks a lot, and their volatility was a median 0.66 of the table's |
| 0.25% per $50,000, written as 10% per $2,000,000 | 1.14 | 1.14 | 30 minutes, the bundle's setting |

The skew is a whole number of ticks per lot, applied in proportion to the position (`position × ticks per lot / lot`), so the lot is only a unit: a large lot keeps the rounding small. At $2,000,000 the smallest is WBD's 3 ticks a lot, and none is 0.

**Expansion** (AC-05 of T-0056). `validate --expand` gives every symbol a half spread of at least one tick: 40 symbols' half spreads (half their table spread) were under a tick and were raised to one, so a single maker quotes them about twice their table spread; 52 quote one tick either side in all. Quote sizes run from 9 shares (BKNG) to 4,167 (WBD); the traders' $20,000 orders from 4 shares (BKNG) up; no size was raised to the one-lot minimum and no skew is 0.

**The 30-minute run** (2026-10-15, market 1.0.10, 1,830 s with 30 s of settling, on the machine of [Scale](#scale) at a load average of about 16). Healthy throughout: market data in every twenty-second interval (at least 149,450 events in each), every book changing (at least 430 times a symbol) and every symbol trading (at least 2,053 trades), 1,573 messages a second sent, 1,247,752 fills, no agent behind or failed, no session dropped. Against the table, over the 100 symbols:

| Figure | Min | Median | 90th percentile | Max | Band (AC-10) |
|--------|-----|--------|-----------------|-----|--------------|
| Mid's distance from table price, in days' volatility | 0.00 | | | 0.53 (AMAT) | 1 |
| Spread / table, 69 symbols whose table spread is 2 ticks or more | 0.72 | 0.93 | 1.49 | 1.72 (AVGO) | 0.5 to 2 |
| Spread in ticks, 31 symbols whose table spread is under 2 ticks | 1.52 | 2.16 | 2.87 | 4.47 (TSLA) | at most 5 |
| Volatility / table | 0.80 | 1.14 | 1.66 | 1.97 (CMCSA) | 0.5 to 2.5 |

Median spread ratio over all symbols 1.14 and median volatility ratio 1.14, both inside 0.75 to 1.5. The tightest symbols are the ones a maker cannot quote at their table spread; the calmest low-priced ones (CMCSA, INTC, EXC, KHC) are the most volatile relative to the table, as one tick of skew is a larger share of their price. The bands were proposed from this run and agreed with the user on 2026-10-15.

**A symbol called `ON` became `true`.** YAML 1.1, which the market reads its configuration with, takes a bare `ON`, `YES`, or `NO` as a boolean, so the market listed ON Semiconductor as `true` and refused every order and subscription for it. The harness quotes symbols; T-0057's derived configuration must quote every string it writes.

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

> **Correction (2026-10-14, T-0056).** The market stopped sending market data 20 to 60 seconds into a run at this scale, while trading carried on ([market-requests.md](market-requests.md), M-11). T-0054 counted market-data events over each run and did not look at when they arrived; its 84-agent scenario reproduced the stop on market 1.0.2, so the runs below called "healthy" very likely had stale books for most of their 45 seconds. The rates, refusals, and limits found still stand.
>
> **On the market's release 1.0.10 (2026-10-15, T-0064)**, which fixes the stall, the measurement was repeated with market data checked throughout: "healthy" now also requires market data in every twenty-second interval and every instrument's book to change. Each run traded for 120 seconds on 100 instruments with the limits raised as below, with traders waking twice a second, on the same machine with a load average of 15 to 18 from other work:
>
> | Agents | Makers / value / momentum / noise | Sent per second | Market data per 20 s | Fills | Healthy |
> |--------|-----------------------------------|-----------------|----------------------|-------|---------|
> | 84 | 4 / 40 / 20 / 20 | 1,299 | 145,361 to 151,321 | 75,614 | Yes |
> | 150 | 6 / 72 / 36 / 36 | 1,461 | 199,035 to 218,411 | 92,708 | Yes |
> | 200 | 8 / 96 / 48 / 48 | 1,495 | 199,942 to 231,583 | 80,037 | Yes: every subscription was served, unlike before |
>
> No agent fell behind in any of them, and nothing was refused but cancels and replaces of orders already finished. The market and the rest of the JVM used about 7 cores, the simulator's threads about 1.3. So the market-data ceiling found below (item 4) is gone: 200 agents on 100 instruments run, and where the next limit is was not looked for. Items 1 to 3 are answered by the market's releases 1.0.2 and 1.0.3; items 5 and 6 are the simulator's own and stand.

Measured by T-0054 on 2026-10-13 and 2026-10-14, with `ScaleMeasurementTest` in `simulator-integration-test`: a harness that takes the number of instruments and of each kind of agent from system properties, generates the market's instruments, firms, and sessions and the scenario, runs the agents against the market embedded as the integration tests embed it, and records rates, backlogs, drops, refusals, how many threads wait for the library lock, heap, and processor time by thread. It runs only on request. Every instrument is at $100.00 (10,000 ticks) so that one set of agent parameters suits all; the fundamental values move about 25 ticks either side, so that agents trade throughout.

Taken on an Intel i9-8950HK (6 cores, 12 threads), 32 GB, macOS 15.6, JDK 25.0.1, against the `market-app` jar installed on 2026-10-13 at 17:21. Another session's builds kept the machine's load average between 15 and 35 throughout, so absolute rates are low and vary between repeats; the comparisons between runs, and where things break, are what to rely on. Each run traded for 45 seconds. Results are in `simulator-integration-test/target/scale/results.csv` when the test is run.

**With the market's limits raised** (below), 100 instruments, makers quoting all of them, traders on 10 each, waking twice a second:

| Agents | Makers / value / momentum / noise | Sent per second | Market data events | Fills | Healthy |
|--------|-----------------------------------|-----------------|--------------------|-------|---------|
| 50 | 4 / 24 / 12 / 10 | 1,303 | 344,714 | 25,990 | Yes |
| 84 | 4 / 40 / 20 / 20 | 1,194 and 1,202 | 303,168 and 164,540 | 26,960 and 24,058 | Yes, twice |
| 100 | 4 / 48 / 24 / 24 | 1,122 and 1,372 | 38,612 and 223,575 | 21,830 and 29,074 | Yes, twice |
| 150 | 6 / 72 / 36 / 36 | 1,462 | 21,408 | 32,260 | Yes |
| 200 | 8 / 96 / 48 / 48 | 216 | 2,858 | 8,710 | **No**: 195 subscriptions never received market data |
| 200, on 2 instruments | 8 / 96 / 48 / 48 | 275 | 372,996 | 9,034 | Yes |

"Healthy" means no agent failed, no session dropped, no message failed to decode or to send, every subscription was confirmed, and no agent fell behind: in every run the largest must-deliver backlog of any agent was 0 and no best-effort event was dropped. At most five threads were ever waiting for the library lock, two on average in the busiest runs. The simulator's own threads used under 0.7 of a core between them; the market and the rest of the JVM used 3.5 to 6 cores, much of it whether or not anything was trading.

**What broke, in the order it was met:**

1. **The market's resting-order limit (from 50 instruments).** With the integration tests' market settings, from 50 instruments on most orders were refused with "Open exposure limit exceeded". The cause was `pre-trade.max-resting-orders`, 512 in those settings: raising it to 20,000 (and `matching.order-state-pool-size` with it, which must be at least as large) removed every refusal. Each maker had at most 200 orders resting, so the limit is not counted per session as the market's code comments say, and its refusal names the wrong limit. Reported to the market as M-6.
2. **The market's inbound queue (at 100 instruments).** With `transport.inbound-queue-capacity` at 128, the market logged "Matching dispatch FAILED (shard queue full)" and refused some orders with "Venue busy - request not processed (queue full)". At 8,192 it did not recur. Reported as M-6.
3. **The market's price limit is not in wire units.** An order at 10,000 ticks was refused with "Price above maximum" against `max-price: 10000000`. The harness sets `max-price` to 10^12. Reported as M-4.
4. **Market data, between 150 and 200 agents.** At 200 agents on 100 instruments (about 2,300 instrument subscriptions on 200 market-data sessions) the market logged every subscription request, three for each that went unanswered, and sent market data for almost none: 195 subscriptions were reported failed after three requests, and the agents traded little. 200 agents on 2 instruments were healthy, as were 150 agents on 100 instruments (about 1,700 subscriptions). Below that point the volume of market data delivered varied up to sixfold between repeats of the same run (38,612 and 223,575 events at 100 agents) with similar numbers of fills; the cause was not established. Reported as M-5.
5. **The simulator falls behind the clock when traders are busier.** With traders waking five times a second in place of twice, the 84-agent run took 87 wall seconds to simulate 45; with four kernel threads in place of two, 55. Sends took longer (a mean of about 0.9 ms, the slowest over 200 ms), more threads waited for the library lock, and the scheduler thread used little processor time, so it was waiting, not working. Wakeups run inline on the scheduler thread and send under the one library lock that the poll thread also holds while it delivers market data. This is the first limit on the simulator's side. Filed as T-0062.
6. **A market maker threw while requoting**, twice in about 20 runs, both at scale: a `NullPointerException` in `TradingAgent.bestWorkingPrice` and in `workingQuantityAt`, a working-order slot that was empty inside the tracker's count. The kernel counted it and the agent carried on. Filed as T-0061.

**A market maker on its own.** One maker quoting all 100 instruments against 40 value traders sent 272, 342, and 324 messages a second with its requote interval at 100 ms, 250 ms, and 1 s, and the market kept up at each. The interval is not what sets a maker's rate: a maker requotes after every market-data update for an instrument, and on a fill, as well as on its timer, so its rate follows the market's activity. Several makers quoting the same instruments react to each other's quotes. Raising the interval does not reduce the load; making the maker requote less on market data would, and is a change of behaviour for F-005 to decide if it is wanted.

**Settings.** For NASDAQ Mini's `market.yaml`: `pre-trade.max-resting-orders` and `matching.order-state-pool-size` far above the default (100,000 was used), `transport.inbound-queue-capacity` and `outbound-queue-capacity` at 8,192, the `risk` limits out of the way unless they are part of the scenario, and `max-price` on each instrument in the market's internal units. On the simulator's side nothing had to change for 84 agents waking twice a second. The kernel's thread count and lane capacities cannot be set from a scenario, a deployment, or the command line; more threads made things worse here, so NASDAQ Mini does not need them, and T-0062 records the gap.

**The ceiling, on this machine under this load:** about 150 agents on 100 instruments, set by the market's market-data delivery, with traders waking twice a second. (On market 1.0.10 that limit is gone; see the note at the head of this section.) F-010's sketch of about 85 agents sits well inside it.

The user confirmed on 2026-10-14 that NASDAQ Mini is to be built around the sketch: about 85 agents, traders waking twice a second, with T-0056 tuning the exact numbers to the first reports.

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
| How many agents and instruments do one simulator process and one market sustain? | Measured by T-0054: about 150 agents on 100 instruments, set by the market's market-data delivery (see Scale) | Answered |
| How is a population assigned to overlapping subsets of the table? | Answered by T-0055: `instruments_per_agent` (see Derivation Notes) | Answered |
| Tape by tapping the agents' market data, or by an observer session? | T-0058, starting with the tap | The report |
| Is Gaussian, independent volatility close enough? | The user, with the first reports (T-0059) | Nothing at first |

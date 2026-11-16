# Feature 010 — Scenario bundles and orchestration: Design

**Status: Partly built.** Bundles, the instrument table, the parameter forms, and dividing instruments between agents are built (T-0055); see "What T-0055 built" below. NASDAQ Mini is built (T-0056). Starting the market, `up`, and the orchestrator behind it are built (T-0057). The admin interface over the orchestrator is built (T-0065). NYSE Mini (T-0080), Treasury OTR (T-0081), and NASDAQ Regular and Full (T-0088) are built. The report (T-0058) is designed. See [requirements.md](requirements.md) for the rules and [market-requests.md](market-requests.md) for the market's side.

## Summary

A scenario becomes a directory of data, a **bundle**, that one command can start: `up <bundle>` validates it, expands it, starts the market it describes as a separate process, runs the agents, reports on each instrument, and stops everything it started. The first bundle is NASDAQ Mini, 100 symbols at realistic price levels, spreads, and volatilities on fewer than 100 agents. The second, NYSE Mini (T-0080), runs 100 NYSE-listed stocks through one NYSE trading day on the market's schedule. The third, Treasury OTR (T-0081), runs the on-the-run U.S. Treasuries on an interdealer order book through the market's Treasury week, its securities moving together along the curve, and runs accelerated. NASDAQ Regular and NASDAQ Full (T-0088) run every NASDAQ-listed stock, a regular session and the full day, with agents that act on the market's trading phases.

## Scope

In: the bundle's files and their validation; an instrument table; parameters relative to price and taken from the table; a deployment that launches the market; deriving the market's instrument and session lists; the `up` command; a per-instrument report; the NASDAQ Mini, NYSE Mini, Treasury OTR, NASDAQ Regular and NASDAQ Full bundles.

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
| Where does the orchestrator live? | In the simulator's command line | It reuses the loaders and the runner; this is where ADR-003's market launcher was meant to go. As built (T-0057), the orchestrator is `BundleRun` in `simulator-app` and the command line drives it, so that an admin interface can drive it too |
| Fat tails and volatility clustering? | Deferred at first, then (T-0073) jumps and a varying volatility in the fundamental, keeping each symbol's volatility | They could not be judged until the report existed. T-0059 measured nearly Gaussian returns and clustering gone within 30 minutes, and showed the agents add no movement of their own, so the user chose on 2026-10-22 to put both into the fundamental; a common factor and more agents were declined. See "Fat tails and clustering" |
| How is a population divided between overlapping subsets of the table? (2026-10-14) | `instruments_per_agent: k`: even, consecutive windows that wrap round | Deterministic, readable in the expansion, and every symbol gets the same number of traders. A seeded sample is uneven and can leave a symbol untraded; groups by column give no overlap within a population |
| A second market: NYSE, how much of its day? (2026-10-26, T-0080) | The market's schedule only: it runs the day, and the agents, unaware of phases, keep sending their usual orders | The user's choice over teaching the agents the phases and the auction orders, or splitting that into a task of its own. The auctions cross only what rests at each uncross, which is little (see "NYSE Mini") |
| NYSE Mini's day: real or shortened, and how lined up with real time? (2026-10-26) | A real day at normal speed, about 7 hours, the market's clock set to 09:25 New York time when it starts; the simulator stamps its orders in the market's time | The user's choice over a shortened day, or a run started at 09:25 on a real morning. It was taken on the understanding that the market would refuse orders stamped in the machine's time; release 0.1.23 turned out not to read an order's `TransactTime` (M-20), so the stamping matters only to a market that does |
| How many NYSE symbols? (2026-10-26) | 100, like NASDAQ Mini | The two bundles comparable, the load known |
| How does a scenario written out in full give per-instrument values? (2026-10-14) | `{ per_instrument: { SYMBOL: value } }` on any key that takes the forms | Unambiguous beside `{ column: ... }`, and what `validate --expand` prints, so that its output loads back as the same scenario |

Two earlier answers were superseded by the "no code per scenario" requirement: a generator writing both sides' files ahead of time became expansion at load, and the market's configuration became derived at start.

## Implementation Approach

### Where things go

| Piece | Module | Notes |
|-------|--------|-------|
| Bundle loading, the instrument table, parameter forms, expansion | `simulator-config` | Extends `ScenarioLoader` and `DeploymentLoader`. A new `Bundle` and `BundleLoader`. The expanded result is an ordinary `Scenario`, so nothing downstream changes |
| Deriving the market's configuration | `simulator-app` | One class that knows the market's configuration format, and the only one |
| Starting and stopping the market process | `simulator-app` | `MarketProcess`, in the package `app.market` with `MarketConfiguration`; a run of a bundle is `BundleRun`, in `app.orchestrator`. The architecture document placed a market launcher in `simulator-controller`; it belongs with the code that runs a scenario in one process, and the controller module must stay free of anything agents could reach. (Designed as a `MarketLink` owning a process; built as a separate class, since the link is opened after the market is ready and the run directory outlives both) |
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

### The market's configuration (built, T-0057)

`MarketConfiguration` writes it, and is the only class that knows the market's format. Two parts: the bundle's `market.yaml`, passed through but for its `left-out:` part; and what the simulator derives and owns, which `market.yaml` may not set (`instruments`, `firms`, `sessions.list`, `sessions.acceptor-comp-id`, the order-entry, market-data, and drop-copy ports, `readiness-file`, `work-dir`). Until T-0079 a third part came first, defaults of the simulator's own choosing beneath `market.yaml` (the market's feature catalog by `spring.config.import`, continuous trading, risk limits out of the way); they are in NASDAQ Mini's `market.yaml` now, and the simulator adds nothing it does not derive (R-06a). The layout in full is [api-contracts.md](../../system/api-contracts.md) 5.5. `validate --market-config` prints it. Every string is quoted: the market reads YAML 1.1, in which a bare `YES` or `NO` is a boolean, and the ON Semiconductor lesson of T-0056 applies to any symbol.

The scale harness derives its market configuration through the same class, for a bundle and for a generated run alike, so the market's format is written in one place in production and the harness; the integration tests' `application-topology-a.yml` remains as a hand-written fixture.

How a standalone market is started and configured, and which settings it needs, the market answered in its release 1.0.4 with a HOWTO, `docs/tech-design/reference/standalone-venue.md` in the market project (M-2, M-3). What T-0057 found by running the 1.0.10 jar is in [market-requests.md](market-requests.md).

### Settings for each instrument, and the clock (built, T-0080)

`market.yaml` may hold a third part, `each-instrument:`, in the market's keys for an instrument; `MarketConfiguration` merges it into every instrument it writes, after its own fields, and refuses it if it sets one of them (`id`, `symbol`, `tick`, `lowest-price`, `highest-price`, `min-qty`, `max-qty`, `lot-size`, `shard`; the three prices are decimal strings from the scenario's tick since T-0086 and release 0.1.24). The release's list of settings has `market.instruments` as one setting, which the simulator owns, so `each-instrument:` is not checked against the list; the market checks its instruments as it starts. NYSE Mini puts each instrument's daily schedule and price band there.

A `market.yaml` that moves the market's clock (`market.clock.start` or `offset`) gets `market.clock.anchor` from the simulator: the instant it writes the configuration, which is just before it starts the market. `MarketConfiguration.venueClock` gives the market's clock against the machine's from the same anchor: it reads `start` (or the anchor plus the offset) at the anchor, and runs at the clock's rate. `BundleRun` hands it to the link (`ArtioMarketLink.Address`), and the connector's sender stamps each order's `TransactTime` with the machine's time read on it (`BootstrapConfig.venueClock`, a `VenueClock`). The anchor counts as a setting the simulator writes in `MarketSettings.check`, and a `market.yaml` that sets it beside `start` or `offset` is refused; one that leaves the clock alone may set or leave out the anchor as before. `clock.rate` is the simulator's to write (T-0081): the scenario's time rate, which `WallClockPacer` paces simulated time at, so that the two run together; 1 unless the scenario is `ACCELERATED`, whose `market.yaml` must then move the clock. See "Accelerated runs". The scale harness does the same for a bundle that moves the clock. `UpCommandTest` runs a bundle with the market's clock nine hours behind; release 0.1.23 does not read an order's `TransactTime` (M-20, item 8), so that run trades with or without the offset, and the stamping is checked by `ArtioSessionSenderLockingTest`.

`by-instrument:` (T-0081) is a fourth part: settings for one instrument, by its symbol, merged into that instrument after `each-instrument:`'s, and refused for a field the simulator writes or a symbol the scenario does not list (`MarketConfiguration.scenarioRefusals`, which `validate`, `up` and the admin service call with the tick check). Treasury OTR gives each security its reference data there. Each instrument's `price-basis` is the scenario's `price_basis`, and is the simulator's.

### Accelerated runs (built, T-0081)

The user asked on 2026-10-29 that long runs be accelerated, and chose to build it in T-0081. A scenario says `time_mode: ACCELERATED` and `time_rate: r`, simulated seconds a wall-clock second:

- **The simulator's time.** `ScenarioRunner` gives `WallClockPacer` the rate: after each step it waits until the wall clock has covered the step divided by the rate, and counts how far behind it is in simulated time. Everything an agent does is on simulated time, so a wakeup rate of 2 a second becomes `2r` a wall-clock second.
- **The market's time.** `MarketConfiguration` writes `market.clock.rate: r`, so the launched market's clock, and everything it schedules on it (the sessions, the end of day, good-till-date expiry), runs as fast. Its clock starts where `market.yaml` says (`start` or `offset`), which an accelerated bundle must give, and the connector stamps orders in it (`VenueClock`).
- **What stays on the wall clock:** logons, heartbeats, logouts and reconnects; the check of order entry; the wait for final reports as the run ends; and the unreachable limit. The market's own answers take wall-clock time, so seen in simulated time they take `r` times as long: an order's acknowledgement 2 ms after it is sent arrives `2r` ms of simulated time later. That bounds the rate as much as the load does.
- **Refused:** `run`, and `up` against a market already running, since the simulator cannot set such a market's clock; `ACCELERATED` without a duration or a rate; a rate without `ACCELERATED`.
- **The run's start.** The market's clock runs from the moment the simulator writes its configuration, so by the time the agents have logged on, start-up has passed `r` times as fast: about 15 s at a rate of 10 is two and a half minutes of the market's time. A bundle sets its start that much earlier where it matters.

How fast each bundle runs is under "Treasury OTR", "Measured".

### Every setting given (built, T-0079)

R-06a, as the user asked on 2026-10-23: a bundle that launches the market gives every setting the release reads, so a release that changes a default does not change the bundle's market.

**Which settings.** T-0079 first looked for them in release 0.1.19 and found no list: no Spring configuration metadata in any jar; the release's `application.yml` holds some defaults and the code the rest; and `/actuator/configprops`, with the actuator switched on by launch flags, lists about 130 bound settings with where each value came from, but leaves out settings whose value is null and the roughly 100 keys read in code by `@Value`, `getProperty`, and `@ConditionalOnProperty`. The user decided that the market should publish the list, and it does from 0.1.22 ([M-17](market-requests.md#m-17--publish-every-venue-setting-with-its-type-default-and-description-in-each-release)): `META-INF/market-settings.json` in the venue's jar, 389 settings in 0.1.22, each with its key, type, default, where it applies, and whether it can change at runtime; the market's build fails if the code reads a key the list lacks. The simulator reads it from the jar the deployment launches (`MarketSettings` in `simulator-app`), not from a build dependency: no market artifact is on a production module's classpath (L-1).

**The check.** `MarketSettings.check` walks `market.yaml`'s `market:` mapping: a path that is a key of the list is a setting given, whatever its value (a list or a mapping included, but not null); a path that leads to keys is followed; anything else is a setting the release does not have. A key with `{n}` in it, such as `market.cluster.shard-{n}.dir`, takes any number there. Every key of the list then has to be given, written by the simulator, or covered by `left-out:`. The refusals name each key and the release's default. `MarketSettings.refusals` adds this to `MarketConfiguration.refusals` for a deployment that launches the market, and `validate`, `up`, and the service's bundle list all call it; `validate` on a good bundle says how the release's settings are covered. A bundle that connects to a market already running is not checked: the simulator does not know that market's release.

**Left out, and why.** A setting is left out, rather than set to the release's default, when setting it would say nothing true about the bundle's market:

- settings only another topology reads (`ROLE_DRIVEN`'s channels, cluster, leases, migrations; topologies B and C's codec, relay channel, and persistence paths), named by prefix;
- settings read only when a switch the bundle keeps off is on (the SBE feed, session replication, cold spares, scaled-out market-data slots, a JDBC settings source), named by prefix, except the switch itself, which is set;
- settings with no default whose absence is the behaviour wanted (no settlement files, the machine's clock, no instrument groups, no closed dates), and the ports and paths that are the deployment's or the run's to give;
- settings the release binds but reads nowhere, and gives no default (the market's T-0279 retires or implements them). Those with a default are set to it, so a release that starts reading one does not change the bundle's market unseen.

Settings read only when a feature is on that the bundle keeps off but that have defaults (rate limits, RFQ) are set to the release's defaults, so turning the feature on is the only change needed. A nested block is set in full: the market's 0.1.22 notes say that a block given in part gives its other settings 0 or null rather than their defaults (the market's T-0280), and setting all of it avoids that. One setting with no default is set because the release requires it once its block is given: `market-data.incremental.max-delta-entries`, 32, what the market uses when the block is absent.

**Established to change nothing.** NASDAQ Mini's `market.yaml` was written from the 0.1.22 list: the release's defaults, the bundle's own 13 settings as before, and the three the simulator used to supply (every implemented feature, the continuous schedule, the risk limits at 4×10^18). To check that the move changed nothing, release 0.1.22 was started twice, with the configuration the simulator wrote before T-0079 and with the one it writes now (the same instrument and ports in both, given on the command line), with `configprops` and `env` exposed. Of the catalog's keys, every one whose resolved value differed was absent before and is now the catalog's default. Of the bound properties, seven differed in value: `admin.enabled` (false before, but the admin configuration's condition matches a missing key, so it was on), `admin.command-rate-limit` and `sessions.max-auth-failures` (0 before, which the market reads as its default, 20 and 5), `market-data.pool-size` (0 before, read as 256), and `drop-copy.queue-size`, `rfq.max-dealers`, and `rfq.selection-timeout-seconds` (0 before, read only when drop copy or RFQ is on, and both are off). So the market NASDAQ Mini runs on is the same; the scripts and the dumps are in the T-0079 scratch files, not kept. A 40 s scale run of the bundle (`ScaleMeasurementTest`, the market embedded) traded 97 of the 100 symbols after 10 s of settling.

**Tests' bundles.** The integration tests' bundles that launch the market (`UpCommandTest`, `AdminUiBrowserTest`) take their `market.yaml` from the test resource `market/market.yaml`, every setting of the build's release with the release's defaults, but for the continuous schedule, every feature, and the risk limits. Moving the build to a new release fails those tests, and `BundleReleasesTest`, with the settings new and gone, until the file and the bundles move with it.

### Starting and stopping (built, T-0057)

`MarketProcess` starts the market with `ProcessBuilder`: this JVM's own `java` (`java.home`), the JVM flags the market's HOWTO lists, `-Xmx` from the deployment, the jar, and `--spring.config.additional-location=file:<run dir>/market.yml`, in the run directory, with its output to `market.log` and its process id to `market.pid`. **Ports (T-0074).** The market chooses its own: `market.yml` gives order entry and market data as the deployment fixes them, or 0, and drop copy and the HTTP server always as 0. The market binds a free port for each 0 and writes the ports it bound in its readiness file (`order-entry-port`, `market-data-port`, and, where it has them, `drop-copy-port` and `http-port`), which is read by key, since later releases may add lines; the run connects to those. A readiness file that does not give order entry or market data, or gives 0 or something not a port, fails the run, naming the file and the key: a market before 0.1.18 reports a port it was given as 0 as 0 and binds its default (M-12). Nothing in the simulator chooses a port any more. Until T-0070 the simulator chose them as the operating system's choice for `ServerSocket(0)`, released them, and passed them in; under load another process took one about once in twenty starts, between the choice and the market's bind, and the market then failed to start ("Port … was already in use"), or, with the port held on `127.0.0.1` by a socket that was not listening, bound every address beside it, reported itself ready, and refused connections to `127.0.0.1`. T-0070 narrowed that to a process naming the port itself, by choosing from 20000 to 32767, below the ranges macOS and Linux hand out, each checked by a bind without `SO_REUSEADDR`. With port 0 the market binds a port the operating system has checked is free on every address, and there is no moment in between: the race is gone, with the code that narrowed it.

It is ready when it writes `venue/market.ready` with `ready=true`, polled every 100 ms; the ports are read from the same file. A market that exits first, is not ready within `ready_timeout`, or is abandoned by a stop request meanwhile, is stopped and fails the run. During the run a market that exits stops the run and fails it. So does one that stops answering without exiting (T-0071): once no agent has held its sessions for longer than `market.unreachable_limit` (default 60 s; F-008 R-14), the run stops in order, fails with the end of the market's log, and stops the market, killing it after `stop_timeout` if it does not exit. In T-0059 a market out of heap stayed alive and answered nothing for an hour, while every agent retried its logon, before the run was stopped by hand. `UpCommandTest` sends a launched market `SIGSTOP`: with the agents proposing a 2 s heartbeat their sessions timed out about 4 s later, and with a 5 s limit the run failed about 6 s after that. At the end it is sent `SIGTERM` (`Process.destroy`), which it answers by logging its sessions out and exiting with status 143, within a second when idle; after `stop_timeout` it is killed. Its working files are under `venue/work` (`market.work-dir`), which it removes when it stops; a market killed from outside cannot, so `venue/` is deleted before every start.

The `up` command's shutdown hook, which stops `run` in order on `SIGINT` or `SIGTERM`, stops `up` the same way, and so the market. Tested by hand with `SIGTERM` to the simulator's JVM during an 84-agent NASDAQ Mini run: the run was stopped 94.6 s in, the summary printed, the market stopped with status 143, and the JVM was gone 3 s after the signal. A simulator killed outright leaves its market running (M-13).

### The orchestrator (built, T-0057)

`BundleRun` is one run of a bundle, from nothing to nothing. It is written to be driven by more than one client: the `up` command today, and the admin interface below later.

- **A lifecycle.** `RunState`: `CREATED`, `STARTING_MARKET` (skipped for `connect_to`), `CONNECTING`, `RUNNING`, `STOPPING`, then `FINISHED` or `FAILED`. `ScenarioRunner` reports `running` and `stopping` through an `Observer`, so a run's state follows what the scenario runner is doing.
- **Status as a flat record.** `RunStatus` holds the run's id, bundle, scenario, state and since when, run directory, whether it launched the market, the market's process id and ports, the number of agents, and the failure: plain values, keyed by `runId`. `status()` returns the latest from any thread; listeners are told of every change.
- **A stop command.** `stop()` may be called from any thread and returns at once; the run then winds down in order. The CLI's signal handler and a future HTTP command both come to this.
- **A result.** `run()` blocks until everything the run started has stopped, and returns the final status, the summary, and, when the market caused a failure, the end of its log.
- **A directory.** `<runs>/<scenario id>-<yyyyMMdd-HHmmss>`, which also names the run.

### The admin interface (built, T-0065)

An admin interface over the orchestrator, built with the webui framework the market's admin interface uses (a separate project, at `../webui` on this machine; the market's interface is `../market/admin-ui`). Since T-0068 it is built and tested against one release of the framework, `webui.version` in the root POM (0.1.2 since T-0134), never against a checkout: the jars come from the framework's local release repository, the monolith is that release's executable jar, and the shell is built from the release's tag. [build-and-test.md](../../reference/build-and-test.md#the-webui-framework) gives the settings profile, the commands, and how to move to a new release. Decided with the user on 2026-10-15: the orchestrator came first, and its design allowed the interface; the framework is domain-agnostic, so everything about the simulator lives in this project, and changes and fixes to the framework are proposed to it: in [webui-requests.md](webui-requests.md) until 2026-10-31 (W-1 to W-6, kept there as the record), and since then, as decided with the user that day, as issues in its GitLab project, [soliscode/soliscode-webui](https://gitlab.com/soliscode/soliscode-webui/-/issues).

**What the framework expects** (read on 2026-10-15, at its milestone M5). A separate process, the framework's monolith (Spring Boot 4.1, Java 25), serves the interface over its WebSocket protocol to a browser shell served apart from it (the framework's `client/apps/demo`), and loads **plugin jars** for the domain: a data-source plugin (`DataSourcePlugin`) that answers subscriptions or snapshots with rows, and an action plugin (`ActionPlugin`) that carries out commands, from forms the framework generates from a JSON application definition. Rows are keyed and flat. A pull table is read every `refreshMs`. The market follows the framework's rule that the interface never shares the venue's JVM, and so does the simulator.

```mermaid
flowchart LR
    ui["Browser shell"] --> mono["webui monolith"]
    mono --> ds["soliscode.agent-simulator, tables"]
    mono --> act["soliscode.agent-simulator-admin, commands"]
    ds -->|"HTTP GET"| orch["Orchestrator service, simulator serve"]
    act -->|"HTTP POST"| orch
    orch --> run1["BundleRun"]
    run1 --> mp["Market process"]
    run1 -->|"FIX"| mp
```

Agreed with the user on 2026-10-15, before it was built: the HTTP API, the tables, and the commands as below; the service on **Spring Boot web** (the user's choice over the JDK's own server); **one active run** at a time; and **bundles only from one directory, by name**, so that nothing a browser sends reaches the file system as a path.

**The orchestrator service** (`simulator serve [--port 8095] [--bundles scenarios] [--runs runs] [--step-ms 50]`, in `simulator-app`'s package `app.service`). The simulator's first Spring application, `OrchestratorApplication`, listening on 127.0.0.1 only. `RunService` does the work: lists and checks the bundles in its directory, starts a `BundleRun` on a thread of its own (refusing a second while one is active, `RUN_ACTIVE`, and an invalid bundle, `BUNDLE_INVALID`), keeps every run for the service's life, stops runs, and reads a run's agents (`BundleRun.agents()`, which `ScenarioRunner`'s `Observer.started` now feeds) and the end of its market's log. Closing the service stops every run and the markets they started. `OrchestratorController` is the HTTP API ([api-contracts.md](../../system/api-contracts.md) 6.7); a refusal is `{code, message}` with 400, 404, or 409.

**The plugins** (module `simulator-admin-ui`, a shaded `-plugin` jar). They depend on no simulator module and reach the service over HTTP only; Jackson travels inside the jar, and the SPI does not.

| Plugin | Id | Serves |
|--------|----|--------|
| `SimulatorDataSourcePlugin` | `soliscode.agent-simulator` | Pull tables: `bundles` (key `name`), `runs` (`runId`, a `RunStatus` each), `agents` (`runId`, `agentId`), `market-log` (`runId`, `line`, the last 100 lines). A failed run raises an error notification, once |
| `SimulatorCommandPlugin` | `soliscode.agent-simulator-admin` | `sim.bundle.validate` (problems as field errors), `sim.run.start` (returns the run id), `sim.run.stop`; a form is offered the valid bundles' names |

The ids avoid `soliscode.simulator` and `soliscode.market-simulator`, which the framework's own demo data generator and test definitions use. A table maps to its data by id, or a `table.<id>` config entry, as in the market's plugins, since the monolith does not pass `sourceOptions` to a plugin.

**The application definition** (`simulator-admin-ui/webui/simulator-admin.json`): four panels, each opened from the shell's catalog. **Bundles** (row actions Start run and Validate); **Runs** (row action Stop run; selecting a run emits its id on the `org.soliscode.simulator.run` context); **Agents** and **Market Log**, each narrowed to the selected run by a `filter` link on that context. Separate panels by the user's choice after looking at the first version, which had the four tables in one panel. The data sources take the service's address from `${SIMULATOR_SERVICE_URL}`.

**What the framework made us work around**, written up in [webui-requests.md](webui-requests.md) and filed in the framework's project: a command cannot refresh a table at once (W-1, [#316](https://gitlab.com/soliscode/soliscode-webui/-/work_items/316)), so the run tables poll every second; a table view cannot be scoped by a selection (W-2, [#317](https://gitlab.com/soliscode/soliscode-webui/-/work_items/317)), so the per-run tables serve every run's rows and the view filters them; and the stock REST plugin could not have served any of it (W-3, [#318](https://gitlab.com/soliscode/soliscode-webui/-/work_items/318)).

**Tested.** `RunService` and the HTTP API through a real server (`OrchestratorServiceTest`); `serve` (`SimulatorCliTest`); each plugin against a stub service (`SimulatorDataSourcePluginTest`, `SimulatorCommandPluginTest`); the framework's conformance kit against the data-source plugin, with a scope and two refusals that must read alike (6 of its 17 cases run; the rest need push); the definition through the framework's own validator (`AppDefinitionTest`); and the built jar through the host's real plugin discovery (`PluginJarIT`).

**Running it.** Three processes, after `mvn install` here (which copies the release's monolith to `simulator-integration-test/target/webui/`) and the release's shell built as build-and-test.md says:

```bash
# 1. The orchestrator service (with the Artio flags of F-008 in MAVEN_OPTS)
mvn -q -pl simulator-cli exec:java -Dexec.mainClass=com.soliscode.simulator.cli.SimulatorCli \
    -Dexec.args="serve --port 8095 --bundles $PWD/scenarios"

# 2. The webui monolith, with the plugin jar and the definition
mkdir -p /tmp/simulator-webui-plugins
cp simulator-admin-ui/target/simulator-admin-ui-0.1.0-SNAPSHOT-plugin.jar /tmp/simulator-webui-plugins/
SIMULATOR_SERVICE_URL=http://127.0.0.1:8095 WEBUI_PLUGINS_DIR=/tmp/simulator-webui-plugins \
    java -jar simulator-integration-test/target/webui/webui-monolith-app-0.1.2.jar \
    --spring.profiles.active=dev --server.port=8090 \
    --webui.metadata.bundled=file:$PWD/simulator-admin-ui/webui/simulator-admin.json

# 3. The release's browser shell, built for the monolith's port in the release's source
cd ~/.soliscode/webui-src/0.1.2/client/apps/demo && VITE_SWP_URL=ws://localhost:8090/swp pnpm preview
# then open http://localhost:4174/shell.html and add the Bundles, Runs, Agents, and Market Log panels
```

The monolith, the SPI the plugins were built against, and the shell must come from matching builds of the framework ([webui-requests.md](webui-requests.md), W-4, [#319](https://gitlab.com/soliscode/soliscode-webui/-/work_items/319), and W-5); taking all three from one release makes them match.

**Run end to end** (2026-10-15). `serve` over `scenarios/` and the monolith (`webui-monolith-app`, dev profile, port 8090) with the plugin jar and the definition: the monolith discovered both plugins. Through the service's API a NASDAQ Mini run was started (a second start was refused, `RUN_ACTIVE`), reached `RUNNING` with 84 agents in about 25 s, served its agents with fills climbing (24,014 after 20 s) and its market's log, and was stopped: `FINISHED` 2 s later, every agent `STOPPED`, the market's process gone. The browser shell then came up once rebuilt for the monolith's build ([webui-requests.md](webui-requests.md), W-4, [#319](https://gitlab.com/soliscode/soliscode-webui/-/work_items/319)), and the user checked the panels in Chrome against a NASDAQ Mini run; at the user's request the four tables then became four panels. `AdminUiBrowserTest` (in `simulator-integration-test`, run in every `verify` by the user's decision) now drives the same steps in headless Chrome: it starts the service, the monolith with this build's plugin jar and definition, and the shell, opens the four panels, starts a run of a small launching bundle from its row, sees it reach `RUNNING`, selects it and sees its agents' fills climb and its market log, and stops it from its row.

### The tape and the report (built, T-0058)

**The tape** (`MarketTape`, in `simulator-report`) is a `MailboxSink` in front of `FillTally`, so it sees every event a connector or the fundamental engine delivers, before any agent does, and needs no session of its own at the market.

- **The book.** It keeps each instrument's best bid and offer and their sizes, and changes them only when they change: an update that several agents receive counts once. Between changes it accrues, in simulated time (each event's delivery time), the spread in ticks and in basis points of the mid and the mean of the two top sizes, while the book has both sides, and how long it had both sides.
- **Trades.** Every trade is between two agents, each told of its own side; the tape counts the buyer's fill only, so a trade counts once, with its quantity and price.
- **Volatility.** The mid is sampled at every multiple of the return interval (default 30 s) from the run's start, as it stood then, and the log returns between consecutive samples are accumulated. The daily figure scales their standard deviation by the session length (default 6 h 30 m, as `daily_volatility_pct` assumes) over the return interval.
- **Unobserved.** An instrument no event has mentioned is reported as unobserved: nobody subscribed to it.
- **Cost.** One map lookup and arithmetic on arrays per event, under one lock that only a report contends; measured at under 0.1 bytes allocated per event over a million events (`MarketTapeTest`). The integration tests, every run of which now writes a report, took no longer with it (2026-10-16, before and after, seconds per class): `ScenarioRunSmokeTest` 37.9 and 37.2, `UpCommandTest` 62.0 and 57.7, `TwoInstrumentSmokeTest` 35.0 and 31.4, `TopologyAEmbeddedMarketSmokeTest` 23.9 and 18.7, `AdminUiBrowserTest` 36.4 and 39.7; the tests are paced to the wall clock and vary by a few seconds from run to run.

**The report** (`ReportWriter`) goes to the run's directory: `report.csv`, one row per instrument over the whole run, beside the instrument table's `price`, `spread_bps`, and `daily_volatility_pct` where it has them; `report-intervals.csv`, one row per instrument per interval, appended; and `report.txt`, a short summary. It is written every `--report-every` of simulated time (default 5 minutes), whether or not the run has a duration, and once more at the end, after the sessions are logged out, so that it counts every fill the run's summary does. A run refused before its agents start writes none. A failure to write is logged and the run goes on. `run` writes it to `runs/<scenario>-<time>/` (`--runs`), made only when the report is first written, and prints nothing more; `up` and the orchestrator service write it to the run's directory.

**Tap or observer** (decided 2026-10-16 from evidence): **the tap**, with no observer session. NASDAQ Mini run by `up` for 360 s on market 1.0.10, reporting every 2 minutes: every one of the 100 instruments was observed (the makers subscribe to all of them), and each book had both sides for at least 99.9% of the run; 303,944 trades. Against the table, the median spread ratio was 0.96 and the median volatility ratio 1.15, beside 0.93 and 1.14 from T-0056's 30-minute measurement with the scale harness's independent `InstrumentTape`, which samples the same books once a second. Trades and volume agree exactly with the integration tests' fill ledger (`MarketReportSmokeTest`) and with the run's own fill counts (`ScenarioRunSmokeTest`). An observer would cost a session in the market's configuration and a client that is not an agent, for an instrument nobody trades, which the report already names as unobserved. If a bundle ever leaves an instrument without a subscriber, an observer is the change to make.

The same run found that WBD's mid did not move in six minutes (12 trades at $11.99 against quotes of about 4,000 shares), so its volatility read 0: a fact about NASDAQ Mini's tuning that the report shows as it is. A first attempt at the run, without `caffeinate`, lost its FIX runtime when the machine slept and then never exited: T-0066. The final report is now written after the sessions log out and before the FIX runtime closes, so it does not depend on the close.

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

### Running for hours (T-0059, T-0072)

NASDAQ Mini is continuous and has no end of day, so a run lasts as long as it is left. On the market's release 0.1.13 it could not last an hour: the venue kept every order's context, its old generation grew about 30 MB a minute, and its 2 GB heap ran out after 55 minutes ([M-14](market-requests.md#m-14--the-session-layer-keeps-every-orders-context-a-continuous-market-runs-out-of-memory)). 0.1.17 bounds that memory, and the simulator builds and launches 0.1.19 since T-0072.

**Measured** (2026-10-22, T-0072, release 0.1.19): `up` on `scenarios/nasdaq-mini` itself, 5,702 s, stopped by `SIGTERM`, exit 0, at a load average of 9 rising to 84 from other work. 3,545,297 trades, about 620 a second; the report's 30 s volatility a median 1.24 of the table's. The launched market's old generation (`jstat -gc` every 2.5 minutes) rose to about 380 MB in the first 13 minutes, as the retention windows and the bust window filled, then stayed between 370 and 405 MB for the next 80 minutes, with no trend. T-0059's two 3-hour runs on 0.1.17 (from a copy of the bundle naming that release) levelled off at about 400 MB the same way. The market's notes say a venue that never runs end of day without persistence keeps 64 bytes of settlement record a fill, which over this run's fills would be some hundreds of megabytes; no such growth shows in the old generation, and why was not looked into. A run of days, not hours, has not been tried. The market's log held no warning but the bust window filling once, the usual "too late" cancel refusals, and four unknown-order answers ([M-15](market-requests.md#m-15--unknown-order-for-an-order-placed-seconds-earlier)). Run directory, heap samples, and scripts are in `runs/t0072/` (git-ignored).

### Fat tails and clustering (T-0073)

T-0059 found NASDAQ Mini's returns nearly Gaussian and their clustering short, and found that the agents add no movement of their own. So T-0073 put both into the fundamental (F-006 R-09 to R-11): about two Laplace-sized jumps an hour, carrying a quarter of each symbol's variance, and a log-normal volatility with a half life of two hours and a volatility of volatility of 0.45. The bundle's comments give the reasons. The table's volatility is still each symbol's average.

What the fundamental alone gives, from a simulation of 300,000 minutes with these values:
- **Long run:** the excess kurtosis of 1-minute returns is 12.8. The autocorrelation of absolute 1-minute returns is 0.16 at 1 minute, 0.15 at 10, 0.14 at 30, 0.11 at 60, 0.08 at 120 and 0.04 at 240.
- **In a 3-hour window,** the way T-0059's analysis measures each symbol:
  - the median kurtosis is 3.7 (p10 0.3, p90 25.7);
  - the autocorrelation is only 0.04 at 1 minute, 0.03 at 10, and 0 at 30. A window that short holds little more than one level of volatility, and measuring around each window's own mean removes that level.

**Measured** on 2026-10-26, release 0.1.23. The run was `up` on `scenarios/nasdaq-mini`, 11,392 s, reported every minute, stopped by `SIGTERM` with exit 0, at a load average of 9 to 18. It was analysed with T-0059's script: 183 one-minute returns a symbol after 5 minutes of warm-up. T-0059's runs s1 and s2 used release 0.1.17 and a constant volatility.

| Measure (1-minute returns; last trade / VWAP) | T-0059 s1 | T-0059 s2 | T-0073 | Fundamental alone, 3 h | Real large U.S. stocks |
|---|---|---|---|---|---|
| Excess kurtosis, median over symbols | 1.43 / 1.83 | 0.52 / 0.87 | 1.25 / **3.54** | 3.7 | about 5 to 20 |
| Excess kurtosis, p90 | 10.5 / 12.3 | 4.3 / 4.2 | 9.4 / 25.0 | 25.7 | |
| Excess kurtosis, pooled | 4.06 / 4.32 | 3.75 / 3.02 | 3.35 / **8.85** | | |
| ACF of \|r\|, lag 1 min | 0.32 / 0.28 | 0.16 / 0.11 | 0.08 / 0.09 | 0.04 | 0.1 to 0.3 |
| ACF of \|r\|, lag 10 min | 0.13 / 0.14 | 0.07 / 0.06 | 0.02 / 0.03 | 0.03 | |
| ACF of \|r\|, lag 30 min | 0.01 / 0.02 | 0.02 / 0.02 | 0.01 / 0.02 | 0.01 | decays over hours |
| Volatility / table, 30 s returns (report), median | 1.34 | 1.30 | 1.48 | 1 | |
| Volatility / table, 1-min VWAP returns, median | 0.77 | 0.95 | 0.91 | 1 | |

**Tails reached the market's prices.** On VWAP returns the median kurtosis went from 0.87 and 1.83 in T-0059's runs to 3.54, which is what the fundamental gives in a window this long, and the pooled figure doubled. Last-trade returns show less, as the bounce between bid and offer adds Gaussian noise to each minute.

**Clustering cannot be judged from a 3-hour run.** The autocorrelation at 1 to 10 minutes fell from T-0059's levels to about what the fundamental alone gives in such a window. T-0059's short clustering came from the market itself, from bursts on thinly traded symbols, and is weaker in this run. Neither a 3-hour run nor this measure can show a volatility that changes over hours:
- Measured on 5-minute returns, no run, T-0059's or this one, shows autocorrelation beyond 10 minutes.
- Each symbol's volatility in the first half of a run, against the table, correlates with the second half by 0.47 in this run. The fundamental alone gives 0.51, but T-0059's constant-volatility runs give 0.35 and 0.49 as well, because some symbols are persistently busier than the table says.

The clustering is checked where it can be seen: `FundamentalProcessTest` checks the fundamental's autocorrelation of absolute increments against its closed form at lags of 0.1 to 20 half lives. Measuring it in the market's prices needs runs of a day or more.

**Volatility still matches the table.** The medians, 1.48 from the report's 30 s returns and 0.91 from 1-minute VWAP returns, are within T-0059's range (1.30 to 1.34, and 0.77 to 0.95).

Correlation between symbols is still zero, as T-0073 does not address it. Run directory and scripts are in `runs/t0073/`, which is git-ignored.

### NYSE Mini (T-0080)

The second bundle, `scenarios/nyse-mini/`, asked for by the user on 2026-10-23: 100 NYSE-listed stocks through one NYSE trading day. NASDAQ Mini is the pattern, and the agents are its agents; what differs is the day, which the market runs from its schedule, and one designated maker per symbol.

**What NYSE needs, against what the market and the agents can do** (release 0.1.23, read from its source and settings list and checked by running the bundle):

| NYSE | The market | In NYSE Mini |
|------|------------|--------------|
| Orders gather before the open, from 09:25 or earlier | A daily schedule in a time zone (`trading-schedule.mode: DAILY`, `timezone: America/New_York`); an instrument is in `PRE_OPEN`, taking limit orders without matching, from the end of the previous day. But the market-wide state that refuses every order as "Market not open for trading" opens only at start-up, if told to (M-20, item 6) | **Modelled.** The market's clock starts at 09:25 New York time; on starting, it runs the previous day's end of day, which puts every instrument in `PRE_OPEN`, and `publish-market-open-on-start` opens it to orders |
| Opening auction at 09:30 | An uncross at `opening-uncross-time`, at the price that crosses the most volume (its feature 016); only when the uncross comes at or before `open-time` | **Modelled.** Uncross at 09:30:00, continuous trading from 09:30:01 |
| Continuous trading to 16:00, closing orders gathering meanwhile | Continuous matching ends at `pre-close-time`, when the closing call starts | **Approximated.** The closing call starts at 15:59: continuous trading ends a minute early (M-20, item 1) |
| Closing auction at 16:00 | An uncross at `closing-uncross-time`; the instrument is then `CLOSED` | **Modelled.** At 16:00:00 |
| Market-, limit-on-open and -on-close orders, imbalance and indicative-price messages | The orders, yes (its feature 035); the messages, no (M-20, item 5) | **Left out.** No agent sends auction orders, by the user's decision; the auctions cross only the limit orders resting in the book |
| One designated market maker per stock, with obligations and parity | No roles (M-20, item 4) | **Approximated.** Ten makers on ten symbols each, the windows not overlapping, quoting the table's spread at twice the other makers' size and inventory limit; three more makers on every symbol |
| Round lots of 100, odd lots accepted | A lot size that refuses other quantities (M-20, item 3) | **Approximated.** A lot of one share; agents size orders in dollars |
| Tick of $0.01, $0.0001 under $1 | One tick per instrument (M-20, item 7) | **Modelled** for these stocks: all are above $1 |
| Limit-up/limit-down: 5% bands around a five-minute average for large stocks, a limit state, a five-minute pause | A fixed band around the last trade that refuses orders outside it; no pause (M-20, item 2) | **Approximated.** A 5% band around the last trade |
| A trading day on a real date | A venue clock that can start at any instant (`market.clock.start`) | **Modelled.** 2026-10-27, a Tuesday, from 09:25 New York time, whatever the machine's time; the scenario lasts 6h40m, to about 16:05:30, before the end of day at 16:30 |

**The agents through the day.** They know nothing of the phases. In the pre-open and the closing call the market takes limit orders and refuses the takers' immediate-or-cancel orders, so the makers' quotes gather and nothing else does; at each uncross only where the makers' quotes cross each other trades. After the close the market refuses every new order and every cancel ("Instrument not available for trading: CLOSED"); the makers keep requoting, so its log gains about 770 such lines a second until the scenario ends. In a trial of the opening (2026-10-26, reported every second), nothing traded before 09:30:00, and the second holding the uncross had 36 trades over 100 symbols, against about 700 a second once continuous trading began. In a trial of the close, the closing auction crossed 2 trades over 100 symbols.

**Measured, the morning** (2026-10-26, release 0.1.23). `up` on `scenarios/nyse-mini` itself, reported every minute, stopped by `SIGTERM` with exit 0 after 6,064 s, to about 11:07 New York time, at a load average of 2 rising to 28 from other work. The laptop had to be powered down, so the user chose on 2026-10-27 to stop it there and run the full day later as its own task (T-0085). Nothing traded in the first four minutes, the pre-open; from the uncross on, about 930 trades a second, 5,984,263 in all, every symbol trading. Against the table: last price a median 0.32% from the table's price (at most 2.09%), spread a median 1.50 times the table's (0.75 to 1.68), volatility over 30 s returns a median 1.03 times (0.43 to 2.85). The market refused 231,191 orders as not taken in `PRE_OPEN` and 226 in the opening auction, all takers' immediate-or-cancel orders, and none for the price band; it refused about 160 cancels a second of orders already finished, as in NASDAQ Mini (M-19). The run directory and scripts are in `runs/t0080/` (git-ignored). The full day, through the closing auction, is T-0085's.

**Both bundles on release 0.1.24, with prices as decimals on the wire** (2026-10-29, T-0086). `up`, about 11 minutes each, reported every minute, exit 0, `runs/t0086/`.
- **NASDAQ Mini:** 614 s at a load average of 24 to 89 from other work. 319,278 trades, and every symbol traded. Against the table, medians: spread 1.03 times, volatility 1.61 times, last price 0.16% off.
- **NYSE Mini:** 644 s from 09:25 New York time, at a load average of 3 to 24. Nothing traded in the four minutes of pre-open, then 281,627 trades, and every symbol traded. Medians: spread 1.70 times, volatility 0.84 times, last price 0.12% off.

Neither run had a price come back off its tick, an inbound message that failed to decode, or a warning from the simulator. The cancels the market refused as too late, 5,228 and 7,154 across the two runs, were all of orders already finished. The run's end found every final report it waited for, so M-19 is gone.

**The symbols.** The largest NYSE-listed companies, with figures from memory as of about mid-2025, marked approximate in the file. Seven of the largest are left out because their tickers are words in the simulator's code (V, BA, LOW, CB, CL, GD, AMT), which `BundlesNotNamedInCodeTest` would refuse, and Berkshire Hathaway for its dotted ticker; the next largest take their places.

### Treasury OTR (T-0081)

The third bundle, `scenarios/treasury-otr/`, asked for by the user on 2026-10-23: the on-the-run U.S. Treasuries on a general interdealer order book, not a particular venue. It needed three things of the simulator, each built here or just before: prices on FIX as the venues send them (T-0086), notional in face value (`price_basis`), and moves correlated along the curve (common factors, F-006 R-12). It needed of the market exact prices to 1/256, notional by price basis, and the Treasury week, which release 0.1.24 brought (the market's T-0288 to T-0291 and T-0294, asked for by the user from the simulator's survey of 2026-10-27).

**What the Treasury market needs, against what the market and the agents can do** (release 0.1.24; unchanged in 0.1.25 but for RFQ, which T-0087 builds in the simulator and #116 puts in an off-the-run bundle):

| Treasury market | The market | In Treasury OTR |
|-----------------|------------|------------------|
| Prices in 32nds and fractions of a 32nd, sent on FIX as decimal percent of par | Prices held to 9 decimals, refused if finer (its T-0288, T-0290) | **Modelled.** A tick of 1/256 of a point, 0.00390625; the simulator sends `ticks × tick` exactly (F-003 R-21) |
| Ticks by tenor: an eighth of a 32nd on the 2- and 3-year, a quarter on the 5- to 10-year, a half on the 20- and 30-year | One tick per instrument, any decimal | **Approximated.** 1/256 for all: the finest. Dealers quote the table's spread, which for the long end comes to the venues' tick; a taker can still improve on it by a 256th, which a venue's coarser tick would not allow |
| Quantity in face value, $1 million lots; notional is face × price / 100 | `price-basis: PERCENT_OF_PAR` counts notional so (its T-0289) | **Modelled.** `lot_size: 1000000`, `price_basis: PERCENT_OF_PAR`; the simulator sizes notional parameters the same way |
| Sessions from 18:30 New York time the evening before to 17:30, no auctions, the trading date rolling at the break, weekends closed, T+1 | The Treasury week (its T-0291): `opens-previous-day`, `auctions: NONE`, `break-state`, a weekday calendar, `settlement-lag-days` | **Modelled.** The run is midweek, so the weekend is not met |
| The end of day at the close: day orders cancelled, order-entry sequence numbers reset | The end of day at the close; a Logon with `ResetSeqNumFlag=Y` to each logged-on session | **Modelled.** The connector answers the reset and stays `READY` (F-003 R-20) |
| Moves correlated along the curve | Nothing: the market prices nothing itself | **Modelled** in the fundamental value: level and slope factors, each security loading by its duration (F-006 R-12) |
| Dealers as the main liquidity | No roles | **Approximated.** Five makers on every security, $25 million a side at the table's spread |
| Reference data: CUSIP, coupon, maturity, issue date | Its feature 041: a reference block, SecurityList and SecurityDefinition | **Modelled** without CUSIPs, which the table does not know; the agents do not ask for it |
| Workup after a trade | None (its T-0293) | **Left out** |
| Roll and switch (spread) trades | None (its T-0031) | **Left out** |
| Dealer-to-client RFQ | Built in release 0.1.25 (its T-0300 to T-0305); two parts outside FIX 4.4 (soliscode/soliscode-market#351), and no dealer invited to an instrument without a dealer list (soliscode/soliscode-market#352), both fixed in 0.1.27 | **Left out** of this on-the-run bundle, whose venues are order books; the simulator's RFQ connector and agents are T-0087, an off-the-run bundle on them #116 |
| A `PriceType` (423) of 1 on orders, as FIX's fixed-income practice sends | Not read; the price basis is the instrument's | **Left out**: the interdealer venues imply it by the instrument, as here |

**The agents through the day.** They know nothing of the sessions. At the 17:30 close the market cancels every day order, moves each security to `CLOSED` and runs the end of day; the security stays `CLOSED` through the break (`break-state: CLOSED`), refusing every order, until it goes to `CONTINUOUS` at the 18:30 open. The dealers then quote again from the last trade, and the value traders pull the prices back to value.

**Why the book is closed in the break.** The first full run (2026-10-29, at 5 times, `runs/t0081/day5`) had `break-state: PRE_OPEN`, the market's default, in which it takes limit orders to rest and refuses immediate-or-cancel ones. Through the hour the dealers' quotes rested and moved, and nothing else did: a dealer takes as fair value the middle of the other dealers' quotes, shaded by its own inventory (T-0056), so with no taker to trade against them their quotes walked together, unseen, since nothing traded. At the 18:30 open every security but the 2-year traded at once where the book had got to: the 3-year at 114, the 5-year at 50, the 10-year at 19.6, the 30-year at 4.5, from about 99. Real dealers anchor to value and to the futures, which these do not; in continuous trading the value traders hold them, and in the break nothing could. A venue that takes orders in its break needs dealers that see the sessions; until the agents do (out of scope, as for NYSE Mini), the bundle refuses orders through the break, which a venue in its maintenance window does.

**Trials** (2026-10-29, on the wall clock, 5 minutes each, `runs/t0081/`):
- **Across the close**, from 17:28: trading stopped at 17:30 with each security `CLOSED`, the end of day for 2026-10-28 ran ("Day orders cancelled, daily volumes reset"), and each went to `PRE_OPEN`. The market reset all 26 order-entry sessions' numbers with a Logon carrying `ResetSeqNumFlag=Y`; the connector answered each, and no session dropped or warned. In the break the market refused 48,001 immediate-or-cancel orders as not taken in `PRE_OPEN`, and 199 cancels as the instrument was `CLOSED`.
- **Across the open**, from 18:28: every security `PRE_OPEN` until 18:30, then `CONTINUOUS`, every one trading. The run's end waited for the final reports of 10 orders that did not come within 2 s, at a load average of 43 to 56; not seen at the close or since.

**Measured** (2026-10-29, release 0.1.24, `up` on `scenarios/treasury-otr` at a time rate of 5, `runs/t0081/otr5`): 8,100 s of simulated time, 16:31 to 18:46 New York time, in 1,620 s, exit 0, at a load average of 5 rising to 169 from other work, at which the run fell 1 to 3 s of simulated time behind its pace several times.
- **The day:** about 4,000 trades a simulated minute until the 17:30 close, none through the closed break, and trading again from the 18:30 open, every security at once; 357,809 trades and $2.9 trillion of face value in all, every security trading. The end of day reset the sessions' numbers and the connector stayed `READY`; nothing failed to decode, no price came back off the tick, and every final report came.
- **Against the table:** last price a median 0.08% from the table's (at most 0.21%); spread a median 1.01 times the table's (0.73 to 1.70); volatility over 30-second mid returns a median 2.12 times (1.40 to 3.06).
- **The volatility's excess is the tick's.** By security it falls with the security's own volatility: 3.06 times on the 2-year, 2.42 on the 3-year, 2.1 on the 5- and 7-year, 1.64 on the 10-year, 1.4 to 1.75 on the 20- and 30-year. Over 30 seconds the 2-year's value moves about one tick of 1/256, and the mid moves by half a tick whenever a dealer requotes one side, so the mid's own flicker is as large as the move it follows; the 30-year's moves are many ticks, and the flicker barely shows. On the venues' coarser ticks it would show more.
- **Correlated along the curve, less than the loadings say.** Over the first session's 58 minutes, from last trades: neighbouring maturities correlate at 0.6 to 0.8 a minute and 0.7 to 0.9 over 5 minutes (the 10- and 30-year 0.73 and 0.85, the 20- and 30-year 0.80 and 0.88, against 0.97 and 0.99 implied); the 2-year with the long end at 0.2 to 0.5 (0.83 to 0.93 implied). The same flicker is each security's own and dilutes the correlation, most for the quietest securities; a last trade's bounce between bid and offer adds more; and 11 five-minute returns leave a standard error of about 0.3. The fundamental values themselves correlate as implied (`FundamentalEngineTest`).

**How fast each bundle runs accelerated** (2026-10-29, `up`, `runs/t0081/rate-*`, at a load average of 11 to 37 from other work). "Behind" is the most the run fell behind its pace, in simulated time; the run is said to keep pace while that stays within a second:

| Bundle | Rate | Simulated / wall | Behind, at most | Trades | Spread / table, median | Volatility / table, median |
|--------|------|------------------|-----------------|--------|------------------------|----------------------------|
| Treasury OTR | 5 | 20 m in 240 s | 0.25 s | 98,217 | 0.96 | 1.57 |
| Treasury OTR | 10 | 20 m in 120 s | 1.24 s | 79,370 | 1.01 | 1.22 |
| Treasury OTR | 20 | 20 m in 60 s | 5.00 s | 60,059 | 1.19 | 1.47 |
| NASDAQ Mini | 2 | 10 m in 300 s | 0.30 s | 226,456 | 0.97 | 0.87 |
| NASDAQ Mini | 4 | 10 m in 150 s | 0.95 s | 220,375 | 1.08 | 1.29 |
| NYSE Mini | 2 | 10 m in 300 s | 0.56 s | 174,673 | 1.76 | 0.66 |
| NYSE Mini | 4 | 10 m in 150 s | 1.27 s | 182,749 | 1.90 | 1.18 |

So Treasury OTR keeps pace at 5, and runs at 5; NASDAQ Mini and NYSE Mini keep pace at 2, which takes NYSE Mini's day (T-0085) from 6h40m to 3h20m. Faster, a run falls behind, and it also trades less in simulated time: the market answers in the same wall-clock time, which is more simulated time, so agents see their fills and the book later. Treasury OTR's trades fall from 98,217 at 5 to 60,059 at 20 over the same 20 simulated minutes. Volatilities over 10 or 20 minutes vary more than these differences, so the table's last two columns say only that nothing changed grossly. The rate is a property of this machine and the market's release as much as of the bundle.

### NASDAQ Regular and Full (T-0088)

Two bundles of every stock NASDAQ lists, asked for by the user on 2026-10-30 while the market builds RFQ: `scenarios/nasdaq-regular/`, one regular session, and `scenarios/nasdaq-full/`, NASDAQ's whole day, from one instrument table. They brought three things to the simulator that NYSE's bundles (T-0090) reuse: agents that act on the market's trading phases (F-005 R-14), the connector's reading of `SecurityStatus` (F-003 R-22), and a generator for instrument tables. And one to the scenario format: the `WHERE(column=value)` selector, by which each population takes a tier's stocks from the table.

**The table.** `tools/instrument-tables/generate.py nasdaq <nasdaqlisted.txt> <instruments.csv>` reads Nasdaq Trader's symbol directory and writes every stock-like listing: 3,440 from the directory of 2026-10-30 08:31 New York time (Global Select 1,317, Global Market 702, Capital Market 1,421). It leaves out ETFs, test issues, and, by the words of their names, warrants, rights, SPAC-style units, preferreds, notes, depositary shares that are not American (fractions of a preferred) and depositary warrants; ADRs, partnerships' units ("units representing limited partner interests", kept by the user's decision of 2026-11-01), and issuers the directory flags for their financial status, stay in. The directory gives no price, size or volume, so each stock's price, daily volatility and spread are drawn from a log-normal model by tier, from a hash of the symbol, the same every time, and the file says they are synthetic:

| Tier | Price, median (σ of log) | Daily volatility | Spread |
|------|--------------------------|------------------|--------|
| Global Select (Q) | $60 (0.9) | 2.0% (0.35) | 5 bp (0.6) |
| Global Market (G) | $15 (0.9) | 3.5% (0.35) | 25 bp (0.6) |
| Capital Market (S) | $4 (1.0) | 6.0% (0.4) | 80 bp (0.6) |

Both bundles carry the same table, `instruments.csv`, and are regenerated together. Prices are held between $1 and $2,000, since the market has one tick an instrument (a cent), and a spread is at least a cent. Nasdaq Trader serves only the current day's directory, so the copy used is kept. It is not checked in, by the user's decision of 2026-11-01, since Nasdaq Trader's terms for keeping copies were not checked: it is at `~/.soliscode/instrument-tables/nasdaqlisted-2026-10-30.txt` on the development machine (348,774 bytes, SHA-256 `dd96591f…ab40077`, as the table's header records, so that any copy can be checked before it is used). The table can be made again from it, and is, byte for byte, into both bundles (checked 2026-11-01). Both bundles' tables come from one run of the generator, copied, so they are identical; regenerating writes one and copies it to the other.

**Symbols that are words.** With every listed stock, 22 tickers appear unquoted in production sources: 18 of them only in the FIX dictionary (OPEN among them), and four as words of the code, API, BID, ROOT and RUN. AC-11's scan now counts a symbol as named only in quotes, as code names one, and leaves out the FIX dictionary, whose enumeration values (`"Z"`) are one or two letters in quotes; decided with the user on 2026-10-30.

**What NASDAQ needs, against what the market and the agents can do** (release 0.1.25):

| NASDAQ | The market | In the bundles |
|--------|------------|----------------|
| Pre-market from 04:00, continuous, before the opening cross | No continuous trading before an opening cross (its T-0336) | **Approximated** in Full: continuous from 04:00 with no crosses (`auctions: NONE`), closed outside the day (`break-state: CLOSED`). Regular starts at 09:25 |
| The opening cross at 09:30, orders gathering before it | An uncross at `opening-uncross-time`, only at or before `open-time` | **Modelled** in Regular: uncross 09:30:00, open 09:30:01 |
| Continuous trading to 16:00, closing orders gathering meanwhile | Continuous trading ends when the closing call starts (its T-0327) | **Approximated** in Regular: the closing call from 15:59 |
| The closing cross at 16:00 | An uncross at `closing-uncross-time` | **Modelled** in Regular |
| After-hours to 20:00 | Closed after the closing cross (its T-0336) | **Approximated** in Full, as one continuous session to 20:00; left out of Regular |
| Market- and limit-on-open and -on-close, imbalance-only orders | MOO, LOO, MOC, LOC (its feature 035), with close orders on TimeInForce 59=5, not FIX 4.4's 59=7 (its T-0337); no imbalance-only orders (asked as its [T-0344](https://gitlab.com/soliscode/soliscode-market/-/work_items/344)) | **Partly.** Takers send limit or market orders At the Opening (59=2), and At the Close (59=7), which 0.1.25, as 0.1.24, refuses until T-0337; no imbalance-only orders |
| Imbalance and indicative-price messages (NOII) | None (its T-0331) | **Left out.** The agents would read them as news, 326 values 5 to 16, and not act on them |
| Unpriced orders in the book | Market-on-open and -on-close orders published as levels at 0 (its T-0339) | **Worked around**: on the scenario's grid of positive prices the connector leaves out bids and offers below one tick (F-003 R-11). The first trial of the opening, before this, had value traders take a best offer of 0: the market refused 63,485 of their orders |
| Trading status per stock | `SecurityStatus` to every order-entry session and to market-data subscribers: 326 17 continuous, 21 pre-open and opening and intraday calls, 22 closing call, 20 pre-close, 18 closed, 2 halted, 9 suspended; no 625, and no 324 or 325 to tell an answer from a change (its [T-0345](https://gitlab.com/soliscode/soliscode-market/-/work_items/345)). 9, 20 and 22 mean other things in FIX 4.4 (its T-0340) | **Modelled**: the agents act on it (F-005 R-14), reading 326 by FIX 4.4's meaning. The pre-close, 20, is unknown to that reading and passes at once to the closing call; 22 is read as a call, and which call it is from whether the stock has traded; a suspension, 9, would be read as news, and the agents would go on trading |
| Halts, limit-up/limit-down: bands around a 5-minute average, a limit state, a pause | A fixed band around the last trade that refuses orders outside it; no pause (its T-0328) | **Approximated.** A 5% band around the last trade. No halt is scheduled; agents withdraw if one comes |
| Round lots of 100, odd lots accepted | A lot size that refuses other quantities (its T-0329) | **Approximated.** A lot of one share |
| A cent tick, $0.0001 under $1 | One tick per instrument (its T-0333) | **Approximated**: the table starts no stock under $1, but a stock near it with a high volatility can trade below $1 in a run, still on a cent |
| Thousands of stocks | One matching thread; about half a megabyte of heap a stock; 1,000 resting orders a session by default; each stock's status sent to every order-entry session at each change; market data for every instrument since 0.1.25 (0.1.24 served instrument ids 0 to 999 only, its T-0341) | Order-state and resting-order pools raised to 300,000, resting orders a session to 2,000; the market given 6 GB. A change every stock makes at once (the open, the closing call, the close) is about 145 × 3,440 ≈ 498,800 status messages, and as many status requests go out as agents subscribe; the trials saw 22 × 346. The rate a machine sustains, these bursts included, is measured on the new one (T-0089) |

**The agents.** Every population is phase-aware. Per stock, by tier: Global Select, about 2.3 makers, 3.8 value traders and 2.3 momentum traders (raised from 2, 3 and 1.5 after the trials below, the user's choice); Global Market and Capital Market, one maker and one value trader. 145 agents. Value traders send limit orders for the crosses at a fifth of the arrivals on which they would have traded, and momentum traders market orders at a tenth. In Full, takers act at a tenth of their arrivals in extended hours (`extended_hours_activity: 0.1`), which takes effect once the market sends `TradingSessionSubID` (625) `1` or `5` with the extended sessions' status, as asked on its T-0336 (T-0092); until then they trade at their regular rate all day. The market should also send 625 `2` with the opening call: without it, the agents take a call after continuous pre-market trading for the closing call.

**Trials** (2026-11-01, release 0.1.25, `up` accelerated at a time rate of 2, this machine, at load averages of 4 to 22; `runs/t0088-0125/` in the task's worktree, git-ignored). Each ran a copy of a bundle, made by T-0088's `trial.py`, with its clock started just before one change of phase:
- **Stocks:** every tenth stock of each tier, 346 in all: Global Select 132, Global Market 71, Capital Market 143.
- **Agents:** as many per stock as the bundle has, as near as whole agents allow, 22 in all.
  - Global Select: 2.33 makers, 3.82 value traders and 2.30 momentum traders per stock. The bundle has 2.30, 3.80 and 2.28.
  - The other two tiers: 1.01 makers and 1.01 value traders per stock.
- **Clocks:** the market's clock starts when the market does, and the agents about ten wall-clock seconds later. So a trial "from 09:25" starts its report at about 09:25:20, and its changes of phase fall about 20 simulated seconds earlier in the report than the round figures suggest.

The figures come from the reports every 30 simulated seconds, by tier, in the order Global Select, Global Market, Capital Market (Q / G / S). "Spread" and "volatility" are medians against the table's. Volatility is over 30-second returns, scaled to the scenario's trading day (16 h for Full), and is taken over the stocks that traded. A phase's stocks are those that traded in the 30-second intervals it covers.

| Trial | Simulated | Behind, at most | Phases, by the market's log | Trades | Stocks traded Q / G / S | Spread Q / G / S | Volatility Q / G / S |
|-------|-----------|-----------------|-----------------------------|--------|-------------------------|------------------|----------------------|
| Regular, the open (from 09:25:19) | 660 s in 330 s | 0.11 s | Nothing traded in the pre-open. Every stock's opening cross at 09:30:00 to 09:30:01; in the interval holding it, 113 / 25 / 23 stocks traded. Then trading | 95,670 | 124 / 40 / 41 | 1.31 / 1.04 / 1.04 | 3.62 / 0.36 / 0.45 |
| Regular, the close (from 15:55:20) | 360 s in 180 s | 0.10 s | Trading to the 15:59 closing call; nothing in the call; the closing cross at 16:00 traded 10 Global Select stocks; every stock closed, and the end of day at 16:00:30 put every stock in the next day's pre-open | 52,549 | 108 / 23 / 18 | 1.16 / 1.04 / 1.04 | 3.13 / 0.36 / 0.51 |
| Full, pre-market (from 03:55:19) | 660 s in 330 s | 0.10 s | Closed, and nothing quoted, sent or refused, until 04:00. Then trading in every stock: 70 / 13 / 6 stocks in the first interval | 79,032 | 116 / 24 / 22 | 1.34 / 1.04 / 1.04 | 5.33 / 0.44 / 0.70 |
| Full, after-hours (from 19:55:36) | 360 s in 180 s | 0.14 s | Trading to 20:00. Every stock closed, and the end of day ran; after it nothing was quoted, traded or refused | 50,278 | 97 / 13 / 11 | 1.19 / 1.04 / 1.04 | 2.77 / 0.46 / 0.60 |

No agent took a stock's phase because the wait ran out: no run's summary has a `phases-assumed` count. Every run exited 0.

**The market's order entry fell behind (its [T-0346](https://gitlab.com/soliscode/soliscode-market/-/work_items/346), a regression in 0.1.25).** In every trial the market's order-entry session layer fell further and further behind its matching engine: 165 s at the open, 65 s at the close, 145 s and 80 s in Full. So fills and statuses reached the agents later and later. That accounts for Global Select's wider spreads and higher volatility, against 0.1.24's trials of 2026-10-30, whose Q spreads were 1.05, 1.04, 1.06 and 1.08. It also accounts for three times as many replaces refused because the order had already filled (25,000 against 8,000 at the open). A control run settled the cause: the same simulator build, on the same opening trial, an hour later on 0.1.24, logged no lag, and had a Q spread of 1.04 and a Q volatility of 1.48 (against 1.31 and 3.62 on 0.1.25). Global Select's volatility against the table is for T-0089 to bring into band (#89), once the market has a fix.

What the market refused:
- **Close orders, 2,891, all in the closing call.** The agents sent At the Close (59=7), as FIX 4.4 defines it. Release 0.1.25, like 0.1.24, does not take it (its T-0337). So the closing cross held only the makers' quotes, and 10 stocks traded in it.
- **Nothing in Full's pre-market, and nothing after either close.** At the Opening (59=2) orders in the opening call were all taken.
- **A few orders at a change of phase in the closing trial:** 4 in the pre-close and the call as they began, and 20 as the stock closed.
- **Replaces and cancels of orders already filled:** the agents had not yet been told, because of [T-0346](https://gitlab.com/soliscode/soliscode-market/-/work_items/346).

**After the close in Regular.** The market's end of day, 30 s after the closing cross, moves every stock into the next day's pre-open, so a stock is closed for only those 30 s. The makers then quote the next day's opening call, as they should for the phase the market gives them. Full closes at 20:00, and the end of day leaves its stocks closed.

**What the first trials found** (2026-10-30, release 0.1.24, `runs/t0088/`), each fixed in T-0088 before the runs above:
- **Market orders shown at 0.** The market publishes market-on-open orders as book levels at 0 (its T-0339). Value traders took a best offer of nothing, and 63,485 of their orders were refused. The connector now leaves out levels below one tick on the scenario's grid of positive prices.
- **Silence about the starting phase.** The market tells a new subscriber nothing of a stock in continuous trading, or of one closed since it started.
  - Agents that started in the afternoon took the closing call for the opening one, and sent 3,161 At the Opening orders into it.
  - Makers quoted closed stocks before 04:00: 1,802 refusals, then 1,298 after a first fix.
  - Fixes: the connector asks for each stock's status; an agent counts a trade it sees arrive as trading since the close; and an aware agent sends nothing for a stock until it is told the phase.
- **A partial instrument schedule.** Building the trading-phases test, a schedule naming only some of its times stopped the market at start-up (its T-0338); the tests' schedules and NASDAQ Regular's are complete. NASDAQ Full's names only its open and close, which is enough with `auctions: NONE`: the market starts with it, as its T-0338 says, and the trial copies ran on it.
- **A status lost while subscribing.** The connector now keeps every stock's latest status and tells it at subscription.
- **Makers stepping away from orders for the cross.** In a call, a maker's rule of staying inside the others' quotes made it move its ask above a value trader's order for the cross, priced at that ask. So the cross had nothing to trade. Makers no longer apply the rule in a call.

**NASDAQ Regular as checked in** (2026-11-01, release 0.1.25, `up` on the bundle itself, on the wall clock from about 09:25:30, stopped after about 10.5 minutes; `runs/t0088-0125/nasdaq-regular-scale2`). On this machine the bundle runs like this:
- 3,440 stocks and 145 agents.
- 1×: 634 s of simulated time in 634 s, never a second behind, at load averages of 6 to 18.
- Every stock through the 09:30 opening cross. The market took 35 s to uncross them all and 35 s more to mark them continuous.
- 76,022 trades.

**Every stock gets market data.** Release 0.1.25 fixed the market's T-0341: 0.1.24 served instrument ids 0 to 999 only, and refused about 28,000 subscriptions as unknown. Every subscription was confirmed. The first run on 0.1.25 found that the connector's wait for confirmation, 2 s for each of 3 requests, was too short for some 15,300 subscriptions sent at once. Its re-sends made the market slower still (37,955 requests), and 142 agents gave up on 6,698 of their stocks. The connector now doubles each wait and keeps waiting while confirmations are still arriving, within 16 s (F-003 R-14). The last of the 26,971 requests reached the market 11.1 s after the first (when its data arrived the log does not say), so the deadline, which runs from each subscription's first request, had something under 5 s to spare. T-0089's larger and busier runs may need more; the timeout is set in code (`SubscriptionConfirmPolicy.defaults()`), and T-0104 would put it in the deployment file. With that, no subscription failed, and the market had 26,971 requests.

The stocks traded, and the medians against the table's, by tier:

| Tier | Stocks traded | Trades | Spread | Volatility |
|------|---------------|--------|--------|------------|
| Global Select | 1,213 of 1,317 | 74,549 | 1.16 | — |
| Global Market | 208 of 702 | 1,105 | 1.06 | 0.22 |
| Capital Market | 101 of 1,421 | 368 | 1.06 | 0.29 |

- **Global Select's volatility can't be read** from 10 minutes. Most of its stocks have 2 to 6 thirty-second returns, and those read 0.
- **The thin tiers trade little,** as in the trials: one maker and one value trader a stock.
- **The market's order entry fell behind** (its [T-0346](https://gitlab.com/soliscode/soliscode-market/-/work_items/346)), to 362 s and 56,003 events by the end. Without that regression, Global Select's spread would be nearer the trials' figures on 0.1.24, about 1.04.
- **284 auction orders were refused** as they reached a stock that had already uncrossed. Every stock's status reaches every agent's session at each change of phase, about 145 × 3,440 ≈ 498,800 messages, so an agent hears of the open a little after it happens.

The full bundle's rate and a whole day, measured on the new machine, are T-0089's.

**What the trials say of the bundles:**
- **Global Select ran away at the bundle's first numbers, and no longer does at its present ones.**
  - At 2 makers, 3 value traders and 1.5 momentum traders per stock, the same trials gave Global Select 3 to 18 times the table's volatility, its price moving several percent in a minute against a daily volatility of about 2%. Two makers following each other's quotes, with three value traders, did not hold the price to value.
  - The user chose about 2.3, 3.8 and 2.3 per stock on 2026-10-30, on a trial of the closing phase whose copy happened to have about those numbers (counts rounded up, each agent on more stocks), which gave 1.15 times (`runs/t0088/before-resize/close-ceil`).
  - The trials of 2026-10-30 on release 0.1.24, at the bundle's numbers, gave 1.4 to 2.3 times: 2.08 in the same closing phase. The control run of 2026-11-01 on 0.1.24 gave 1.48. Those on 0.1.25 give 2.8 to 5.3, inflated by the market's order entry falling behind (its [T-0346](https://gitlab.com/soliscode/soliscode-market/-/work_items/346)). With 12 to 22 thirty-second returns a stock in a run of 6 to 11 minutes, the ratio cannot tell 1.15 from 2.1. What the trials show is that the prices no longer run away. Above NASDAQ Mini's band of 0.75 to 1.5 (AC-10), Global Select's volatility is for T-0089 to bring in when it sizes the populations.
- **Global Market and Capital Market are thin.** With one maker and one value trader per stock, a third to a half of Global Market's stocks, and under a third of Capital Market's, trade in ten minutes, and their volatility is below the table's. A lone maker has no outside quote to follow, so its price moves only when its value trader trades.
- **Volatility in Full.** Full spreads the table's daily volatility over 16 hours, as `session_length: 16h` says, and the report scales the volatility it measures to the same day: the loaded scenario keeps its `session_length` (`Scenario.sessionNanos`), and `up` and `run` pass it to the report (`ReportSettings.sessionNanos`), which uses 6h30m only for a scenario that sets none. The figure measured before this, 1.4 for Full's Global Select against a 6h30m day, is about 2.2 against 16 hours (×√(16/6.5) ≈ 1.57), in line with Regular's 2.1 to 2.3.
- **The phase wait in accelerated runs.** The agents' phase wait (F-005 R-14) is two simulated seconds, so only 2/*r* wall-clock seconds at a rate *r*, while the answers to the connectors' status requests come in wall-clock time. The summary `up` prints and writes says how many instruments the agents took to trade because the wait ran out (a sentence for the run, and `phases-assumed=` on each agent's line), and a run that shows any traded instruments that may have been closed or in a call at its start.

### NYSE Regular and Full (T-0090)

Two bundles of every stock NYSE lists, asked for by the user on 2026-10-30 with NASDAQ's (T-0088) and built the same way: `scenarios/nyse-regular/`, NYSE's core session, and `scenarios/nyse-full/`, the full day of an NYSE-listed stock, from one instrument table. They need nothing new of the simulator's code: T-0088's phase-aware agents, the connector's reading of `SecurityStatus`, the `WHERE(column=value)` selector and the table generator carry them. What is new is the generator's `nyse` mode, and eleven NYSE tickers that the code quotes as its own words (below).

**The table.** `tools/instrument-tables/generate.py nyse <otherlisted.txt> <instruments.csv>` reads Nasdaq Trader's directory of stocks listed elsewhere than NASDAQ, takes the NYSE-listed issues (`Exchange` N), and keeps the stock-like ones by NASDAQ's rule (the user's decision of 2026-11-01): from the directory of 2026-10-30 08:31 New York time, 2,214 of 2,805 that are neither ETFs nor test issues. The directory has no " - " between issuer and kind, as `nasdaqlisted.txt` has, so NYSE's names are matched whole, with the symbols' suffixes first:
- **Out by symbol:** `$` a preferred (`BAC$E`), `.U` a SPAC-style unit, `.W` a warrant, `.R` a right. A share class (`.A`, `.B`) is a stock: 24 kept stocks have a dot, `BRK.A`, `BRK.B`, `BF.B` and `PBR.A` among them. NYSE Mini left Berkshire out for its dot; neither the simulator's loader nor release 0.1.26's instrument settings check a symbol's characters, and the symbol goes out as written (`55=BRK.B`, with no `SymbolSfx` (65); a market that wants the suffix apart would need it split). The runs below say whether such a symbol trades.
- **Out by name:** warrants, rights, SPAC-style units, preferreds, notes, debentures and mortgage bonds, depositary shares that are a fraction of a preferred, "Corporate Units" (mandatory convertibles), and debt that lists like a stock (structured products' trust certificates, STRATS, CorTS, PPlus; exchangeable ZONES; the Tennessee Valley Authority's power bonds).
- **In by name, before those words are looked at:** ADRs, even of a foreign issuer's preferred shares, which are its equity (ITUB, PBR.A); funds that list as shares, even those investing in preferreds ("Preferred and Income Fund"), but not their notes or term preferreds; partnerships' and trusts' units (common units, "Limited Partnership Units", royalty trusts' "Units of Beneficial Interest"); and a name ending in "Common Stock", "Common Shares" or "Ordinary Shares", whatever words come before.

The directory gives no tier, so each stock is given a size tier from a hash of its symbol, apart from the draws of its figures (the user's decision of 2026-11-01), and its figures by that tier, from the same log-normal model as NASDAQ's:

| Tier | Share | Stocks | Price, median (σ of log) | Daily volatility | Spread |
|------|-------|--------|--------------------------|------------------|--------|
| Large (L) | 25% | 537 | $90 (0.8) | 1.6% (0.3) | 4 bp (0.5) |
| Mid (M) | 35% | 786 | $35 (0.8) | 2.4% (0.35) | 15 bp (0.6) |
| Small (S) | 40% | 891 | $12 (0.9) | 3.8% (0.4) | 50 bp (0.6) |

The tiers are not NYSE's, nor the figures market data; the file says both. Prices are held between $1 and $2,000, a spread is at least a cent. Both bundles carry the same table from one run, copied. The directory copy used is kept, as NASDAQ's is, outside the repository at `~/.soliscode/instrument-tables/otherlisted-2026-10-30.txt` on the development machine (542,903 bytes, SHA-256 `0796a1a6…9b50ec82a`, as the table's header records); it is the copy downloaded with NASDAQ's on 2026-10-30, so no new download was asked for. The generator's `nasdaq` mode still makes NASDAQ's table byte for byte (checked 2026-11-01).

**Tickers that are words of the code.** With every NYSE stock, the source scan of AC-11 found eleven tickers quoted in production code, in five files, for the code's own meaning: FIX's ExecType values `A` to `H` in `ExecType.java`, topology `A` in the deployment schema, the instruments selector `ALL` (a scenario writes it bare; a symbol list never does, `[ALL]` or `EXPLICIT([ALL])`), the protocol's name `FIX` in the market link's probe, and the market-data session's kind `MD`. The user chose on 2026-11-01 to keep the stocks and name these in the test (`BundlesNotNamedInCodeTest.CODE_WORDS`), each with the file that quotes it; the same word in any other file, or any other quoted symbol, still fails.

**What NYSE needs, against what the market and the agents can do** (release 0.1.26, to which T-0090 moved the simulator, on the user's word, for its fix of T-0346; NYSE's hours from nyse.com, Trading Information, read 2026-11-01). NYSE Mini's table (T-0080) is the starting point; what the market has answered since is in its issues:

| NYSE | The market | In the bundles |
|------|------------|----------------|
| Its own listings (Tape A): a pre-opening from 06:30, orders queued for the open; no early or late session on NYSE (the early session NYSE runs from 07:00 is for other exchanges' listings, Tapes B and C) | An instrument is in `PRE_OPEN`, taking limit and auction orders without matching, from the previous day's end of day; the market-wide state opens only at start-up, if told to (its T-0332) | **Approximated** in Regular: orders gather from 09:25, when the market's clock starts, not 06:30; the run would otherwise spend three hours gathering |
| The opening auction at 09:30 (the designated maker opens each stock, at 09:30 or later) | An uncross at `opening-uncross-time`, only at or before `open-time` | **Modelled** in Regular at 09:30:00 for every stock, open 09:30:01; no stock opens late, as no maker opens it (its T-0330) |
| Continuous trading to 16:00, closing orders gathering meanwhile | Continuous trading ends when the closing call starts (its T-0327) | **Approximated** in Regular: the closing call from 15:59 |
| The closing auction at 16:00 | An uncross at `closing-uncross-time` | **Modelled** in Regular at 16:00:00; the stock is closed from it to the end of day at 16:30, past the scenario's end |
| Market- and limit-on-open and -on-close orders; MOC and LOC entry until 15:50, and after it no cancel or reduction except to correct a legitimate error; Closing D orders until 15:59:50; closing offset orders | MOO, LOO, MOC, LOC (its feature 035), with close orders on 59=5, not FIX 4.4's 59=7 (its T-0337); no cutoff within the call, no D orders, no closing offset orders (asked as its [T-0350](https://gitlab.com/soliscode/soliscode-market/-/work_items/350), filed by T-0090) | **Partly**, as NASDAQ's: takers send limit or market orders At the Opening (59=2) and At the Close (59=7), which 0.1.26, as 0.1.25, refuses until T-0337, at any time in the call; no D or offset orders |
| The imbalance and indicative price, published in the calls (from 15:50 for the close) | None (its T-0331) | **Left out.** The agents would read them as news and not act on them |
| One designated market maker per stock: quoting obligations, parity, a part in the auctions | No roles (its T-0330) | **Approximated**, as NYSE Mini's: in each tier, one maker per stock (`count × instruments_per_agent` is the tier's size, so the windows do not overlap) quoting the table's spread at twice the size and inventory limit a maker of the tier would have (NASDAQ's tier makers') |
| Limit-up/limit-down: bands around a 5-minute average, a limit state, a pause | A fixed band around the last trade that refuses orders outside it (its T-0328) | **Approximated.** A 5% band around the last trade; no halt is scheduled; agents withdraw if one comes |
| Round lots of 100, 40, 10 or 1 share by price (the SEC's round lot since November 2025; the table's `round_lot`, from the directory: 2,077 stocks at 100, 125 at 40, 11 at 10, 1 at 1), odd lots accepted | A lot size that refuses other quantities (its T-0329) | **Approximated.** A lot of one share; agents size orders in dollars |
| A cent tick, $0.0001 under $1; and a half-cent tick for stocks whose quoted spread is at most a cent (the SEC's amended Rule 612, due from 2026-11-02 under its relief of 2025-10-31; a later delay is reported but was not confirmed when this was written) | One tick per instrument (its T-0333 asks for one that depends on the price) | **Approximated**, as NASDAQ's: every stock on a cent; the table starts none under $1, and one that falls below trades on a cent. A half-cent stock could be given its own tick, which the market takes per instrument, but the table's spreads are synthetic and say nothing of which stocks the rule would pick |
| Extended hours: NYSE-listed stocks trade on NYSE Arca, 04:00 to 09:30 and 16:00 to 20:00, around NYSE's auctions | No continuous trading before an opening auction or after a closing one (its T-0336) | **Approximated** in Full, as NASDAQ Full: continuous trading from 04:00 to 20:00 with no auctions (`auctions: NONE`), closed outside it (`break-state: CLOSED`); the real day is T-0092's. Takers act at a tenth of their arrivals in extended hours once the market says which session it is (`TradingSessionSubID` 625, asked on its T-0336); until then at their regular rate |
| Trading status per stock | `SecurityStatus` as NASDAQ's table says (T-0088), with 326 values FIX 4.4 defines otherwise (its T-0340) and no answer marked from a change (its T-0345) | **Modelled**: the agents act on it (F-005 R-14), as in NASDAQ's bundles |
| An order's `TransactTime` | Never read: the stale and future check compares the venue clock with itself (its T-0334) | **Not needed**: the simulator stamps its orders in the market's time (T-0080) |
| About 2,200 listed stocks | One matching thread; about half a megabyte of heap a stock; each stock's status sent to every order-entry session at each change; order entry falling ever further behind matching on 0.1.25 (its [T-0346](https://gitlab.com/soliscode/soliscode-market/-/work_items/346)), fixed in 0.1.26 | NASDAQ's pools (order state and resting orders 300,000, 2,000 a session); the market given 4 GB. A change every stock makes at once is about 72 × 2,214 ≈ 159,400 status messages, a third of NASDAQ's. The rate a machine sustains through a whole day is T-0091's |

**The agents.** As NASDAQ's tiers, every population phase-aware, 72 agents:
- **Large,** as Global Select: a designated maker (3 agents of 179 stocks), 1.3 other makers (7 of 100), 3.8 value traders (20 of 102) and 2.3 momentum traders (12 of 103) on each stock: about 2.3 makers in all, the number at which NASDAQ's Global Select stopped running away. The momentum traders send $10,000 orders, half NASDAQ's, the user's choice after the trials below.
- **Mid and small,** as Global Market and Capital Market: a designated maker (6 of 131; 9 of 99) and a value trader (6 of 131; 9 of 99) on each stock, one of each exactly.

Each stock has exactly one designated maker by R-04a's arithmetic: agent *i* of a population's *count* takes *k* stocks from position floor(*i* × *n* / *count*), which is *i* × *k* when *count* × *k* = *n*, so the windows tile the tier without overlap: 3 × 179 = 537, 6 × 131 = 786, 9 × 99 = 891, the tiers' sizes in the table. `validate` checks only that no stock is left untraded.

The designated makers quote twice the size a maker of the tier would have, NASDAQ's tier makers' ($100,000, $40,000, $20,000), with twice their inventory limit. Value traders send limit orders for the auctions at a fifth of the arrivals on which they would have traded, momentum traders market orders at a tenth; in Full, takers act at a tenth of their arrivals in extended hours (`extended_hours_activity: 0.1`). Full spreads the table's daily volatility over 16 hours (`session_length: 16h`), as NASDAQ Full does.

**The day.** Regular: the market's clock starts at 09:25 New York time on 2026-10-29, a Thursday; the opening auction at 09:30:00, the closing call from 15:59, the closing auction at 16:00:00, and the end of day at 16:30 (as NYSE Mini's), after the scenario's 6h40m end at about 16:05:30, so every stock stays closed from the auction to the end of the run. Full: the clock starts at 03:55, continuous trading 04:00 to 20:00, and the end of day at 20:00; 16h10m.

**The runs** (2026-11-01, this machine, `up`; scripts as T-0088's, `runs/t0090/`, `runs/t0090-0126/` and `runs/t0090-0126b/` in the task's worktree, git-ignored). Four trials, each a copy of a bundle made by T-0088's `trial.py`, accelerated at a time rate of 2, with the market's clock started just before one change of phase:
- **Stocks:** every tenth stock of each tier, 223 in all: large 54, mid 79, small 90.
- **Agents:** as many per stock as the bundle has, as near as whole agents allow, 14 in all. Each tier's designated makers come down to one agent covering the tier's stocks exactly, so every stock keeps one.
- **Then NYSE Regular as checked in:** every stock and 72 agents, on the wall clock from 09:25, stopped by `SIGTERM` after about 11 minutes.

The figures come from the reports every 30 simulated seconds. "Spread" and "volatility" are medians against the table's, by tier (large / mid / small). Volatility is over 30-second returns, scaled to the scenario's trading day (16 h for Full), and taken over the stocks that traded. Load averages were raised by other work on the machine throughout, as the table says.

**What the first runs found, and the two changes they led to.**
- **On release 0.1.25 the large tier ran away.** Its volatility was 22.9 times the table's at the open, 19.3 at the close, 9.1 in Full's pre-market and 54.5 after hours. A stock such as RACE swung from $38 to $29.61 and back to $45.59 within four minutes. Mid and small stocks held, at 0.36 to 0.67.
- **The opening's runaway was the market's.** A control of the same trial on release 0.1.24, before the market's [T-0346](https://gitlab.com/soliscode/soliscode-market/-/work_items/346), gave 2.15. A trial with the designated makers at an ordinary maker's size still gave 18.4. 0.1.25's order entry fell up to 75 s behind matching in the trials, and 385 s in the run of NYSE Regular as checked in. The user chose to move to release 0.1.26, which fixes T-0346; the simulator's build and every bundle moved with it. On 0.1.26 Regular held: 3.99 at the open, 1.59 at the close, 1.71 for the whole bundle. Full did not: 25.5 in pre-market and 15.6 after hours.
- **The late-day runaway was the momentum traders'.** It stayed on 0.1.24 too: 46 after hours. Variants of that trial, each changing one thing, gave these figures:

  | After hours on 0.1.24, large tier | Volatility ÷ table |
  |---|---|
  | As sized | 46 |
  | Designated makers at ordinary size | 13 |
  | The tier given Global Select's figures (2.0%, 5 bp) | 27 |
  | Half as many momentum traders | 7.7 |
  | Momentum orders halved to $10,000 | 2.9 |
  | No momentum traders | 2.2 |

  The user chose $10,000 momentum orders on large stocks in both bundles. NASDAQ's busiest Global Select stocks run as hot (33 to 62 times the table in T-0088's after-hours trial), hidden in a median over many stocks that trade little; that is for T-0089, which sizes NASDAQ's populations.

**As checked in** (release 0.1.26, $10,000 momentum orders):

| Run | Simulated | Load | Phases, by the market's log and the reports | Trades | Stocks traded L / M / S | Spread L / M / S | Volatility L / M / S |
|-----|-----------|------|---------------------------------------------|--------|-------------------------|------------------|----------------------|
| Regular, the open | 660 s in 330 s | 2 to 27 | Nothing traded in the pre-open. Every stock's opening auction at 09:30; in the interval holding it, 49 / 42 / 13 stocks traded. Then continuous trading | 62,592 | 53 / 56 / 26 | 0.99 / 1.03 / 1.02 | 3.36 / 0.43 / 0.64 |
| Regular, the close | 360 s in 180 s | 13 to 25 | Continuous trading to the 15:59 closing call. Nothing traded in the call. The closing auction at 16:00 traded 1 stock, as every close order was refused on 59=7 (the market's T-0337) and the makers' quotes did not cross. Then closed | 30,208 | 52 / 37 / 8 | 0.96 / 1.03 / 1.02 | 2.65 / 0.35 / 0.45 |
| Full, pre-market | 660 s in 330 s | 10 to 38 | Closed, and nothing sent or refused, until 04:00. Then trading in every tier: 34 / 16 / 3 stocks in the first interval | 62,694 | 49 / 42 / 15 | 1.01 / 1.03 / 1.02 | 4.83 / 0.48 / 0.78 |
| Full, after hours | 360 s in 180 s | 19 to 28 | Trading to 20:00. Every stock closed, and the end of day ran; after it nothing traded | 35,272 | 50 / 32 / 4 | 1.03 / 1.03 / 1.02 | 5.86 / 0.45 / 0.59 |
| NYSE Regular as checked in, every stock | 666 s in 666 s; the simulator never behind | 12 to 36 | Nothing traded in the pre-open. The opening auction traded 426 / 164 / 57 stocks in its interval. Then continuous trading | 356,478 | 523 / 285 / 119 of 537 / 786 / 891 | 0.99 / 1.04 / 1.01 | 1.50 / 0.56 / 0.47 |

- **The market's order entry kept up in the trials, and nearly so with every stock.** No trial logged it behind matching. The run of NYSE Regular as checked in logged it behind from 5 s after the opening auction, climbing to 25 s over the next 20 s (5, 10, 15, 20, 25 s), then 5 s twice later, at load averages of 12 to 18 then; 0.1.25 fell 385 s behind in the same run. So fills and statuses reached the agents up to 25 s late just after the open, which is likely why 13 auction orders reached a stock already uncrossed.
- **Every run exited 0.** No summary has a `phases-assumed` count. Last prices ended a median 0.1% to 0.5% from the table's.
- **What the market refused:**
  - Close orders on 59=7 (its T-0337): 1,659 in the closing trial.
  - Orders and cancels in flight at a change of phase: a few in each run, and 13 auction orders in the run of NYSE Regular as checked in, that reached a stock already uncrossed.
  - Cancels of orders already finished: 517 to 1,954 a run.
  - Nothing for the price band but 6 replaces after hours.
  - One `SIM-ORDER-ENTRY-CHECK` per session, the connector's check of order entry, refused as an unknown symbol as designed. Since 0.1.26 (the market's T-0325) a client no longer needs that check.
- **Dotted symbols trade.** Ten of the 24 traded in the run of NYSE Regular as checked in, `BRK.A`, `BF.A` and `PBR.A` among them, sent as `55=BRK.A`.
- **The market's log** ends with an Aeron "unexpected interrupt" from its market-data library as it shuts down, after every session has logged out, as in T-0088's runs.

**What falls short:**
- **The large tier's volatility in the trials** is 2.7 to 5.9 times the table, above NASDAQ Mini's band of 0.75 to 1.5 (AC-10). The run of NYSE Regular as checked in gives 1.50 at the band's edge, but over 11 minutes with few returns a stock. Sizing the populations to bring it into band, through a whole day, is T-0091's.
- **Mid and small stocks are thin,** as NASDAQ's Global Market and Capital Market are. With one designated maker and one value trader on each, a third to nearly three-quarters of the mid stocks, and under a third of the small, trade in ten minutes. Their volatility is half the table's, since the maker's price moves only when its one value trader trades.
- **The closing auction crosses almost nothing** until the market takes 59=7 (its T-0337).
- **Order entry on 0.1.26 falls up to 25 s behind matching at the opening auction** with every stock (above), the burst of 2,214 uncrosses and every stock's status to all 72 sessions. Whether it keeps up through a whole day, on the new machine, is T-0091's to measure.

### Treasury Off-the-Run Mini (built, #116)

`scenarios/treasury-off-the-run-mini/` (R-14): 60 off-the-run Treasuries traded by RFQ alone, 20 clients asking 5 dealers, on market release 0.1.27, through Treasury OTR's week; from T-0122, 10 dealers, each client asking 3 to 5 of its own panel of 6, on release 0.1.31 ("Dealer selection", below); from T-0124 on release 0.1.32, with two-way requests ("Two-way", below). It needs of the simulator the RFQ connector and agents (T-0087), each session's RFQ role in the derived configuration, and the RFQ report; of the market, its RFQ (release 0.1.25, standard FIX 4.4 from 0.1.27, soliscode/soliscode-market#351 and #352).

**The table** (`tools/instrument-tables/treasury.py`, run through `generate.py treasury <as-of> <notes.json> <bonds.json> <instruments.csv> <by-instrument.yaml>`). TreasuryDirect's `TA_WS/securities/search`, `securityType` Note and Bond by issue date, fetched 2026-11-02: 884 notes issued since 2016 and 377 bonds since 1995, kept outside the repository as R-14 says. Off the run on 2026-10-28 means not the latest issue of its original term issued on or before then, counting each issue by its first auction; a reopening adds to an issue and is not counted as one. Within each original term the issues maturing 2027 to 2055 are sorted by maturity and taken evenly, the first, the last, and evenly between: from 19 two-year to 80 seven-year issues a term, 60 in all, maturing from 2027-01-15 to 2055-11-15, and as old as 1997 (a 30-year with three months left). The figures are approximate, the table's header says how, and none is market data:

| Figure | How |
|--------|-----|
| Yield | A curve through each term's latest auction high yield on or before 2026-10-28 (2-year 4.787% to 30-year 5.618%), linear in years to maturity, flat beyond its ends; plus the security's spread to the curve |
| Spread to the curve | 0.5 bp, and 0.3 bp a year of age, at most 4 bp: old issues trade a little cheap |
| Price | The clean price at that yield, settling 2026-10-28, semi-annual coupons, actual/actual accrual, to the nearest 1/256 |
| Duration | Modified, at that yield |
| RFQ spread | A typical bid-offer to a client: 0.6 bp of yield, and 0.05 bp a year of age, times the duration, in bp of the price; at least two ticks |
| RFQ size | $10 million to 5 years to maturity, $5 million to 10, $2 million beyond |
| Volatility, loadings | Treasury OTR's rule by the duration: level 6 bp a day, slope 2 bp weighted by maturity (+1 at 2 years to −0.8 at 30), own 0.5 bp |

The same run writes the `by-instrument:` block, each security's type, CUSIP, coupon, maturity and issue date, which is pasted into `market.yaml`: written by hand it would be 60 copies of the table's columns. This widens R-01's exception, which had the bundle's other files written by hand; the user kept it on 2026-11-03. That the block in `market.yaml` is the one the tool makes is checked by making it again and comparing (`cmp`).

**The scenario** (as built by #116; T-0122's changes are under "Dealer selection", below). Clients: one `RfqRequesterAgent` population of 20 on every security, each asking at random about a security it has no request open in, at a mean of 0.15 a simulated second, 3 a second in all, or one a security every 20 s; for the table's `rfq_size`, buying or selling at even odds, and accepting the best quote within 0.6 of the table's RFQ spread of its estimate of value. Dealers: three `RfqDealerAgent` populations of 2, 2 and 1, by appetite, passing on 10%, 30% and 50% of invitations: on average 3.4 of 5 dealers quote. Each quotes half the table's RFQ spread from its estimate, for the request's size, skewed by its inventory, after a delay drawn from an exponential of mean 500 ms (`response_time`), so that nearly every quote is in before the clients choose at 3 s; it revises a live quote when its estimate moves by its half spread, and passes outright beyond an inventory of 20 requests' size. Everyone sees value through a private signal with half a basis point of noise, once a simulated second. No agent sends an order.

**The market** (`market.yaml`, Treasury OTR's but for RFQ and the reference data):

| Setting | Value | Why |
|---------|-------|-----|
| `rfq.enabled`, `features.quote-management` | `true`, `[RFQ]` | |
| `each-instrument: trading-mode` | `RFQ` | every security by RFQ alone; the release's default, `ORDER`, refuses requests |
| `rfq.allow-dealer-quote-update` | `true` | the dealers revise their quotes |
| `rfq.execution-mode` | `EXPLICIT` | the requester accepts |
| `rfq.quote-presentation` | `LIVE` | decided |
| `rfq.anonymization.strategy` | `FULL_DISCLOSURE` | the design's, T-0122: each quote shown to a client names its dealer, which the client's record needs (F-005 R-20) and no other model gives on the quote; each invitation names the client, as the platforms disclose both (Riggs et al.: "the customer reveals his identity"); `ANONYMOUS`, decided for #116, was the only model built until release 0.1.31 (#313) |
| `rfq.anonymization.min-dealers` | 1 | release 0.1.31's default; read only under `ANONYMOUS` |
| `rfq.dealer-feedback` | `COVER` | From T-0123 (the user's, 2026-11-12; "Covers", below): the cover dealer is told it was the cover, the others traded away, no price. Until then `TRADED_AWAY`, release 0.1.31's default and the behaviour #116 decided (`done-away-notification: true`, which 0.1.31 removes) |
| `rfq.no-dealer-list` | `EVERYONE` | a request naming no dealer would ask every logged-on dealer (#311, #352); from T-0122 every request names its dealers, and only those are invited |
| `rfq.quote-type.default-value` | `TRADEABLE` | firm quotes |
| `rfq.quantity-matching` | `EXACT` | dealers quote the size asked |
| `rfq.quote-window` | `TIMER`, 5 s, the longest 120 s | quoting closes 5 s after a request; the clients choose at 3 s (`quote_wait`) or 200 ms after a late first quote |
| `rfq.selection-timeout-seconds` | 5 | a request with quotes ends 5 s after quoting closes, when the client has not chosen (T-0087's finding) |
| `rfq.max-concurrent-rfqs-per-requester-instrument` | 1 | the release's default; a client has one request a security at a time |
| `rfq.list.invitation` | `WHOLE_LIST` | T-0119: each dealer is sent a list as one request, as the dealer-to-client platforms show a dealer the whole list |
| `rfq.list.max-lines` | 37 | the most a 16 KB session buffer holds for an invitation of the whole list (352 bytes a line, and from T-0122 26 more for the client named under `FULL_DISCLOSURE`, less 2 KB; 40 before); the clients send at most 15 |
| `rfq.list.quote-window-seconds` | 30 | a list's quoting closes 30 s after it is sent, against 5 s for a single request; the clients choose on each line at 20 s (`list_quote_wait`) |
| `rfq.list.reject-mode` | `INVALID_LINES` | the release's default: an invalid line is refused alone |
| `rfq.list.selection-timeout-seconds` | left out | a line with quotes ends 5 s after its quoting closes, as a single request (`selection-timeout-seconds`) |

**Lists** (T-0119, R-14, F-005 R-19). One client arrival in ten sends a list rather than a single request (`list_share: 0.1`), of 5 to 15 securities drawn at random from those it has no request open in, each line for half the table's `rfq_size` (rounded to the nearest $1 million lot, half a lot up: 1, 3 and 5 million for sizes of 2, 5 and 10), on a side drawn at even odds; it chooses on each line 20 s after the list (`list_quote_wait`). The dealers pass on more of a list's lines than of single requests, 20%, 40% and 60% by appetite (`list_pass_probability`), and take 3 s on average to quote one (`list_response_time`). Each prices a line with its skew counting the list's other lines it is answering (F-005 R-19). With arrivals unchanged at 3 a second, lists add about 3 lines a second (0.3 lists a second of 10 lines on average), so the market sees about twice as many requests as before. Each figure is an estimate (F-005 R-19, "The figures"): no public figure for Treasuries' share of lists was found.

**RFQ roles** (`MarketConfiguration`). With the release's default, every firm session is `BOTH`, and every client is invited to every other's requests, which it declines: 19 needless invitations and declines a request. When the scenario has an RFQ population, the simulator writes each order-entry session's `rfq-role`: `DEALER` for an `RfqDealerAgent`, `REQUESTER` for every other agent, so only dealers are invited. A scenario with none writes no role, so the configurations of the other bundles do not change. This is derived from the scenario, as the firms are (R-06). The session's `rfq-cancel-on-disconnect` is left at the market's default, `true`: a dealer's quotes are withdrawn when it disconnects, and the dealer agent learns of that withdrawal when it asks after its reconnect (F-005 R-18).

**The RFQ report** (built, #116; `RfqTape`, in `simulator-report`). The market tape (above, "The tape and the report") sees what comes to the agents, and not what they send. So in a scenario with an RFQ population each agent's connector is wrapped in a recorder (`RecordingConnector`). It passes every call on unchanged and then tells the tape, with the agent and the simulated time, of each request, acceptance and pass a client sends, and each quote, withdrawal and decline a dealer sends; a call that throws is not recorded. A request is followed by the client and the client's id for it.

*Two feeds, in no fixed order.* The market tape records an incoming event on the connector's poll thread, before the agent sees it; the recorder records a call on the agent's thread, after it returns. The market's answer can reach the tape first: the quotes for a request before the request, a fill before its acceptance, the end that answers a pass before the pass. So the tape does not depend on the order:
- A request's record opens on the first sight of it, from either feed, but only for a client: the recorder is told at the start which agents are clients and which dealers, from their kinds, so a dealer's own quote acknowledgements, which carry a request id too, open nothing. Events about a request the recorder has not yet told of are kept on its record, each with the value read as it arrived, and applied when the recorder does, since the spread to value needs the client's side. A record the recorder never confirms is dropped after 60 s of simulated time and counted (`report.txt`'s "unmatched: N request record(s)").
- An execution report or a business reject to a client (never a dealer) whose id is no acceptance or request the tape knows is kept, every one, by the client and that id until the call is recorded. Every report to a client counts, marked previously quoted or not: FIX 4.4 makes `OrdType` optional, and a client sends no orders. One still unmatched after 60 s of simulated time is dropped and counted (`report.txt`'s "unmatched: … M report(s) or reject(s)"), and the last settlement, at the run's end, counts everything still held, however young, the same way.
- A request is settled 2 s of simulated time after its first end, or at the final report, whichever comes first; until then a later fact can change how it ended. A fill makes it traded whatever came before. A pass the client sent makes it passed rather than expired: a client that passed had not yet handled the market's end, and counts it passed itself. Otherwise the first end stands. Anything about a settled request is ignored.

Outcomes:

| Outcome | When |
|---------|------|
| refused | a `QuoteRequestReject`, or a `BusinessMessageReject` whose reference id is the request |
| traded | a fill on the client's acceptance of one of its quotes |
| passed | the client passes on one of its quotes |
| expired | a status report about the request itself (expired, cancelled, removed) with no trade: by the requester agent's rule, a report naming a quote shown for the request is about that quote, and anything else is about the request |
| forgotten | the client sends another request in the same security while this one is still open. This relies on one open request a client and security, the requester agent's rule and the market's `max-concurrent-rfqs-per-requester-instrument: 1`; it is not the agent's `request_timeout` |

Each is counted in the period it is settled in; `open` is the requests not yet settled, as of the report. An acceptance is refused by an `ExecutionReport` with `ExecType` 8 under its `QuoteRespID`, and the request goes on; or by a `BusinessMessageReject` naming it, which ends the request as refused, as the requester agent ends it.

*Quotes per request.* The quotes shown for a request (as the requester agent counts them: tradeable, with a price on the client's side), less those the market says, while the request is open, were removed (a status 6 naming a quote shown for it): a revision replaces a quote, and the client is told the old one was removed, so a revised quote counts once, and a dealer that withdraws its quote leaves the count. A quote that expires (7) still counts. The mean is over settled requests other than refused; `drew_0` to `drew_5_plus` count them. `quotes_shown` is the gross count, and `quoted` the requests shown at least one, as the agent's `requestsQuoted`. The dealers' side is counted apart, from the invitations they receive and the calls they make: invitations, those quoted (the first quote for an invitation), revisions, withdrawals and declines. The hit ratio is traded over settled requests shown at least one quote (`quoted`).

*Spread to value.* On the dealer's side, in basis points of the value: (price − value) / value for a client buying, (value − price) / value for one selling; positive when the dealer earns. Quoted, for every quote shown to a client, revisions included, at the moment it is shown; traded, for every fill to a client on an acceptance, at the moment it comes. Averages are over quotes and over trades. The table's `rfq_spread_bps` is a bid-offer, so the target beside them is half of it.

The value is the fundamental engine's (`FundamentalEngine.lastValue`): the security's value as the engine last computed it, which draws no random number and moves nothing. Asking for the value now (`value`) would advance the process and the factors at times set by the market's messages, and change the path the agents observe from run to run with the same seed (constitution, "a seed fixes the random numbers"). The engine computes a security's value at each observation of it, so here it is at most a second of simulated time old; the factors may be fresher than the security's own part. `simulator-app` gives it to the tape as a function of the security; `simulator-report` does not depend on `simulator-controller`, and no agent sees it.

*Locks.* The RFQ tape has no lock of its own: it is kept under the market tape's lock, which `MarketTape.report` holds as it reports both. The recorder calls the tape after the connector call has returned, so no thread holds the tape's lock while it waits for an Artio library's lock; the poll thread takes the library's lock and then the tape's, and nothing takes them the other way. The engine's value is read before the tape's lock is taken: the engine delivers its observations through the market tape while holding its own lock.

*Checked against the agents' own counts* (`RfqAgentsSmokeTest`, one client and four dealers, without a reconnect, a business reject or a request timeout, which the test checks did not happen): `sent` is the client's `requestsSent`; `refused` its `requestsRefused`; `traded` its `traded`; `passed` its `passed`; `expired` its `endedByMarket`; `forgotten` its `forgotten`, both 0; `quotes_shown` its `quotesShown`; `accepted` and `acceptances_refused` its `acceptancesSent` and `acceptancesRefused`; `invitations` the dealers' `invited` plus `declined`; `dealer_quoted` their `quoted`; `dealer_declined` their `passed` plus `declined`; `revisions` and `withdrawals` their `revised` and `withdrawn`. They differ by design where a run has what the test excludes: the tape counts a business reject as refused, which the agent does not; the agent's `forgotten` is its timeout, the tape's a request asked again; the dealer agent counts a decline before it sends it, so a call that throws is counted by the agent and not the tape; and a pass the client handles more than 2 s of simulated time after the market's end reached the tape is expired to the tape and passed to the agent, which a client that keeps up does not do. `RfqTapeTest` checks the order rules, quotes per request and the spreads to value against hand computations over recorded sequences.

*Lists* (T-0119; R-14, AC-19). A list's lines are counted apart from the single requests, by security, with the same rules: each line is a request of its own to the tape, so the outcomes, quotes per request, the hit ratio and the spreads to value above hold of a line as of a single request.
- **What the tape takes in.** Every record and map the tape keeps by a request's id is kept by the id and the instrument once a list's lines share an id: the client's request records, and, on the dealers' side, `invitations` and `liveOn` (by dealer, the market's `QuoteReqID` and the instrument), so that a dealer's quotes on two lines of one list invited whole are two invitations quoted, neither a revision of the other, and the acknowledgement of one leaves the other's quote live. The recorder tells it of `requestQuoteList` with the client, the list's id and its lines. It opens a record per line, keyed by the client, the id and the line's instrument, and marked a line; a single request's key is as before. An event to a client is placed by its id and its instrument: a quote shown, a status report and a fill (the acceptance's id is one line's) each name one; a `QuoteRequestReject` names the lines it refuses, and one naming none ends every line under the id, as does a business reject naming the id. An event about an id no call has yet told of is held under the client and id, as a single request's is, and placed by instrument when the call is told of. A line is forgotten, as a request is, when the client asks again in its security while it is open.
- **By security** (`report-rfq.csv` and the intervals file, as columns appended at the end): `list_lines_sent`, `list_lines_refused`, `list_lines_quoted`, `list_lines_traded`, `list_lines_passed`, `list_lines_expired`, `list_lines_forgotten`, `list_quotes_shown`, `list_accepted`, `list_acceptances_refused`, `list_quotes_per_line` (quotes per request, over its settled lines), `list_hit_ratio` (traded over settled lines shown a quote), and `list_quoted_edge_bps` and `list_traded_edge_bps` (the spreads to value over lines' quotes and trades). The single request columns (sent to spreads, `accepted`, `acceptances_refused`) count single requests only; `rfq_volume` counts every RFQ trade, lines included; `requests_recovered` and `requests_lost` count lines and single requests together, as the agent does (F-005 R-19). `open` counts single requests only, and lines have no `drew_*` columns: quotes per line come from a total of quotes drawn over settled lines. The dealers' columns (invitations, quoted, declined, revisions, withdrawals) count every invitation, lines included, as the dealer agent does; `dealer_list_lines` counts the invitations that are lines (they carry a `list`).
- **For the run** (`report.txt`'s RFQ paragraph): lists sent, their mean length, and how many lists traded with 1, 2, 3, 4 and 5 or more dealers. A list here is a list as the market named it to the dealers: the `QuoteReqID` of a whole-list invitation (an invitation's `list`). The dealers a list traded with are those with a fill on a quote they sent for one of its lines (the tape follows a dealer's quote to its fill, "Reconnects", below). This assumes the market tells every dealer it invites to a list the same id, as the market project's venue does: a market that gave each dealer an id of its own would show each list traded with one dealer, and one that invites line by line gives no figure, which the report says ("no list invited whole"). The client's list and the market's are not tied to each other: the market tells neither side the other's id, so the figure is over the market's lists, each of which is one client's list.
- **Checked against the agents' own counts** (`RfqListsSmokeTest`, half the requests lists of two invited whole and half single, so that a single request and a line take turns in one security; the single requests' and the dealers' columns are checked there too): `list_lines_sent` is the clients' `listLinesSent`; `list_lines_refused`, `_quoted`, `_traded`, `_passed` and `_forgotten` the clients' `listLinesRefused`, `listLinesQuoted`, `listLinesTraded`, `listLinesPassed` and `listLinesForgotten`, `list_lines_expired` their `listLinesEndedByMarket`, `list_quotes_shown` their `listQuotesShown`, `list_accepted` and `list_acceptances_refused` their `listAcceptancesSent` and `listAcceptancesRefused`, under the exclusions the single requests' check has; `dealer_list_lines` the dealers' `listLinesInvited`; lists sent the clients' `listsSent`. A list of two lines whose securities two dealers price apart trades with both, and the report counts it among the lists traded with 2 dealers (F-005 AC-28). `RfqTapeTest` adds a dealer quoting two lines of one list invited whole, each counted quoted, neither a revision, and both followed to their ends.

*Reconnects* (Built, T-0131; R-14, AC-18).
- **What the tape takes in.** For each RFQ agent it takes in the `SessionStateEvent`s (`concerns` adds them), every `QuoteStatusEvent` to a dealer as well as to a client, and the dealers' execution reports and `QuoteResponseEvent`s. The last two are needed so it can follow a dealer's quotes.
- **Following a dealer's quotes** (new). A quote the recorder reports sent is *live* until one of these:
  - a later quote of the dealer's on the same invitation is acknowledged (0); if that later quote is refused (5), the earlier one stays live, as R-17 has it. An earlier quote noted at a reconnect and not yet decided is then lost: a dealer quotes again on an invitation only once it has taken its quote to be gone;
  - its invitation is forgotten by the tape (`REMEMBER_NANOS`, as long as the dealer's 10-minute `request_timeout`), for a market that never tells a dealer it lost;
  - it withdraws the quote;
  - a report unasked names the quote with status 1, 4, 5, 6, 7 or 9;
  - an execution report to the dealer under the quote's id;
  - a `QuoteResponseEvent` naming it;
  - the end of the run.
- **The snapshot.** At a `READY` with `orderEntryReconnected`, the tape notes, for that agent:
  - a client's requests that have not yet ended (not those ended and still settling, within `SETTLE_NANOS`);
  - a dealer's live quotes;
  - the time.
- **Answers.** From then until 30 s of simulated time have passed, every `QuoteStatusEvent` to the agent that carries a `statusRequest` is an answer, whatever id it names. That avoids a race with the recorder's report of the ask, which may come after its answer. An answer is not handled as a report unasked, so a 6 in it does not also end the request as `expired`.
  - A client's answer is classified as the requester classifies it (F-005 R-18): a quote shown, a priced quote not shown, or the request.
  - A dealer's answer is about its quote when it names one of its quote ids.
- **Recovered and lost.** 30 s is longer than any `status_wait` a bundle sets.
  - A client's noted request is *recovered* at the first answer 0 about it or any of its quotes. It is *lost* when the 30 s end without one, whether or not an answer said 4, 6 or 7 about it, as the agent loses it at the end of its wait.
  - A lost request is ended with the outcome `expired`, as the market ended it, at the moment of its loss.
  - A recovered request goes on and ends as any other.
  - A noted request not yet decided when the same client asks again in its instrument is lost then, and ended `expired`. A client that asks again has already lost the request at the end of its `status_wait`, which is shorter than the tape's 30 s. Without a noted request, asking again still ends the open one `forgotten`, as before. An answer 4, 6 or 7 about the request itself, after it is recovered, ends it `expired`, once, as the agent ends it; and a tradeable quote an answer 0 reports that the client was not shown can be accepted, and is followed like a quote shown, without counting as one.
  - The recorder tells the tape of each status request sent, so that a business reject of one is not taken for a request's or held as unmatched.
  - A dealer's noted quote is *recovered* at an answer 0 naming it. It is *lost* at any other answer naming it, at the dealer's withdrawal of it, or when the 30 s end without one, and is no longer live.
  - A noted item that ends otherwise before it is decided (a fill, a `QuoteResponse` other than a counter, a refusal, or a report unasked that ends it) is counted neither way, as the agent counts it. From T-0123 a counter (`QuoteRespType` 2) leaves the dealer's quote live, as the agent keeps it ("The report: covers and the dealers' spreads").
  - Each is counted for its instrument in the interval it is decided.
- **What the counts leave out.**
  - A quote reported in an answer is not counted in `quotes_shown`, on the tape as for the agent: it repeats what the venue shows.
  - A dealer's re-answer to an invitation taken up is a quote on an invitation already quoted, so it counts as `revisions`, as the agent counts it `revised`.
  - A refused ask's fallback pass counts as `passed` on both sides, and its request is lost on both.
- **Columns.** The four counts go into `report-rfq.csv` and the intervals file as four columns appended at the end (`requests_recovered`, `requests_lost`, `quotes_recovered`, `quotes_lost`). `report.txt`'s RFQ line gives their totals.
- **Checked against the agents' counts** in `RfqReconnectSmokeTest`:
  - `requests_recovered` and `requests_lost` against the requester's `requestsRecovered` and `requestsLost`;
  - `quotes_recovered` and `quotes_lost` against the dealer's `quotesRecovered` and `quotesLost`.

  They differ by design in four cases:
  - The agent's `status_wait` ends before an answer that the tape takes within its 30 s.
  - An agent stops during its wait. Its counts stand, but the tape counts the quotes it withdraws at stop as lost.
  - The run ends within 30 s of a reconnect. The tape decides nothing still noted, while the agent may already have counted it lost.
  - A second drop comes during the wait, so the dealer cannot withdraw a quote no answer reported live. The agent keeps the quote for its next recovery, while the tape counts it lost at its 30 s.

  A run whose answers come within `status_wait`, and that does not stop or end during a recovery, has none of these.

*Sessions dropped* (Built, T-0131).
- **The settings.** Every population sets `session_drops_per_hour: 0.002`, F-008 R-15's estimate of about once in 20 trading days of 23 hours a session. The RFQ kinds keep the default `status_wait`, 5 s.
- **What a run expects.** Over the run's 2h15m of simulated time the 25 agents expect 25 × 0.002 × 2.25 ≈ 0.11 drops. With the bundle's seed the run most likely has none, and the report then shows no recovery, which is what a real 2h15m would most often show.
- **What a drop would show.** Little, even when one comes.
  - **The back-off outlasts the request.** The reconnect's back-off starts at 1 s of wall time (F-003 R-10), which at the run's rate of 5 is 5 s of simulated time or more. The market's quote window is 5 s and its selection timeout 5 s more. So a request open at a drop has most likely ended before the agent asks, and is lost. A dealer's quote is withdrawn at its disconnect, and its invitation has most likely ended too.
  - **What falls short.** This is a limit of compressing wall-clock reconnects into simulated time, and the run records it as falling short: a real reconnect takes a second or two of a real window.
  - **Where the recovery is shown.** `RfqReconnectSmokeTest`, with a window longer than the back-off.

*Release 0.1.28* (Built, T-0131). The build moves to market release 0.1.28 (`market.version`), the first with T-0363's answers to `QuoteStatusRequest`.
- **The bundles.** Every bundle that launches a market names 0.1.28 (`BundleReleasesTest`). Every `market.yaml` sets the two settings 0.1.28 adds:
  - `market.rfq.quote-type.request-default`: `TRADEABLE`, its default, in Treasury Off-the-Run Mini, whose dealers quote firm. In the bundles with RFQ off, `INDICATIVE`, matching their `default-value`, as before 0.1.28, so that the release does not warn at start-up of a request default its quote default would refuse.
  - `market.rfq.restart.open-rfqs: END`, its default, which has no effect in Topology A.
- **The documents.** `CLAUDE.md`, build-and-test.md and dependency-management.md name 0.1.28.
- **0.1.28's other changes, as they reach the simulator:**
  - RFQ ExecIDs are numbers now. The simulator reads them as text.
  - A request without `QuoteType` asks for tradeable quotes, which the dealers send.
  - Invitations carry `QuoteType` 1, which the dealer reads as tradeable.
  - One more report per open request answers a `QuoteStatusRequest`, which the agents take as R-18 has it.
  - `market-settings.json`'s `market.instruments` entry gains `fields`, which the simulator's `MarketSettings` does not read: it checks only the top-level keys.

*Release 0.1.30* (T-0119). The build moves from 0.1.28 to market release 0.1.30, the first that takes RFQ lists (its T-0355) and their named dealers (T-0379); 0.1.29 came between.
- **The bundles.** Every bundle that launches a market names 0.1.30 (`BundleReleasesTest`), and every `market.yaml`, the tests' fixture's included, accounts for the 28 settings the two releases add and the 4 they remove (`validate --market-config`: 435 settings, each set, left out or written by the simulator):
  - set to the release's defaults, each with a comment: the order-entry engine's message buffers (16 KB), audit's feeds and records, the RFQ trade print's mark on market data (MDMkt RFQ), the per-session throttle's action, disconnection, queue and FIX 5.0 extension (the throttle is off, `rate-limit.enabled: false`; `rate-limit.session.disconnect.enabled: false` takes the place of `rate-limit.firm.enabled`, which was false), the mass-cancel weight, an RFQ's best-execution record (64 quotes), the dealers a request may reach (1 to `max-dealers`), what a dealer's risk refusal does to its quote (kept), and the list settings (`PER_LINE`, 50 lines, the list's id in `RFQReqID`, only invalid lines refused), except in Treasury Off-the-Run Mini, below;
  - left out, with the reason: the drop copy's two trade sub-types (drop copy is off), and a list's own quote window and selection timeout (unset, a line takes its security's, as a single request) except in the Mini;
  - removed: the four `rate-limit.firm.*` settings, gone from 0.1.30. The cancel weights stay at 1.0 as written, though the release's default is now 0: the throttle is off.
- **0.1.29's and 0.1.30's other changes, as they reach the simulator:**
  - **An RFQ trade is checked against both sides' risk limits** (0.1.29, its T-0308), as an order is. The bundles set no limit (`market.risk`, 0). The integration tests' fixture market limits positions to 1,000,000 for its stock smokes, which refused the RFQ tests' bond trades of 5,000,000 (found moving to 0.1.30; the acceptance was refused, `ExecutionReport` 150=8), so the RFQ tests now start it with those limits off (0), as the bundles have them.
  - **A request names the dealers it asks, or asks all** (0.1.29, T-0311); until T-0122 the simulator named none, so every logged-on dealer was invited as before (from T-0122, "Dealer selection", below). A requester's own firm is never invited: the simulator gives each agent a firm of its own, so no dealer is lost to it.
  - **RFQ trades reach every downstream consumer** (0.1.29, T-0307): they are printed on market data, marked MDMkt (275) `RFQ`. No RFQ agent subscribes to market data, and Treasury Off-the-Run Mini has no other agent, so no print reaches the report's book figures.
  - **The message-rate throttle is per session** (0.1.30, T-0375); off in every bundle.
  - **A best-execution record for every RFQ** is kept in the market's audit (0.1.30, T-0309). The simulator does not read it.


*Dealers* (Built, T-0122; R-08, AC-20).
- **The files.** Two more files, rewritten at each report over the whole run, by dealer rather than by security: `report-rfq-dealers.csv`, a row per dealer agent (`dealer`, its agent id; `population`; `party_id`; `invitations`, `list_lines`, `quoted`, `declined`, `won`; `quote_ratio`, quoted over invitations; `hit_ratio`, won over quoted), and `report-rfq-panels.csv`, a row per client and dealer it named (`client`, `client_population`, `dealer`, `named`, the client's requests and lines naming it; `client_requests`, its requests and lines sent; `share`, named over client_requests). `report.txt`'s RFQ paragraph adds the mean dealers named a single request and a list, and the dealers' invitations from fewest to most.
- **How it counts.** The dealers' side comes from what the tape counts for `report-rfq.csv` already, now kept per dealer too: an invitation the first time a dealer is told of a `QuoteReqID` and instrument, quoted at its first quote on it, declined at its decline, and `list_lines` the invitations that are a list's lines. `won` is the invitations with a fill to the dealer on one of its quotes for it, followed as "Reconnects" follows a dealer's quotes, each invitation counted once however many parts it fills in. The clients' side comes from the recorder: each `requestQuote` and `requestQuoteList` call names its dealers (F-003 R-27), each line counted for each dealer it names. A party id is turned back into its dealer agent by the parties the run gives the tape (F-009 R-10); one no agent has is reported under the party id itself, with no population.
- **Checked against the agents' own counts** (`RfqDealerSelectionSmokeTest`, under the exclusions `RfqAgentsSmokeTest` has): a dealer's `invitations` is its `invited` plus `declined`, as `report-rfq.csv`'s; `quoted` its `quoted`; `declined` its `passed` plus `declined`; `won` its `won`; and a client's `named` for a dealer is the requester's `record(partyId).named()`, counted as it sends, exactly. The record's invitations and credit are checked apart, in `RfqRequesterAgentTest`.

*Dealer selection* (Built, T-0122, R-14, F-005 R-20).
- **The dealers.** 10, by the same three appetites as before: 4 keen (passing on 10% of requests), 4 steady (30%) and 2 selective (50%), each as #116's. Twice as many as before, so that a client asking 3 to 5 is choosing: Riggs et al.'s clients asked a few of 20 (F-005 R-20).
- **The clients.** Each has a panel of 6 of the 10 (their median client asked 6 of 20 over a month: the count, not the share, F-005 R-20), drawn from its own random stream, its first dealers favoured (`panel_concentration: 1`: the first weighs twice the second; drawing 3 to 5 without repeats, with an even record, ranks 1 to 6 are named about 94, 81, 69, 60, 52 and 45% of the time) and its record counting in full (`record_weight: 1`). It asks from 3 to 5 a request (`dealers_per_request_min: 3`, `_max: 5`, the same for every security, as no figure gives them by security or size), one set for a list.
- **What to expect.** A mean of 4 dealers named a request, against just over 4 in their data. A keen dealer answers 9 times in 10, a selective one 5, so a client's record favours its keen dealers: its keen panel dealers should be named more often than its selective ones of the same rank. Quotes per request fall from 3.69 (five dealers asked) to about 4 × the named dealers' answer rate, near 3, and the hit ratio a little with them. Each dealer is asked by the clients whose panels hold it: about 12 of the 20 on average.
- **The market.** `FULL_DISCLOSURE`, so that each quote names its dealer (above). The bounds on dealers a request may name stay the release's (`dealers-per-request` 1 to `max-dealers`); no venue figure was found for a Treasury platform's, and Bloomberg's swap facility's five (Riggs et al.) is what the clients keep to themselves.
- **The deployment.** Unchanged: the market is launched, so each dealer's party id is the firm id the simulator writes (F-009 R-10).

*Release 0.1.31* (Built, T-0122). The build moves from 0.1.30 to market release 0.1.31, the first that names the dealer on the quotes it shows a client (its T-0313, soliscode/soliscode-market#313).
- **The bundles.** Every bundle that launches a market names 0.1.31 (`BundleReleasesTest`), and every `market.yaml`, the tests' fixture's included, accounts for the two settings it adds and the one it removes: `rfq.anonymization.min-dealers` set to 1, its default; `rfq.dealer-feedback` set to `TRADED_AWAY` in the Mini, which had `done-away-notification: true`, and to `NONE` in the bundles with RFQ off, which had it `false` and so keep what a losing dealer was told before (RFQ is off there, so nothing reads it); `rfq.done-away-notification` removed.
- **The integration tests.** `RfqConnectorSmokeTest`, `RfqAgentsSmokeTest`, `RfqListsSmokeTest` and `RfqReconnectSmokeTest` start the market with `--market.rfq.done-away-notification=true`, a key 0.1.31 refuses at start-up; each moves to `--market.rfq.dealer-feedback=TRADED_AWAY`, what it meant.
- **0.1.31's other changes, as they reach the simulator:**
  - **Disclosure.** Under `FULL_DISCLOSURE` an invitation names the client (PartyRole 13 inside `NoRelatedSym`) and the fills name the other side (35 to the client, 17 to the dealer). The connector reads none of them but the quote's dealer (F-003 R-27).
  - **What a losing dealer is told is unchanged for every bundle.** 0.1.31 makes it a level (`dealer-feedback`) and changes its default, and the bundles set the level each had: `TRADED_AWAY` is what `done-away-notification: true` did, a dealer that never quoted told by `QuoteStatusReport` 6 "Done away" under the venue's own RFQ id as `QuoteID` (as since 0.1.27), which the dealer agent ignores, as it owns no such quote (F-005 R-17), and the tape holds a while and lets go; `NONE` is what `false` did.
  - **An anonymous request needs `min-dealers` dealer firms.** The bundles keep 1, so nothing changes.

*Two-way* (Built, T-0124, R-14, F-005 R-21).
- **The clients.** `two_way_share: 0.15` at `two_way_reference_size: 5000000` and `two_way_reference_bid_offer_bps: 2.72`, the table's median `rfq_spread_bps`; `two_way_size_power: 0.5` and `two_way_bid_offer_power: 0.5`; `bid_offer_bps: { column: rfq_spread_bps }`. In the table size goes with time to maturity ($10 million to 5 years, $5 million to 10, $2 million beyond) and bid-offer with duration and age, so they partly pull against each other: the chance runs from 11% (the shortest note, $10 million at 0.78 bp) to 34% (an old 30-year bond maturing in 2031, $10 million at 7.1 bp), about 17% of single requests on average. Lists stay one-way. Tradeweb's request-for-market is about 45% of its European rates flow, mostly swaps (F-005 R-21); Treasuries' D2C trade is mostly one-way, and the share is set well below, an estimate.
- **The dealers.** Every population `two_way_premium: 0.25`: a two-way quote's sides are each a quarter further from the dealer's estimate than its one-way quote for the size, so its width is 2.5 times the one-way half spread. No figure was found (F-005 R-21); practitioners describe the premium as small, and a dealer's one-way quote is the side it is asked, already priced for it.
- **What to expect.** About 3,700 of the run's 22,000 single requests two-way, more of them in the long bonds. Before rounding, a two-way quote's width is 2.5 times the one-way half spread, 1.25 times the one-way spread; each price rounds a tick away from the dealer's estimate, so the width is about (2.5h + 1 tick) / (2h + 1 tick) of the one-way spread, h the half spread the dealer quotes in ticks: near 1.25 where h is many ticks, and about 1.1 at the short end, where h is under a tick. A two-way request trades less often than a one-way one: its best quote on the client's side is the one-way quote widened by the premium, so fewer are within the client's `max_cost` (0.6 of the table's bid-offer, 1.2 half spreads). At the short end, where the dealers' learnt spread leaves a one-way quote at the one-tick floor, already 1.15 to 1.2 times the target from value with a hit ratio of 0.65 to 0.74 (T-0122's run, below), a two-way side lands about 1.35 ticks from value, past the client's limit: most short-end two-way requests should be passed on.
- **The market.** `show-size-to-dealers: true` (release 0.1.32's default): the dealers are told the size, as the platforms show it; the dealers' `reference_size` stands for a hidden size, which no bundle uses. `execution-mode: EXPLICIT` already: release 0.1.32 refuses a two-way request under `AUTO_BEST`.

*The report: two-way* (Built, T-0124, R-08, AC-21).
- **What the tape takes in.** `RfqTape.requested` marks a two-way request (`RfqRequest.twoWay()`) and counts it in `two_way_sent` as well as `sent`; its end as refused, quoted or traded counts in `two_way_refused`, `two_way_quoted` and `two_way_traded` as well as the single requests' columns. A quote shown for it counts as shown (in `quotes_shown`, `two_way_quotes_shown` and the quotes the request drew) when it is tradeable and has both prices, as the tape cannot know the client's side, and adds its width, (offer − bid) / value in bp, to `two_way_width_bps`; it does not add to `quoted_to_value_bps`. A fill of it is taken on the side the client's fill reports, which is what moves its position (a market that traded it on the wrong side, as 0.1.31 did, is then seen, not hidden), and adds to `two_way_traded_to_value_bps`, not `traded_to_value_bps`: so `quoted_to_value_bps` and `traded_to_value_bps` stay the one-way requests', as earlier runs measured them. A dealer's first two-way quote on an invitation (`DealerQuote.twoWay()`) counts in `two_way_dealer_quoted`. In an answer after a reconnect, a quote of a two-way request not yet shown is one with both prices, as a one-way one is one with a price on its side. A two-way line of a list is not counted as two-way, nor its quotes shown: no agent sends one (F-005 R-21).
- **Columns.** `report-rfq.csv` and the intervals file append `two_way_sent`, `two_way_refused`, `two_way_quoted`, `two_way_traded`, `two_way_hit_ratio`, `two_way_quotes_shown`, `two_way_dealer_quoted`, `two_way_width_bps`, `two_way_traded_to_value_bps` and `one_way_spread_bps` (twice `quoted_to_value_bps`, the one-way quotes' mean distance from value: their bid-offer, were the dealer to quote both sides alike). `report.txt`'s RFQ paragraph adds the two-way requests as a share of single requests, the two-way and one-way hit ratios, and the medians by security of the two-way width and of its ratio to the one-way spread.
- **Checked against the agents' own counts** (`RfqTwoWaySmokeTest`): summed over securities, `two_way_sent` is the requesters' `twoWaySent`, `two_way_traded` their `twoWayTraded`, and `two_way_dealer_quoted` the dealers' `twoWayQuoted`, exactly; the width and the fill's side checked against the prices and sides sent in `RfqTapeTest`.

*Release 0.1.32* (Built, T-0124). The build moves from 0.1.31 to market release 0.1.32, the first to trade a two-way request on the side the requester names (its T-0312, soliscode/soliscode-market#312), with RFQ counters (T-0357), partial sizes (T-0358) and timers set by the client and dealer (T-0361).
- **The bundles.** Every bundle that launches a market names 0.1.32 (`BundleReleasesTest`), and every `market.yaml`, the tests' fixture's included, sets the four settings it adds, each at its default: `rfq.show-size-to-dealers: true`, `rfq.min-quote-size: 0`, `rfq.quote-life: PAST_CLOSE` and `rfq.quote-window.min-timer-seconds: 0`.
- **0.1.32's other changes, as they reach the simulator:**
  - **An acceptance's `OrderQty` is read**, and must be at most the quote's size. The requester accepts for its request's size, and the dealers quote it (`EXACT`), so nothing changes.
  - **A one-way acceptance's `Side` is checked** against the request's. The connector sends the request's side, so nothing changes.
  - **A quote without a size is for the requested size.** The dealers always state one.
  - **Counters, partial sizes and the client's and dealer's timers** are new in the market and were used by no bundle (`allow-negotiation: false`, `EXACT`, and no `ExpireTime` or `ValidUntilTime` sent): the simulator's #121, #126 and #129. Treasury Off-the-Run Mini counters from T-0121 (below).

*Counters* (Built, T-0121, R-14, F-005 R-22).
- **The clients.**
  - `counter_share: 0.4` at `counter_reference_size: 5000000` and `counter_reference_bid_offer_bps: 2.72` (the table's median `rfq_spread_bps`, as two-way's), with `counter_size_power: 0.5` and `counter_bid_offer_power: 1`. Illiquidity counts more than size: counters are a less-liquid-bond practice (F-005 R-22).
  - Given a best quote within the margin, the chance runs from 16% (the shortest note, $10 million at 0.78 bp) to 100% (from 4.8 bp at $10 million, as the old 30-year bond maturing in 2031 at 7.1 bp, 6.8 bp at $5 million, and 10.8 bp at $2 million, the long end), 54% on average over the table, 42% for a list's line at half the size.
  - `counter_margin_bps: { column: rfq_spread_bps, times: 0.3 }`: a client counters only a best quote within 0.3 of the table's bid-offer past its limit, itself 0.6 of the bid-offer from its estimate. Further out it passes, as before.
  - `counter_fraction: 0.3`: 30% of the way from its limit to the quote (halfway in the first two runs, below).
  - `bid_offer_bps` is already given, for two-way.
- **The dealers.** Every population `counter_min_edge_bps: { column: rfq_spread_bps, times: 0.35 }`: a dealer accepts a counter that leaves it at least 0.35 of the table's bid-offer from its estimate, skewed by its inventory, and otherwise re-quotes at that limit with `counter_requote_probability: 0.5`, or declines. The edge was set just inside the half spread the dealers learn to quote, about 0.4 of the bid-offer at the wide end (T-0122's and T-0124's quoted-to-target ratios of 0.75 to 0.9 there), in the hope that a re-quote at the limit would be a tick or more better than the quote there; with the client's counter 30% of the way to the quote, it has a dealer decline about two in five of the counters it does not accept. The two earlier runs, at a quarter and at three tenths of the bid-offer with counters halfway (`runs/t0121/`, `runs/t0121b/`, below), accepted more. No setting tried brought a deliberate re-quote: "Measured with counters", below, says why.
- **The market.** `allow-negotiation: true`. `negotiation-timeout-seconds: 10`, the dealer's window to answer: the Tradeweb patent's 10 s (F-005 R-22), against the dealers' 500 ms mean delay, so a counter expires unanswered about once in e^20. The window runs on the venue's clock, which a launched market runs at the scenario's rate (`RfqConfiguration`'s `venueClock`, T-0218, "Accelerated runs" above), so it is 10 s of simulated time, as the dealers' delay is. The release's 0, the selection timeout's 5 s, would serve as well; 10 s is explicit. Under `LIVE` presentation a counter is taken while quoting is open, as the clients choose at 3 s, before quoting closes at 5 s.
- **What to expect.**
  - **How often.** A client counters only what it would have passed on. In T-0124's run the clients passed on about 17% of the requests that were quoted and not refused (2,067 of about 12,200), most at the short end, where the dealers' one-tick floor leaves quotes past a client's limit, and few beyond. If about half of those passed are within the margin, at the average chance of about a half, about 4% of quoted requests are countered. By security the two pull apart: the short end has the most quotes in the margin but the lowest chance, and the long end the reverse. So the rate should be a few percent in each, not rising steeply with the bid-offer as the chance does.
  - **How dealers answer** (as first expected, at a least edge of a quarter of the bid-offer and counters halfway). A countered quote was past the client's limit, so the counter's price is about 0.6 to 0.75 of the bid-offer from the client's estimate. The dealer's estimate differs from the client's by their observation noise, and the dealer needs only a quarter of the bid-offer. So most counters should be accepted. Of the rest, beyond the short end, about half were expected to be re-quoted and half declined. At the short end, where a quote is a tick or two from value and the counter a tick inside it, a re-quote at the dealer's limit is never a tick better than its quote, so the dealer accepts or declines and never re-quotes. A re-quote is always past the client's limit (F-005 R-22, "Re-quoted"), and within the margin it countered within, so it trades unless a better quote within the limit is live. The runs bore out the acceptances and the short end, and not the re-quotes beyond it ("Measured with counters").
  - **The improvement.** Part of the distance from quote to limit, a tick or so at the short end, less than a tenth of the bid-offer in bp of value beyond.
  - **None of these figures is published** (F-005 R-22). The run checks the design's own arithmetic, not the market's behaviour.

*The report: counters* (Built, T-0121, R-08, AC-22, AC-23).
- **What the tape takes in.** `RecordingConnector` tells the tape of a client's `counterQuote` (the quote it names, the counter's id and price), and of a dealer's `acceptCounter`, `declineCounter` and a `sendQuote` whose `DealerQuote` answers a counter, each with its instrument.
  - A client's counter counts in `counters_sent` for its request's security. The tape notes it on the request's record with the countered quote's price, shown to the client and kept on the record (above), and claims the counter's id as the request's acceptance id (`byAcceptance`), as `accepted` does, so that the client's fill under it is the request's trade: counted traded, in `rfq_volume` and the traded edge, as an acceptance's fill is.
  - A dealer's answer counts in `counters_accepted`, `counters_requoted` or `counters_declined` for the security it names, in the interval in which it is sent.
  - `counters_unanswered` is `counters_sent` less the three, over the run, in `report-rfq.csv` only. In the intervals file it is left empty: a counter sent near the end of one interval and answered in the next would make one interval's figure too high and the next one's negative.
  - A client's fill under a counter's id adds (countered price − fill price) to `counter_improvement_bps`, in bp of the value and signed for the client (lower buying, higher selling). A fill on a quote shown that names the client's counter (`QuoteEvent.counter`) adds its improvement against the countered price to `requote_improvement_bps`.
  - `countered_share` is `counters_sent` over the security's single requests and lines sent.
  - A list's line is counted as a single request is; the tape attributes each by its instrument.
- **Columns.** `report-rfq.csv` and the intervals file append `counters_sent`, `counters_accepted`, `counters_requoted`, `counters_declined`, `counters_unanswered`, `countered_share`, `counter_improvement_bps` and `requote_improvement_bps`. `report.txt`'s RFQ paragraph adds the run's counters, the share countered, the answers, and the two improvements.
- **Checked against the agents' own counts** (`RfqCountersSmokeTest`). Summed over securities:
  - `counters_sent` is the requesters' `countersSent`;
  - `counters_accepted`, `counters_requoted` and `counters_declined` are the dealers' `countersAccepted`, `countersRequoted` and `countersDeclined`, exactly;
  - the requesters' `countersAccepted` equals the dealers' (each accepted counter traded);
  - the improvement is checked against the prices sent in `RfqTapeTest` (AC-23).

*Covers* (Built, T-0123, R-14, F-005 R-23).
- **The market.** `dealer-feedback: COVER` (it was `TRADED_AWAY`), decided with the user on 2026-11-12: the dealer of the best other firm quote standing at the trade on the side traded is told it was the cover (`QuoteResponse` 4), every other losing dealer with a live quote that the request was traded away (5), and none is told a price. This is what the platforms tell (F-005 R-23, "The figures"). `BEST`, which adds the traded price, tells losing dealers more than the platforms do, and no bundle uses it; the integration test does (F-003 AC-71, F-005 AC-38).
- **The dealers.** Every population `cover_weight: 0.5`: a cover narrows a dealer's spread by half as much as being traded away, at the same `learning_rate: 0.02`. No `price_weight`: the market sends no price. A win widens it as before; the winner is not told the cover (F-005 R-23, "What is left out").
- **What to expect.**
  - **How often.** A request that trades has a cover whenever another firm quote stands at the trade: nearly always where two or more were shown, as the clients choose at 3 s, after nearly every quote is in, and quoting closes at 5 s. So `covered_trades` should be nearly all the trades of requests shown two quotes or more, and the dealers' covers summed should equal it. A traded request shown about 3.7 quotes leaves one cover and about 1.7 traded away, so about a third of the dealers' losses on traded requests should be covers.
  - **The spreads.** Losses push the multiplier down by r for a traded away and r/2 for a cover. A traded request gives one win (+r), one cover and about 1.7 traded away: −2.2r against +r, where it was −2.7r (F-005 R-23, "What follows"). So the spreads still drift down, towards `spread_multiplier_min` (0.5), about 30% more slowly (net −1.2r against −1.7r a traded request). In T-0121's run (`runs/t0121c/`) the quotes' median distance from value fell from 1.12 of the table's target in the first quarter-hour to 0.80 at 45 minutes, flattening near 0.70 over the last three quarter-hours, and the trades' median over the run was 0.72; this run should fall less far over the same 2h15m. The run measures it by security (`quoted_vs_target`, `traded_vs_target`, against T-0121's) and by dealer (`report-rfq-dealer-intervals.csv`, new). Settling above the floor would need `learning_rate` or `spread_multiplier_min` changed, a calibration for the user.
  - **The cover's distance.** The quotes differ by the dealers' estimates (each sees value with half a basis point of noise, once a second, filtered), their skews, and rounding to the tick, 1/256 of a point (of percent of par), about 0.4 bp of value. The second-best of three such quotes lies about 0.85 of their standard deviation from the best, so the cover should be a few tenths of a basis point behind the winner, and level with it (0) where two dealers round to the same tick, most often at the short end. No published figure for the distance in Treasuries was found (F-005 R-23).

*The report: covers and the dealers' spreads* (Built, T-0123, R-08, AC-24, AC-25).
- **The cover, from the client's side.** At a client's fill on a request or a list's line, the tape takes the request's quotes shown that are tradeable, still live (not reported removed or expired, and not the one traded) and have a price on the side traded, and the best of them, lowest offer on a buy, highest bid on a sell, is the cover. It counts the trade in `covered_trades` and adds (cover − fill) on a buy, or (fill − cover) on a sell, in bp of the value, to `cover_distance_bps`, the mean: so the distance is 0 or more when the client took the best quote. A trade with no other live quote has no cover and counts in neither. On a two-way request the side traded is the fill's. A counter's fill (R-22) is the countered quote's trade, its cover the best other live quote as for any. This is the market project's venue's own definition of the cover (its "What losing dealers learn"), from what the client was shown, so a quote revised or withdrawn on its way to the client may be counted where the venue had already dropped it.
- **The dealers' side.**
  - The tape counts a `QuoteResponseEvent` 4 or 5 to a dealer naming one of its quotes on an invitation that it has not withdrawn, in `covered` or `traded_away` for that dealer: the agent's own rule (F-005 R-23), less a quote lost at a reconnect, which the market does not name after it.
  - A counter on a dealer's quote (`QuoteResponse` 2) no longer ends the quote's record, as any `QuoteResponse` did until T-0123: the quote stands at the market until the counter is answered, and the agent keeps it live, so a cover or traded away on it after a declined counter is counted, and a quote countered and unanswered at a reconnect is noted and decided as any live quote ("Reconnects"), not left out.
  - A cover or traded away that reached the tape before the recorder told of the quote (a trade between the dealer's call returning and the recorder's report of it) is not counted, unlike a status report or fill, which are held for it; no run has been seen to have one.
  - At each quote a dealer sends, and each side of a two-way one, it adds the distance from value on the dealer's side, (offer − value) or (value − bid), in bp of the value, the value read as for the clients' quotes, to the dealer's `spread_to_value_bps`, the mean of its quotes, over the run and over the interval.
- **Columns.** `report-rfq.csv` and the intervals file append `covered_trades` and `cover_distance_bps`. `report-rfq-dealers.csv` appends `covered`, `traded_away` and `spread_to_value_bps`. A new file, `report-rfq-dealer-intervals.csv`, appended at each interval as the intervals file is: `from_s`, `to_s`, `dealer`, `population`, `quotes` (quotes it sent, revisions and re-quotes included, each counted once whatever its sides), `won`, `covered`, `traded_away`, `spread_to_value_bps`, a row per dealer that quoted or was told an outcome in the interval. `report.txt`'s RFQ paragraph adds the trades with a cover, the cover distance by security, the dealers' covers and traded-aways, and the dealers' spreads to value, by dealer, over the run and over the last interval in which a dealer quoted (quantiles, as its other lines; the run's last interval may be a moment in which fills come and nobody quotes).
- **Checked against the agents' own counts** (`RfqCoverSmokeTest`; the Mini's run checks the report's two sides against each other, as it prints no agent's counts): each dealer's `covered` and `traded_away` are its `covered` and `tradedAway`, the rules being the same (a run with a reconnect may differ by the outcomes that crossed it); `covered_trades` summed over securities is the dealers' `covered` summed, where no quote is revised or withdrawn during a request (the test's dealers revise none); the cover distance is checked against the prices sent in `RfqTapeTest` (AC-25).

An RFQ trade is also a trade between two agents, counted in `report.csv` from the buyer's fill like any other.

**What it models, approximates and leaves out:**

| Dealer-to-client RFQ in off-the-run Treasuries | In the bundle |
|------------------------------------------------|---------------|
| Clients ask several dealers for a price in a size, and trade with the best | **Modelled**: one-way requests, accepted explicitly; until T-0122 each to every dealer, from it to the dealers the client chooses (next row) |
| A client chooses its dealers | **Modelled** (T-0122): 3 to 5 from a panel of 6 of the 10, by relationship and its record of their answers and prices (F-005 R-20); until T-0122 every dealer was invited |
| Dealers decline by appetite and inventory | **Modelled**: by a probability each, and an inventory limit |
| A client counters a quote, and the dealer accepts, re-quotes or declines | **Modelled** (T-0121): sometimes, within a margin of the client's limit, more for less liquid securities and larger sizes (F-005 R-22); every figure an estimate, as none is published |
| Losing dealers learn the cover; the winner learns the cover price | **Modelled** for the losers (T-0123): the cover dealer is told it was the cover and the others traded away, and each narrows its spread by what it is told (a cover half as much); **left out** for the winner, which FIX 4.4 has no field to tell, and which learns from its win alone (F-005 R-23) |
| Dealers hedge in the on-the-run book or futures | **Left out**: they skew by inventory only |
| Prices by yield, 32nds; sizes in face value | Prices in percent of par to 1/256, quantities in face value (Treasury OTR's conventions) |
| Disclosure to the dealers of who asks | **Approximated** (T-0122): the market discloses both sides (`FULL_DISCLOSURE`), and the clients use the dealer named on each quote; the dealers are told who asks but do not read it, and price every client alike |
| An instrument tradeable only by RFQ | **Modelled**: `trading-mode: RFQ` on every security (`each-instrument:`); the market refuses orders on it, and a request on one in its default mode, `ORDER`. The release's settings list does not name `trading-mode` ([soliscode/soliscode-market#354](https://gitlab.com/soliscode/soliscode-market/-/work_items/354)), so R-06a cannot check it |
| Real prices and spreads | **Approximated** from the auction record, as above |
| Streams, request-for-stream, portfolio and list trades | **Left out** |
| Two-way requests | **Modelled** (T-0124): a client asks two-way at a chance rising with size and bid-offer, about 17% of single requests, and trades the side it wanted; the dealers quote both sides a quarter wider, skewed by inventory ("Two-way", above). Lists stay one-way |

**Measured** (2026-11-02, release 0.1.27, `up` on `scenarios/treasury-off-the-run-mini` at a time rate of 5, `runs/t0116/`): 8,100 s of simulated time, 16:30 to 18:45 New York time, in 1,620 s, exit 0, at most 0.35 s of simulated time behind its pace, at a load average of 16 rising to 49 from other work on the machine. A first trial of 10 simulated minutes kept within 0.30 s at a load of 11 to 18. Nothing was logged at WARN or ERROR, and the report matched every client event (`unmatched: 0 request record(s), 0 fill(s)`).
- **The day.** 24,236 requests, about 3 a simulated second throughout, as set: 12,264 traded, 1,238 passed, 26 expired, 10,708 refused, none forgotten or open at the end. $81.8 billion of face value traded, every security trading. Quotes per request 3.68 (3.4 expected from the dealers' appetites, more as the dealers' inventory limits rarely bind); hit ratio 0.907 (a median 0.97 by security, 0.65 at the least).
- **The close and the open.** Every request from the 17:30 close to the 18:30 open was refused (`QuoteRequestReject`), about 900 each five minutes, and the end of day ran for every security ("closed for 2026-10-28; its Day orders are cancelled"). At the open the dealers quoted again at once: 862 trades in its first five minutes, as many as before the close. Both changes show in the report about a minute before 17:30 and 18:30: the market's clock starts at 16:30 when the market starts, and the run's own clock some seconds later, when its agents have connected.
- **Against the table.** Quotes shown were a median 0.77 times half the table's RFQ spread from value (0.62 to 1.20 by security), trades 0.60 (0.53 to 0.84): a trade is the best of about 3.7 quotes, so below the average quote.

| From | Sent | Refused | Traded | Passed | Expired | Quotes a request | Hit ratio | Quoted / target | Traded / target |
|------|------|---------|--------|--------|---------|------------------|-----------|-----------------|-----------------|
| 16:30 | 873 | 0 | 685 | 171 | 1 | 3.67 | 0.80 | 1.12 | 0.93 |
| 16:45 | 846 | 0 | 735 | 109 | 0 | 3.71 | 0.87 | 0.88 | 0.71 |
| 17:00 | 935 | 0 | 877 | 58 | 1 | 3.72 | 0.94 | 0.72 | 0.53 |
| 17:20 | 934 | 0 | 877 | 52 | 1 | 3.69 | 0.94 | 0.68 | 0.50 |
| 17:25 | 886 | 186 | 677 | 31 | 9 | 3.70 | 0.95 | 0.70 | 0.50 |
| 17:30 to 18:25 | 10,723 | 10,722 | 0 | 0 | 0 | | | | |
| 18:25 | 897 | 687 | 186 | 5 | 12 | 3.60 | 0.92 | 0.66 | 0.49 |
| 18:30 | 904 | 0 | 862 | 41 | 1 | 3.67 | 0.96 | 0.68 | 0.50 |
| 18:40 | 913 | 0 | 857 | 58 | 0 | 3.66 | 0.94 | 0.68 | 0.50 |

Five-minute intervals from `report-rfq-intervals.csv`, totals over the securities and medians of their ratios; the break's rows are summed.

**Measured with recovery** (2026-11-03, T-0131, release 0.1.28, `up` on `scenarios/treasury-off-the-run-mini` at a time rate of 5, `runs/t0131/`). The run went from 16:30 to 18:45 New York time: 8,100 s of simulated time in 1,620 s, exit 0, keeping pace (no "fell behind" line), at a load average of 6 rising to 12.
- **Drops.** None, in every population (`Sessions dropped on purpose: clients 0 (skipped 0), …`). The 25 agents at 0.002 an hour expected 0.11 over the run, so the chance of none was about e^−0.11 ≈ 0.9. With no drop, no agent asked where its RFQ stood, the agents' recovery counts are all 0, and the report says `At reconnects: 0 request(s) recovered, 0 lost; 0 dealer quote(s) recovered, 0 lost`. This is the rate R-15 asks for, which in a real 2h15m most often has no drop.
- **The day.** Release 0.1.28 traded as 0.1.27 did with the same seed:
  - 24,236 requests, of which 12,292 traded, 1,213 passed, 15 expired and 10,716 were refused (the break), with none forgotten or open at the end;
  - $82.0 billion of face value traded, every security trading;
  - 3.69 quotes a request, and a hit ratio of 0.910;
  - quoted to value a median 0.77 of half the table's spread, and traded to value 0.59;
  - nothing unmatched.

  Against #116's run: 12,264 traded, 1,238 passed, 26 expired and 10,708 refused, with 3.68 quotes a request. The small differences come from the run's own timing, since the agents' decisions are seeded but the market answers in wall time.
- **The market's log.** It held only the 10,716 refusals in the break ("Instrument not available for RFQ"), the schedule's notes at start-up, and the 25 order-entry checks' "Unknown symbol" answers, as before.
- **What falls short.**
  - **No recovery in the run.** At a real rate, no drop came, so the run shows no recovery; `RfqReconnectSmokeTest` shows it against the same release. A rate high enough to show recovery in 2h15m would be one the user decided against (R-15).
  - **A drop would show little.** If a drop had come, the reconnect's wall-clock back-off at rate 5 would most likely have outlasted the request's window ("Sessions dropped", above).
  - **Nothing for the market to add.** No market issue was filed: 0.1.28 answered every status request in `RfqReconnectSmokeTest` and `RfqConnectorSmokeTest` as its contract says.

**Measured with lists** (2026-11-10, T-0119, release 0.1.30, `up` on `scenarios/treasury-off-the-run-mini` at a time rate of 5, `runs/t0119b/`). 16:30 to 18:45 New York time: 8,100 s of simulated time in 1,620 s, exit 0, keeping pace (no "fell behind" line), at a load average of 19 falling to 14 from other work on the machine. No inbound message failed to decode, nothing was logged at WARN or ERROR, and the report matched every client event (`unmatched: 0 request record(s), 0 report(s) or reject(s)`).
- **A first run that went wrong** (`runs/t0119/`, the same day). 66,845 invitations failed to decode ("Symbol (55) missing"), so the dealers missed most requests: one single request of 21,786 was quoted. Artio reuses its repeating-group decoders, and the connector, walking a `QuoteRequest`'s entries by `next()`, read past this message's last entry into one left reset from an earlier list. The connector now walks the group by its count (F-003 R-26; `ArtioInboundSessionHandlerRfqTest`). The unit tests had decoded one message each, and the first list integration test sent only lists; the mixed one (`RfqListsSmokeTest`) would have caught it.
- **The requests.** 21,786 single requests and 2,467 lists of 9.92 lines on average (24,471 lines), against the one arrival in ten set: 2,467 of 24,253 arrivals.
  - Single requests: 11,224 traded, 861 passed, 20 expired and 9,680 refused (the break), 3.69 quotes a request, a hit ratio of 0.928.
  - Lines: 12,098 traded, 1,516 passed, 167 expired and 10,689 refused (the break), 3.18 quotes a line (median by security), a hit ratio of 0.881.
  - The break refused 44% of both, as the market refuses every request from the 17:30 close to the 18:30 open; the 2,467 lists less those refused whole left 1,388 invited to the dealers whole.
  - $117.3 billion of face value traded, every security trading, against $82.0 billion in T-0131's run without lists.
- **Lines against single requests.** A line drew fewer quotes than a single request (3.18 a line, 3.69 a request), as set: the dealers pass on 20%, 40% and 60% of lines, against 10%, 30% and 50% of requests. So a line was traded a little less often (0.881 against 0.928). Quoted, a line was as far from value as a single request (a median 0.72 of half the table's spread, against 0.73); traded, it was nearer (0.48 against 0.56). A list's sides are drawn at even odds, so its other lines push a dealer's skew both ways, and the dealers' prices on a line are spread wider; the client takes the best, so it trades nearer value. Lists all on one side, which would trade further from it, are rare at even odds.
- **Dealers a list traded with.** Of the 1,388 lists invited whole, 1,373 traded at least one line: with 1 dealer 4, 2 dealers 78, 3 dealers 269, 4 dealers 582, and all 5 440. Each line goes to its best quote, and with about 10 lines and 5 dealers quoting most of them, a list's lines are spread across most of the dealers, as a client's list on a platform is when it takes the best on each line.
- **The market's log.** It held only the 20,369 refusals in the break ("Instrument not available for RFQ"), the schedule's notes at start-up, and the 25 order-entry checks' "Unknown symbol" answers.
- **What falls short.**
  - **The share and shape of lists are estimates.** No public figure for Treasuries' share of lists was found (F-005 R-19, "The figures").
  - **A list is a list of independent lines.** Real clients send lists to rebalance a portfolio, so their sides and sizes are tied to one another and to the client's positions; here each line's side is drawn at even odds, within the client's limit.
  - **A dealer weighs a list's other lines in lots, not in risk.** Lots of a 2-year note and a 30-year bond count alike (F-005 R-19), where a dealer would weigh them by duration.
  - **Nothing for the market to add.** No market issue was filed: 0.1.30 took every list and line the clients sent, invited the dealers to each whole, and answered each line on its own.

**Measured with dealer selection** (2026-11-10, T-0122, release 0.1.31, `up` on `scenarios/treasury-off-the-run-mini` at a time rate of 5, `runs/t0122/`). 16:30 to 18:45 New York time: 8,100 s of simulated time in 1,620 s, exit 0, keeping pace (no "fell behind" line), at a load average of 10 rising to 26 from other work on the machine. No session dropped (30 agents at 0.002 an hour expected 0.14), nothing was logged at WARN or ERROR, and the report matched every client event (`unmatched: 0 request record(s), 0 report(s) or reject(s)`).
- **Dealers named.** Every request and every list named 4.00 dealers on average (`report.txt`), against 3 to 5 set and just over 4 in Riggs et al.'s data. Each client named exactly its 6 panel dealers over the run, and each dealer was in 10 to 14 of the 20 clients' panels (12 expected).
- **Whom the clients asked.** A client's dealers, ordered by how often it named them, were named in a median 93, 81, 71, 61, 53 and 42% of its requests and lines (`report-rfq-panels.csv`): close to the 94, 81, 69, 60, 52 and 45% the relationship weights give alone ("Dealer selection"), so rank sets most of the choice. The record moves it towards the dealers that answer: a keen dealer was named in a mean 73% of the requests of the clients whose panel held it, a steady one 64%, a selective one 59%; so the 4 keen dealers had 47% of the invitations, against 40% of the dealers, and the 2 selective 16%, against 20%. Invitations ran from 7,550 (a selective dealer) to 14,255 (a keen one).
- **The dealers' side** (`report-rfq-dealers.csv`). Each kind quoted as often as its appetite: keen 84 to 85% of its invitations, steady 64 to 65%, selective 45%, against 90, 70 and 50% set less the passes for inventory and for lists' lines. Hit ratios, won over quoted, were 0.30 to 0.32 for the keen, 0.25 to 0.27 for the steady and 0.20 to 0.22 for the selective: with about 3 quotes a request, a quote wins about one time in three, and a dealer that quotes less often is also the one asked less.
- **The requests.** 22,041 single requests, of which 10,418 traded, 1,682 passed, 70 expired and 9,870 were refused in the break; 2,486 lists of 10.07 lines (25,031 lines), 10,945 traded, 2,642 passed, 323 expired and 11,121 refused in the break. 3.04 quotes a request (a median 3.05 by security) and 2.67 a line, against 3.69 and 3.18 in T-0119's run, when every dealer was asked; hit ratios 0.860 and 0.802, against 0.928 and 0.881. $103.8 billion of face value traded, against $117.3 billion. Of the 1,378 lists invited whole, 1,368 traded at least one line, most with 3 dealers (590) or 4 (408), and 125 with 5 or more; T-0119's traded most with 4 or 5 of the 5.
- **Against the table.** Quotes shown were a median 0.87 of half the table's RFQ spread from value, trades 0.71, against 0.72 and 0.48 for T-0119's lines and 0.73 and 0.56 for its single requests: with 4 dealers asked rather than 5, fewer of them each loss in four, so the dealers' learning narrows their spreads less, and the best of 3 quotes is further from value than the best of 3.7.
- **The market's log.** It held only the 20,991 refusals in the break ("Instrument not available for RFQ"), the schedule's notes at start-up, and the 30 order-entry checks' "Unknown symbol" answers. No request was refused for the dealers it named.
- **What falls short.**
  - **The dealers answer less often than Riggs et al.'s.** About 71% of invitations were quoted, against about 90% for requests to 3 to 5 dealers in their data. The appetites are #116's, set when every dealer was invited; a dealer on a platform answers more of what is sent to it alone, and the bundle does not raise its appetite with the client's choice. Raising the pass probabilities' complement to match is a bundle setting, not a code change, and is left for the bundle's next calibration.
  - **The figures are approximate.** They are index CDS's on two swap facilities in 2016, under a rule that a request asks at least three dealers; Treasuries have no such rule, and no Treasury figures were found (F-005 R-20). `panel_concentration` and `record_weight` are estimates.
  - **Dealers price every client alike.** The market names the client on each invitation (`FULL_DISCLOSURE`), and a dealer would tier its prices by client; the dealer agent does not read it.
  - **Nothing for the market to add.** No market issue was filed: 0.1.31 invited exactly the dealers each request and list named and named the dealer on every quote shown (`RfqConnectorSmokeTest`, `RfqDealerSelectionSmokeTest`, and this run's counts, each dealer's invitations those named).

**Measured with two-way requests** (2026-11-11, T-0124, release 0.1.32, `up` on `scenarios/treasury-off-the-run-mini` at a time rate of 5, `runs/t0124/`). 16:30 to 18:45 New York time: 8,100 s of simulated time, exit 0. It fell behind the wall clock by as much as 5.2 s (five "behind the wall clock" lines, the only WARN lines), at a load average of 57 falling to 25 from other work on the machine; T-0122's run, at 10 to 26, kept pace. No session dropped (30 agents at 0.002 an hour expected 0.14), nothing was logged at ERROR, and the report matched every client event (`unmatched: 0 request record(s), 0 report(s) or reject(s)`).
- **How often.** 3,672 of 21,725 single requests two-way, 16.9%, against the 17.2% the table's sizes and bid-offers give (`report.txt`). By security the share followed the chance set, from 7% to 36%, a correlation of 0.92 and a mean difference of −0.2 points (standard deviation 2.1, about what a few hundred requests a security give by chance): 7 to 15% for the notes maturing within 1.3 years ($10 million at under 1 bp, a chance of 11%), 36% for the old 30-year bond maturing in 2031 ($10 million at 7.1 bp, 34%), 13 to 25% for the bonds beyond 10 years ($2 million at 7 to 16 bp, 16 to 23%). Lists stayed one-way.
- **How wide.** A two-way quote's width was a median 2.94 bp of the value (1.14 to 15.4 by security), 1.19 times the one-way spread by median (1.07 to 1.34), against the 1.25 the premium gives before rounding: 1.15 at the short end, where each side's rounding to the tick adds a tick to the one-way spread and to the two-way width alike, as "What to expect" said (about 1.1), and 1.21 beyond.
- **How often traded.** The two-way hit ratio was 0.769, against 0.842 for one-way requests: by security a median 0.40 against 0.53 within 1.3 years, where a two-way side lands past the client's limit more often than the one-way quote at the one-tick floor, so most short-end two-way requests were passed on as predicted, and 0.87 against 0.97 beyond. The single requests' hit ratio, 0.829, is T-0122's 0.860 less the two-way requests'.
- **The rest, against T-0122's run.** 21,725 single requests (22,041), of which 10,070 traded (10,418), 2,067 passed (1,682) and 9,511 were refused in the break (9,870); 2,410 lists of 10.10 lines, lines' hit ratio 0.791 (0.802), unchanged as lists stay one-way. 3.01 quotes a request (3.04). Quotes shown were a median 0.89 of half the table's RFQ spread from value and trades 0.71 (0.87 and 0.71), the one-way requests' alone from T-0124. $99.7 billion of face value traded ($103.8 billion).
- **The market.** Release 0.1.32 traded every two-way acceptance on the side the client named, at the offer for a buy and the bid for a sell (`RfqTwoWaySmokeTest` checks each fill against the quote and side taken); no request or quote was refused but in the break. Its log held only the break's 20,170 refusals ("Instrument not available for RFQ: CLOSED", the 9,511 single requests and 10,659 lines the report counts), the schedule's notes at start-up and the 30 order-entry checks' "Unknown symbol" answers.
- **What falls short.**
  - **The figures are estimates.** No public figure for Treasuries' share of two-way requests, its dependence on size and liquidity, or the premium was found (F-005 R-21); the bundle's share is set well below Tradeweb's 45% of European rates flow, which is mostly swaps.
  - **Size and bid-offer pull against each other in this table.** The table sizes requests by maturity ($10 million to 5 years, $2 million beyond) and the bid-offer grows with duration, so the longest bonds, the least liquid, are asked in the smallest size, and their chance is no higher than the 5-year notes'. A client choosing two-way for a large ticket in an illiquid bond does not occur here, as no request is large there.
  - **A two-way request at the short end mostly fails.** The dealers' learnt spreads leave a one-way quote at the one-tick floor there (above), and a two-way side a tick wider still, past the client's `max_cost`: a client on a platform would widen its limit for a two-way request, or ask one-way. The client keeps one limit for both; a limit per kind is a bundle setting not built.
  - **The run fell behind the wall clock** by up to 5.2 s under the machine's load, so agents acted up to that much later than the scenario says; the counts above are not affected beyond the timing of the requests.
  - **Nothing for the market to add.** No market issue was filed.

**Measured with counters** (2026-11-12, T-0121, release 0.1.32, `up` on `scenarios/treasury-off-the-run-mini` at a time rate of 5, `runs/t0121c/`). 16:30 to 18:45 New York time: 8,100 s of simulated time in 1,620 s, exit 0. It fell behind the wall clock by as much as 2.4 s at a load average of about 27 from other work on the machine (six "behind the wall clock" lines, the only WARN lines). No session dropped, nothing was logged at ERROR, and the report matched every client event (`unmatched: 0`).
- **How often.** 1,172 counters, 4.63% of the 25,288 requests and lines that were quoted (2.55% of all sent, the break's refusals included), against the design's "about 4%". By bid-offer the rate stayed flat, as "What to expect" said it would: 5.5% of quoted at the short end (bid-offer under 1.5 bp, a chance of 16 to 29%), 4.5% in the middle (1.5 to 5 bp, 33 to 75%) and 3.8% at the wide end (5 bp and over, 68 to 100%). The short end has the most best quotes just past the client's limit (the dealers' one-tick floor, T-0122's run), the wide end the highest chance; the two offset.
- **How the dealers answered.** 694 accepted (59%), 452 declined (39%), 26 unanswered (2%: the market's 10 s window, a quote withdrawn for inventory, or one revised as the counter crossed it, below), and no re-quote. By band: the short end 88 accepted and 363 declined, the middle 314 and 87, the wide end 292 and 2.
- **The improvement.** An accepted counter traded a median 0.42 bp of value better for the client than the quote it countered (0.39 to 1.30 by security; 0.40 at the short end, a tick, 0.92 at the wide end).
- **The rest, against T-0124's run.** 21,837 single requests (21,725), of which 10,447 traded (10,070) and 1,692 were passed on (2,067): counters turned passes into trades, as they should. Lines' hit ratio 0.834 (0.791). 3.03 quotes a request (3.01); quotes a median 0.87 of half the table's RFQ spread from value (0.89), trades 0.72 (0.71).
- **The market's log.** Only the break's 20,444 refusals, the schedule's notes at start-up and the 30 order-entry checks' answers. The venue logs nothing of counters at INFO.
- **Two runs before it** (`runs/t0121/`, `runs/t0121b/`), with counters halfway between limit and quote and the dealers' least edge at a quarter, then three tenths, of the bid-offer, counted 4.48% of quoted requests countered both times, 77% and 71% accepted, and no re-quote. `t0121b`, with the review's fixes in, gave a re-quote's improvement in three securities with no re-quote counted from the dealers; `t0121c` in two. Those are, most likely, a dealer's revision at a new observation crossing a counter on its way to the dealer: the market takes any new quote on a countered quote for the answer (its contract, 8. Counter), shows it to the client naming the counter, and refuses the dealer's decline that follows on a quote no longer live. The market does not log it at INFO, so it is not shown; the dealers' `counterAnswersRefused` would show it, which the run's summary does not print.
- **What falls short.**
  - **No deliberate re-quote.** The design expected about half the counters a dealer does not accept to be re-quoted beyond the short end; there were none, in three runs at three settings. The cause is the model with these figures, not the code (the integration test re-quotes, `RfqCountersSmokeTest`):
    - at the wide end the clients' estimates are close to the dealers' (their noise is 0.5 bp against a bid-offer of 5 to 16 bp), so a best quote past a client's limit comes from a dealer that has learnt to quote wide, 0.6 of the bid-offer or more, and its fixed least edge of 0.35 is far below the counter, which it accepts: 292 of 301;
    - at the short and middle, where the estimates differ more, a counter below the dealer's limit is rarely more than a tick below its quote, so a re-quote at the limit would not be a tick better, and it declines.
    A dealer's limit set relative to its own current half spread (accept a counter that keeps, say, 90% of it), rather than a fixed edge around its estimate, would re-quote at the wide end. The issue asked for "a limit around its estimate", so the model is kept, and the alternative is left for the user to choose.
  - **The figures are estimates.** No public figure was found for how often clients counter, how dealers answer, or what a counter wins (F-005 R-22). The run shows the design's own arithmetic holds: the rate as estimated and flat by bid-offer.
  - **The run fell behind the wall clock** by up to 2.4 s under the machine's load; the counts are not affected beyond the timing.
  - **Nothing for the market to add.** No market issue was filed.

**Measured with covers** (2026-11-13, T-0123, release 0.1.32, `up` on `scenarios/treasury-off-the-run-mini` at a time rate of 5, `runs/t0123/`). 16:30 to 18:45 New York time: 8,100 s of simulated time in 1,620 s, exit 0. It fell behind the wall clock by at most 1.0 s (one "behind the wall clock" line, the only WARN line). No session dropped, nothing was logged at ERROR, and the report matched every client event (`unmatched: 0`).
- **How often.** 18,840 of the 20,533 requests and lines traded had a cover (92%), and the dealers were told 18,838 covers and 20,089 traded-aways: the report's two sides agree within 2 in 18,840, the client's side the higher: a quote revised or withdrawn on its way to the client, which the client's side still takes for a cover after the venue had dropped it, or a cover that reached the tape before the recorder told of its quote, which the dealer's side does not hold ("The report: covers and the dealers' spreads"). Covers were 48% of the dealers' losses, not "about a third" as expected: the expectation took about 3.7 quotes a request from #116's run, and this run, like T-0121's, drew 3.03, so a traded request leaves one cover and about one traded away. By dealer: 818 to 3,136 covers, about as many as its traded-aways, the selective dealers a little fewer.
- **The cover's distance.** A median by security of 0.29 bp of value behind the trade (0.12 to 1.04), the few tenths expected: the narrowest at the short end (0.12 to 0.14 bp, notes maturing in 2027), the widest in the long bonds (0.83 to 1.04 bp, 2043 to 2052), where the table's bid-offer, and so the dealers' half spreads and skews, are widest and the quotes lie further apart.
- **The spreads.** The quotes' median distance from value, over half the table's RFQ spread, fell from 1.14 in the first five minutes to 0.95 at 45 minutes and about 0.90 over the last quarter-hour, still edging down; T-0121's run (`runs/t0121c/`) fell from 1.12 to 0.80 and 0.70. The trades' went from 0.98 to 0.74 (T-0121's 0.95 to 0.56). Over the run, quotes 1.01 and trades 0.82 of the target (0.87 and 0.72). By dealer (`report-rfq-dealer-intervals.csv`), the median spread to value went from 2.76 bp in the first interval to 1.98 in the last full one. The fall was about half as steep as T-0121's (in log terms −0.24 against −0.47), more than the 30% the design expected for the same reason as the covers' share: with three quotes a request the push is −1.5r against +r, a net −0.5r where it was −r. The drift is still down, and the floor (`spread_multiplier_min` 0.5) is not yet reached at 2h15m.
- **What else moved.** The wider spreads put more best quotes past the clients' limits: passes rose to 2,129 (1,692) and counters to 1,851 (1,172, 4.02% of the requests and lines sent), 1,320 accepted and 2 re-quoted, the first deliberate re-quotes in four runs of the Mini ("Measured with counters" found none at three settings), most likely as the wider spreads now and then left a dealer's limit a tick or more inside its quote; two are too few to say more, and they were not examined. Traded requests 10,000 (10,447), lines 10,533. Hit ratios by dealer 0.29 to 0.30 keen, 0.26 to 0.28 steady, 0.22 to 0.24 selective, as before.
- **The summary's last interval.** Its line "the same, the last interval" read `none`: the run's last report is a moment at 8,100 s in which two dealers' fills came and nobody quoted. The summary now gives the last interval in which a dealer quoted (changed after the run; the files were right).
- **The market's log.** Only the break's 20,207 refusals (the 9,557 requests and 10,650 lines above), the schedule's notes at start-up, the 30 order-entry checks' answers, and an interrupt as its Aeron client closed at shutdown. Nothing was found for the market to add, and nothing was filed: it sends what the platforms tell losing dealers, and what it does not send, the cover price to the winner, FIX 4.4 has no field for (F-005 R-23, decided with the user).
- **Against the platforms.** The dealers are told what the platforms tell them (F-005 R-23): the second-best that it was the cover, the others traded away, no price. The winner is not told the cover price, which the platforms tell it and FIX 4.4 has no field for. How far real dealers move on each is not published; `cover_weight: 0.5` is an estimate.

**What falls short, and why:**
- **The dealers' spreads narrow to two-thirds of the table's within the first 40 minutes,** and stay there (#116's run; from T-0123 they narrow about half as fast, a cover narrowing a dealer's spread half as much as a loss further off, "Measured with covers"). Each dealer learns (`learning_rate: 0.02`): a loss narrows its spread and a win widens it, and with 3.7 quotes a request each dealer loses about three requests in four. The spreads settle where wins and losses balance, at about 0.68 of the target quoted and 0.50 traded, and the clients, who take a quote within 1.2 half-spreads of their estimate, then pass on fewer requests (hit ratio 0.80 rising to 0.94). The table's spread is the start, not where competition leaves it; a dealer that keeps to it needs `learning_rate: 0`, or limits on the multiplier (`spread_multiplier_min`).
- **Nothing happens in the break but refusals,** as decided: the clients, like Treasury OTR's agents, know nothing of the sessions and keep asking, about 10,700 requests refused. Clients that stop asking when the market closes need phase-aware RFQ agents, which T-0087 left out (F-005).
- **The short end's hit ratio is the lowest,** 0.65 to 0.74 for the notes maturing within about 15 months, against 0.97 by median, and their quotes stay 1.15 to 1.2 times the target from value while the rest narrow: their RFQ spread is the floor of two ticks, a quote is at least a whole tick from the dealer's estimate, so learning cannot narrow it, and the clients' limit, 1.2 half-spreads of their own estimate, leaves little room for the dealers' and their own noise.
- **The order book is empty by design** (`trading-mode: RFQ`), so `report.csv`'s spread and volatility columns are empty and its prices are the RFQ trades'.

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

> **Keeping pace with the wall clock (T-0062, 2026-10-17, market 1.0.10).** Every figure in this section until now was taken with JaCoCo's coverage agent attached to the test JVM, as it is to every test unless `-Djacoco.skip=true` is given. It instruments the simulator and the embedded market alike and made both about three times slower: the 84-agent run at 5 Hz took 168 s to simulate 60 with it and 60.1 s without. The harness now reports where the time goes (the scheduler thread's time in sends, how long polls and sends wait for the library lock and hold it, and how long the market's first answer to an order takes to reach the agent), and was run without the agent, at 84 agents (4 makers, 40 value, 20 momentum, 20 noise) on 100 instruments for 60 s, at load averages of 12 to 17 from other work.
>
> With the one Artio library the connector had, the limit was its one poll thread. It decoded every inbound message of all 168 sessions, about 28 µs each, and held the library lock 73 to 79% of the time; every poll read its full ten fragments, so messages were always waiting on the simulator's side. Each send waited about 300 µs for the lock, and wakeups send from the scheduler thread, which spent 98% of its working time in those waits. At 2 Hz the scheduler thread was busy 40% of the time and kept pace; at 5 Hz it was busy 93 to 99% and fell up to 8 s behind. The agents' own handlers took about 2% of it. Whatever the rate, the market's first answer to an order reached the agent late: 0.2 s at 2 Hz, 0.56 to 0.65 s at 5 Hz. The market was not the slower side. A smaller poll (two fragments) let sends in sooner and the run keep pace, but answers then arrived 1.1 s late.
>
> The connector now runs several libraries, each with its own lock and poll thread (four by default; F-003 R-13). At 5 Hz:
>
> | Libraries | Kernel threads | Wall s for 60 | Furthest behind | Scheduler thread busy | Mean send | First answer, mean | Received per second | Each maker sent per second |
> |-----------|----------------|---------------|-----------------|-----------------------|-----------|--------------------|---------------------|----------------------------|
> | 1 | 2 | 60.5 | 0.5 s | 93% | 346 µs | 557 ms | 27,802 | 352 |
> | 2 | 2 | 60.0 | 0.3 s | 50% | 198 µs | 126 ms | 64,006 | 1,001 |
> | 4 | 1 | 60.1 | 0.0 s | 9% | 33 µs | 27 ms | 64,471 | 1,307 |
> | 4 | 2 | 60.0 | 0.1 s | 12% | 36 µs | 40 ms | 62,217 | 1,244 |
> | 4 | 4 | 60.1 | 0.1 s | 12% | 37 µs | 68 ms | 58,688 | 1,050 |
> | 8 | 2 | 60.1 | 0.1 s | 8% | 22 µs | 43 ms | 66,340 | 1,237 |
>
> And at 2 Hz with four libraries: 60.0 s, at most 0.1 s behind, the scheduler thread busy 7%, the first answer 22 ms on average (208 ms with one library). Every run was healthy. Four libraries keep the run in step with the wall clock with most of the scheduler thread to spare; eight gain little more. With four, each poll thread holds its lock about a third of the time, so the 20 to 70 ms that remain before an answer arrives are not spent queueing in the simulator. Faster delivery raises the load: a maker requotes on every market-data update, so with answers arriving sooner each maker sends three to four times as much, and the agents receive more than twice as many messages.
>
> **Kernel threads.** One thread dropped 1,930 best-effort market-data events (854 from one agent); two and four dropped none and did no better than each other. The default of two stays, and no setting for it is added to the deployment file or the command line. `ScenarioRunner.Options.kernelThreads` remains for code that builds a run. A run that falls more than a second behind now says so in its log and its summary (F-008 R-05).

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
5. **The simulator falls behind the clock when traders are busier.** With traders waking five times a second in place of twice, the 84-agent run took 87 wall seconds to simulate 45; with four kernel threads in place of two, 55. (These runs had JaCoCo's coverage agent attached, which made them about three times slower; see the T-0062 note at the head of this section, which found and removed the cause.) Sends took longer (a mean of about 0.9 ms, the slowest over 200 ms), more threads waited for the library lock, and the scheduler thread used little processor time, so it was waiting, not working. Wakeups run inline on the scheduler thread and send under the one library lock that the poll thread also holds while it delivers market data. This is the first limit on the simulator's side. Filed as T-0062.
6. **A market maker threw while requoting**, twice in about 20 runs, both at scale: a `NullPointerException` in `TradingAgent.bestWorkingPrice` and in `workingQuantityAt`, a working-order slot that was empty inside the tracker's count. The kernel counted it and the agent carried on. Filed as T-0061.

**A market maker on its own.** One maker quoting all 100 instruments against 40 value traders sent 272, 342, and 324 messages a second with its requote interval at 100 ms, 250 ms, and 1 s, and the market kept up at each. The interval is not what sets a maker's rate: a maker requotes after every market-data update for an instrument, and on a fill, as well as on its timer, so its rate follows the market's activity. Several makers quoting the same instruments react to each other's quotes. Raising the interval does not reduce the load; making the maker requote less on market data would, and is a change of behaviour for F-005 to decide if it is wanted.

**Settings.** For NASDAQ Mini's `market.yaml`: `pre-trade.max-resting-orders` and `matching.order-state-pool-size` far above the default (100,000 was used), `transport.inbound-queue-capacity` and `outbound-queue-capacity` at 8,192, the `risk` limits out of the way unless they are part of the scenario, and `max-price` on each instrument in the market's internal units. On the simulator's side nothing had to change for 84 agents waking twice a second. The kernel's thread count and lane capacities cannot be set from a scenario, a deployment, or the command line; more threads made things worse here, so NASDAQ Mini does not need them. T-0062 measured it again without the coverage agent and decided no setting is needed (see the note at the head of this section).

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
    O->>M: wait for its readiness file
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
| The market process exits during the run | The run ends at once with a failure naming the exit status, and the end of the market's log is shown. (The report so far is T-0058's) |
| The market stops accepting orders but stays up (for example its trading day ends) | The agents carry on and are refused, and the run goes on to its duration or a stop. Checked by T-0057 with a market whose day had ended. A launched market trades continuously unless `market.yaml` says otherwise (M-1, answered in 1.0.5). The report is to show trading stopped |
| The report cannot be written | Logged. The run continues: a full disk must not stop a market |
| The market does not exit when asked | Terminated forcibly after a timeout, and that is logged |

## Open Questions

| Question | Who answers | Blocks |
|----------|-------------|--------|
| Can the market trade continuously without a daily schedule, or must a run end at the close? | Answered by the market's release 1.0.5: `trading-schedule.mode: CONTINUOUS` | Answered |
| How is a standalone market given an external configuration, and under which profile? | Answered by the market's release 1.0.4: `standalone-venue.md`; no profile | Answered |
| The orchestrator service's HTTP API: JDK server or Spring, and its exact routes | Answered by the user on 2026-10-15: Spring Boot web, with the routes of api-contracts 6.7 | Answered |
| How many agents and instruments do one simulator process and one market sustain? | Measured by T-0054: about 150 agents on 100 instruments, set by the market's market-data delivery (see Scale) | Answered |
| How is a population assigned to overlapping subsets of the table? | Answered by T-0055: `instruments_per_agent` (see Derivation Notes) | Answered |
| Tape by tapping the agents' market data, or by an observer session? | T-0058, starting with the tap | The report |
| Is Gaussian, independent volatility close enough? | The user, with the first reports (T-0059) | Answered on 2026-10-22: no; jumps and a varying volatility (T-0073) |

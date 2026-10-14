# Simulator BOARD

Next task ID: T-0063

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0050

id: T-0050
feature: F-003 MarketConnector (failed first logon)
component: simulator-connector + docs
tags: connector, logon, cleanup, sessions
blocked-by: []
created: 2026-10-13
updated: 2026-10-13

**Log out the order-entry session when the market-data logon of the same connector fails**

`ArtioConnectorBootstrap.createSplitConnector` logs on the order-entry session, then the market-data session. If the second logon fails it throws `ArtioInitiationException`, and the order-entry session that did log on is left as it is: no connector was created, so nothing owns it, and it stays logged on at the market until the bootstrap is closed. Seen in T-0045, in `ScenarioRunSmokeTest.startsNoAgentWhenASessionCannotLogOn`: the market received that session's Logout about ten seconds after the bootstrap began closing, when Artio's engine shut down, and recorded a remote disconnect. F-003 R-05 states this as it is. A caller that keeps the bootstrap open after such a failure, to retry or to carry on with other agents, holds a session at the market that belongs to no agent, and with it the session name.

Acceptance criteria:
- [ ] When any logon of a connector being created fails, every session of that connector that had logged on is logged out (F-003 R-09: a Logout, and the logout timeout) before the factory method throws or as part of it, and the exception still says which logon failed and why
- [ ] The same holds for a failure after the logons: if constructing or wiring the connector throws, no session is left logged on
- [ ] After such a failure the same agent's connector can be created again on the same bootstrap, once the market accepts the session name again
- [ ] In shared mode, which has one session, a failed logon leaves nothing behind either; this is checked, not assumed
- [ ] Unit or integration tests cover a market-data logon that fails after order entry has logged on, and assert that the market has no session of the agent's left well before the bootstrap is closed
- [ ] F-003 R-05 and the design's error table say what now happens, and the sentence that the session "stays logged on until the bootstrap is closed" is removed
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0051

id: T-0051
feature: build
component: module poms + docs
tags: build, dependencies, transitive
blocked-by: []
created: 2026-10-13
updated: 2026-10-13

**Declare the dependencies that modules use but only receive transitively**

`dependency-management.md` ("Known wrinkles", "Transitive use") lists three: `simulator-app` imports SLF4J and declares no `slf4j-api`, compiling only because `spring-boot-starter` brings the jar; `simulator-connector` imports Aeron classes (`io.aeron.driver.MediaDriver`, `io.aeron.logbuffer`) and declares no Aeron artifact, receiving them through Artio; `simulator-integration-test` imports JSpecify and declares no `jspecify`. Each compiles today and breaks if the dependency that brings the jar drops it or is removed. The first matters most: the starters in `simulator-app` were kept by decision in T-0046, and if that decision is ever reversed the module stops compiling for a reason that has nothing to do with Spring.

Acceptance criteria:
- [ ] Every artifact whose classes a module's main or test sources import is declared by that module, at the scope it is used in; the three known cases are fixed and the rest of the build is checked for others, by `mvn dependency:analyze` or an equivalent, with what was found recorded
- [ ] No resolved version changes: the resolved dependency lists of every module are compared before and after, as in T-0046, and any difference is explained or undone
- [ ] Declared dependencies that `dependency:analyze` reports as unused are listed in the task's outcome. They are not removed here unless plainly wrong: the placeholders' and the kept starters' are deliberate
- [ ] `dependency-management.md` is updated: the "Transitive use" wrinkle goes, and the tables show the new declarations
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0052

id: T-0052
feature: F-004 Topology A smoke (test stability)
component: simulator-integration-test + simulator-connector
tags: flake, tests, subscribe, reconnect
blocked-by: []
created: 2026-10-13
updated: 2026-10-13

**Find out why `FirstSubscribeSmokeTest` and `ReconnectSmokeTest` have each failed in a full run, and make them reliable**

Two integration tests failed during the measurement runs of T-0047 and were not looked into. `FirstSubscribeSmokeTest.subscriptionSentBeforeMarketAcquiresSessionStillTakesEffect` failed once, on 2026-10-12, on its own precondition: "market had already acquired the MD session when the agent subscribed". The test means to subscribe in the instant between the logon completing and the market's market-data component acquiring the session, and asserts that it got there first; on a slow or loaded machine it may not. `ReconnectSmokeTest.connectorReconnectsAfterMarketDropsOrderEntrySession` errored twice on 2026-10-11, both times on the code from before T-0042, with "post-reconnect order acknowledged" not met within 15 seconds, in runs made while the disk was filling (T-0048), so it may have been the environment. The logs of all three runs are gone. Neither has failed in the twenty or so full runs since, several of them under a load average above 20.

Acceptance criteria:
- [ ] Each test's failure is reproduced, or its rate is measured over at least 20 full runs of `mvn -pl simulator-integration-test -am verify` on current code with the load recorded, and a failing run's log is kept for as long as the task is open
- [ ] `FirstSubscribeSmokeTest`: it is established whether the precondition is a race the test can lose. If it is, the test is changed so that losing the race neither fails it nor quietly passes it without testing anything: it either makes the window certain, or retries until it wins, or reports the run as not having exercised the case. The user is shown the proposed change before the assertion is altered
- [ ] `ReconnectSmokeTest`: if the failure recurs its cause is found from the log (which session dropped, what the reconnector did, what the market answered) and fixed in the connector or the test as the evidence says; if it does not recur in the measured runs, that is recorded with the number of runs, and the test is left alone
- [ ] No timeout is lengthened and no assertion loosened as the whole of a fix
- [ ] After any change, 10 consecutive full runs pass
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` passes with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0055

id: T-0055
feature: F-010 Scenario bundles (format)
component: simulator-config + simulator-agents-core + simulator-cli + docs
tags: config, scenario, bundle, parameters
blocked-by: []
created: 2026-10-13
updated: 2026-10-13

**Bundles, the instrument table, and parameters relative to price**

F-010 R-01 to R-04. A scenario today lists its instruments in the file and gives each population one set of parameters in ticks for every instrument. This task adds the bundle directory and its validation, an instrument table the scenario can take its instruments from, and parameter forms that are relative to an instrument's price or read from its table row, expanded per instrument when the scenario is loaded. The agent kinds already take parameters per instrument and do not change. It does not start a market: `up` and `market.launch` are T-0057.

Acceptance criteria:
- [ ] A bundle directory is loaded as a whole (`scenario.yaml`, `deployment.yaml`, and `instruments.csv` and `market.yaml` when used); a missing required file, a stray file, and files that do not fit each other are refused with every problem found (F-010 R-02, AC-01)
- [ ] `instruments: { table: … }` takes every row of the table as an instrument; a bad row, a repeated symbol, a missing column, and a price that is not a whole number of ticks are refused naming the row (R-03, AC-02)
- [ ] Each parameter form of R-04 (absolute, basis points of price, notional, table column with a factor) is implemented for every parameter of every agent kind that the rule can sensibly apply to, with the rounding and the one-tick and one-lot minimums; which parameters take which forms is in the kinds' schemas and in F-010's configuration section; two forms of one parameter and a form a parameter does not take are refused (AC-03)
- [ ] An instrument's fundamental value takes the same forms, including volatility as a daily percentage converted as the F-010 design gives, with the session length settable
- [ ] A population can be assigned to subsets of the table's instruments without writing them out one by one, so that many traders can each take a different, overlapping part of 100 symbols; the way of saying so is proposed to the user before it is built
- [ ] A scenario written with relative and table forms and the same scenario written out in full produce equal `Scenario` values and run identically from the same seed (AC-04)
- [ ] `validate` accepts a bundle directory and can print the expanded scenario (AC-05, the scenario half)
- [ ] Scenario and deployment files outside a bundle load exactly as before; every existing test scenario is unchanged and still passes
- [ ] F-007 and F-009 requirements and `api-contracts.md` sections 4 and 5 describe the additions, and F-010 is marked built for the rules this task delivers
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0060

id: T-0060
feature: F-008 Running a scenario (logging)
component: simulator-cli + docs
tags: cli, logging, run
blocked-by: []
created: 2026-10-13
updated: 2026-10-13

**Give the command-line tool a logging configuration, and run it for real**

No module ships a logging configuration. The command-line tool logs through Logback, brought by the Spring Boot starter kept in T-0046, and with no configuration Logback prints every logger at DEBUG to standard output: the simulator's own lines, Artio's, and Aeron's, mixed into the output the `run` command is supposed to produce, which is a line saying how the run ended and a line per agent. This has not been seen because `run` has only ever been executed by the integration tests, which call `SimulatorCli.execute` in a JVM that has the market's logging. `CLAUDE.md` says as much: only `validate` has been run through `exec:java`. F-010's orchestrator makes the command line the normal way to run, so this comes first.

Acceptance criteria:
- [ ] `run` is executed from the command line, outside the tests, against a market started for the purpose, and what it prints is captured and recorded in the task's outcome before anything is changed
- [ ] The tool has a logging configuration of its own: log lines go to standard error or to a file, at INFO for the simulator's packages and WARN for libraries by default, and never into the summary on standard output
- [ ] The level can be raised without rebuilding, by an option or a system property, and the way is documented
- [ ] The integration tests' assertions on what `run` prints still hold, and one asserts that standard output holds the summary and nothing else
- [ ] `CLAUDE.md`, `AGENTS.md`, `build-and-test.md`, and F-008 say that `run` has been run from the command line and how; the note that only `validate` has is removed
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0061

id: T-0061
feature: F-005 Agent behaviours (order tracking)
component: simulator-agents-core
tags: bug, market-maker, order-tracker, concurrency
blocked-by: []
created: 2026-10-14
updated: 2026-10-14

**Find why a market maker's order tracker held an empty slot, and fix it**

Found by T-0054's scale measurement, twice in about 20 runs, both with 84 or more agents on 100 instruments: a `MarketMakerAgent` threw a `NullPointerException` while requoting after market data, once in `TradingAgent.bestWorkingPrice` and once in `workingQuantityAt` (through `LiquidityProviderAgent.externalBestBid` and `MarketMakerAgent.fairValue`), because `OrderTracker.openAt(i)` returned `null` for an index below `openCount()`. The tracker keeps open orders in an array and fills a removed order's slot with the last one, so a null inside the count means the array and the count disagree. Two explanations fit and neither is established: the tracker was used from two threads at once, which the kernel's one-event-at-a-time guarantee should prevent, or an order was removed twice, or removed and its slot reused, by a sequence of reports that arrives at scale (a fill completing an order racing a replace or a cancel, which the measurement saw thousands of as "Order already terminal"). The kernel counted the error and the agent carried on; a second within ten simulated seconds would have failed it. The logs of both occurrences are in the T-0054 scratch measurements and may be gone; the harness reproduces the load.

Acceptance criteria:
- [ ] The cause is established from evidence: a reproduction, by the scale harness or by a unit test that drives the tracker through the sequence of reports seen at scale, or the order of events around a failure in a log
- [ ] If it is a sequence of reports, `OrderTracker` handles it so that an order is removed once and the array and the count always agree, with a unit test of that sequence; if it is two threads, the path by which a handler ran concurrently is found and closed in the kernel or the agent, with a test
- [ ] An assertion or check that would have caught the inconsistency where it arose, not later in a reader, is added if it costs nothing on the normal path, or the reason not to is recorded
- [ ] The scale harness is run at 100 instruments and 84 agents at least five times with no handler error from this cause
- [ ] F-005 is updated if the tracker's contract changes
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0062

id: T-0062
feature: F-002 Agent kernel / F-003 MarketConnector (throughput)
component: simulator-kernel + simulator-connector + simulator-app + docs
tags: scale, scheduler, wall-clock, library-lock, performance
blocked-by: []
created: 2026-10-14
updated: 2026-10-14

**Keep simulated time in step with the wall clock when agents are busier**

Found by T-0054. With 84 agents on 100 instruments, traders waking twice a second kept simulated time in step with the wall clock. Waking five times a second, 45 simulated seconds took 87 wall seconds; with four kernel threads in place of two, 55. Sends took longer (mean about 0.9 ms, slowest over 200 ms), more threads waited for the Artio library lock, and the scheduler thread used little processor time: it was waiting. Wakeups run inline on the scheduler thread, and an agent that sends from a wakeup takes the one library lock that the poll thread holds while it decodes and delivers market data for every session. Nothing reports that a run has fallen behind. The kernel's thread count and its lane capacities cannot be set from a scenario, a deployment, or the command line; more threads did not help here. NASDAQ Mini as first sized (about 85 agents waking twice a second) is within what works, so this is not needed for it; it bounds anything busier.

Acceptance criteria:
- [ ] Where the time goes when the run falls behind is established by measurement: how long the poll thread holds the library lock per poll and per message, how long sends wait for it, how much of the scheduler thread's time is spent in handlers and how much waiting, and whether the market or the simulator is the slower side
- [ ] A run that falls behind the wall clock says so: the runner logs it once it is behind by more than a set margin, and the run summary reports by how much, so that a slow run is never mistaken for a normal one
- [ ] The change that lets the 84-agent, 100-instrument run keep up with traders waking five times a second is found and made, or it is shown that the limit is the market's and recorded for the market project; the user is asked before any change to how wakeups are dispatched (inline on the scheduler thread, F-002 R-07) or to the one-lock design of the connector (F-003)
- [ ] Whether the kernel's thread count needs a setting a user can reach is decided from the measurement, and if so it is added to the deployment file or the command line
- [ ] The scale harness of T-0054 is used to show the result, and the F-010 design's Scale section is updated
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

## In Progress

## Blocked

### T-0056

id: T-0056
feature: F-010 Scenario bundles (NASDAQ Mini)
component: scenarios/nasdaq-mini + docs
tags: nasdaq-mini, bundle, data, calibration
blocked-by: [T-0054, T-0055]
created: 2026-10-13
updated: 2026-10-13

**The NASDAQ Mini bundle: 100 symbols, their figures, and a population**

F-010 R-09. The bundle itself, as data: the instrument table, the scenario, the deployment, and the market settings. The table is a static snapshot assembled by hand from what is known of the 100 most traded NASDAQ symbols, dated and marked approximate, by the user's decision of 2026-10-13: it is not fetched and not generated. The population is fixed here from the ceiling T-0054 measures. Until T-0057 exists the bundle is run by the means T-0054 used; this task does not wait for the launcher.

Acceptance criteria:
- [ ] `scenarios/nasdaq-mini/instruments.csv` lists 100 NASDAQ symbols with `price`, `daily_volatility_pct`, `spread_bps`, and `adv_shares`, with a header comment or a note beside it giving the date of the figures, that they are approximate and from memory, not from a data feed, and what each column means
- [ ] The user reviews the table before it is relied on: the list of symbols and any figure the user knows to be wrong are corrected
- [ ] The scenario gives every parameter in relative or table form, so that no number in it belongs to one symbol
- [ ] The population is under 100 agents, sized from T-0054's results and confirmed with the user, with every symbol quoted by at least two makers and traded by several takers
- [ ] The bundle validates, and its expansion is inspected: every symbol's half spread, quote size, thresholds, and volatility are plausible, and those that rounding moved to a minimum are listed
- [ ] It runs for at least 30 minutes with every agent logged on and no agent failed, and the per-symbol price, spread, and trading are read from whatever measurement exists at the time (the report of T-0058 if built, the harness of T-0054 otherwise) and recorded
- [ ] The acceptance bands of F-010 AC-10 (how close price, spread, and volatility must come to the table) are proposed to the user from those first measurements, and the agreed bands are written into F-010
- [ ] No class, test fixture, or schema names the bundle or any of its symbols; a test scans for it (AC-11)
- [ ] F-010 is updated with the population and the bands, and `CLAUDE.md` and `AGENTS.md` say where bundles live
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0057

id: T-0057
feature: F-010 Scenario bundles (orchestrator)
component: simulator-app + simulator-cli + simulator-config + docs
tags: orchestrator, launch, market, cli
blocked-by: [T-0055]
created: 2026-10-13
updated: 2026-10-13

**The `up` command: start the market from a bundle, run, and stop it**

F-010 R-05 to R-07. A deployment may say `market.launch` in place of `connect_to`; the orchestrator derives the market's instrument and session lists from the bundle, writes the market's configuration, starts the market's jar as a child process, waits for it, runs the scenario, and stops everything it started. The market stays a separate process reached only over FIX. Several things this needs are questions to the market project, in `market-requests.md` (M-1 to M-3): how a standalone market is given a configuration, how to tell it is ready, how to stop it. Those answers are not a task on this board, so this one is not marked blocked by them: it starts by getting them, from the user or by experiment with the jar, and records what it found.

Acceptance criteria:
- [ ] The answers to M-2 and M-3 of `market-requests.md` are obtained, from the market project through the user or by experiment, and written into the F-010 design; anything that had to be guessed is marked as a guess
- [ ] `deployment.market.launch` is accepted with the keys F-010 R-05 gives; `connect_to` and `launch` together are refused; the F-009 text that says a managed market is refused is changed
- [ ] The market's configuration is derived from the bundle: exactly the scenario's instruments and exactly the sessions the deployment names, with `market.yaml` passed through; a `market.yaml` that lists instruments or sessions is refused; the market's format is known to one class only (R-06, AC-06)
- [ ] `validate` can print the derived market configuration without starting anything (AC-05)
- [ ] `up <bundle>` starts the market as a separate process, waits until both ports accept connections or `ready_timeout` passes, runs the scenario, logs the sessions out, stops the market, and waits for it to exit (R-07)
- [ ] Nothing the orchestrator started is left running when the run reaches its duration, when it is stopped by a signal, when a logon fails, and when the bundle is invalid; an integration test covers each and checks for the process (AC-07)
- [ ] A market that is not ready in time, and one that exits during the run, each end the run with a failure that names the cause and shows the end of the market's log (AC-08)
- [ ] The market's output goes to a file in a run directory, which also records the market's process id; the command's own output is as F-008 defines it
- [ ] No market class is on the classpath of any production module: the module poms are unchanged in that respect and the existing check still passes
- [ ] An open-ended run against a market whose trading day ends behaves as F-010 says, and what was learned about M-1 is recorded for the user
- [ ] F-008, F-009, F-010, `api-contracts.md` sections 5 and 6, `architecture.md`, and `CLAUDE.md` with `AGENTS.md` are updated
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0058

id: T-0058
feature: F-010 Scenario bundles (report)
component: simulator-report + simulator-app + simulator-cli + docs
tags: report, market-data, tape, measurement
blocked-by: [T-0055]
created: 2026-10-13
updated: 2026-10-13

**A per-instrument report of what the market did**

F-010 R-08. The run prints fills and positions per agent and nothing about the market. This task records best bid and offer and trades per instrument as the run goes, and writes, per instrument, trades and volume, price, time-weighted spread and top-of-book size, and realised volatility, beside the bundle's targets where it has them. It is written at an interval for a run with no duration, and at the end. It is the first content of `simulator-report`, which is reserved and empty, and is far smaller than the report ADR-010 describes.

Acceptance criteria:
- [ ] A market tape records per instrument the best bid and offer and each trade, with simulated time, from the market data the agents already receive, counting each instrument once however many agents subscribe to it; an instrument nobody subscribes to is reported as unobserved, not as silent
- [ ] Whether tapping the agents' market data is reliable enough, or an observer with a session of its own is needed, is decided from evidence and recorded in the F-010 design
- [ ] The report gives per instrument, over the run and over each interval: trade count, volume, last price, volume-weighted average price, time-weighted spread in ticks and basis points, time-weighted size at the best bid and offer, and realised volatility as a daily figure, with the return interval and the session length it assumes stated
- [ ] Where the bundle's table has `price`, `spread_bps`, or `daily_volatility_pct`, the report sets the target beside the measurement
- [ ] The figures agree with an independent count of the same run: the trades with the fill ledger of the integration tests, the spread with a computation over a recorded sequence of books (AC-09)
- [ ] It is written as CSV, one row per instrument, and a short text summary, to a run directory; a run with no duration writes it at an interval, default five minutes, settable; a failure to write is logged and does not stop the run
- [ ] The tape and the report add no allocation per event beyond what is measured and stated, and a full run of the existing smokes is no slower for them beyond what is stated
- [ ] `run` and `up` both produce it; what `run` prints to standard output is unchanged
- [ ] F-008 and F-010, `api-contracts.md`, and the `simulator-report` module description are updated
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0059

id: T-0059
feature: F-006 Fundamental value / F-010 (return behaviour)
component: simulator-controller + simulator-config + docs
tags: fundamental, volatility, correlation, calibration
blocked-by: [T-0056, T-0058]
created: 2026-10-13
updated: 2026-10-13

**Decide from measurement whether the fundamental value model needs fat tails, clustering, or co-movement**

Each instrument's fundamental value is an independent mean-reverting process with Gaussian increments. Real returns have fat tails and volatility that clusters, and NASDAQ symbols move together. The user decided on 2026-10-13 that matching each symbol's volatility is enough for the first NASDAQ Mini and that the rest waits until a run can be measured. This task is that decision point. It is an investigation that ends in a recommendation to the user; it changes the model only if the user then says so, and what it would change is written as criteria of a task filed at that point, not assumed here.

Acceptance criteria:
- [ ] From NASDAQ Mini runs of at least a full session's length, the report's figures are compared with the table: per-symbol volatility, and where they can be computed from the tape, the kurtosis of returns, the autocorrelation of absolute returns, and the correlation of returns between symbols
- [ ] What produces each gap is identified: the fundamental process, the agents' behaviour, or the smallness of the population
- [ ] The options are set out for the user with what each costs: jumps or stochastic volatility in the fundamental, a common factor across instruments (which the design documents put out of scope, so the constitution would change), more or different agents, or leaving it
- [ ] The user decides. If the model is to change, a task is filed with its own criteria; if not, F-010 records that the behaviour was measured and accepted, with the figures
- [ ] No production code is changed by this task

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

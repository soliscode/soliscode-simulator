# Simulator BOARD

Next task ID: T-0067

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

### T-0066

id: T-0066
feature: F-003 MarketConnector (shutdown)
component: simulator-connector
tags: connector, artio, aeron, shutdown, sleep
blocked-by: []
created: 2026-10-16
updated: 2026-10-16

**Closing the FIX runtime hangs for ever once its media driver is gone**

Found by T-0058 on 2026-10-15: the developer machine slept for about five minutes during an `up` of NASDAQ Mini started without `caffeinate`. On waking every send failed ("transport failure on OE session"; `NotConnectedException ... missing an engine or library`), the run stopped, and the market was stopped, but the simulator's JVM never exited: 18 hours later its main thread was still in `ArtioConnectorBootstrap.close` → `releaseRuntime` → `FixEngine.close` → `FramerContext.startClose`, idling in a `BackoffIdleStrategy` for a framer that had died with the media driver. The `serve` and `up` shutdown hooks wait up to 150 s and then halt, so a signal ends the process, but a run that ends by itself does not, and the run's last steps after the close never happen.

Acceptance criteria:
- [ ] The hang is reproduced in a test: a bootstrap whose media driver or engine is gone, closed, returns within a bounded time
- [ ] `ArtioConnectorBootstrap.close` returns within a stated bound however the runtime died, closing what it can and logging what it could not
- [ ] A run whose FIX runtime dies mid-run ends, with a failure that says so, and its process exits
- [ ] F-003 records the behaviour, and the market-requests' M-10 note on sleep is cross-referenced
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0059

id: T-0059
feature: F-006 Fundamental value / F-010 (return behaviour)
component: simulator-controller + simulator-config + docs
tags: fundamental, volatility, correlation, calibration
blocked-by: []
created: 2026-10-13
updated: 2026-10-16

**Decide from measurement whether the fundamental value model needs fat tails, clustering, or co-movement**

Each instrument's fundamental value is an independent mean-reverting process with Gaussian increments. Real returns have fat tails and volatility that clusters, and NASDAQ symbols move together. The user decided on 2026-10-13 that matching each symbol's volatility is enough for the first NASDAQ Mini and that the rest waits until a run can be measured. This task is that decision point. It is an investigation that ends in a recommendation to the user; it changes the model only if the user then says so, and what it would change is written as criteria of a task filed at that point, not assumed here.

Acceptance criteria:
- [ ] From NASDAQ Mini runs of at least a full session's length, the report's figures are compared with the table: per-symbol volatility, and where they can be computed from the tape, the kurtosis of returns, the autocorrelation of absolute returns, and the correlation of returns between symbols
- [ ] What produces each gap is identified: the fundamental process, the agents' behaviour, or the smallness of the population
- [ ] The options are set out for the user with what each costs: jumps or stochastic volatility in the fundamental, a common factor across instruments (which the design documents put out of scope, so the constitution would change), more or different agents, or leaving it
- [ ] The user decides. If the model is to change, a task is filed with its own criteria; if not, F-010 records that the behaviour was measured and accepted, with the figures
- [ ] No production code is changed by this task

## In Progress

## Blocked

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

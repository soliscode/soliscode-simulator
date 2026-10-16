# Simulator BOARD

Next task ID: T-0069

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0068

id: T-0068
feature: F-010 Scenario bundles (admin interface)
component: simulator-admin-ui + simulator-integration-test + root pom + docs
tags: webui, admin-ui, build, release, browser-test
blocked-by: []
created: 2026-10-16
updated: 2026-10-16

**Build and test the admin interface against a pinned release of the webui framework, not the live checkout**

On 2026-10-16 `verify` failed in `AdminUiBrowserTest` on the simulator's main branch as well as on T-0067's: the webui shell stayed at `init` and never connected to the monolith. Someone was changing `../webui` at the time (uncommitted edits to the client packages' Vite configuration and `package.json`, and the shell and monolith rebuilt minutes before). The simulator follows that checkout in two ways. `simulator-admin-ui` compiles against `com.soliscode.webui:*:0.1.0-SNAPSHOT`, which any install in `../webui` replaces. `AdminUiBrowserTest` runs the monolith jar from `server/webui-monolith-app/target`, the shell from `client/apps/demo/dist`, and `vite` from the checkout's `node_modules`, found through the root POM's `webui.dir`. So work in progress in the framework breaks the simulator's build. The market was moved off its snapshot to numbered releases for the same reason (T-0056). This task makes the webui framework the same: a release named in one place, installed from `~/.m2`, and nothing read from `../webui` at build or test time. It waits on the webui project: W-6 in `webui-requests.md` asks for numbered releases of the SPI jars, the monolith's boot jar, and the built shell. It can start when the framework publishes one, or answers W-6 with another way to pin a build.

Acceptance criteria:
- [ ] The root POM names the webui release in one property (as `market.version` names the market's), and `simulator-admin-ui` and the integration tests take every webui artifact at that version from the local Maven repository; no build step or test reads `../webui`, and `webui.dir` is gone
- [ ] `AdminUiBrowserTest` starts the monolith from the release's boot jar and serves the release's built shell, without the checkout's `node_modules`, and still checks what it checks today
- [ ] A test fails with a message naming the release and the command that installs it when the release is not installed, as the market's does
- [ ] The test passes with `../webui` moved aside or holding uncommitted changes, which is checked once and recorded in the outcome
- [ ] `CLAUDE.md`, `AGENTS.md`, `build-and-test.md`, `dependency-management.md`, and the F-010 design say how the admin interface's framework is pinned and how to move to a new release; W-5 and W-6 in `webui-requests.md` record the answer
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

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

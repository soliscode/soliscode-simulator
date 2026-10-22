# Simulator BOARD

Next task ID: T-0074

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0072

id: T-0072
feature: F-009 Deployment configuration / F-010 Scenario bundles (versions)
component: root pom + scenarios + simulator-integration-test + docs
tags: versions, release, market, build, memory
blocked-by: []
created: 2026-10-22
updated: 2026-10-22

**Move the simulator to the market's release 0.1.17**

The simulator builds and launches the market's 0.1.13 (`market.version` in the root POM, NASDAQ Mini's `launch.release`). On 0.1.13 the session layer keeps every order's context, and a launched NASDAQ Mini market runs out of its 2 GB heap after about 55 minutes (M-14, found in T-0059). 0.1.17 (the market's T-0271, ADR 044) bounds that memory. It also changes what a participant sees after the retention windows: a closed order's context is kept 60 s and its ClOrdID 10 minutes, after which a ClOrdID may be reused and a cancel or replace is answered unknown order (`CxlRejReason=1`). Busts apply to each shard's last `order-state-pool-size` fills. 0.1.14 to 0.1.16 changed nothing for Topology A, as their release notes say, but this task checks that. `spring.boot.version` (4.1.1) matches 0.1.17's.

Acceptance criteria:
- [ ] `market.version` and `scenarios/nasdaq-mini/deployment.yaml`'s `launch.release` are 0.1.17, and `BundleReleasesTest` passes
- [ ] The release notes from 0.1.14 to 0.1.17 are read for changes a Topology A caller can see, and each is either handled or recorded as not affecting the simulator, in `market-requests.md`'s history of releases
- [ ] The simulator's handling of a cancel or replace answered unknown order (`CxlRejReason=1`, after the retention windows) is checked against what an agent does today with "too late" (`CxlRejReason=0`), and changed if an agent would treat its order wrongly
- [ ] CLAUDE.md and AGENTS.md (in step), build-and-test.md, dependency-management.md, and the docs that give 0.1.13 as the current release say 0.1.17; history keeps the numbers it had then
- [ ] A NASDAQ Mini run through `up` from the bundle itself, for at least 90 minutes, shows the market's heap levelling off, recorded in the F-010 design
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes

### T-0071

id: T-0071
feature: F-010 Scenario bundles (up and the orchestrator service)
component: simulator-app + simulator-connector + docs
tags: up, serve, orchestrator, market, liveness
blocked-by: []
created: 2026-10-22
updated: 2026-10-22

**Fail a run whose market is alive but no longer answering**

Seen in T-0059 (2026-10-21): the market launched by `up` for NASDAQ Mini ran out of heap after 55 minutes (release 0.1.13, M-14, the market's T-0271, fixed in 0.1.17). Its process stayed alive but answered nothing: every session dropped on `FIX_HEARTBEAT_TIMEOUT`, and each agent's reconnector retried its logon ("Unable to connect to any of the addresses specified") every few seconds for the next hour, 505 warnings, until the run was stopped by hand. `BundleRun` fails a run only when the market's process exits ("the market exited during the run"), so a run with a duration goes on to its end with no market, and an ongoing run (`duration: ongoing`, as NASDAQ Mini is) never ends. The run's report and summary give no sign that most of it ran against nothing.

Acceptance criteria:
- [ ] A run that `up` or the orchestrator service started fails, and stops what it started, when no agent has held a session with the market for longer than a limit (default chosen and stated, configurable in the deployment if it needs to be), saying so and showing the end of the market's log, as for a market that exits
- [ ] A market that drops some sessions while others stay up does not fail the run; the agents' reconnects behave as F-003 R-10 says
- [ ] A run against a market the simulator did not launch (`run`) reports the same condition; whether it fails the run or only warns is decided with the user and written in F-008 or F-010
- [ ] Tested: an integration test with a launched market that stops answering without exiting (for example sent `SIGSTOP`), and one where a single session drops
- [ ] The F-010 design, api-contracts section 6.6, and F-008 say what happens
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test -am verify` passes

## In Progress

## Blocked

### T-0073

id: T-0073
feature: F-006 Fundamental value / F-010 (return behaviour)
component: simulator-controller + simulator-config + docs
tags: fundamental, volatility, jumps, stochastic-volatility
blocked-by: [T-0072]
created: 2026-10-22
updated: 2026-10-22

**Give the fundamental value jumps and volatility that changes over time**

T-0059 measured NASDAQ Mini over two 3-hour runs on market release 0.1.17. Volatility is close to the table's, but returns are nearly Gaussian (median excess kurtosis of 1-minute returns 0.5 to 1.4, pooled 3.8 to 4.1, against roughly 5 to 20 or more for real large stocks), and the clustering of volatility is short and unstable (autocorrelation of absolute 1-minute returns 0.16 to 0.31 at lag 1, gone by 30 minutes, against real clustering that lasts hours). What tails there are come from symbols that happen to trade thinly, and which symbols those are changes between runs of the same fundamental; the busiest symbols are Gaussian. With the fundamental held almost still, 91 of 100 symbols stopped trading, so the agents add no movement of their own. The user decided on 2026-10-22 to put the tails and the clustering into the fundamental: jumps, and a variance that moves over time. Correlation between symbols (zero in every run) is not part of this task; constitution row 108 stays as it is.

Acceptance criteria:
- [ ] The fundamental can have jumps: arrivals at a rate and sizes from a distribution, both set in the scenario per instrument, absolutely or relative to the instrument table like the other parameters (F-010), using the process's existing `jump`
- [ ] The fundamental's volatility can vary over time: a variance process per instrument whose long-run level is the volatility the scenario gives today, so a symbol's daily volatility still matches the table on average, with its speed and its own volatility set in the scenario
- [ ] Both are off unless the scenario asks for them: existing scenarios run unchanged, and a key the code does not implement is refused
- [ ] The scenario format, schema, loader, `validate --expand`, and api-contracts say what the new keys are and mean; F-006 says what is built
- [ ] Unit tests check the processes' moments against the parameters: the jump rate and size distribution, the long-run variance, and the decay of the autocorrelation of absolute increments, all seeded and deterministic
- [ ] NASDAQ Mini is given values for both, chosen and justified in the bundle's comments, and a run of at least 3 hours is measured with T-0059's analysis: kurtosis and clustering are compared with T-0059's figures and the approximate real ones, and per-symbol volatility still matches the table. The figures go in F-010
- [ ] The install gate, with no new ErrorProne findings, and `verify` of the integration tests pass

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

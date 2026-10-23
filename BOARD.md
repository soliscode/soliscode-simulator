# Simulator BOARD

Next task ID: T-0075

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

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

### T-0073

id: T-0073
feature: F-006 Fundamental value / F-010 (return behaviour)
component: simulator-controller + simulator-config + docs
tags: fundamental, volatility, jumps, stochastic-volatility
blocked-by: []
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

### T-0074

id: T-0074
feature: F-010 Scenario bundles (launching the market)
component: simulator-app + docs
tags: market, ports, launch, up, serve
blocked-by: []
created: 2026-10-22
updated: 2026-10-22

**Let a launched market choose its own ports**

A market that `up` or `serve` launches is given ports the simulator chose (`MarketProcess.freePorts`, called by `BundleRun`): since T-0070, at random from 20000 to 32767, each checked by a bind and held until all four are chosen. The market binds them some seconds later, so another process can still take one in between (M-12, seen in T-0052's runs as a market that failed to start or was ready and refused connections). The market's release 0.1.18 (its T-0270) answers M-12: each of `market.order-entry.port`, `market.market-data.port`, `market.drop-copy.port` and `server.port` may be 0, the venue binds a free port, and its readiness file and `VENUE_READY` line give the ports it bound (read by key, since lines may be added; `http-port` and `drop-copy-port` are new lines). An explicit 0 no longer means the default. T-0072 moves the simulator to 0.1.19; the user asked on 2026-10-22 for this change as a task of its own.

Acceptance criteria:
- [ ] A market launched by `up` or `serve` is given port 0 for each port the simulator sets, and the run reads the ports it bound from the readiness file, by key; the agents and the report use those ports
- [ ] `freePorts`, and the port range and checks T-0070 added, are removed, unless something still needs to choose a port, in which case what and why is stated in the F-010 design
- [ ] A readiness file that lacks a port the run needs, or gives 0, fails the run naming the file and the key
- [ ] Tests: `MarketProcessTest`'s port tests are replaced by ones that read the bound ports from a readiness file, including a missing or 0 port; `UpCommandTest` still passes with the market on ports it chose itself
- [ ] F-010's design, api-contracts (`up`'s steps), and market-requests M-12 (answered in 0.1.18, and what the simulator now does) say how the ports are chosen
- [ ] The install gate passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes

## In Progress

## Blocked

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

# Simulator BOARD

Next task ID: T-0078

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0076

id: T-0076
feature: F-003 Market connector
component: simulator-connector + simulator-app + docs
tags: connector, logon, reconnect, orders
blocked-by: []
created: 2026-10-22
updated: 2026-10-22

**Hold order entry until the market has answered, so that an order sent just after a logon is not lost**

Found in T-0075 (2026-10-22). The market loses, without a reject, a message that reaches its order-entry engine after the Logon reply and before its library holds the session (its `standalone-venue.md`, "After a logon"; the simulator's M-16). The connector reports `READY` when its own side of the logon completes, so an order sent at once can be lost: in `ReconnectSmokeTest` an order sent 22 to 58 ms before the market's library took the session was never answered. Real runs meet this after a reconnect, and at the start of a run, when the last agents to connect log on just before every agent is started. A lost order is held by its agent as working: a maker clears it at its next requote, which the market answers unknown order; an agent that sends an order and leaves it keeps it until the run ends. The user agreed on 2026-10-22 to file this rather than handle it in T-0075.

Acceptance criteria:
- [ ] What the market answers in the window is established by test: an order, a session-level request such as a `TestRequest` (35=1), and a request the market always answers (for example an order for an unknown symbol, as the market's reference test uses), each sent at once after the logon
- [ ] The connector does not report `READY`, after a logon or a reconnect, until its order-entry session has had an answer from the market to something that is always answered, or reports the agent's first orders as unconfirmed and sends again one unanswered after a few seconds; the choice, and what it costs at the start of an 84-agent run, are stated in F-003
- [ ] An order sent the moment the connector is `READY`, after a logon and after a reconnect, is answered: tested repeatedly, so that the window would be met if it were open; and `ReconnectSmokeTest`'s resend (T-0075) is either kept as a guard or removed, with the reason stated
- [ ] F-003 (the edge case T-0075 recorded, and R-04 or R-10 as changed) and market-requests M-16 say what the connector now does
- [ ] The install gate passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test -am verify` passes

### T-0077

id: T-0077
feature: F-008 Command line + F-010 Scenario bundles (test stability)
component: simulator-integration-test
tags: flake, tests, load
blocked-by: []
created: 2026-10-23
updated: 2026-10-23

**Make `ScenarioRunSmokeTest` and `UpCommandTest` reliable: a traded-count mismatch, and fixed timings under load**

Found in T-0075's 10 consecutive `mvn -pl simulator-integration-test -am verify` runs (2026-10-22 to 23, logs in `runs/t0075/`, git-ignored), three of which failed in tests other than the one T-0075 changed. (1) v02, load average 14 to 9: `ScenarioRunSmokeTest.runsABoundedScenarioToItsDurationAndLeavesCleanly`, line 104, "everything the takers traded, they traded with the maker": the maker's summary said 62 fills and 2,120 shares, the momentum and noise agents' 21 + 43 fills and 580 + 1,610 shares, while the positions (-180, +10, +170) net to zero. Either the two takers traded 35 shares with each other (the momentum agent sends IOC limits and the noise agent market orders, so neither should rest, unless the market rests a market order's remainder), or the maker missed one buy and one sell report. (2) v07, load rising to 55 from other work on the machine: `aSessionDroppedByTheMarketDoesNotFailTheRun`, line 183, "the market had the session to drop": the test drops `SIM_AGENT1.OE` at a fixed 2 s after starting the run, before the agent had logged on. (3) v08, the same load: `UpCommandTest.aStopEndsAnOpenEndedRunInOrder` and `aFailedLogonStopsTheMarket`: the launched market was not ready within 60 s; its web context alone took 25 to 29 s to start.

Acceptance criteria:
- [ ] The v02 mismatch's cause is found, from a run that reproduces it with each fill's counterparty or ClOrdID logged: a trade between the takers (then the assertion is corrected to what the scenario allows), or a fill report the maker did not count (then that is fixed, in the simulator or filed against the market in market-requests.md)
- [ ] `aSessionDroppedByTheMarketDoesNotFailTheRun` drops the session once the agent holds it, not at a fixed time
- [ ] `UpCommandTest`'s launched markets have a ready timeout that a loaded machine meets, or the tests wait on readiness some other way; the reason for the value is stated
- [ ] 10 consecutive runs of `mvn -pl simulator-integration-test -am verify` pass, with the load recorded
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` passes with 0 new Checkstyle / ErrorProne / NullAway findings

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

## In Progress

## Blocked

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

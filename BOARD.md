# Simulator BOARD

Next task ID: T-0070

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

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

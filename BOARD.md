# Simulator BOARD

Next task ID: T-0071

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0070

id: T-0070
feature: F-008 Command line / F-010 Scenario bundles / F-003 Market connector (test stability)
component: simulator-integration-test + simulator-cli
tags: flake, tests, load, up, serve, logon
blocked-by: []
created: 2026-10-20
updated: 2026-10-20

**Make four tests that fail under load reliable: two in `UpCommandTest`, `FailedLogonCleanupTest`, and `SimulatorCliTest`'s `serve` test**

T-0052 ran `mvn -pl simulator-integration-test -am verify` 20 times on 2026-10-20 (logs in `runs/t0052/`, git-ignored; `summary.txt` gives each run's load). From about 13:00 the market project's session was running beside them and the load average was 30 to 57. Seven runs failed, none in the tests T-0052 was about, each in a test that assumes something happens within a fixed time:

- `UpCommandTest.aMarketNotReadyInTimeFailsTheRunAndShowsItsLog` (m15, m19, m20): with a 3 s ready timeout the market's log was still empty, so `up` said, correctly, that the log "has nothing in it"; the test expects "the end of the market's log".
- `UpCommandTest.aMarketThatExitsDuringTheRunFailsTheRunAndShowsItsLog` (m06, m16): in m06 the run failed with "cannot reach the market's order-entry port … (Connection refused)" after the market was ready, before the test killed it; in m16 the market was not ready within the test's 2 minutes at a load of 50.
- `FailedLogonCleanupTest.aFailedMarketDataLogonShouldLogOrderEntryOutAndLetTheAgentTryAgain` line 85 (m19): `marketHasOrderEntrySession` was false the moment the new connector was `READY`; the market registers the session on its own thread after it answers the Logon.
- `SimulatorCliTest.serveShouldRunTheServiceUntilStoppedAndTakeOnlyItsOptions` (m17): `serve` printed nothing within 30 s; its Spring service had not started at a load of 57.

Acceptance criteria:
- [ ] Each failure's cause is established from its kept log, and for m06 whether the market was ready and refused connections or had not bound the port (a fault to report to the market, as a market-requests entry, if it is the market's)
- [ ] Each test is changed so that a slow machine neither fails it nor lets it pass without testing what it means to: waiting for a state rather than assuming it, or making the condition certain; where the test's assertion is altered, the user is shown the change first
- [ ] No timeout is lengthened and no assertion loosened as the whole of a fix
- [ ] After the changes, 10 consecutive full runs of `mvn -pl simulator-integration-test -am verify` pass, with the load recorded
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

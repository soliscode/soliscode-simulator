# Simulator BOARD

Next task ID: T-0027

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0023

id: T-0023
feature: F-004 Topology A embedded-market smoke (follow-up)
component: simulator-connector + market (external)
tags: connector, execution-report, fix, investigation, follow-up
blocked-by: []
created: 2026-10-07
updated: 2026-10-07

**Chase down `ExecutionReport`s arriving with `Side=0`**

Noted at T-0019 close: the market occasionally emits 35=8 with tag 54 `Side=0`, which is not a defined FIX 4.4 value, apparently on the self-match-prevention cancellation path. `Side.fromWire` throws, and the catch-all in `ArtioInboundSessionHandler` logs at ERROR and drops the report, so the agent never learns that order's outcome.

Acceptance criteria:
- [ ] Root cause identified and written up in the task outcome: which market code path emits `Side=0`, and under what conditions
- [ ] A test reproduces the condition deterministically (two same-firm agents crossing, or whichever trigger the investigation finds)
- [ ] If the defect is market-side, it is reported to the market project with the reproduction, and the report is linked in the task outcome
- [ ] The simulator no longer loses the report: the agent receives an `ExecutionReportEvent` for the affected order, with the side recovered from the connector's own record of the order when the wire value is invalid
- [ ] The invalid-side case is logged once at WARN with the `ClOrdID`, not as an ERROR-level decode failure
- [ ] Unit test covers an inbound 35=8 with `Side=0`
- [ ] `TopologyAEmbeddedMarketSmokeTest` runs with no ERROR-level decode logs
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` passes with 0 new Checkstyle / ErrorProne / NullAway findings

## In Progress

_(empty)_

## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

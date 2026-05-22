# Simulator BOARD

Next task ID: T-0013

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0012

id: T-0012
feature: design
component: docs/design/system/decisions
tags: adr, market-connectivity, amendment, managed-market
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**Amend ADR-003 — external vs. managed market in Topology B/C**

Add a paragraph to [`docs/design/system/decisions/003-market-connectivity.md`](docs/design/system/decisions/003-market-connectivity.md) clarifying that Topology B and C support two deployment-time modes for the market under test: **external** (operator started the market separately; simulator just connects) and **managed** (simulator's controller launches the market from market JARs and a operator-supplied market config YAML). The wire-level behavior is identical between the two; the difference is who owns the market's process lifecycle. Topology A is necessarily managed (the market is embedded in the simulator JVM).

Acceptance criteria:
- [ ] ADR-003 carries a new section "External vs. managed market" (or similar)
- [ ] The section states that wire behavior (FIX 4.4 over TCP) is identical in both modes
- [ ] The section notes that the market's config is operator-authored and supplied as a separate YAML file in managed mode; the simulator does not synthesize the market's config
- [ ] Topology A remains the only purely-managed mode (in-JVM embed); Topology B/C support either
- [ ] No regression: existing connector / session / topology language is unchanged













## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

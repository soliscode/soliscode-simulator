# Simulator BOARD

Next task ID: T-0012

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0011

id: T-0011
feature: design
component: docs/design/system/decisions
tags: adr, observability, ongoing-mode, amendment
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**Amend ADR-010 — checkpoint reports + CSV rotation for ongoing mode**

Amend [`docs/design/system/decisions/010-observability.md`](docs/design/system/decisions/010-observability.md) to add ongoing-mode observability:
- Periodic checkpoint report ZIPs on a scenario-configured cadence (no default — author must specify per the user directive)
- CSV file rotation policy to bound disk usage for time-series outputs
- Rolling-window stylised-fact computation in addition to the per-run-end form

Acceptance criteria:
- [ ] ADR-010 carries an "Ongoing-mode observability" section
- [ ] Checkpoint report mechanism is defined (per-cadence ZIP + `current` symlink, no default cadence)
- [ ] CSV rotation policy is defined (rotation by size or by time, with retention window)
- [ ] Rolling-window stylised-fact computation is committed alongside the per-run-end form
- [ ] No regression: bounded-scenario observability remains unchanged












## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

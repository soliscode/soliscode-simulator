# Simulator BOARD

Next task ID: T-0011

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0010

id: T-0010
feature: design
component: docs/design/system/decisions
tags: adr, event-model, ongoing-mode, amendment
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**Amend ADR-007 — EventTimeline must be lazy/live for ongoing-mode correctness**

Add an implementation-discipline note to [`docs/design/system/decisions/007-event-model.md`](docs/design/system/decisions/007-event-model.md) clarifying that the controller's `EventTimeline` must be implemented as a lazy / live data structure so it supports ongoing scenarios without unbounded memory growth. Stochastic generators emit events incrementally as their arrival processes fire; scripted events are inserted at parse time with relative-timestamp resolution (`at: "+1h"` per the T-0009 amendment to ADR-009).

Acceptance criteria:
- [ ] ADR-007 carries an "Implementation discipline: lazy EventTimeline" note in the Decision or Consequences section
- [ ] The note explains why the timeline cannot be pre-resolved into a list at scenario load for ongoing scenarios
- [ ] Relative-timestamp event-script form is acknowledged (cross-references ADR-009)
- [ ] No regression: bounded-scenario behaviour is unchanged











## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

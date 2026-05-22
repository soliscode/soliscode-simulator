# Simulator BOARD

Next task ID: T-0010

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0009

id: T-0009
feature: design
component: docs/design/system/decisions
tags: adr, scenario-configuration, ongoing-mode, amendment
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**Amend ADR-009 for ongoing-mode support**

Amend [`docs/design/system/decisions/009-scenario-configuration-model.md`](docs/design/system/decisions/009-scenario-configuration-model.md) to add explicit support for ongoing scenarios (run until operator-stopped) per the user directive. Changes:

- `scenario.duration` accepts `ongoing` (or `null`) in addition to ISO-8601-style durations
- Ongoing + `ACCELERATED` time mode is rejected at config-validation time
- Scripted events support relative timestamps (`at: "+1h"`) — relative is the only sensible form in ongoing mode; absolute timestamps continue to work in bounded scenarios
- Termination semantics: an `ongoing` scenario terminates only via operator-issued `STOP` ControlEvent (admin API or scripted `controls:` block)

Acceptance criteria:
- [ ] ADR-009 carries an "Ongoing mode" subsection that defines the `duration: ongoing` form
- [ ] Validation rule against `ongoing + ACCELERATED` is documented
- [ ] Relative-timestamp event-script form (`at: "+Nh"`) is described with an example
- [ ] The ControlEvent semantics for ongoing termination are clarified
- [ ] No regression: existing bounded-scenario examples in the ADR remain valid










## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

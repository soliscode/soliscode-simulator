# Simulator BOARD

Next task ID: T-0014

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0013

id: T-0013
feature: design
component: docs/design/system/decisions
tags: adr, scenario-configuration, deployment, amendment
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**Amend ADR-009 — `market:` deployment block for external vs. managed mode**

Replace the simple `market_connection:` block in [`docs/design/system/decisions/009-scenario-configuration-model.md`](docs/design/system/decisions/009-scenario-configuration-model.md)'s deployment.yaml example with a richer `market:` block that takes one of two forms:

- `market.connect_to: { host, port_a, port_b }` — external mode (current behavior)
- `market.launch: { jar, config_yaml, jvm_opts, ready_check, shutdown_grace }` — managed mode

The simulator hands `config_yaml` to the market launch command verbatim — no synthesis. Aligned with ADR-003's "External vs. managed market" section from T-0012.

Acceptance criteria:
- [ ] ADR-009's deployment.yaml example shows the new `market:` block with both `connect_to:` and `launch:` forms documented
- [ ] Validation rule "exactly one of `connect_to:` or `launch:` is set" is captured
- [ ] Topology A scenarios use `market.launch:` form (or an implicit embed form documented in ADR-003)
- [ ] Cross-reference to ADR-003's managed-market discussion
- [ ] No regression: bounded-scenario / ongoing-mode examples elsewhere in the ADR remain valid














## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

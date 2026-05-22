# Simulator BOARD

Next task ID: T-0009

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0008

id: T-0008
feature: design
component: docs/design/system/decisions
tags: adr, observability, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-010: Observability**

Write [`docs/design/system/decisions/010-observability.md`](docs/design/system/decisions/010-observability.md) consolidating the metrics, aggregation, recording, and reporting commitments that every prior ADR has piled onto the observability surface. Must cover: the per-tier metrics taxonomy (per-agent, per-instrument, per-process, controller-level, scenario-run-level), the aggregation pipeline (per-process emit → controller collect), the instrumentation library choice, the storage and reporting formats (live dashboards, post-run reports), per-scenario-run metadata (ADR-009), and how the simulator's observability stack relates to the market under test's existing Micrometer + Prometheus setup.

Acceptance criteria:
- [ ] ADR file exists at `docs/design/system/decisions/010-observability.md`
- [ ] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [ ] Survey section cites concrete sources (ABIDES post-run analysis approach, MAXE logging agents, Simudyne built-in metrics, commercial observability stacks for trading systems, the market under test's Micrometer/Prometheus baseline)
- [ ] At least three options considered for the metrics architecture (in-process Micrometer mirroring the market, controller-side aggregation via SBE/Aeron, post-run log-file analysis pipeline only)
- [ ] Decision fixes: (a) the per-tier metrics taxonomy with concrete metric names per tier, (b) the instrumentation library and emit-aggregate model, (c) the live and post-run reporting surfaces, (d) the per-run metadata bundle from ADR-009, (e) parity-violation alarm wiring from ADR-008
- [ ] Consequences enumerate what tooling the simulator must provide (post-run report generator, dashboards, alarm integration) and the path forward for time-series storage at scale









## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

# Simulator BOARD

Next task ID: T-0008

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0007

id: T-0007
feature: design
component: docs/design/system/decisions
tags: adr, scenario-configuration, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-009: Scenario and Configuration Model**

Write [`docs/design/system/decisions/009-scenario-configuration-model.md`](docs/design/system/decisions/009-scenario-configuration-model.md) consolidating the scenario configuration grammar that every prior ADR has piled commitments onto. Must cover: scenario top-level structure, instrument catalogue (with ADR-006 fundamental parameters), agent population blocks (kind / count / parameters / `InstrumentSelector` per ADR-005, with `LatencyProfile` per channel per ADR-008), event blocks (scripted `events:` and stochastic `event_generators:` per ADR-007), the wall-clock vs accelerated time toggle (ADR-001), the controller-level `ControlEvent`s (clock advance, halt, configuration reload), the deployment-config split (`simulator.topology`, `simulator.sessions.mode` per ADR-003 — separate from scenario), and the "simple-to-complex spectrum" from the handoff prompt.

Acceptance criteria:
- [ ] ADR file exists at `docs/design/system/decisions/009-scenario-configuration-model.md`
- [ ] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [ ] Survey section cites concrete sources (ABIDES Python config, MAXE XML config, Simudyne / QuantReplay / SHIFT config approaches, mainstream YAML / Spring Boot / Helm overlay patterns)
- [ ] At least three options considered for the configuration approach (single-file YAML vs. modular YAML with includes/overlays vs. code-based scenarios as ABIDES does) with pros and cons
- [ ] Decision fixes: (a) configuration language (YAML), (b) top-level scenario file structure, (c) the deployment-vs-scenario split, (d) the validation and template/overlay mechanism, (e) the `ControlEvent` taxonomy and how the controller delivers control messages, (f) how the simple-to-complex spectrum is supported (no-event smoke test → full-stack realistic scenario)
- [ ] Consequences enumerate what the decision requires of ADR-010 (per-scenario run metadata, scenario-run identifiers), and what tooling the simulator must provide (validator, template-expansion, dry-run)








## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

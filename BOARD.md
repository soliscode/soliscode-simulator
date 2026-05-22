# Simulator BOARD

Next task ID: T-0006

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0005

id: T-0005
feature: design
component: docs/design/system/decisions
tags: adr, event-model, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-007: Event Model**

Write [`docs/design/system/decisions/007-event-model.md`](docs/design/system/decisions/007-event-model.md) defining the full `MarketEvent` taxonomy and the controller-side mechanism for generating, scheduling, and injecting exogenous events. Aligned with ADR-004's `onMarketEvent` handler + `InstrumentScope`, ADR-005's `NewsTraderAgent` and `InformedAgent` consumers, and ADR-006's `MarketEvent.fundamental_impact` payload commitment.

Acceptance criteria:
- [ ] ADR file exists at `docs/design/system/decisions/007-event-model.md`
- [ ] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [ ] Survey section cites concrete sources (ABIDES news/oracle shocks, Poisson and Hawkes news arrival models, regime-change literature, commercial-simulator event injection)
- [ ] At least three options considered for event generation (scripted/scheduled vs. stochastic process vs. hybrid; per-instrument vs. broadcast)
- [ ] Decision fixes: (a) the full `MarketEvent` category taxonomy with payload schema per category, (b) the controller-side generation/scheduling mechanism, (c) the advance-knowledge delivery model for `InformedAgent`, (d) the relationship between `MarketEvent` arrival and the ADR-006 fundamental-impact jump
- [ ] Consequences enumerate what the decision requires of ADR-008 (event routing/scope-filter delivery), ADR-009 (scenario YAML for event scripts and stochastic-event generators), and ADR-010 (event-arrival metrics)






## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

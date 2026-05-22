# Simulator BOARD

Next task ID: T-0004

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0003

id: T-0003
feature: design
component: docs/design/system/decisions
tags: adr, agent-taxonomy, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-005: Agent Taxonomy**

Write [`docs/design/system/decisions/005-agent-taxonomy.md`](docs/design/system/decisions/005-agent-taxonomy.md) enumerating the agent kinds the simulator ships, their hierarchy, and the behavioural contract each kind commits to. Aligned with ADR-004's `Agent` base class and ADR-007's `MarketEvent` taxonomy (deferred — must not depend on the specific event categories).

Acceptance criteria:
- [ ] ADR file exists at `docs/design/system/decisions/005-agent-taxonomy.md`
- [ ] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [ ] Survey section cites concrete sources (ABIDES, SHIFT, MAXE, Stockyard, plus the classical agent-zoo academic precedent — Santa Fe, Chiarella, Lux/Marchesi, etc.) for the agent kinds they ship
- [ ] At least three options considered for the taxonomy structure (flat list vs. hierarchical class tree vs. behaviour-composition / mixin) with pros and cons
- [ ] Decision enumerates a concrete starter set of agent kinds with one-line behavioural contracts each, organised as a hierarchy under `Agent` (ADR-004)
- [ ] Consequences enumerate what the decision requires of ADR-006 (Valuation) and ADR-009 (Scenario config), and call out the extensibility surface for user-supplied agent kinds




## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

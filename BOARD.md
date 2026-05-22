# Simulator BOARD

Next task ID: T-0003

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0002

id: T-0002
feature: design
component: docs/design/system/decisions
tags: adr, agent-architecture, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-004: Agent Architecture**

Write [`docs/design/system/decisions/004-agent-architecture.md`](docs/design/system/decisions/004-agent-architecture.md) defining the base agent model: the actor isolation contract, lifecycle / state machine, the inputs an agent receives (clock ticks, market data, execution reports, session-state changes), the surface for outbound actions (orders, cancels, market-data subscriptions), the extensibility model for new agent kinds, and the actor constraints (no agent-to-agent communication, single-owner state, mailbox semantics). Aligned with ADR-002 (ForkJoinPool actor model) and ADR-003 (MarketConnector surface).

Acceptance criteria:
- [ ] ADR file exists at `docs/design/system/decisions/004-agent-architecture.md`
- [ ] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [ ] Survey section cites concrete sources (ABIDES, SHIFT, MAXE, Stockyard, plus any relevant academic ABM precedent) for how each models the base agent
- [ ] At least three options considered for the agent execution model (event-handler vs. step-based vs. coroutine/continuation) with pros and cons
- [ ] Decision defines a complete state machine for an agent (lifecycle states + transitions), the mailbox contract, and the agent extensibility model
- [ ] Consequences enumerate what the decision requires of downstream ADRs (taxonomy, valuation, event model, information model, scenario model)



## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

# Simulator BOARD

Next task ID: T-0005

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0004

id: T-0004
feature: design
component: docs/design/system/decisions
tags: adr, valuation-model, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-006: Valuation Model**

Write [`docs/design/system/decisions/006-valuation-model.md`](docs/design/system/decisions/006-valuation-model.md) defining the fundamental-value process per instrument, the form of private noisy observations that `ValueAgent` and `InformedAgent` read (ADR-005), how exogenous `MarketEvent`s (ADR-007 — deferred) impact the fundamental process, and the responsibility split between the simulation controller (which owns the fundamental process) and agent code (which only sees its private signal).

Acceptance criteria:
- [ ] ADR file exists at `docs/design/system/decisions/006-valuation-model.md`
- [ ] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [ ] Survey section cites concrete sources (ABIDES's Ornstein-Uhlenbeck mean-reverting fundamental, Chiarella-Iori, Lux-Marchesi, and any other relevant academic precedent for the fundamental-value process used in agent-based market simulators)
- [ ] At least three options considered for the fundamental-value process (e.g. mean-reverting OU, geometric Brownian motion, jump-diffusion, regime-switching) with pros and cons
- [ ] Decision fixes (a) the per-instrument fundamental process, (b) the private-signal model that `ValueAgent`/`InformedAgent` consume, (c) the channel by which `MarketEvent`s modify the fundamental, (d) the ownership split between controller and agents
- [ ] Consequences enumerate what the decision requires of ADR-007 (event payload shape), ADR-008 (how the private signal is delivered to agents — sidechannel or mailbox), and ADR-009 (per-instrument fundamental parameters in scenario YAML)





## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

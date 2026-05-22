# Simulator BOARD

Next task ID: T-0007

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0006

id: T-0006
feature: design
component: docs/design/system/decisions
tags: adr, information-model, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-008: Information Model**

Write [`docs/design/system/decisions/008-information-model.md`](docs/design/system/decisions/008-information-model.md) defining the agent's information surface: the three distinct information channels (public market data via FIX, exogenous `MarketEvent` from the controller, private `PrivateSignal` from the controller), the per-channel subscription/visibility rules, the latency model on each channel, and the routing/scope-filtering layer that delivers each event kind from its producer to the appropriate agents.

Acceptance criteria:
- [ ] ADR file exists at `docs/design/system/decisions/008-information-model.md`
- [ ] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [ ] Survey section cites concrete sources (ABIDES per-pair latency matrix, MAXE delay model, Stockyard network-latency matrix, real-market data feed structure such as ITCH/MDPL/MDP3)
- [ ] At least three options considered for the latency model (zero/idealised, fixed per-channel, per-pair matrix as ABIDES does, distribution-based jitter)
- [ ] Decision fixes: (a) the three information channels and what each carries, (b) the subscription/visibility rules per agent kind, (c) the latency model on each channel including the public-data parity guarantee for `InformedAgent`, (d) the routing/scope-filtering layer (per-process and per-agent)
- [ ] Consequences enumerate what the decision requires of ADR-009 (per-agent and per-channel latency configuration in scenarios) and ADR-010 (per-channel latency histograms, drop counters, parity-violation alarms)







## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

# Simulator BOARD

Next task ID: T-0002

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0001

id: T-0001
feature: design
component: docs/design/system/decisions
tags: adr, market-connectivity, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-003: Market Connectivity**

Write [`docs/design/system/decisions/003-market-connectivity.md`](docs/design/system/decisions/003-market-connectivity.md) describing how agents connect to the market under test: FIX session management at scale (Artio), SBE encoding, session lifecycle, and the in-process vs over-the-wire mode selection. Aligned with the market's transport-and-codec decision (market ADR-004) and session-layer decision (market ADR-008).

Acceptance criteria:
- [ ] ADR file exists at `docs/design/system/decisions/003-market-connectivity.md`
- [ ] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [ ] Survey section cites concrete sources (ABIDES, SHIFT, MAXE, Stockyard, plus any relevant commercial systems) for how each handles FIX-style connectivity
- [ ] At least three options considered for connectivity topology / FIX-session strategy with pros and cons
- [ ] Decision is consistent with ADR-002 (Artio + multi-process) and with the market's existing Transport/Codec design
- [ ] Consequences enumerate what the decision requires of downstream ADRs (agent process sizing, session pooling, codec selection, accelerated-time integration)


## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

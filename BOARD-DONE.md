# Simulator BOARD — Done

Archive of completed tasks for the agent-based market simulator. Newest completion first. See [BOARD.md](BOARD.md) for active work and [CLAUDE.md](CLAUDE.md) for the task-tracking rules.

## Done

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
- [x] ADR file exists at `docs/design/system/decisions/003-market-connectivity.md`
- [x] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [x] Survey section cites concrete sources (ABIDES, SHIFT, MAXE, Stockyard, plus any relevant commercial systems) for how each handles FIX-style connectivity
- [x] At least three options considered for connectivity topology / FIX-session strategy with pros and cons
- [x] Decision is consistent with ADR-002 (Artio + multi-process) and with the market's existing Transport/Codec design
- [x] Consequences enumerate what the decision requires of downstream ADRs (agent process sizing, session pooling, codec selection, accelerated-time integration)

Outcome: one FIX-only connector across the market's three topologies (A/B/C), with session structure (`split` default / `shared` opt-in) as a second orthogonal config axis. SBE is reserved for the control plane (controller-to-agent over Aeron), not the trading path. Same scenario YAML runs unchanged across all six (3×2) deployment combinations. See [003-market-connectivity.md](docs/design/system/decisions/003-market-connectivity.md).


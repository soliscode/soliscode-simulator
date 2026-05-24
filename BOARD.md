# Simulator BOARD

Next task ID: T-0017

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0016

id: T-0016
feature: F-003 MarketConnector (continuation)
component: simulator-agent-api + simulator-connector + simulator-kernel
tags: feature, connector, artio, session-2-continuation
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**F-003 continuation — shared session mode + reconnect-with-backoff**

Continues T-0015's F-003 work. Implements two deferred items that do not require Artio FIX 4.4 codec generation: shared session mode (F-003 R-03 alternate branch) and reconnect-with-backoff (F-003 R-10). The Artio runtime adapter and full FIX round-trip remain deferred to a future session along with the Topology A embedded-market smoke.

Acceptance criteria:
- [ ] `SessionMode` enum exists (`SPLIT`, `SHARED`) in `simulator-agent-api`
- [ ] `ArtioMarketConnector` accepts either one `SessionSender` (SHARED) or two (SPLIT) at construction; routing in `submit` / `cancel` / `subscribe` picks the correct sender per mode
- [ ] Shared-mode unit tests cover: aggregate-state derivation from the single session, all outbound message kinds routed to the shared sender, inbound dispatch unchanged
- [ ] `Reconnector` (new class in `simulator-connector`) implements exponential-backoff retry on the F-001 `Scheduler` interface
- [ ] `ArtioMarketConnector` integrates `Reconnector`: when an unexpected session drop occurs while in `READY`, the reconnector schedules retry attempts; on max-attempts exhaustion, the connector transitions to `FAILED`
- [ ] Reconnector unit tests cover: initial-backoff scheduling, exponential growth capped at max-backoff, max-attempts terminal, reset on successful reconnect
- [ ] Full `mvn clean install` succeeds; checkstyle 0 violations; ErrorProne + NullAway 0 findings on the opted-in modules; all existing tests still pass

















## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

# Simulator BOARD

Next task ID: T-0039

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0037

id: T-0037
feature: F-002 / F-003 / F-004 (documentation)
component: docs
tags: docs, cleanup
blocked-by: []
created: 2026-10-09
updated: 2026-10-09

**Bring the F-002, F-003, and F-004 docs in line with what has been built**

Three early feature docs still describe as deferred, or as limits, things that later tasks delivered. Found when sweeping the docs for unfiled work on 2026-10-09.

Acceptance criteria:
- [ ] F-003 no longer lists `shared` session mode as out of scope; it is implemented and covered by `ArtioMarketConnectorSharedModeTest`
- [ ] F-004 no longer says the smoke has one agent and one connector, or that it does not assert a fill; its out-of-scope and open-question entries match the smokes that exist
- [ ] F-002's out-of-scope list no longer defers the connector wiring (delivered by F-003) or the fundamental-engine wiring (delivered by F-006), and no longer calls the control API "F-007", which is scenario configuration
- [ ] Each remaining out-of-scope and open-question entry in F-001 to F-004 is checked against the code, and any other stale entry found is corrected
- [ ] `CLAUDE.md`'s pointers to `docs/design/system/constitution.md` and to "Features 001–029" are checked against what exists, and the user is told what is missing rather than the pointers being silently changed

## In Progress

_(empty)_

## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

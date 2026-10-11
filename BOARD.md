# Simulator BOARD

Next task ID: T-0042

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0040

id: T-0040
feature: project documentation
component: CLAUDE.md + docs
tags: docs, claude-md, cleanup
blocked-by: []
created: 2026-10-09
updated: 2026-10-11

**Rewrite `CLAUDE.md` for this repository**

`CLAUDE.md` tells every session to read files that do not exist and describes a different project's layout; it reads as though it was copied from the market project. T-0037 checked each pointer and changed nothing. Missing: `docs/design/system/constitution.md`, `architecture.md`, `domain-model.md`, `api-contracts.md`; all four files under `docs/design/reference/`; `docs/design/components/`; `docs/design/modules/`; `.ai/_index.md`; `.ai/agents/`; `.claude/commands/`; `.settings/org.eclipse.jdt.core.prefs`. Wrong: ADRs "001–011" (there are ten), features "001–029" (there are nine), the `market-*` module names and the "Planned Module Structure" table (the modules are `simulator-*`), and build commands naming `com.soliscode.MarketApplication` and `market-1.0-SNAPSHOT.jar`.

The rules the file sets for how work is done — task tracking in `BOARD.md`, a branch per task, no unilateral decomposition, the static-analysis gates and prohibited flags, the Mermaid convention — are in use and are not in question.

The first criterion was answered by the user on 2026-10-11: the missing design documents do not exist elsewhere and are to be written from the simulator's design before `CLAUDE.md` is rewritten. That is T-0041, which blocks this task; `CLAUDE.md` should then refer to the documents as written.

Acceptance criteria:
- [ ] Before anything is rewritten, the user is asked whether the missing design documents (constitution, architecture, domain model, API contracts, reference docs) exist elsewhere and should be brought in, or do not exist and should stop being referenced; the answer is recorded in this task
- [ ] Every path `CLAUDE.md` names exists, or the reference is removed
- [ ] The project overview, repository layout, and module table describe this repository: its `simulator-*` modules, what each holds today, and which are still empty
- [ ] The documentation table lists what exists: the ADRs under `docs/design/system/decisions/` and features 001 to 009, with the counts right
- [ ] The navigation rules name documents that exist; "read the constitution and architecture before writing any code" is replaced by a rule that can be followed
- [ ] Build and run commands work as written from the repository root, including how to run the `validate` and `run` commands of F-008
- [ ] The dependency rule in the module section matches the module graph as built (for example, that the agent modules do not depend on the controller)
- [ ] The task-tracking, branching, no-decomposition, static-analysis, and Mermaid sections are kept, changed only where they refer to something that does not exist
- [ ] The Java tooling section is checked against what is installed and usable in this repository, and corrected or removed
- [ ] The empty "Critical Design Constraints" heading is either filled with constraints the code relies on or removed
- [ ] `AGENTS.md`, untracked in the working tree, is not touched unless the user says what it is for

## In Progress

_(empty)_

## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

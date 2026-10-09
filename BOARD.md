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

### T-0036

id: T-0036
feature: F-009 Deployment configuration (first slice)
component: simulator-config + simulator-app + simulator-cli + simulator-integration-test + docs
tags: deployment, configuration, yaml, json-schema, sessions, feature-spec
blocked-by: []
created: 2026-10-09
updated: 2026-10-09

**Deployment configuration, first slice — where the market is and which session each agent uses, from a file**

ADR-009 splits configuration in two: `scenario.yaml` says what runs, `deployment.yaml` says where. Only the first exists. The market's address and the mapping from a scenario's agents to FIX sessions are supplied by the caller: the test fixture hands out its three connectors in file order, and the `run` command of T-0035 takes them as command-line options. This task builds the first slice of `deployment.yaml`: enough to run one scenario, unchanged, against differently configured markets by changing only the deployment file.

In scope: `deployment.topology` (A only), `deployment.sessions.mode` (split or shared), `deployment.market.connect_to` (host and ports), and the mapping from population and index to session name; validation against a JSON Schema and against the scenario it is paired with; `validate` and `run` taking a deployment file. Not in scope: `market.launch` (managed mode); `controller` and `processes` blocks and anything multi-process; TLS; Topology B and C.

Blocked by T-0035: a deployment file has no consumer until something runs a scenario.

Acceptance criteria:
- [ ] `docs/design/features/009-deployment-configuration/requirements.md` and `design.md` exist, covering this slice and naming what later slices add
- [ ] A `deployment.yaml` is parsed with Jackson's YAML support and validated against a JSON Schema (Draft 2020-12) under `simulator-config/src/main/resources/schemas/`, with the same every-problem-at-once reporting as the scenario loader
- [ ] The file gives the market's host and its order-entry and market-data ports, and the session mode
- [ ] The file gives the rule that names each agent's sessions from its population and index, with a way to name individual agents' sessions explicitly
- [ ] A deployment is validated against the scenario it is paired with: a population it names must exist, every agent must end up with a session name, and no two agents may share one
- [ ] Blocks of ADR-009's `deployment.yaml` that this slice does not implement (`market.launch`, `controller`, `processes`, topology B or C) are refused, not ignored
- [ ] `validate <scenario> <deployment>` checks both files and their pairing; `run <scenario> <deployment>` uses the deployment in place of T-0035's command-line options, which remain as a default-local deployment when no file is given
- [ ] Unit tests cover parsing, each validation failure, the session-naming rule and its overrides, and both session modes
- [ ] An integration test runs one scenario file against the embedded market under two different deployment files and passes under both
- [ ] ADR-009's example `deployment.yaml` is checked against this slice, and the F-009 docs list which of its blocks are supported and why the others are not
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

## In Progress

_(empty)_

## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

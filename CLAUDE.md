# CLAUDE.md

An agent-based electronic market simulator in Java 25 with Maven. It runs a population of trading agents against a real market, the sibling `market` project at `../market`; the simulator has no matching engine, and every agent connects to the market as its own client over the FIX Trading Community's protocols: FIX 4.4, FIX 5.0 SP2 market data over FIXT.1.1, and FIXP 1.1 order entry with SBE application messages, each for a population whose deployment says so (`deployment.protocols`, T-0136, T-0138). It must work with any such market, so don't shape its behaviour on the sibling market's quirks.

The ADRs (001–010, proposals; 011, accepted) describe a much larger system than has been built. What exists is one process that loads a scenario, connects agents to a market (running already, or started by `up`), runs for the scenario's duration, and reports. **Don't describe something from an ADR as existing without checking the feature docs and the code.** [`AGENTS.md`](AGENTS.md) points Codex, which reviews the code written here, at this file.

## Where things are

| Path | What |
|------|------|
| [`docs/design/system/constitution.md`](docs/design/system/constitution.md) | Goals, scope, quality requirements, isolation rules (section 7), anti-patterns. **Read before writing code**, with `architecture.md`. |
| [`docs/design/system/architecture.md`](docs/design/system/architecture.md) | Tiers, modules and their dependency graph (section 3), topologies, threading, and where the ADRs and the code differ (section 9) |
| `docs/design/system/domain-model.md`, `api-contracts.md` | State machines, orders, P&L; FIX messages field by field, the agent API, file formats, the command line |
| `docs/design/system/decisions/` | ADRs 001–010: proposals, describing more than is built; ADR-011 (accepted, T-0138): binary order entry over FIXP 1.1 with SBE |
| `docs/design/features/NNN-*/` | Features 001–010, `requirements.md` and `design.md` each. **Read the feature's folder before designing or implementing it.** 010 says at its head which parts are built. |
| `docs/design/reference/` | `java-conventions.md`, `build-and-test.md` (commands, the gates, the embedded market, the webui framework, pitfalls), `dependency-management.md`, `framework-patterns.md` |
| `scenarios/<name>/` | Scenario bundles (F-010): `scenario.yaml`, `deployment.yaml`, `instruments.csv`, `market.yaml` |
| `tools/instrument-tables/` | `generate.py`, which makes a bundle's instrument table from a dated public dataset: an exchange's symbol directory (T-0088), or TreasuryDirect's auction record (`treasury`, with `treasury.py`, #116) (F-010 R-01) |
| `docs/archive/` | The retired `BOARD.md` and `BOARD-DONE.md`. Nothing there is current. |

When the docs and the code disagree, the code and the feature docs say what exists; the ADRs say what was intended. The system documents mark each part "Built", "Partly built" or "Designed"; keep to that.

## Claude Code setup

- **Skills** (`.claude/skills/`): `proceed` (a task from start to ready-to-merge), `commit-and-merge`, `gitlab-task` (the task workflow in full), `gates`, `codex-review`, and `fix-protocol` (the FIX specification reference, the same as the market's).
- **Agents** (`.claude/agents/`): `design-reviewer` and `code-reviewer`, read-only, Opus at high effort (max until 2026-11-01), to [`.claude/review-standard.md`](.claude/review-standard.md), the standard Codex reviews to as well.
- **Reviews** (decided with the user on 2026-10-30; the `codex-review` skill): every task's design, before its code, and every branch, before "commit and merge". The stand-in agent goes first and runs again until it approves; Codex then reviews the approved version once, and again only if its findings lead to changes in behaviour, which the stand-in checks first. If Codex is at its limit, the stand-in's approval is enough to merge. To spend fewer tokens (2026-11-01): the first round gets a tight brief, later rounds resume the same reviewer on what changed since, and a documentation-only fix waits for the next round.
- **Hooks** (`.claude/hooks/`, set in `.claude/settings.json`): edits under `target/`, `generated-sources/` and `runs/` are refused, and so are shell commands that would print or change `~/.m2/settings.xml`.
- **Settings:** `.claude/settings.json` holds only the schema, the hooks and `deny` rules. Personal allows go in `.claude/settings.local.json`, which is git-ignored with `.claude/scheduled_tasks.lock` and `.mcp.json`.
- **Never** print `~/.m2/settings.xml` (it holds credentials) or touch its `soliscode` profile; Maven reads it without being told to. Never commit `.claude/settings.local.json` or `.mcp.json`.

## Tasks (GitLab issues)

Decided with the user on 2026-10-26 (T-0084): tasks are issues in [`soliscode/soliscode-simulator`](https://gitlab.com/soliscode/soliscode-simulator/-/issues); GitLab is reached with `glab` only, not the MCP server; and a task lands on `main` as one squash commit. Issue #N is task `T-N`, padded to four digits (#73 is T-0073). Status is a `workflow::planned`, `workflow::in-progress` or `workflow::blocked` label on an open issue; done is closed. The `gitlab-task` skill has the procedure.

- **Commit only when the user asks.** "Proceed with T-####" means the `proceed` skill: do the task and stop before committing. "Commit and merge" means the `commit-and-merge` skill.
- **One branch per task**, `T-####-<kebab-slug>` off `main`, made before the first edit, design-only tasks included, never reused. Its child tasks (GitLab Tasks under its issue) are done on it too. Only `main` is pushed (`git push origin main`).
- **Ship the whole acceptance list.** Don't split a filed task, defer listed work to a follow-up, call it out of scope, or close with a box unticked. If it looks too large for one session, say so before starting and ask. A regression the work exposes is fixed in the task.
- Decisions that are the user's go to the user, with a recommended option.
- **What the simulator finds in the market** (bugs, and what it needs the market to add) is filed as an issue in the market's project, [`soliscode/soliscode-market`](https://gitlab.com/soliscode/soliscode-market/-/issues), in its form: labels `workflow::planned`, `fix` for a bug, and the `component:C-*` it touches; a "Found in:" line naming the simulator's task; evidence and an acceptance list; then the title prefixed `T-<IID padded to 4>:`. Decided with the user on 2026-10-29. `docs/design/features/010-scenario-bundles/market-requests.md` keeps M-1 to M-20 as the record and takes no new items; a doc that needs to cite one links the market's issue.
- **What the simulator needs from the webui framework** (bugs, and what it needs the framework to add) is filed as an issue in [`soliscode/soliscode-webui`](https://gitlab.com/soliscode/soliscode-webui/-/issues), in its form: no labels, a plain title, a "Found in:" line naming the simulator's task, what was seen, what is proposed, and an acceptance list. Decided with the user on 2026-10-31. `docs/design/features/010-scenario-bundles/webui-requests.md` keeps W-1 to W-6 as the record and takes no new items; a doc that needs to cite one links the framework's issue.
- **GitLab work items are the only work tracker** (decided with the user on 2026-10-31): a task, or a request to another project, is an issue there, and a step of a task worth tracking on its own (a review round, a decision, a run to redo) is a child task under it (the `gitlab-task` skill), never a list in a document. Work on a task may file child tasks under it for its own steps without asking (decided with the user on 2026-11-01); a new task, or anything in another project, waits for the user's ask.

## Context

Decided with the user on 2026-11-01. Claude recommends clearing the context (`/clear`, or a new session) in one line of its closing report, and never clears it itself. The points:
- after a task merges and its issue is closed, before the next task starts (the issue, CLAUDE.md, the skills and memory carry what the next task needs);
- after a release, and any message sent about it;
- before a task in an unrelated area, even mid-session;
- when the session has been compacted and a new task is about to start;
- never in the middle of a task: its review rounds, its test runs and its merge belong to one context.

## Build and test

All commands run from the repository root. Detail and pitfalls are in [`build-and-test.md`](docs/design/reference/build-and-test.md); the `gates` skill says which to run. **Never run two Maven builds at once**: they share `target/` and `~/.m2`.

```bash
mvn -Djacoco.check.skip=true -DskipTests install                  # the install gate: enforcer, Checkstyle, licences, ErrorProne/NullAway, Javadoc (architecture and coverage need the tests)
mvn -pl simulator-integration-test,simulator-admin-ui -am verify  # everything, integration and browser tests (10-16 min)
mvn -pl <module> -am install                                      # one module and its upstream, with tests and coverage
mvn -pl <module> -Djacoco.check.skip=true -Dtest='Class#method' test
mvn -pl simulator-integration-test -Djacoco.check.skip=true -Dtest=Class -Dsurefire.failIfNoSpecifiedTests=false test
mvn -pl <module> validate                                         # enforcer, Checkstyle, licences for one module
```

- The integration tests boot the market inside the test JVM from its release jars in `~/.m2` (`market.version` in the root POM, 0.1.35 today, released from `../market`; `../market/RELEASES.md` lists them). The root POM's `spring.boot.version` must match the market's.
- `simulator-admin-ui` builds against a release of the webui framework (`webui.version`, 0.1.3), never a checkout, from `~/.soliscode/maven-repo` through a `webui-release` profile in `~/.m2/settings.xml`. `AdminUiBrowserTest` drives it in headless Chrome and needs ports 8090 and 4174 free. build-and-test.md, "The webui framework", says how to move to a new release.
- Measure performance with `-Djacoco.skip=true`: the coverage agent makes the simulator and the embedded market about three times slower.

### Running the simulator

No launcher: run `com.soliscode.simulator.cli.SimulatorMain` through Maven after an install, with the Artio JVM flags in `MAVEN_OPTS` for `run` and `up` (F-008, Configuration):

```bash
mvn -q -pl simulator-cli exec:java -Dexec.mainClass=com.soliscode.simulator.cli.SimulatorMain -Dexec.args="<command> ..."
```

Commands: `validate <scenario> [<deployment>] [--expand]` and `validate <bundle> [--expand] [--market-config]` check files and connect to nothing; `up <bundle> [--step-ms n] [--runs dir]` starts the market if the deployment says `market.launch` (from its release jar in `~/.m2`, `launch.release`, or a path, `launch.jar`), runs, and stops everything, writing to `runs/<scenario>-<time>/`; `serve [--port n] [--bundles dir] [--runs dir]` is the orchestrator the admin interface talks to (127.0.0.1:8095; how to run the interface is in the F-010 design, "The admin interface", and what the framework could not do is filed in soliscode-webui, with the record before 2026-10-31 in `docs/design/features/010-scenario-bundles/webui-requests.md`); `run <scenario> <deployment>` or `run <scenario> --host h --oe-port p --md-port p` needs a market already up. Standard output holds only the summary; the log goes to standard error (`-Dsimulator.log.level=DEBUG`, `-Dsimulator.log.libraries=INFO` raise it). Example files are under `simulator-integration-test/src/test/resources/`. See F-008, F-009, F-010.

**Scenario bundles are data.** No class, schema, or production resource may name a bundle, or a symbol in its table in quotes (`"OPEN"`; the bare word is fine), and no test may name a bundle (`BundlesNotNamedInCodeTest`). A bundle that launches a market must name the release the build tests against (`BundleReleasesTest`), and its `market.yaml` must set every setting that release lists in `META-INF/market-settings.json`, or name it under `left-out:` with the reason (F-010 R-06a); the simulator adds no settings of its own beyond what it derives. Per-instrument figures come from the report or `ScaleMeasurementTest` (`-Dscale.run=true -Dscale.bundle=$PWD/scenarios/<name>`).

## Static-analysis gates

The build inherits **soliscode-parent 0.1.19** (T-0156; `../soliscode-parent`, its `docs/guide/`), which brings and fixes every gate: the enforcer (dependency upper bounds, banned artifacts such as `commons-logging`), Checkstyle (the parent's rules, plus the simulator's own in `config/checkstyle/simulator-rules.xml`), the licence check, ErrorProne and NullAway (JSpecify mode, warnings fail), the ArchUnit architecture rules, Javadoc (doclint, every public and protected declaration), and JaCoCo coverage. Each is a **gate, not an advisory**: a finding fails the task like a compile error, and "the tests pass" is no substitute. No property or child setting turns one off (the parent refuses the attempt at `validate`). Before calling Java work done, run the install gate and confirm zero violations and warnings. ErrorProne findings print with an `errorprone.info` link and no `[WARNING]` prefix: count them with `grep -c 'errorprone.info' <log>`.

Never use, without the user's approval in the current session (approval on another task doesn't carry over): `-Dcheckstyle.skip=true`, `-Derrorprone.severity=WARN`, `-Dmaven.test.skip=true` (`-DskipTests` is fine), a `<SuppressionSingleFilter>` for one file, or `@SuppressWarnings("NullAway"|"checkstyle:...")` on production code (on tests only where the rule truly doesn't apply). Nor deactivating one of the parent's profiles (`-P '!…'`). Neither POM has a property to demote the checks; don't add one.

If a gate fires on code you didn't touch, pre-existing or not: stop and tell the user the gate, file and count, and offer (a) fix in line, (b) a filed clean-up task (the default recommendation), or (c) a narrow time-boxed suppression, which must come with a filed task to remove it.

Every module with main code has an empty `.errorprone` file in its root, which the parent requires to run ErrorProne and NullAway there (main sources only); a new module gets one, and `.mvn/jvm.config` must stay as the parent's guide gives it. Every Java file starts with the copyright header (`Copyright 2026 Evan Bergstrom`, `SPDX-License-Identifier: Apache-2.0`), and every public and protected declaration in main code has a doc comment with its `@param`, `@return` and `@throws`. Test JVM flags go in the root POM's `simulator.test.jvm.flags`, never a plugin's `<argLine>`.

## Java tooling

The `LSP` tool (jdtls-lsp plugin) is reliable for one file: use `documentSymbol` to skim a file's structure, and `hover` and `goToDefinition`. Its cross-file answers (`findReferences`, `workspaceSymbol`, `incomingCalls`) are a lower bound: the language server does not import the Maven build, reports the sources as non-project files, and finds only what it has happened to open. **Before renaming or removing a non-private symbol, find its uses with a text search across every module's `src`, main and test**, and use `findReferences` only to add to them. There are no diagnostics or rename operations: compile with Maven (`mvn -pl <module> -am -Djacoco.check.skip=true -DskipTests install`) and edit each use.

Checked here on 2026-10-26: `findReferences` on `WallClockPacer` found 4 references in 2 files, where a text search finds 42 in 9 (it missed `ScenarioRunner` and every test). Check again the same way before trusting it more, and update this section.

## Modules

Fifteen modules; the dependency graph and their contents are in `architecture.md` section 3. `simulator-agent-api` (the agent API: `Agent`, events, `MarketConnector`, `KernelHandle`, `MailboxSink`); `simulator-kernel` (`DefaultScheduler`, `AgentKernel`, `WallClockPacer`); `simulator-connector` (the connector: FIX 4.4, and FIX 5.0 SP2 market data over FIXT.1.1, over Artio; FIXP 1.1 order entry with SBE over its own non-blocking initiator, `FixpRuntime` and `FixpSession`; each session in the protocol `WireProtocol`, the build's registry of protocols, names; generates the FIX and SBE codecs at build time); `simulator-agents-core` (`TradingAgent` and the market maker, momentum, noise and value agents; `ScenarioAgents`); `simulator-config` (scenarios, deployments, bundles, instrument tables, the JSON Schemas); `simulator-controller` (`FundamentalEngine`; the rest is not built); `simulator-app` (`ScenarioRunner`, `BundleRun` behind `up`, `MarketProcess`, and `RunService`/`OrchestratorController` behind `serve`, the one Spring Boot application); `simulator-admin-ui` (the admin interface's webui plugins; talks to `serve` over HTTP only); `simulator-cli`; `simulator-report` (`MarketTape`, `ReportWriter`); `simulator-integration-test` (end to end against the embedded market). `simulator-api`, `-control`, `-metrics` and `-dashboards` are empty, reserved.

## Critical design constraints

The isolation rules in full, and what enforces each, are in `constitution.md` section 7. The ones a change is most likely to break:

- **The simulator reaches the market only over the FIX Trading Community's published protocols (FIX, FIXT, FIXP with SBE), through `MarketConnector`** (L-1). Only `simulator-integration-test` depends on a market artifact, at test scope.
- **The agent modules never depend on `simulator-controller`**: `simulator-agent-api` and `simulator-agents-core` have no route to the fundamental value engine (a test checks). `simulator-app` is the only production module that depends on both.
- **Nothing calls an agent's handlers except the kernel.** Producers deliver through `MailboxSink.enqueue`. Agent state has no locks because one event is handled at a time.
- **An agent reaches the kernel only through its own `KernelHandle`, and can wake only itself.** Don't add a `KernelHandle` method that takes an agent id (a test checks); agent code is never given the `AgentKernel`.
- **Every use of Artio holds its library's lock.** Several Artio libraries run, four by default, each with its own lock and poll thread. Only `ArtioConnectorBootstrap` and `ArtioSessionSender` may call `trySend` or `FixLibrary.poll` (a test checks).
- **Agent code sees no Artio, Aeron or SBE codec types.** They belong to `simulator-connector` (constitution L-4, ADR-011).
- **A scenario says what runs, a deployment says where.** Hosts, ports, session names and topology never go in a scenario.
- **A configuration key the code doesn't implement is refused, never ignored.**
- **Agent logic uses simulated time** (`KernelHandle.currentTime()`), not the wall clock.
- **An agent that drives itself by wakeups schedules the next one in a `finally`**, or one error silences it for the rest of the run.

## Conventions

- **Checkstyle** (soliscode-parent's rules and `config/checkstyle/simulator-rules.xml`, main and test sources): the copyright header, `final` parameters, lines of at most 120 characters, no star imports, import order (`java`, `javax`, `jakarta`, `net`, `org`, `com`, then static), declaration order, no hidden fields (constructor parameters end in `Arg`), cyclomatic complexity at most 15 and NPath at most 500 per method (tests too), test methods in plain camelCase, no `Thread.sleep` in tests, no `System.out`/`System.err` anywhere (`SimulatorMain` opens the CLI's streams on the file descriptors), `main` only in a class named `*Main` or `*Application`. No formatter config: match the surrounding code. More in `java-conventions.md`.
- **Nullness:** JSpecify `@Nullable` in `@NullMarked` packages.
- **Mermaid:** no semicolons in diagrams (node text, edge labels, `Note over`); Mermaid reads `;` as a statement end.
- **Commits:** stage explicitly (no `git add -A`, `git commit -a` or bare `git stash`); end the message with the `Co-Authored-By:` trailer.

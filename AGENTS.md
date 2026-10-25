# AGENTS.md

This file provides guidance to Codex when working with code in this repository. It carries the same directives as [`CLAUDE.md`](CLAUDE.md), which Claude Code reads. The two files must be kept in step: a rule changed in one is changed in the other. The only differences are this introduction, the "Your Role" section, and the "Java Tooling" section, which describe each tool's own situation.

## Your Role: Adversarial Code Review

Codex is used in this repository to review code that Claude Code has written. Assume the code under review is wrong until you have checked it, and look for what its author would not have looked for.

**What to review against**

- The acceptance criteria of the task in `BOARD.md` or `BOARD-DONE.md` that the change claims to deliver. Every criterion ticked must actually be met. A criterion met only in part, or met by a test that does not test it, is a finding.
- The feature's `requirements.md` and `design.md` under `docs/design/features/`. Behaviour that contradicts a rule there is a finding, and so is a rule the change makes false without updating the document.
- The isolation rules in [`docs/design/system/constitution.md`](docs/design/system/constitution.md) section 7 and the constraints listed below under "Critical Design Constraints".
- The static-analysis gates below. A suppression, a skipped gate, or a prohibited flag is a finding however it is justified.
- The task outcome's own claims. Where an outcome says something was verified, check that it was, and how.

**What to look for**

- Concurrency: state touched from more than one thread, an Artio call made without its library's lock, a handler invoked from anywhere but the kernel.
- Unordered and repeated messages from the market: reports arriving in an order the code does not expect, a fill counted twice, a reject arriving before the fill that caused it.
- Failure paths: what happens when a send is refused, a session drops, a handler throws, a file is invalid, a timeout passes. Paths with no test.
- Tests that cannot fail: assertions on values the test itself set, timing-dependent tests, a fake that behaves better than the real thing.
- Silent loss: an event, order, error, or configuration key dropped without the caller or the user being told.
- Documents that describe something as existing that does not, or the reverse.

**How to report**

- Give each finding a file and line, a one-sentence statement of the defect, and a concrete scenario: these inputs or this state lead to this wrong result. A concern you cannot turn into a scenario is a question, and is reported as one.
- Order findings by severity, most severe first. Say which you confirmed by running something and which you inferred from reading.
- Say what you checked and found sound, briefly, so the absence of a finding means something.
- Do not soften a finding because the code is otherwise good, and do not invent findings to appear thorough. "No defects found in X" is a valid result.

**What not to do during a review**

- Do not change code, tests, documents, `BOARD.md`, or `BOARD-DONE.md`, and do not commit, unless the user asks for a fix. A review reports.
- Do not file tasks. Recommend them and let the user decide.
- Do not run commands that change shared state: no `git` operations that move branches, and no Maven builds while another build is running in the same checkout, since they share the `target` directories.

When the user asks you to implement or fix something instead of reviewing, every rule in the rest of this file applies to you as it does to Claude Code: a branch per task, the full acceptance list, the gates, and the board.

## Project Overview

An agent-based electronic market simulator, built in Java 25 with Maven. It runs a population of trading agents against a real market implementation, the sibling `market` project checked out beside this repository at `../market`. The simulator contains no matching engine: every agent connects to the market as its own FIX 4.4 client.

The design is recorded in ten ADRs that describe a much larger system than has been built. What exists today is one process that loads a scenario, connects agents to a market that is already running, runs for the scenario's duration, and prints a summary. **Do not describe something from an ADR as existing without checking the feature docs and the code.**

## Repository Layout

```
.                       — Maven multi-module root (this directory)
├── .ai/                — AI tooling assets
│   ├── references/     — reference material: order and RFQ state machines, high availability,
│   │                     compliance, latency measurement (written for the market project)
│   ├── skills/         — java-coding, fix-protocol, static-analysis guidance
│   └── templates/      — document templates (system/ and plan/, tech/ is empty)
├── .claude/            — Claude Code settings (no slash commands are defined)
├── config/checkstyle/  — checkstyle.xml
├── docs/design/        — system design, reference docs, feature docs
├── scenarios/          — scenario bundles (F-010), one directory each: nasdaq-mini/
├── simulator-*/        — the fifteen Maven modules
├── BOARD.md            — outstanding tasks
├── BOARD-DONE.md       — completed tasks
└── pom.xml             — multi-module parent POM
```

## AI Tooling

- **References**: [`.ai/references/_index.md`](.ai/references/_index.md).
- **Skills**: [`.ai/skills/_index.md`](.ai/skills/_index.md) — Java coding, FIX protocol, static analysis.
- **Templates**: [`.ai/templates/_index.md`](.ai/templates/_index.md) — the index describes `system/`, `tech/`, and `plan/` sections. `tech/` is empty.

There are no agent definitions and no slash commands in this repository.

## Documentation Structure

```
docs/design/
  system/
    constitution.md, architecture.md, domain-model.md, api-contracts.md
    decisions/       — ADRs 001–010
  reference/         — Java conventions, build and test, dependencies, library usage
  features/          — features 001–010, each with requirements.md and design.md
```

Key files:

| File | Purpose |
|------|---------|
| [`docs/design/system/constitution.md`](docs/design/system/constitution.md) | Goals, scope and non-goals, quality requirements, isolation rules, anti-patterns, success criteria — read this first |
| [`docs/design/system/architecture.md`](docs/design/system/architecture.md) | Tiers, modules and their dependency graph, topologies, data flows, threading model, configuration, and where the ADRs and the code differ |
| [`docs/design/system/domain-model.md`](docs/design/system/domain-model.md) | Domain concepts, events, the agent, connector, and order state machines, order types, positions and P&L |
| [`docs/design/system/api-contracts.md`](docs/design/system/api-contracts.md) | FIX messages field by field, the agent-facing Java API, the scenario and deployment file formats, the command line |
| [`docs/design/system/decisions/`](docs/design/system/decisions/) | ADRs 001–010 — one file per architectural decision. All are proposals, and describe more than is built |
| [`docs/design/reference/java-conventions.md`](docs/design/reference/java-conventions.md) | Naming, nullness, value types, data-structure choices, test conventions |
| [`docs/design/reference/build-and-test.md`](docs/design/reference/build-and-test.md) | Maven commands, module graph, FIX codec generation, the gates, the embedded market, known pitfalls |
| [`docs/design/reference/dependency-management.md`](docs/design/reference/dependency-management.md) | Dependency tables, how versions are managed, the sibling market dependency |
| [`docs/design/reference/framework-patterns.md`](docs/design/reference/framework-patterns.md) | How Artio/Aeron, Agrona, JCTools, Jackson and JSON Schema, SLF4J, and the test libraries are used here |
| [`docs/design/features/`](docs/design/features/) | Features 001–010: `requirements.md` and `design.md` each. 001–009 describe what is built. 010 (scenario bundles and an orchestrator that starts the market) is built but for the checks of its acceptance bands through `up`: bundles, instrument tables, relative parameters, the NASDAQ Mini bundle, `up`, which starts the market, the per-instrument report, and an admin interface on the webui framework. It says which at its head |

### Navigation Rules

- **Before writing any code**, read `docs/design/system/constitution.md` and `docs/design/system/architecture.md`
- **Before designing or implementing a feature**, read `docs/design/system/constitution.md` and the relevant `docs/design/features/NNN-name/` folder
- **When the docs and the code disagree**, the code and the feature docs say what exists; the ADRs say what was intended. `architecture.md` section 9 lists the known differences
- **After completing any task**, update `BOARD.md` (move the task to `## Done` in `BOARD-DONE.md` and tick its acceptance criteria checkboxes)

## Task Tracking

All outstanding work lives in [`BOARD.md`](BOARD.md) at the repo root. It is the single source of truth for what needs to be done, what is in flight, and what is blocked. Completed tasks are archived in [`BOARD-DONE.md`](BOARD-DONE.md) (see below).

### Structure

Tasks are `### T-####` heading blocks. A task's status is determined solely by which `## Column` heading it sits under — there is no separate status field.

| Column | File | Meaning |
|--------|------|---------|
| `## Planned` | BOARD.md | Ready to start; no unresolved blockers |
| `## In Progress` | BOARD.md | Actively being worked on |
| `## Blocked` | BOARD.md | Has a `blocked-by:` entry pointing to a non-Done task |
| `## Done` | BOARD-DONE.md | Complete; acceptance criteria ticked |

`BOARD.md`'s own `## Done` heading is just a pointer to `BOARD-DONE.md` — the archive split keeps the active board at a manageable length while preserving the historical record.

Each task has a small front-matter block (plain key-value, no fenced code):

```
id: T-####
feature: F-###
component: C-XXX
tags: tag1, tag2
blocked-by: [T-####, ...]   ← empty [] when not blocked
created: YYYY-MM-DD
updated: YYYY-MM-DD
```

### How to work a task

1. **Starting work** — create a git branch for the task (see "Git branching per task" below); move the task block from `## Planned` to `## In Progress` in `BOARD.md`; update the `updated:` date.
2. **Finishing work** — **append** the block at the top of `BOARD-DONE.md`'s `## Done` section (newest completion first); tick every acceptance-criteria checkbox (`- [x]`); update `updated:`; remove the block from `BOARD.md`.
3. **Dependency reconciliation** — after appending a task to `BOARD-DONE.md`, scan `BOARD.md`'s `## Blocked` for tasks whose entire `blocked-by:` list is now in `BOARD-DONE.md` and promote them to `## Planned` in `BOARD.md`.

### Git branching per task

**Every top-level task gets its own git branch.** The branch name MUST start with the task tag (e.g. `T-0120`); a short kebab-case slug describing the task follows. Examples:

- `T-0120-artio-aeron-infrastructure`
- `T-0121-marketdata-artio-migration`
- `T-0035-security-status-broadcast`

**When to branch.** At task-start time (step 1 of "How to work a task" above), before any code, design, or ledger edits. The very first action when picking up a task is `git checkout -b T-####-<slug>` off the current main branch tip. The task's `## Planned → ## In Progress` ledger move belongs on this branch, not on main.

**Scope of the branch.** All work for the task — code changes, design docs, BOARD-edits moving the task from Planned → In Progress, BOARD-DONE updates moving it to Done, reconciliation note, sibling-link annotations on related tasks — lives on the task branch. Any out-of-band fix discovered during execution that the task body covers stays on the task branch too (per the no-decomposition rule).

**Merging.** Land the branch back to main only after every acceptance checkbox is ticked and BOARD-DONE.md has the closing entry. Use a regular merge or squash per the user's preference; either way the branch name preserves the T-#### tag in `git log --first-parent`. After the merge, push main to the repository's GitLab project, [`soliscode/soliscode-simulator`](https://gitlab.com/soliscode/soliscode-simulator) (`git push origin main`, `origin` tracking `main`). Only main is pushed: task branches stay local, their names kept in main's merge commits.

**Sub-tasks / handoff branches.** Sub-tasks created mid-execution to track session-level progress (the harness `TaskCreate` items) live entirely on the parent task's branch; they don't get their own branches. The "one branch per top-level task" rule applies only to tasks filed in BOARD.md.

**Design-only tasks.** Tasks that only edit docs (e.g. T-0119) still get their own branch — same rule. Branch name still starts with the task tag.

**Don't reuse a branch across tasks.** Once a task closes and its branch is merged, that branch is done. The next task starts a fresh branch off the new main tip.

### How to create a task

1. Read the `Next task ID: T-####` line at the top of `BOARD.md`.
2. Use that ID, then increment the line — **both in the same edit** to prevent collisions.
3. Place the new block under the appropriate column heading.
4. If the task has a blocker, set `blocked-by: [T-####]` **and** place the block under `## Blocked` — never one without the other.

### Locating and editing tasks

Always anchor `str_replace` on `### T-####` — it is globally unique. A "move within BOARD.md" is two steps: cut the block (from its `### T-####` heading through the line before the next `###` or `##`), then paste under the target column heading. A "move to BOARD-DONE.md" cuts from BOARD.md and prepends to BOARD-DONE.md's `## Done` section. Update `updated:` in the same edit.

### No unilateral decomposition — ship the full acceptance list

When the user instructs you to execute a filed task ("proceed with T-####", "do T-####", "finish T-####"), you ship **every** acceptance-criterion checkbox in that task's body. The pass/fail bar for the work is the task body the user already approved — not a subset you renarrow on the fly.

**Forbidden mid-execution moves**:
- Splitting a filed task into "sub-scope A / B / C" and shipping only A.
- Filing a "follow-up" task for work the original task already enumerated.
- Filing a "carryover" task that defers any acceptance criterion the original task listed.
- Labeling deferred work as "out of scope" when the original task body listed it as in scope.
- Declaring closure (moving to BOARD-DONE) while any acceptance checkbox is unticked.

**Required posture**:
- If the filed acceptance list is too large for one session, **say so before starting**. State which criteria will not fit, ask the user whether to (a) split into separate filed tasks before execution, (b) descope acceptance criteria from the original task, or (c) attempt the full scope anyway. Do not start until the user picks.
- If a regression surfaces during execution (T-0110 → T-0112 pattern: the work exposes a pre-existing bug), the original task does not close until the regression is fixed. The fix is not a new task; it's part of the in-flight one.

This rule overrides the natural impulse to ship a coherent slice and label the remainder. The user has consistently and explicitly stated: "don't stop before you are finished" and "no leaving work behind." Mechanically: a task in `## In Progress` with mixed-state acceptance (some `[x]`, some `[ ]`) is the failure footprint to avoid — either every box is ticked and the task moves to BOARD-DONE, or every box is empty and the task is unstarted.

## Build & Run Commands

All commands run from the repository root. Full detail, and the pitfalls, are in [`docs/design/reference/build-and-test.md`](docs/design/reference/build-and-test.md).

```bash
# Compile everything and run the gates, without running tests (tests are still compiled)
mvn -Djacoco.check.skip=true -DskipTests install

# Build and test everything, integration tests included (six to eight minutes)
mvn -pl simulator-integration-test -am verify

# One module and what it depends on, with tests
mvn -pl <module> -am -Djacoco.check.skip=true install

# One module alone, against upstream jars already installed
mvn -pl <module> -Djacoco.check.skip=true install

# One test class or method in a module
mvn -pl <module> -Djacoco.check.skip=true -Dtest=ClassName test
mvn -pl <module> -Djacoco.check.skip=true -Dtest='ClassName#methodName' test

# One integration test class
mvn -pl simulator-integration-test -Djacoco.check.skip=true -Dtest=ClassName -Dsurefire.failIfNoSpecifiedTests=false test

# Checkstyle errors for one module
mvn -pl <module> checkstyle:check@validate
```

`simulator-admin-ui` builds against a release of the webui framework, `webui.version` in the root POM (0.1.1), never a checkout (T-0068). Releases come from the framework's local repository, `~/.soliscode/maven-repo`, which a `webui-release` profile in `~/.m2/settings.xml` names. `verify` also runs `AdminUiBrowserTest`, which drives the admin interface in headless Chrome. It runs the release's monolith, which the build copies from that repository, and serves the release's browser shell, built for port 8090 in the release's source checked out from its tag at `~/.soliscode/webui-src/<version>` (`webui.dir`). It needs ports 8090 and 4174 free. build-and-test.md, "The webui framework", gives the profile, the commands, and how to move to a new release. How to run the admin interface is in the F-010 design, "The admin interface", and what the framework could not do is in `docs/design/features/010-scenario-bundles/webui-requests.md`.

The integration tests boot the sibling market inside the test JVM. They need a release of the market's jars (`com.soliscode:market-app`, at the version the root POM's `market.version` gives, 0.1.23 today) installed in `~/.m2` from `../market`, and the root POM's `spring.boot.version` must match the market's. The market's releases are listed in `../market/RELEASES.md`.

### Running the simulator

There is no executable jar or launcher script. The entry point is `com.soliscode.simulator.cli.SimulatorCli`, run through Maven after an install:

```bash
mvn -q -pl simulator-cli exec:java -Dexec.mainClass=com.soliscode.simulator.cli.SimulatorCli \
    -Dexec.args="validate path/to/scenario.yaml [path/to/deployment.yaml]"
```

| Command | Does |
|---------|------|
| `validate <scenario> [<deployment>] [--expand]` | Checks the files, and that they fit each other. Connects to nothing. `--expand` also prints the scenario written out in full, every parameter in ticks and shares. |
| `validate <bundle directory> [--expand] [--market-config]` | The same for a scenario bundle (F-010): `scenario.yaml`, `deployment.yaml`, and the instrument table and `market.yaml` when used. `--market-config` also prints the configuration a market the bundle launches would be started with. |
| `up <bundle directory> [--step-ms <n>] [--runs <dir>]` | Runs a bundle from nothing to nothing: starts the market as a separate process if the deployment says `market.launch`, runs the scenario, and stops everything it started. The run's files go in `runs/<scenario>-<time>/`. |
| `serve [--port <n>] [--bundles <dir>] [--runs <dir>]` | Runs the orchestrator service the admin interface talks to (HTTP on 127.0.0.1:8095), running bundles from `scenarios/` by name, one at a time, until interrupted. |
| `run <scenario> <deployment> [--step-ms <n>]` | Runs the scenario against the market the deployment names. |
| `run <scenario> --host <h> --oe-port <p> --md-port <p> [...]` | The same, with the market given by options instead of a file. |

`run` needs a market that is already up; `up` starts one when the bundle's deployment launches it, from the market's release jar in `~/.m2` (`launch.release`) or a path (`launch.jar`). `run` and `up` start the simulator's Artio runtime, which needs JVM flags: under `exec:java` they go in `MAVEN_OPTS`, as F-008's Configuration shows. `run` has been run this way against a market started by hand (T-0060): standard output holds only the summary, and the tool's log goes to standard error, the simulator's packages at INFO and libraries at WARN; `-Dsimulator.log.level=DEBUG` and `-Dsimulator.log.libraries=INFO` on the `mvn` line raise them, as F-008 R-13 says. The integration tests call `SimulatorCli.execute` directly, with their own logging; `CommandLineOutputTest` runs `main` in a JVM of its own. Example files are under `simulator-integration-test/src/test/resources/scenarios/` and `deployments/`. See F-008 and F-009.

**Scenario bundles** (F-010) live in `scenarios/<name>/` at the repository root: `scenario.yaml`, `deployment.yaml`, the instrument table (`instruments.csv`), and `market.yaml`. A bundle is data. No class, schema, or production resource may name a bundle or any symbol in its table, and no test may name a bundle; `BundlesNotNamedInCodeTest` in `simulator-config` scans for both. A bundle is run by `up`. Until the report exists (T-0058) its per-instrument figures come from the scale harness: `ScaleMeasurementTest` with `-Dscale.run=true -Dscale.bundle=$PWD/scenarios/<name>`, which writes them to `simulator-integration-test/target/scale/instruments-*.csv`. Measure with `-Djacoco.skip=true`: JaCoCo's coverage agent, attached to every test JVM otherwise, makes the simulator and the embedded market about three times slower (T-0062). A bundle that launches a release of the market must name the release the build tests against (`market.version`); `BundleReleasesTest` checks it. Its `market.yaml` must set every setting that release lists in `META-INF/market-settings.json` in its jar, or name it under `left-out:` with the reason (F-010 R-06a); the simulator adds no settings of its own beyond what it derives. `validate` and `up` refuse a bundle that falls short, naming each setting, so moving to a new release lists what is new and gone (build-and-test.md, "The embedded market").

## Static-Analysis Gates — Definition of Done

Checkstyle, NullAway, and ErrorProne are **gates, not advisories**. Treat their failures the same as compile errors.

**Before marking any Java task complete:**

1. Run `mvn -pl <touched-modules> -am validate compile` (use `-am` so upstream modules also validate). For changes that span enough modules that listing them is awkward, run from the root: `mvn -Djacoco.check.skip=true -DskipTests install`.
2. Confirm **zero** new violations and **zero** new warnings. "The unit tests pass" is not a substitute — most violations are caught before tests even run.
3. Pre-existing violations in code you did not touch are **never** an excuse to skip a gate. See the handling rules below.

**Flags that are never acceptable** without explicit user approval *in the current session*:

| Flag | Why it's prohibited |
|------|---------------------|
| `-Dcheckstyle.skip=true` | Silently locks in style debt; subsequent tasks inherit the same shortcut. |
| `-Derrorprone.severity=WARN` | Demotes NullAway findings from gating errors to silent warnings. |
| `-Dmaven.test.skip=true` | Skips test **compilation**, masking real type errors. (`-DskipTests` only skips execution and is fine.) |
| `<SuppressionSingleFilter>` for a specific source file | Per-file checkstyle exemptions accrete forever; reach for them last. |
| `@SuppressWarnings("NullAway"|"checkstyle:...")` on production code | Same; OK on tests only when the rule genuinely doesn't apply (e.g. `@TempDir` initialization). |

Prior approval on a different task **does not transfer**. If a gate fires on code you did not touch:

1. Stop and tell the user. State which gate, which file, how many violations.
2. Offer three options: (a) fix in-line, (b) open a focused cleanup task in `BOARD.md`, (c) accept a narrow time-boxed suppression.
3. Default recommendation is (b). If (c) is chosen, the suppression **must** be paired with a `BOARD.md` task whose acceptance criteria include removing it — no bare suppressions.

ErrorProne and NullAway are tightened *module by module*: a module opts in with an empty `.errorprone` file in its root directory (today `simulator-agent-api`, `simulator-kernel`, `simulator-connector`, `simulator-report`; check with `ls -a simulator-*/.errorprone`). The root POM has no `errorprone.severity` or `errorprone.warnings.only` property, so the second flag in the table has nothing to act on here; the prohibition stands, and no way to demote the checks may be added. A module that has not opted in is still held to Checkstyle, and code written there should be written as if the other two applied.

ErrorProne findings print with an `errorprone.info` link and no `[WARNING]` prefix. Count them with `grep -c 'errorprone.info' <build log>`; searching for `WARNING` misses them.

## Java Tooling

There is no reliable semantic Java tooling in this repository. A language server (`jdtls`) is installed for Claude Code, but when last checked (2026-10-11) it treated the sources as non-project files, so its find-references results covered only the file asked about.

So:

- **Find every use of a symbol with a text search across `simulator-*/src`**, main and test, before concluding it is unused, before renaming or removing it, and when tracing who calls what in a review.
- For compile-error feedback, run `mvn -pl <module> -am -Djacoco.check.skip=true -DskipTests install`.
- Generated FIX codec sources are under `simulator-connector/target/generated-sources/codec/` after a build. They are not checked in.

## Module Structure

Fifteen Maven modules. The dependency graph, and what each module holds in detail, is in [`architecture.md` section 3](docs/design/system/architecture.md).

| Module | Holds today |
|--------|-------------|
| `simulator-agent-api` | The agent programming interface: `Agent`, the events, `MarketConnector`, `KernelHandle`, `MailboxSink`, lifecycle states |
| `simulator-kernel` | `DefaultScheduler`, `AgentKernel` (mailboxes, lifecycle, the failure rule), `WallClockPacer` |
| `simulator-connector` | The FIX 4.4 connector over Artio: bootstrap, per-agent connector, encoding and decoding, reconnect, subscriptions. Generates the FIX codecs at build time |
| `simulator-agents-core` | `TradingAgent` and its bases, and the four agent kinds: `MarketMakerAgent`, `MomentumAgent`, `NoiseAgent`, `ValueAgent`. `ScenarioAgents` builds them from a scenario |
| `simulator-config` | `Scenario` and `Deployment`, their loaders, scenario bundles and instrument tables, `ScenarioWriter`, and the JSON Schemas |
| `simulator-controller` | `FundamentalEngine` and `ScenarioFundamentals`. The rest of the controller is not built |
| `simulator-app` | `LocalScenario`, `ScenarioRunner`, `ArtioMarketLink`, `RunSummary`; `MarketConfiguration` and `MarketProcess` (a market started as a child process); `BundleRun` (the orchestrator behind `up`); `RunService` and `OrchestratorController`, the orchestrator service behind `serve`, the one Spring application (Spring Boot web) |
| `simulator-admin-ui` | The admin interface's webui plugins, a shaded `-plugin` jar, and its application definition in `webui/`. Talks to `serve` over HTTP only and depends on no simulator module |
| `simulator-cli` | `SimulatorCli`: the `validate` and `run` commands |
| `simulator-integration-test` | End-to-end tests against the market embedded in the test JVM |
| `simulator-report` | The per-instrument report of a run (F-010 R-08): `MarketTape`, which records each instrument's book and trades from the events the agents receive, and `ReportWriter`, which writes `report.csv`, `report-intervals.csv`, and `report.txt` to the run directory |
| `simulator-api`, `simulator-control`, `simulator-metrics`, `simulator-dashboards` | Empty: a `package-info.java` each, reserved for parts of the design that are not built |

## Critical Design Constraints

The isolation rules in full, with what enforces each, are in [`constitution.md` section 7](docs/design/system/constitution.md). The ones a change is most likely to break:

- **The simulator reaches the market only over FIX, through `MarketConnector`.** No module but `simulator-integration-test` depends on a market artifact, and that one only at test scope.
- **The agent modules never depend on `simulator-controller`.** `simulator-agent-api` and `simulator-agents-core` must have no route to the fundamental value engine; a test fails if the dependency appears. `simulator-app` is the only production module that depends on both sides.
- **Nothing calls an agent's handlers except the kernel.** Producers deliver through `MailboxSink.enqueue`. Agent state has no locks because one event is handled at a time.
- **An agent reaches the kernel only through its own `KernelHandle`, and can wake only itself.** `KernelHandle.scheduleWakeup` takes no agent, and agent code is never given the `AgentKernel`. Do not add a method to `KernelHandle` that takes an agent id; a test fails if one appears.
- **Every use of Artio holds its library's lock.** The runtime runs several Artio libraries, four by default, each with its own lock and poll thread, and a connector's sessions all belong to one of them. Only `ArtioConnectorBootstrap` and `ArtioSessionSender` may call `trySend` or `FixLibrary.poll`; a test fails otherwise.
- **Agent code sees no Artio or Aeron types.** Those belong to `simulator-connector`.
- **A scenario file says what runs, a deployment file says where.** Hosts, ports, session names, and topology never go in a scenario.
- **A configuration key the code does not implement is refused, never ignored.**
- **Agent logic uses simulated time** (`KernelHandle.currentTime()`), not the wall clock.
- **An agent that drives itself by wakeups schedules the next one in a `finally`.** Otherwise one error silences it for the rest of the run.

## Documentation Conventions

- **No semicolons in Mermaid diagrams**: Mermaid interprets `;` as a statement terminator, which breaks diagram rendering. Use commas or rephrase instead. This applies to node text (`["..."]`), edge labels, and `Note over` text in `sequenceDiagram` blocks.
- **Say what is built and what is only designed.** The system documents mark each with "Built", "Partly built", or "Designed". Keep to that when adding to them.

## Java Coding Standards

Detail is in [`docs/design/reference/java-conventions.md`](docs/design/reference/java-conventions.md).

- **Checkstyle**: enforced through `config/checkstyle/checkstyle.xml` on main and test sources of every module. Rules met first: `final` parameters, lines of at most 120 characters, no star imports, import order (`java`, `javax`, `jakarta`, `net`, `org`, `com`, then static), declaration order, no hidden fields (constructor parameters end in `Arg`), no `Thread.sleep` in tests, no `System.out` or `System.err` outside `simulator-cli` and `simulator-integration-test`.
- **Nullness**: JSpecify `@Nullable`, in `@NullMarked` packages. NullAway enforces it in the modules that have opted in to ErrorProne.
- **Formatting**: there is no formatter configuration in the repository. Match the surrounding code.
- **Integration tests**: the end-to-end tests in `simulator-integration-test` run agents against the embedded market over real FIX sessions.

# Simulator BOARD

Next task ID: T-0050

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0046

id: T-0046
feature: build
component: pom.xml + module poms + package-info
tags: build, dependencies, junit, jacoco, cleanup
blocked-by: []
created: 2026-10-11
updated: 2026-10-11

**Tidy the build: one JUnit version, a coverage exclusion that matches the generated codecs, no unused starters, and descriptions that describe**

T-0041 found, while documenting the build: JUnit is on the test classpath at two versions, because the root POM pins the `junit-jupiter` aggregate at 5.11.0 while the Spring Boot BOM supplies the API, engine, and params at 6.0.3; `slf4j.version`, `log4j2.version`, and `chronicle.queue.version` are properties with no `dependencyManagement` entry, so they pin nothing; the JaCoCo exclude pattern `**/codec/sbe/generated/**` does not match the generated FIX codecs under `.../connector/codec/`, so generated code counts toward the connector's coverage; `simulator-app` and `simulator-cli` declare Spring Boot starters that no class imports; LMAX Disruptor and `sbe-tool` are version-managed and used by no module; and several pom descriptions and `package-info.java` files describe designed contents ("eleven concrete starter kinds", `SpscArrayQueue`, `LatencyApplier`, `report` and `stitch` commands, parity-violation gates, "deployment configuration deferred").

Acceptance criteria:
- [ ] Every JUnit artifact on every module's test classpath is at one version, chosen deliberately, and `dependency-management.md` records which and why
- [ ] Each version property in the root POM either pins something or is removed; the three that pin nothing are resolved one way or the other
- [ ] The JaCoCo exclusion matches the generated FIX codecs, and a module's coverage report no longer includes them
- [ ] The Spring Boot starters in `simulator-app` and `simulator-cli` are removed if nothing needs them, with logging for the command-line tool still working, or kept with the reason written in the pom; the user is asked first if removing them changes what the `run` command prints
- [ ] Dependencies that are version-managed and unused (Disruptor, `sbe-tool`) are either removed or marked in the root POM as reserved for a named ADR
- [ ] Every module's pom description and `package-info.java` describes what the module holds today, and says "reserved for" where it holds nothing
- [ ] The comment in `checkstyle.xml` about `///` doc comments matches what the code uses
- [ ] `dependency-management.md`, `build-and-test.md`, and `architecture.md` section 3 are updated for whatever changed
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0049

id: T-0049
feature: F-002 Agent kernel (wakeups)
component: simulator-agent-api + simulator-kernel + simulator-agents-core + docs
tags: kernel, agent-api, wakeup, isolation
blocked-by: []
created: 2026-10-13
updated: 2026-10-13

**Make a wakeup self-only: an agent cannot schedule one for another agent**

`KernelHandle.scheduleWakeup(AgentId target, long delayNanos, String reasonTag)` takes any agent id, and the handle is one object shared by every agent, so an agent can schedule a wakeup for another. No agent does. The user decided on 2026-10-13, in T-0045, that this is not to be possible: agents are meant to affect each other only through the market. Making it so changes the agent-facing API and every agent kind, which is why it is its own task. T-0045 corrected the javadoc to say what the code does and to point here.

Acceptance criteria:
- [ ] Agent code has no way to schedule a wakeup for an agent other than itself: either the method loses its `target` parameter and each agent is given a handle of its own, or the kernel refuses a wakeup whose target is not the agent whose handler is running; the choice is recorded with its reason
- [ ] The kernel and the controller can still schedule what they need to (the fundamental value engine's observations, a stop) without going through the agent-facing method
- [ ] Every agent kind and every test double of `KernelHandle` is updated, with a text search across `simulator-*/src` for every use before the signature changes
- [ ] A unit test shows an attempt to wake another agent cannot be written or is refused, and that an agent's own wakeups are unaffected
- [ ] F-002, `api-contracts.md` section 3, and `constitution.md` section 7 (isolation rules) say that a wakeup is self-only and what enforces it
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

## In Progress

## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

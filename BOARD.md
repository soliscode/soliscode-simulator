# Simulator BOARD

Next task ID: T-0015

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0014

id: T-0014
feature: scaffold + kernel
component: top-level + simulator-agent-api + simulator-kernel + simulator-agents-core
tags: scaffold, kernel, walking-skeleton, session-1
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**Session 1 — scaffold + kernel walking-skeleton**

First implementation slice per the walking-skeleton plan. Three deliverables:

1. **Maven scaffold** — root `pom.xml` mirroring market conventions (Java 25, Maven 3.9+, Spring Boot 3.x, pinned Artio/Aeron/Agrona/Micrometer/JCTools/Chronicle versions per the market's dependency-management table). All 14 simulator modules created (`simulator-api`, `simulator-agent-api`, `simulator-kernel`, `simulator-agents-core`, `simulator-connector`, `simulator-control`, `simulator-controller`, `simulator-app`, `simulator-config`, `simulator-metrics`, `simulator-report`, `simulator-cli`, `simulator-dashboards`, `simulator-integration-test`) with their `pom.xml` and `package-info.java`. Static-analysis gates (Checkstyle, NullAway, ErrorProne) wired in the root POM as the market does; modules opt in by `.errorprone` marker file. (Per-module opt-in deferred for modules without production code in session 1.)

2. **Feature specs** — F-001 (DES kernel) and F-002 (Agent kernel) under `docs/design/features/`, each with `requirements.md` + `design.md`.

3. **Kernel implementation** — code in `simulator-agent-api`, `simulator-kernel`, `simulator-agents-core` sufficient to demonstrate the agent execution loop:
   - DES `Scheduler` with simulated time and a priority queue of (time, runnable) entries
   - `Agent` abstract class with the 10 handlers from ADR-004 + ADR-006 (no-op defaults)
   - Per-agent `Mailbox` over JCTools `SpscArrayQueue`
   - `AtomicBoolean` per-agent guard and FJP-based drain
   - Agent lifecycle state machine (NEW → INITIALIZING → ... → STOPPED)
   - `NoiseAgent` stub that overrides `onWakeup` and self-schedules
   - Synthetic test driver that runs the loop end-to-end (no FIX, no controller, no real configurator)
   - JUnit smoke test that asserts the agent processed N wakeups in the expected order

Acceptance criteria:
- [ ] Root `pom.xml` exists and declares all 14 modules; `mvn validate` succeeds on the multi-module project
- [ ] `mvn -pl simulator-agent-api,simulator-kernel,simulator-agents-core -am compile` succeeds
- [ ] `docs/design/features/001-des-kernel/requirements.md` and `design.md` exist
- [ ] `docs/design/features/002-agent-kernel/requirements.md` and `design.md` exist
- [ ] `Agent`, `Scheduler`, `Mailbox`, `AgentKernel` (or similarly-named) classes exist with the contract from ADR-004 (lifecycle states, handlers as overridable methods, mailbox per agent, FJP execution)
- [ ] `NoiseAgent` extends `Agent` and demonstrates the wakeup self-scheduling pattern
- [ ] A JUnit test (`AgentKernelSmokeTest` or similar) drives a `NoiseAgent` through ≥ 5 wakeups in deterministic simulated-time order
- [ ] No real FIX, no real Aeron, no Spring required for the smoke test — pure in-process kernel exercise
- [ ] Per-module status-analysis (checkstyle, error-prone, NullAway) wiring is in place at the root POM; modules opted-in this session ship a `.errorprone` marker















## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

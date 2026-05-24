# Simulator BOARD

Next task ID: T-0018

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0017

id: T-0017
feature: F-003 MarketConnector (Artio runtime)
component: simulator-connector
tags: feature, connector, artio, codec-generation, session-2-final
blocked-by: []
created: 2026-05-24
updated: 2026-05-24

**Finish F-003 — Artio codec generation + ArtioSessionSender + bootstrap**

Final F-003 push. Phases:

1. Artio FIX 4.4 codec generation via `CodecGenerationTool` + `exec-maven-plugin`; generated sources included by `build-helper-maven-plugin`; excluded from Checkstyle and ErrorProne.
2. `ArtioSessionSender` — production `SessionSender` wrapping `uk.co.real_logic.artio.session.Session`; dispatches `FixOutboundMessage` to the generated encoders; calls `Session.trySend(...)`.
3. `ArtioConnectorBootstrap` skeleton — per-JVM `MediaDriver` + `FixEngine` + `FixLibrary` lifecycle + `createConnector(...)` factory.

Phase 4 (full Artio round-trip with in-process acceptor) explicitly deferred to the Topology A embedded-market session — both need the same Aeron MediaDriver runtime setup and they belong together.

Acceptance criteria:
- [ ] `simulator-connector/src/main/resources/fix/FIX44.xml` exists (extracted from quickfixj-core)
- [ ] `mvn -pl simulator-connector generate-sources` produces FIX 4.4 codec classes under `target/generated-sources/codec/`
- [ ] Generated codecs are on the compile classpath; `simulator-connector` compiles them alongside hand-written sources
- [ ] Generated sources are excluded from Checkstyle and ErrorProne
- [ ] `ArtioSessionSender` class exists; implements `SessionSender`; wraps `uk.co.real_logic.artio.session.Session`
- [ ] `ArtioSessionSender.send` dispatches `FixOutboundMessage.NewOrder` / `OrderCancel` / `MarketDataRequest` to the generated Artio encoders and calls `Session.trySend(...)`
- [ ] Unit tests instantiate the generated encoders directly (no Aeron runtime) and verify that each `FixOutboundMessage` variant populates the encoder with the right FIX field values
- [ ] `ArtioConnectorBootstrap` class exists with `createConnector(AgentId, host, ports)` factory method (full runtime integration deferred per scope note)
- [ ] Full `mvn clean install` succeeds; checkstyle 0 violations; ErrorProne + NullAway 0 findings on opted-in modules; all existing tests pass


















## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

# Simulator BOARD

Next task ID: T-0019

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0018

id: T-0018
feature: F-004 Topology A embedded-market smoke
component: simulator-integration-test + simulator-connector + simulator-agents-core
tags: feature, smoke, topology-a, integration, artio, end-to-end
blocked-by: []
created: 2026-05-24
updated: 2026-05-24

**Topology A embedded-market smoke — first real FIX round-trip simulator ↔ market**

The first end-to-end integration test where the simulator JVM embeds the sibling market application via Spring (`@ActiveProfiles("topology-a")`), the simulator's Artio initiator opens a real FIX session over loopback TCP to the market's QuickFIX/J order-entry acceptor, a NoiseAgent submits a `NewOrderSingle`, and the matching engine returns an `ExecutionReport` that lands in the agent's mailbox. Validates everything F-003 (T-0015 / T-0016 / T-0017) built. Closes out the structural work the F-003 design.md called out as "structurally complete but not integration-tested."

Acceptance criteria:
- [ ] `docs/design/features/004-topology-a-smoke/{requirements.md, design.md}` exist
- [ ] `ArtioConnectorBootstrap.initiate(...)` no longer throws on null `resultIfPresent()` — async logon polling lands, with logon timeout surfaced as connector `FAILED` via `ArtioMarketConnector.onFailure(...)`
- [ ] `ArtioConnectorBootstrap` owns a polling thread that drives `fixLibrary.poll(fragmentLimit)`; thread shuts down cleanly on `close()`
- [ ] An Artio `SessionHandler` decodes inbound `ExecutionReport` (35=8) into `ExecutionReportEvent` and routes to the correct `ArtioMarketConnector` via a per-bootstrap registry keyed on `session.id()`
- [ ] `NoiseAgent` submits a `NewOrderSingle` via its `MarketConnector` on each wakeup (random buy/sell, configurable size and limit price); `onExecutionReport` counts received fills
- [ ] `simulator-integration-test/pom.xml` depends on `market-app` (test scope), `Awaitility`, the simulator's `simulator-connector`
- [ ] `simulator-integration-test/src/test/resources/topology-a/market-config.yml` carries a minimal market topology-a fixture with the simulator's `SenderCompID`s in the firms list and the MD CompID in the infrastructure-sessions list
- [ ] `TopologyAEmbeddedMarketSmokeTest` exists in `simulator-integration-test` — starts the embedded market via `SpringApplicationBuilder` with the `topology-a` profile, allocates ports via `new ServerSocket(0)`, boots `ArtioConnectorBootstrap`, registers a `NoiseAgent` with a `MarketConnector`, runs the scheduler for a bounded window, asserts ≥1 `ExecutionReport` was delivered to the agent's mailbox
- [ ] Teardown order: agent STOP → connector logout → market Spring context close → bootstrap close (MediaDriver, FixLibrary, FixEngine)
- [ ] `mvn -pl simulator-integration-test -am verify` passes locally
- [ ] Full `mvn clean install` passes; 0 Checkstyle / ErrorProne / NullAway regressions on previously-opted-in modules (`simulator-agent-api`, `simulator-kernel`, `simulator-connector`); generated-codec sources remain excluded


















## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

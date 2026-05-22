# Simulator BOARD

Next task ID: T-0016

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0015

id: T-0015
feature: F-003 MarketConnector
component: simulator-agent-api + simulator-connector
tags: feature, connector, artio, session-2
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**F-003 — MarketConnector**

Per ADR-003 (Market Connectivity). The `MarketConnector` is the agent's only outbound surface to the market and its inbound source of `MarketDataEvent` / `ExecutionReportEvent` / `SessionStateEvent`. One Artio `FixLibrary` per JVM hosts all per-agent sessions; `split` mode (default) gives each agent two sessions (OE + MD), `shared` mode gives one. Wire format is FIX 4.4 tag=value.

Scope for this session:
1. **F-003 feature spec** — `docs/design/features/003-market-connector/{requirements,design}.md`
2. **`MarketConnector` interface + supporting types** in `simulator-agent-api`: `Order`, `Side`, `OrderType`, `TimeInForce`, `CancelRequest`, `MarketDataSubscriptionRequest`, `MarketConnectorState`
3. **Artio-backed implementation** in `simulator-connector`: `ArtioMarketConnector` + the session lifecycle state machine + outbound encoders + inbound dispatch
4. **Unit tests** for the connector's state machine (mock-driven; full FIX round-trip deferred to a follow-up that wires the Aeron MediaDriver)
5. **Static-analysis gates** — `.errorprone` markers on the modules touched; `mvn -P error-prone` clean

Out of session-1 scope (deferred):
- Topology A embedded-market smoke (requires embedding `market-app` via Spring + ArchivingMediaDriver — its own feature)
- The `shared` session mode (only `split` is implemented in this pass)
- Reconnect / heartbeat-watchdog edge cases under sustained packet loss

Acceptance criteria:
- [ ] `docs/design/features/003-market-connector/requirements.md` exists with rules (R-XX) and ACs (AC-XX) and configuration table
- [ ] `docs/design/features/003-market-connector/design.md` exists with derivation notes, implementation approach, error handling
- [ ] `MarketConnector` interface compiled, with methods `connect()`, `disconnect()`, `submit(Order)`, `cancel(CancelRequest)`, `subscribe(MarketDataSubscriptionRequest)`, `state()` and inbound delivery via callbacks routed into the agent's mailbox
- [ ] `Order` / `Side` / `OrderType` / `TimeInForce` / `CancelRequest` / `MarketDataSubscriptionRequest` / `MarketConnectorState` types exist
- [ ] `ArtioMarketConnector` compiles against the pinned Artio 0.177 dependency and exposes the connector interface
- [ ] Connector state machine unit-tested: state transitions on logon/disconnect/reconnect signals
- [ ] `.errorprone` marker added to `simulator-agent-api`, `simulator-kernel`, `simulator-connector`; `mvn -P error-prone -DskipTests install` succeeds with 0 ErrorProne / NullAway findings on the touched modules
- [ ] Full `mvn install` succeeds; checkstyle 0 violations; all existing tests pass
















## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

# Simulator BOARD

Next task ID: T-0020

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

_(empty)_

## In Progress

### T-0019

id: T-0019
feature: F-004 Topology A embedded-market smoke (tightening)
component: simulator-integration-test + simulator-agents-core
tags: smoke, topology-a, matching-engine, follow-up
blocked-by: []
created: 2026-05-24
updated: 2026-05-24

**Tighten the Topology A smoke — exercise the matching engine, not just FIX connectivity**

The T-0018 smoke proved the simulator and the market can talk FIX over loopback TCP, but the market was in pre-open phase so every order returned `ExecutionReport(REJECTED, "Market not open for trading")`. The smoke counted these as success because its assertion was "≥1 ER any type". This task tightens that:

1. Open the market state right after Spring context boot (`MarketStateManager.open()`).
2. Register a second agent (`SIM_AGENT2`) with its own OE+MD session pair. Both agents trade the same instrument at the same limit price so their random orders cross.
3. Track `ExecType.TRADE` / `PARTIAL_FILL` / `FILL` separately in `NoiseAgent`.
4. Assert that at least one of the two agents received at least one fill — proves the matching engine actually matched orders, not just rejected them.

Acceptance criteria:
- [ ] `NoiseAgent` exposes a `receivedTrades()` counter that increments on `ExecType` ∈ {`TRADE`, `PARTIAL_FILL`, `FILL`}; existing `receivedReports()` total counter unchanged
- [ ] `application-topology-a.yml` registers a second firm "Simulator Firm 2" (id 11) with `SIM_AGENT2.OE` in its sessions and `SIM_AGENT2.MD` in the infrastructure-sessions list
- [ ] `TopologyAEmbeddedMarketSmokeTest` calls `MarketStateManager.open()` after the Spring context comes up
- [ ] The test creates a second `MarketConnector` for `SIM_AGENT2` and registers a second `NoiseAgent` with the kernel
- [ ] Both agents trade the same instrument at the same `limitPriceTicks` so their random-side orders cross
- [ ] The test asserts `agent1.receivedTrades() + agent2.receivedTrades() >= 1`
- [ ] The existing "≥1 ER" assertion is preserved
- [ ] Teardown disconnects both connectors and stops both agents, in the right order
- [ ] `mvn -pl simulator-integration-test -am verify` passes locally
- [ ] Full `mvn clean install` passes; 0 Checkstyle / ErrorProne / NullAway regressions on opted-in modules


















## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

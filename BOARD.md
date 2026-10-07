# Simulator BOARD

Next task ID: T-0025

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0021

id: T-0021
feature: F-003 MarketConnector (cancel / cancel-replace)
component: simulator-agent-api + simulator-connector + simulator-integration-test
tags: connector, cancel, cancel-replace, fix
blocked-by: []
created: 2026-10-07
updated: 2026-10-07

**Cancel and cancel-replace flow, end to end**

`MarketConnector.cancel(CancelRequest)` and the `OrderCancelRequest` (35=F) encoder exist but have never been exercised against a real market, and there is no way to amend a resting order: `OrderCancelReplaceRequest` (35=G) has no API, no `FixOutboundMessage` variant, and no encoder. F-004 lists both as not exercised.

Acceptance criteria:
- [ ] `MarketConnector` gains a replace operation (new request type in `simulator-agent-api`) that returns the new `ClOrdId`, with the same `ConnectorNotReadyException` behaviour as `submit` / `cancel`
- [ ] `FixOutboundMessage` gains an `OrderCancelReplaceRequest` variant and `ArtioSessionSender` encodes it as 35=G on the OE session
- [ ] Inbound `ExecutionReport`s for cancel and replace outcomes (`CANCELED`, `REPLACED`, pending states as the market emits them) map to `ExecutionReportEvent` with the correct `ExecType` and `OrigClOrdID` correlation
- [ ] Inbound `OrderCancelReject` (35=9) is decoded and surfaced to the agent rather than dropped
- [ ] Unit tests cover 35=G encoding and the cancel / replace / cancel-reject inbound mappings
- [ ] A Topology A smoke rests a non-crossing LIMIT order, cancels it, and asserts the agent receives the cancel confirmation
- [ ] A Topology A smoke rests a non-crossing LIMIT order, replaces its price or quantity, and asserts the agent receives the replace confirmation
- [ ] F-003 and F-004 docs updated to describe the cancel-replace API and remove both flows from "Out of Scope"
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0022

id: T-0022
feature: F-004 Topology A embedded-market smoke (reconnect)
component: simulator-integration-test + simulator-connector
tags: smoke, topology-a, reconnect, connector
blocked-by: []
created: 2026-10-07
updated: 2026-10-07

**Reconnect integration smoke — `READY → DEGRADED → READY` against the embedded market**

The reconnect path (`Reconnector`, `ReconnectPolicy`, `ReconnectScheduler`) is covered only by `ReconnectorTest` and `ArtioMarketConnectorReconnectTest` with stub senders. F-004 defers integration coverage. Nothing proves a real Artio session drop is detected, backed off, and re-established.

Acceptance criteria:
- [ ] A Topology A integration test brings a connector to `READY`, then forcibly drops its FIX session mid-run (market-side disconnect or equivalent) without stopping the agent
- [ ] The test asserts the connector transitions to `DEGRADED` and the agent observes the session-state change
- [ ] The test asserts the connector returns to `READY` within the configured `ReconnectPolicy` backoff budget
- [ ] After reconnect, the agent submits an order and receives an `ExecutionReport` for it, proving the re-established session is usable
- [ ] `submit` during the `DEGRADED` window fails with `ConnectorNotReadyException` (asserted in the test)
- [ ] Any defect the smoke exposes in the reconnect path is fixed as part of this task
- [ ] F-004 docs updated: reconnect smoke removed from "Out of Scope" and described in the design
- [ ] `mvn -pl simulator-integration-test -am verify` passes repeatedly (no flakiness across 5 consecutive local runs) with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0023

id: T-0023
feature: F-004 Topology A embedded-market smoke (follow-up)
component: simulator-connector + market (external)
tags: connector, execution-report, fix, investigation, follow-up
blocked-by: []
created: 2026-10-07
updated: 2026-10-07

**Chase down `ExecutionReport`s arriving with `Side=0`**

Noted at T-0019 close: the market occasionally emits 35=8 with tag 54 `Side=0`, which is not a defined FIX 4.4 value, apparently on the self-match-prevention cancellation path. `Side.fromWire` throws, and the catch-all in `ArtioInboundSessionHandler` logs at ERROR and drops the report, so the agent never learns that order's outcome.

Acceptance criteria:
- [ ] Root cause identified and written up in the task outcome: which market code path emits `Side=0`, and under what conditions
- [ ] A test reproduces the condition deterministically (two same-firm agents crossing, or whichever trigger the investigation finds)
- [ ] If the defect is market-side, it is reported to the market project with the reproduction, and the report is linked in the task outcome
- [ ] The simulator no longer loses the report: the agent receives an `ExecutionReportEvent` for the affected order, with the side recovered from the connector's own record of the order when the wire value is invalid
- [ ] The invalid-side case is logged once at WARN with the `ClOrdID`, not as an ERROR-level decode failure
- [ ] Unit test covers an inbound 35=8 with `Side=0`
- [ ] `TopologyAEmbeddedMarketSmokeTest` runs with no ERROR-level decode logs
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` passes with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0024

id: T-0024
feature: F-004 Topology A embedded-market smoke (follow-up)
component: simulator-connector
tags: connector, shutdown, artio, concurrency, follow-up
blocked-by: []
created: 2026-10-07
updated: 2026-10-07

**Clean shutdown of the Artio polling thread**

Noted at T-0019 close: `ArtioConnectorBootstrap.close()` interrupts the poll thread and joins with a timeout, then closes `FixLibrary` regardless. When the join times out, or the interrupt lands mid-`poll()`, `FixLibrary.close()` races with an in-flight `FixLibrary.poll()` and the `pollLoop` catch-all swallows the resulting exception. The shutdown works but is noisy and relies on a catch-all to hide a real race.

Acceptance criteria:
- [ ] `close()` signals the poll loop to stop and the loop exits on its own between `poll()` calls; `FixLibrary.close()` runs only after the poll thread has terminated
- [ ] If the poll thread fails to terminate within `POLL_JOIN_TIMEOUT_MS`, that is logged at WARN as its own condition rather than surfacing as a poll exception
- [ ] The `pollLoop` catch-all no longer fires during a normal shutdown; it still catches and logs genuine runtime failures
- [ ] `close()` remains idempotent and safe to call before `start` completes
- [ ] A test starts and closes the bootstrap repeatedly (at least 20 iterations) and asserts no exception is logged from the poll thread
- [ ] `TopologyAEmbeddedMarketSmokeTest` teardown produces no poll-thread exception logs
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

## In Progress

_(empty)_

## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

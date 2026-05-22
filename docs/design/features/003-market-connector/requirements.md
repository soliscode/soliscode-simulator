# Feature 003 — MarketConnector: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Rules

### R-01 — One MarketConnector per agent

Each registered agent owns exactly one `MarketConnector` instance. The connector is the agent's only outbound surface to the market: orders, cancels, and market-data subscriptions are submitted via the connector. It is also the inbound source of `MarketDataEvent`, `ExecutionReportEvent`, and `SessionStateEvent` deliveries into the agent's mailbox.

### R-02 — One FixLibrary per JVM hosts all sessions

The simulator-connector module wires exactly one Artio `FixLibrary` instance per agent process JVM. That `FixLibrary` is the parent of every per-agent `Session` object owned by a `MarketConnector` in this process. Per ADR-003 (sizing target: 100–500 agents per process).

### R-03 — Split-session topology is the default

In split mode (default), each agent owns two FIX sessions: one connecting to the market's order-entry acceptor (Port A) with `SenderCompID` suffix `.OE`, and one connecting to the market's market-data acceptor (Port B) with `SenderCompID` suffix `.MD`. Outbound order-entry messages (`NewOrderSingle`, `OrderCancelRequest`, `OrderCancelReplaceRequest`) go on the OE session; outbound market-data messages (`MarketDataRequest`) go on the MD session. Inbound messages are dispatched to the correct handler based on the session they arrived on.

### R-04 — Connector state machine

A `MarketConnector` exposes a per-connector aggregate `MarketConnectorState`:

```
NEW → CONNECTING → READY ↔ DEGRADED → STOPPING → STOPPED
                                                   ↓
                                                 FAILED
```

- `NEW`: instance created, no logon attempted
- `CONNECTING`: at least one constituent FIX session has logon in flight
- `READY`: all constituent sessions in `LOGGED_ON` state
- `DEGRADED`: at least one constituent session has dropped to a non-`LOGGED_ON` state; the connector remains alive but cannot submit on the affected session
- `STOPPING`: graceful logout in progress
- `STOPPED`: terminal
- `FAILED`: unrecoverable error; terminal

State changes are pushed to the agent as `SessionStateEvent`s carrying the new aggregate state. The agent observes per-session detail via the event's payload.

### R-05 — Logon is initiated by the connector

When `connect()` is invoked, the connector issues a FIX `Logon` (35=A) on each constituent session via Artio's initiator API. The connector waits up to `simulator.connector.logon.timeout` (default `10s`) for a `Logon` response from the market. On success, the session transitions to `LOGGED_ON`. On timeout or `RejectLogon`, the connector transitions to `FAILED` and the agent's `SessionStateEvent` carries the failure detail.

### R-06 — Heartbeats are managed by Artio

The connector does not implement heartbeat logic itself. Artio's `Session.HeartbtInt` and built-in timer wheel handle heartbeat dispatch and watchdog. The connector configures the heartbeat interval per session at connect time (default `30s` per FIX 4.4 convention), passing the value through to Artio.

### R-07 — Submit / cancel / subscribe semantics

`submit(Order)`: encodes a FIX `NewOrderSingle` (35=D) from the `Order` record fields and sends it on the agent's OE session. Returns a `ClOrdId` that the agent can correlate with later `ExecutionReport`s. Throws `ConnectorNotReadyException` if the connector state is not `READY`.

`cancel(CancelRequest)`: encodes a FIX `OrderCancelRequest` (35=F) and sends it on the OE session. Throws `ConnectorNotReadyException` if state is not `READY`.

`subscribe(MarketDataSubscriptionRequest)`: encodes a FIX `MarketDataRequest` (35=V) and sends it on the MD session. Per ADR-003 the agent's `MarketDataSubscription` (ADR-008) is materialised into one such request per subscribed instrument at scenario start; this method is also callable mid-run for dynamic subscription changes (post-v1).

### R-08 — Inbound dispatch is mailbox-bound

Every inbound FIX message that affects the agent (`ExecutionReport`, `MarketDataSnapshotFullRefresh`, `MarketDataIncrementalRefresh`, session state transitions) is converted into the corresponding `Event` type and enqueued via the kernel's `AgentKernel.enqueue` API per F-002. The connector does **not** call agent handlers directly — the per-agent mailbox + serialisation guard is the only path into the agent.

### R-09 — Disconnect / stop semantics

`disconnect()` initiates a graceful FIX `Logout` (35=5) on each constituent session, waits up to `simulator.connector.logout.timeout` (default `5s`) for the counterparty `Logout`, then closes the session. The aggregate state transitions through `STOPPING` → `STOPPED`. After `STOPPED`, `submit` / `cancel` / `subscribe` throw `ConnectorNotReadyException`.

### R-10 — Reconnect is opt-in via configuration

The connector supports automatic reconnection on unexpected disconnect, gated by `simulator.connector.reconnect.enabled` (default `true`). When enabled and a session drops, Artio attempts reconnect with an exponential backoff starting at `simulator.connector.reconnect.initial-backoff` (default `1s`) up to `simulator.connector.reconnect.max-backoff` (default `30s`). During reconnect the aggregate state is `DEGRADED`. After `simulator.connector.reconnect.max-attempts` (default `0` = unlimited) failed attempts, the connector transitions to `FAILED`.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|--------------|
| AC-01 | A fresh `ArtioMarketConnector` starts in state `NEW`. | Unit |
| AC-02 | Calling `connect()` transitions to `CONNECTING`; on successful logon of all constituent sessions, transitions to `READY` and emits a `SessionStateEvent(READY)`. | Unit |
| AC-03 | Calling `submit(Order)` when the connector is `READY` succeeds and returns a non-null `ClOrdId`. | Unit |
| AC-04 | Calling `submit(Order)` when the connector is `NEW`, `CONNECTING`, `DEGRADED`, `STOPPING`, `STOPPED`, or `FAILED` throws `ConnectorNotReadyException`. | Unit |
| AC-05 | An inbound `ExecutionReport` from the market is delivered to the agent's mailbox as an `ExecutionReportEvent` with the correct `ClOrdId`. | Unit (mocked Artio inbound handler) |
| AC-06 | An inbound `MarketDataIncrementalRefresh` is delivered as a `MarketDataEvent` carrying the affected instrument. | Unit (mocked Artio inbound handler) |
| AC-07 | A session-level disconnect signal transitions the connector to `DEGRADED` and emits a `SessionStateEvent(DEGRADED)`. | Unit |
| AC-08 | Re-logon after a `DEGRADED` transition restores `READY` and emits a `SessionStateEvent(READY)`. | Unit |
| AC-09 | `disconnect()` triggers `STOPPING`, awaits logout acks, and transitions to `STOPPED`. | Unit |
| AC-10 | In split mode, the connector owns exactly two `Session` references (one for OE, one for MD). | Unit |

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `simulator.connector.sessions.mode` | `split` / `shared` | `split` | Session topology per ADR-003. Only `split` implemented in v1. |
| `simulator.connector.logon.timeout` | duration | `10s` | Time to wait for `Logon` response. |
| `simulator.connector.logout.timeout` | duration | `5s` | Time to wait for `Logout` ack. |
| `simulator.connector.heartbeat-interval` | duration | `30s` | FIX `HeartBtInt` tag-108 value, negotiated at logon. |
| `simulator.connector.reconnect.enabled` | bool | `true` | Whether to auto-reconnect on unexpected disconnect. |
| `simulator.connector.reconnect.initial-backoff` | duration | `1s` | First backoff between reconnect attempts. |
| `simulator.connector.reconnect.max-backoff` | duration | `30s` | Cap on exponential backoff. |
| `simulator.connector.reconnect.max-attempts` | int ≥ 0 | `0` | `0` means unlimited; any positive value sets a hard cap before `FAILED`. |

## Edge Cases

- **`submit()` from inside an inbound handler** — agent handler runs on the kernel's drain thread; `submit` is callable from there. The connector must be thread-safe for outbound calls from the agent's drain thread *and* inbound dispatch from Artio's I/O thread. Outbound + inbound use disjoint Artio APIs; both are safe.
- **Connector loses a session mid-`submit`** — the submit is attempted; if Artio reports the session as not currently `LOGGED_ON`, the connector throws `ConnectorNotReadyException` and the agent sees the failure. The order is not buffered for later send.
- **Inbound message for a session that has dropped** — late-arriving messages on a disconnected session are dropped with a logged warning. Artio's session-store mechanism handles sequence-number recovery on reconnect.
- **Heartbeat-watchdog timeout while connector is `READY`** — Artio detects the missed heartbeat and disconnects the session. The connector receives the session-down callback and transitions to `DEGRADED`. Reconnect logic (if enabled) kicks in.
- **`disconnect()` called twice** — second call is a no-op once the connector is `STOPPING` or `STOPPED`.
- **`connect()` called twice in a row** — second call returns immediately (idempotent) if the connector is already `CONNECTING` or `READY`.

## Out of Scope (v1)

- **`shared` session mode** — only `split` is implemented. Adding `shared` is a single-flag switch in the connector's session-setup path; deferred.
- **Dynamic subscription changes** — `subscribe` works but agents call it once at startup. Mid-run subscribe/unsubscribe with proper FIX `MarketDataRequest` `SubscriptionRequestType=2` (unsubscribe) is a follow-up.
- **Multi-leg / multi-instrument single-order semantics** — orders are single-instrument single-side `NewOrderSingle` only.
- **Drop-copy session (Port C)** — out of scope per ADR-003 v1.
- **TLS** — the v1 connector connects over plain TCP. TLS configuration on the Artio initiator side is deferred.

## Dependencies

| Feature | Relationship |
|---------|--------------|
| [F-001 — DES kernel](../001-des-kernel/requirements.md) | The connector uses the kernel's simulated time for timestamping outbound orders. |
| [F-002 — Agent kernel](../002-agent-kernel/requirements.md) | The connector enqueues inbound events into the agent's mailbox via `AgentKernel.enqueue`. |

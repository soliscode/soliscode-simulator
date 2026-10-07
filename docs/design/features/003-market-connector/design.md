# Feature 003 — MarketConnector: Design

## Summary

The `MarketConnector` is a per-agent facade over an Artio `Session` (or pair of sessions in `split` mode) that translates between the agent's order/cancel/subscribe API and FIX 4.4 wire messages. One `FixLibrary` instance per JVM hosts all sessions for all agents in that process. The connector exposes a narrow synchronous outbound surface (`submit`, `cancel`, `subscribe`) and an asynchronous inbound surface that adapts Artio's session-handler callbacks into per-agent mailbox enqueues via the kernel.

## Scope

**In scope:**
- The `MarketConnector` interface and the `ArtioMarketConnector` implementation
- The connector's aggregate state machine and `MarketConnectorState` enum
- Outbound `NewOrderSingle`, `OrderCancelRequest`, `OrderCancelReplaceRequest`, `MarketDataRequest` encoders
- Inbound `ExecutionReport`, `OrderCancelReject`, `MarketDataIncrementalRefresh`, `MarketDataSnapshotFullRefresh` decoders → kernel enqueue
- Session lifecycle (logon, logout, disconnect, reconnect-with-backoff)
- Split-session mode (default, only mode in v1)

**Out of scope (deferred):**
- Topology A embedded-market smoke (separate session)
- `shared` session mode
- TLS, drop-copy, multi-leg orders, dynamic subscriptions

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| One connector per agent or one shared connector per process? | One per agent | Each agent's session credentials, instrument set, and per-session state are different. Sharing a connector across agents would require demultiplexing logic at the connector layer that duplicates Artio's existing per-Session abstraction. |
| Sync or async submit? | Sync API, internally non-blocking | Agents submit from the kernel's drain thread and expect to keep processing. Artio's `Session.trySend(...)` is non-blocking, so the sync API is genuinely sync — encode the message into a pre-allocated buffer, call `trySend`, return the `ClOrdId`. No queue, no callback. |
| Where do `ClOrdId`s come from? | Per-connector `AtomicLong` counter, formatted as `<agentId>-<sequence>` | Agent code does not need to manage IDs. The connector hands one back from each `submit` call. Format makes test failure diagnosis easy. |
| How does the connector know which agent to enqueue inbound events to? | Each connector knows its own `AgentId`; inbound events from its sessions go to its agent | The Artio `SessionHandler` callbacks happen on Artio's I/O thread; we close over the connector's `AgentId` + `AgentKernel` reference and enqueue from there. |
| What about thread safety between agent's `submit` and Artio's inbound `onMessage`? | Artio's `Session.trySend` is documented as safe to call concurrently with inbound dispatch; both paths use distinct internal data structures | This is the foundation of Artio's design: sessions are pure data, the NIO thread reads, the calling thread writes, no shared mutable state on the hot path. |
| How are sessions registered with the single per-JVM FixLibrary? | The kernel-managed `MarketConnectorRegistry` creates each session as the agent registers; the `FixLibrary` is lazily started on first registration | Single-flight `FixLibrary` boot. `FixLibrary` accepts new sessions at any time after start, so we don't need to know agent count up front. |
| What is the `MarketConnectorState` aggregate function? | All sessions `LOGGED_ON` → `READY`; any session not `LOGGED_ON` → `DEGRADED`; explicit `disconnect()` → `STOPPING` → `STOPPED`; reconnect attempts exhausted → `FAILED` | Mirrors the agent's lifecycle state observation pattern from ADR-004. |
| Are inbound events delivered with simulated-time arrival or wall-clock arrival? | Simulated time at the moment the connector enqueues into the mailbox | The kernel's `Scheduler.currentTime()` is the canonical time source; the connector reads it at enqueue time so the event's `deliveredAt` matches the simulator's notion of "when did this arrive at the process". |

## Implementation Approach

### Module layout

- `simulator-agent-api`: `MarketConnector` interface, `MarketConnectorState` enum, `Order` / `Side` / `OrderType` / `TimeInForce` / `CancelRequest` / `ReplaceRequest` / `MarketDataSubscriptionRequest` records, `OrderCancelRejectEvent`, `ClOrdId`, `ConnectorNotReadyException`. No Artio dependency — agent code stays Artio-clean.
- `simulator-connector`: `ArtioMarketConnector` implementation, the per-JVM `FixLibrary` setup, session handlers that translate Artio callbacks into kernel enqueues. Depends on `artio-core` + `artio-codecs`.

### Outbound path

```java
public ClOrdId submit(Order order) {
    if (state.get() != MarketConnectorState.READY) {
        throw new ConnectorNotReadyException(state.get());
    }
    final long seq = clOrdSequence.incrementAndGet();
    final String clOrdId = agentId.value() + "-" + seq;
    // Encode into Artio NewOrderSingleEncoder, populated from the
    // Order record's fields. The encoder is pooled per connector to
    // avoid allocation on the hot path.
    encodeNewOrder(orderEntrySession, order, clOrdId);
    if (!orderEntrySession.trySend(orderEntryEncoder)) {
        // trySend returns false when the outbound buffer is full —
        // back-pressure, not a connector failure.
        throw new ConnectorNotReadyException(state.get(), "outbound backpressure");
    }
    return new ClOrdId(clOrdId);
}
```

The `Order` record is the agent-facing type:

```java
public record Order(
        String instrument,
        Side side,
        OrderType type,
        TimeInForce tif,
        long quantity,
        long limitPriceTicks,       // ignored for OrderType.MARKET
        @Nullable String account
) { }
```

`Side` and `OrderType` and `TimeInForce` are enums with the corresponding FIX tag-54, tag-40, tag-59 values.

### Inbound path

The connector implements Artio's `SessionHandler` interface. On each callback:

1. Decode the message: `ExecutionReport` via the generated Artio `ExecutionReportDecoder`, market data via `InboundMarketDataDecoder` (below).
2. Construct the corresponding `Event` (`ExecutionReportEvent`, `MarketDataEvent`) — these are records, allocation-tracked but unavoidable for the inbound payload.
3. Enqueue via `kernel.enqueue(agentId, event)` — the kernel's mailbox is the only path into the agent.

#### Cancel and replace correlation

`cancel` and `replace` share one send path. Before handing the message to the `SessionSender`, the connector records the request in `pendingAmends`, a `ConcurrentHashMap` from the request's own `ClOrdId` to the original order's id and the request kind. Recording before the send means the market's answer cannot arrive ahead of the entry. If the send is refused the entry is removed and `ConnectorNotReadyException` is thrown.

On the inbound side `onExecutionReport` looks the report's `clOrdId` up in that map. A hit fills in a missing `origClOrdId`, and the entry is dropped if the report resolves the request. `onOrderCancelReject` removes the entry and prefers its contents over the wire's `OrigClOrdID` and `CxlRejResponseTo`. The map is the only state besides the connector's atomics that the agent's drain thread and the Artio poll thread share.

`OrderCancelReject` is decoded with the generated `OrderCancelRejectDecoder`. The handler resets `ExecutionReportDecoder` and `OrderCancelRejectDecoder` before every decode: Artio decoders keep optional-field flags across calls, so without the reset an `OrigClOrdID`, `LastQty`, or `Text` from one report would appear on the next report that omits it.

#### Market-data decoding

`ArtioInboundSessionHandler` routes 35=W and 35=X to an `InboundMarketDataDecoder`. There is one handler, and so one decoder, per acquired Artio session; all of its state is confined to the library poll thread.

The decoder does not use the generated `MarketDataSnapshotFullRefreshDecoder` / `MarketDataIncrementalRefreshDecoder`. The market's `fix.4.4.standard` dialect puts `Symbol` (55) at message level in 35=X, where stock FIX 4.4 has it inside each entry, and the generated decoder skips a message-level 55 as an unknown field — the instrument cannot be recovered from it. The decoder instead scans the raw tag=value bytes and reads only the tags it models (55, 268, 269, 270, 271, 279), which also makes it indifferent to the dialect's extra `RptSeq` (83) and its status rows.

Decoding runs in three passes so that a bad message cannot corrupt the book:

1. **Scan** the message into reusable primitive scratch arrays (one slot per MD entry). An entry opens at `MDUpdateAction` (279), or at `MDEntryType` (269) when the current entry already has a type — this covers 35=W entries, 35=X book entries, and trade prints.
2. **Validate** the whole message: a symbol is present and unique, `NoMDEntries` (268) matches the entries found, and every bid / offer / trade entry has the price, size, and action it needs.
3. **Apply** to the instrument's book — replace on 35=W, delta on 35=X — and build the event from the result.

Each book side is a pair of parallel `long[]` arrays kept best-first, so steady-state decoding allocates only the returned `MarketDataEvent` and its level lists. Instruments are matched on their ASCII bytes, so a `String` is created only the first time a symbol is seen on a session.

Session-state callbacks (`onSessionConnected`, `onSessionDisconnected`, `onSessionLogon`, etc.) update the connector's aggregate `state` (an `AtomicReference<MarketConnectorState>`) and enqueue a `SessionStateEvent`.

### State machine

```java
private final AtomicReference<MarketConnectorState> state =
        new AtomicReference<>(MarketConnectorState.NEW);

private void transition(MarketConnectorState target) {
    final MarketConnectorState previous = state.getAndSet(target);
    if (previous != target) {
        kernel.enqueue(agentId,
                new SessionStateEvent(kernel.currentTime(), target.name()));
    }
}
```

Transition triggers:
- `connect()` called: `NEW` → `CONNECTING`
- All sessions logged on: `CONNECTING` → `READY`
- Any session disconnects: `READY` → `DEGRADED`
- All sessions logged on after reconnect: `DEGRADED` → `READY`
- `disconnect()` called: any → `STOPPING` (only valid from `READY` or `DEGRADED`)
- Logout acks received: `STOPPING` → `STOPPED`
- Reconnect attempts exhausted: any → `FAILED`

### Session lifecycle

`connect()`:
1. Starts the per-JVM `FixLibrary` on first call (lazy, idempotent).
2. Creates two `SessionConfiguration`s — `<agentId>.OE` and `<agentId>.MD` — and initiates them via `FixLibrary.initiate(...)`.
3. Awaits `onSessionLogon` for both. If `simulator.connector.logon.timeout` elapses without both logons, transitions to `FAILED`.

`disconnect()`:
1. Transitions state to `STOPPING`.
2. Calls `Session.requestDisconnect()` on each constituent session — this initiates a FIX `Logout` flow.
3. Awaits the matching `onSessionDisconnected` callbacks. After both: transitions to `STOPPED`.

Reconnect (when enabled and a session drops unexpectedly):
1. Schedule a reconnect attempt at `kernel.currentTime() + backoff`.
2. If `FixLibrary.initiate(...)` succeeds and `onSessionLogon` arrives, the affected session is back; the connector re-evaluates aggregate state.
3. Exponential backoff: `backoff = min(initial-backoff * 2^attempts, max-backoff)`. Reset to initial on successful logon.

### Thread model

Two threads touch the connector:
- **Agent drain thread** (kernel FJP worker holding the per-agent guard): calls `submit`, `cancel`, `subscribe`, reads `state()`.
- **Artio NIO thread**: invokes inbound `SessionHandler` callbacks.

Internal state:
- `state`: `AtomicReference<MarketConnectorState>` — read by both threads.
- `clOrdSequence`: `AtomicLong` — incremented by the drain thread only.
- `orderEntrySession` / `marketDataSession`: references set once at `connect()`, never reassigned. Read by both threads (the drain thread calls `trySend`; the NIO thread invokes handlers on the session).
- `orderEntryEncoder` / `marketDataEncoder`: Artio mutable encoders, used only by the drain thread.

No shared mutable state between threads beyond the atomics above. Submit / cancel / subscribe are reentrant-safe with respect to inbound callbacks.

## Data Flow

```mermaid
sequenceDiagram
    participant A as Agent (drain thread)
    participant C as ArtioMarketConnector
    participant S as Artio Session
    participant N as Artio NIO thread
    participant K as AgentKernel

    A->>C: submit(Order)
    C->>C: state check (READY?)
    C->>C: encode NewOrderSingleEncoder
    C->>S: trySend(encoder)
    Note over S: framed and queued for NIO write

    Note over N: later, on inbound dispatch
    N->>C: onMessage(ExecutionReport)
    C->>C: decode, build ExecutionReportEvent
    C->>K: enqueue(agentId, event)
    K->>A: drain → onExecutionReport(event)
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| `submit` called when state != READY | Throws `ConnectorNotReadyException` | Agent code observes the failure synchronously; no implicit buffering. |
| `Session.trySend` returns false | Throws `ConnectorNotReadyException(state, "outbound backpressure")` | Distinct sub-cause; agent may retry on next wakeup. |
| Inbound market-data decode fails | Log at WARN, drop the message without applying any of it; the book may lag until the next 35=W | Validation completes before the book is touched, so a bad message cannot leave a half-applied delta. |
| `MarketDataRequestReject` (35=Y) received | Log at WARN with the `MDReqID`, reason, and text | The agent has no handler for subscription rejects in v1. |
| Inbound decode fails (malformed FIX from market) | Log at ERROR with the offending message, drop, increment `connector.decode.errors` counter | A malformed market message is unrecoverable at the connector layer — the session would normally already have rejected at the FIX layer. |
| Logon timeout | Transitions to `FAILED`; emits `SessionStateEvent(FAILED)`; further `submit` calls throw | The agent's controller observes the failure via `onSessionState` and can decide whether to terminate the agent or the scenario. |
| `RejectLogon` from the market | Same as logon timeout — transition to `FAILED` with the reject reason in the event payload | Same rationale. |
| Reconnect attempts exhausted | Transition to `FAILED` | Bounded retry policy from configuration. |
| Market rejects a cancel or replace | Deliver `OrderCancelRejectEvent` on the must-deliver lane | The order is still working; the agent must know its request did not take effect. |
| Inbound message for unknown `ClOrdId` | Forwarded to the agent as `ExecutionReportEvent` regardless | The agent owns its `ClOrdId` accounting; the connector doesn't second-guess. |

## Open Questions

- **How does the connector signal back-pressure on outbound to the agent in a useful way?** v1 throws on `trySend == false`; a richer API might offer a `submitAsync(Order, retryPolicy)` variant. Deferred.
- **Should `subscribe` be implicit at `connect()` time from the agent's `MarketDataSubscription`, or always explicit?** v1 makes it explicit — the agent calls `subscribe` from `onStart`. A future refinement could resolve the subscription from scenario config and auto-issue at logon, removing the need for agent code to do it.

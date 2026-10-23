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

State changes are pushed to the agent as `SessionStateEvent`s carrying the new aggregate state. The agent observes per-session detail via the event's payload. The first two, `CONNECTING` and `READY`, are sent while the connector is created, before its agent is registered; the kernel holds them for an agent it has been told to expect and delivers them after the agent's `onStart` (F-002 R-03, T-0067). An agent that reads `MarketConnector.state()` in `onStart` sees `READY`.

### R-05 — Logon is initiated by the connector

The sessions are logged on before the connector exists. `ArtioConnectorBootstrap.createSplitConnector` (or `createSharedConnector`) initiates each session through Artio's initiator API, which sends the FIX `Logon` (35=A), and waits up to the logon timeout (default `10s`) for each to complete, order entry first. Only when every session is logged on is the `ArtioMarketConnector` created; it is then driven to `READY`, and `connect()` on it only records that.

**A first logon that fails** (no answer within the timeout, a refused connection, a logon the market rejects) throws `ArtioInitiationException` from the factory method. No connector is created, so there is no connector state and no `SessionStateEvent`: the caller learns of it from the exception. `ArtioMarketLink` turns it into a `ScenarioRunException` naming the agent's sessions, and the `run` command then starts no agent and exits with a failure ([F-008](../008-running-a-scenario/requirements.md)). Any session of the connector that had logged on before the failure, such as the order-entry session when the market-data logon fails, is logged out first, as `disconnect()` logs out a session (R-09): a `Logout`, and the connection closed if the market has not answered within the logout timeout. The same holds when making the connector fails after every logon has completed. The factory method throws once those sessions have closed, so the market holds no session of the agent's, and the same agent's connector can be created again on the same bootstrap. The exception still names the logon that failed and why.

**A connector becomes `FAILED`** in one way only: its reconnect attempts are exhausted after a session dropped (R-10). With the default policy the attempts are unlimited, so by default a connector never becomes `FAILED`.

### R-06 — Heartbeats are managed by Artio

The connector does not implement heartbeat logic itself. Artio sends the heartbeats and test requests and watches for a silent counterparty.

The connector sets one thing: the interval every session proposes as `HeartBtInt` (108) in its Logon. It is `BootstrapConfig.heartbeatIntervalSeconds`, default 30 s, the FIX 4.4 convention, and applies to every session of the bootstrap, so to every agent in the run. A deployment file sets it with `sessions.heartbeat_interval` ([F-009](../009-deployment-configuration/requirements.md)); the option form of the `run` command uses the default. It must be a whole number of seconds from 1 to 3600, since FIX carries it as an integer. What interval the session then runs at is the market's to say: the market used in the tests answers with its own configured value.

Before T-0045 the connector set nothing, and Artio's default of 10 s was proposed, whatever this rule said.

### R-07 — Submit / cancel / subscribe semantics

`submit(Order)`: encodes a FIX `NewOrderSingle` (35=D) from the `Order` record fields and sends it on the agent's OE session. Returns a `ClOrdId` that the agent can correlate with later `ExecutionReport`s. Throws `ConnectorNotReadyException` if the connector state is not `READY`.

`cancel(CancelRequest)`: encodes a FIX `OrderCancelRequest` (35=F) and sends it on the OE session. Returns the `ClOrdId` of the cancel request. Throws `ConnectorNotReadyException` if state is not `READY`.

`replace(ReplaceRequest)`: encodes a FIX `OrderCancelReplaceRequest` (35=G) and sends it on the OE session. The request restates the order: `quantity` is the new total order quantity and `limitPriceTicks` the new limit price. Instrument and side must match the original order. Returns the `ClOrdId` of the replacement, which identifies the order once the market accepts the replace. Throws `ConnectorNotReadyException` if state is not `READY` or the outbound buffer is full.

`subscribe(MarketDataSubscriptionRequest)`: encodes the subscription as FIX `MarketDataRequest`s (35=V) and sends them on the MD session. How a subscription to several instruments is put on the wire is the connector's subscription request mode. In `PER_INSTRUMENT` mode, the default, each instrument goes in a request of its own, naming that one symbol under its own `MDReqID`: this works with a market that serves one symbol per request, and a re-send asks only for the instruments still silent. In `COMBINED` mode one request names every instrument under one `MDReqID`: fewer messages, for a market that serves every symbol a request names. The sibling market does since its T-0231, and rejects a request whole if any symbol in it is unknown; before that it subscribed only the last symbol named, which is why per-instrument requests were introduced. To the agent it is one subscription in either mode: it is confirmed when every instrument has market data, and it fails as a whole if the market rejects any of its requests. Per ADR-003 the agent's `MarketDataSubscription` (ADR-008) is materialised into one such request per subscribed instrument at scenario start; this method is also callable mid-run for dynamic subscription changes (post-v1).

### R-08 — Inbound dispatch is mailbox-bound

Every inbound FIX message that affects the agent (`ExecutionReport`, `MarketDataSnapshotFullRefresh`, `MarketDataIncrementalRefresh`, session state transitions) is converted into the corresponding `Event` type and enqueued via the kernel's `AgentKernel.enqueue` API per F-002. The connector does **not** call agent handlers directly — the per-agent mailbox + serialisation guard is the only path into the agent.

### R-09 — Disconnect / stop semantics

`disconnect()` moves the connector to `STOPPING` and sends a FIX `Logout` (35=5) on each constituent session that is logged on. It returns at once; it does not wait. A session closes when the market's `Logout` arrives in answer. A session that is not logged on has nobody to tell and its connection is simply closed.

If the market has not answered within the logout timeout (`BootstrapConfig.logoutTimeoutNanos`, default `5s`), the connector stops waiting and closes that session's connection, logging a warning that names the session. If the `Logout` could not be written at all, the connection is closed at once.

The connector is `STOPPED` once its sessions are no longer logged on. From `STOPPING` on, `submit` / `cancel` / `subscribe` throw `ConnectorNotReadyException`, and a session that closes is not reconnected.

Closing the bootstrap waits for these logouts first: `ArtioConnectorBootstrap.close()` waits, for at most the logout timeout and half a second more, until every session of a connector that was asked to disconnect has closed, and only then stops the thread that would read the market's answers. `awaitLogouts` does the same wait for a caller that needs it before closing something else. Sessions of a connector that was never asked to disconnect are not waited for, and are closed with the runtime.

Before T-0045 `disconnect()` dropped the connection without a `Logout`, and the market recorded a remote disconnect, whatever this rule said. A market may treat the two differently, cancelling a session's orders on a dropped connection and not on a logout.

### R-10 — Reconnect is opt-in via configuration

The connector supports automatic reconnection on unexpected disconnect, gated by `simulator.connector.reconnect.enabled` (default `true`). When enabled and a session drops while the connector is `READY`, the connector re-initiates the FIX logon itself — Artio does not reconnect an initiator on its own — with an exponential backoff starting at `simulator.connector.reconnect.initial-backoff` (default `1s`) up to `simulator.connector.reconnect.max-backoff` (default `30s`). Backoff runs on wall-clock time: a dropped TCP session is a real-time event whichever clock the simulation uses. During reconnect the aggregate state is `DEGRADED` and outbound calls throw `ConnectorNotReadyException`; nothing is queued for later. Each attempt re-establishes every one of the connector's sessions that is down, and the connector returns to `READY` when all are logged on again. After `simulator.connector.reconnect.max-attempts` (default `0` = unlimited) failed attempts, the connector transitions to `FAILED`. A disconnect the agent asked for (`disconnect()`) never triggers a reconnect.

Reconnecting restores the session and the market-data subscriptions that were on it. The connector remembers every subscription it has sent. When the session carrying market data is re-established it sends them again, each under a new `MDReqID`, so an agent that subscribed once keeps receiving market data without doing anything. Subscriptions are re-sent only when that session actually dropped: a reconnect of the order-entry session alone sends none, and in shared-session mode a reconnect re-sends them once.

A re-sent subscription is not assumed to have worked; it is pending like any other subscription (R-14). The connector stays `DEGRADED` until market data has arrived for every instrument it re-subscribed to, or until a restored subscription is reported to the agent as failed, and only then reports `READY`. If a subscription cannot be sent at all, the connector drops the market-data session again so that the reconnect cycle re-establishes it and retries. The reconnect cycle itself concerns sessions only: it ends once every session is logged on again, and starts afresh if one drops while subscriptions are still unconfirmed. Orders resting at the market are not restored or re-sent; they are subject to the market's own cancel-on-disconnect rules.

### R-11 — Inbound market data is delivered as book snapshots

The connector decodes `MarketDataSnapshotFullRefresh` (35=W) and `MarketDataIncrementalRefresh` (35=X) and delivers one `MarketDataEvent` per inbound message on the best-effort lane. The connector keeps one book per instrument per session: a 35=W replaces the book, a 35=X is applied to it as a delta (`MDUpdateAction` new / change / delete). Every event carries the full post-update book, best level first on each side, plus the most recent trade print seen for that instrument on the session (`0 / 0` until one arrives). An agent therefore reads the same event shape whichever update mode it subscribed with.

The messages are read with the generated FIX 4.4 decoders. A 35=W names its instrument once at message level; a 35=X names it inside its entries, and all entries of one message must name the same instrument. The market's one extension, a message-level `RptSeq` (83), is ignored. A trade arrives as an entry of `MDEntryType=2`: a 35=X trade print for an incremental subscriber, the last entry of each 35=W for a full-refresh subscriber. Entry types other than bid, offer, and trade are ignored.

`priceTicks` follows the outbound convention of R-07: it is the wire-level integer price. A wire price with a non-zero fractional part cannot be represented and makes the message malformed.

A malformed market-data message is logged at WARN and dropped without being applied, so it never leaves a half-updated book. The book may then lag the market until the next 35=W replaces it. A `MarketDataRequestReject` (35=Y) is not market data and is not handled here: it fails the subscription it answers, and the agent is told (R-14).

### R-12 — Cancel and replace outcomes are correlated to the original order

The market answers a cancel or replace with an `ExecutionReport` (`CANCELED`, `REPLACED`, or a pending state) or with an `OrderCancelReject` (35=9). Both are delivered on the must-deliver lane: the report as an `ExecutionReportEvent`, the reject as an `OrderCancelRejectEvent` dispatched to `Agent.onOrderCancelReject`.

In every such event `clOrdId` is the id the connector returned from `cancel` / `replace`, and `origClOrdId` is the order the request targeted. Both come from the market's `ClOrdID` and `OrigClOrdID`, and a reject's request kind from its `CxlRejResponseTo`; the connector passes them through and keeps no record of its own requests. `rejectReason` is the market's `CxlRejReason`. Reports for a replaced order after the `REPLACED` confirmation carry no `origClOrdId`.

### R-13 — A message is sent or the agent is told it was not

Every outbound call (`submit`, `cancel`, `replace`, `subscribe`) either hands the message to the session or throws `ConnectorNotReadyException`. That covers a connector that is not `READY`, back-pressure, and a failure inside the transport; in the last case the exception carries the transport's exception as its cause and the failure is logged at ERROR. No path drops a message silently.

The connector never uses an Artio `FixLibrary` or `Session` from two threads at once. All sessions of a library, and Artio's own session traffic sent during `poll`, publish through one outbound publication that is not thread-safe, so every poll and every session call is serialised on one lock per library.

The runtime has several libraries in its one engine (four unless configured), each with its own lock and its own poll thread (T-0062). Each connector is given the next library in turn, and all its sessions, reconnected ones included, belong to that library, so one thread reads a connector's inbound messages and they reach its agent in order. A send waits only for its own library's poll and its own library's other senders. With one library, a 5 Hz run of 84 agents on 100 instruments spent almost all its scheduler thread's time waiting for the lock, and fell up to 8 s behind the wall clock; with four it kept pace (the [F-010 design](../010-scenario-bundles/design.md#scale) has the figures).

### R-14 — A subscription is in effect only when market data confirms it

`subscribe` returning means the request was sent. It does not mean the market acted on it. Until its release 1.0.4 the market answered a client's Logon before its market-data component had acquired the session, and dropped without a reject whatever the client sent in between. Since 1.0.4 a request sent straight after the Logon reply is served (T-0064 confirms it), but a request lost or ignored for any other reason would still leave the agent believing it is subscribed. The connector therefore holds every subscription as pending until market data has arrived for each of its instruments.

While a subscription is pending, the connector waits `simulator.connector.subscription.confirm-timeout` (default `2s`) after each request and, if an instrument is still silent, sends the request for each silent instrument again under a new `MDReqID`, up to `simulator.connector.subscription.max-requests` requests in all (default `3`). The timing runs on the same clock as reconnect backoff. A confirmed subscription is never re-sent by this mechanism.

A subscription is abandoned when the market rejects it (`MarketDataRequestReject`, 35=Y) or the requests run out. The connector then logs at ERROR, forgets the subscription, and delivers a `MarketDataSubscriptionFailedEvent` on the must-deliver lane, dispatched to `Agent.onMarketDataSubscriptionFailed`, carrying the original request and the reason. An agent is never left believing it is subscribed when it is not.

A first-time subscription that is pending does not affect the connector's state: the agent can trade while it waits. A subscription restored after a reconnect holds the connector `DEGRADED` until it is confirmed or fails (R-10). Both are the same pending subscription inside the connector.

### R-15 — The connector leaves no files behind

The Artio runtime writes to disk: Aeron's directory, the FIX engine's log files, and a monitoring file each for the engine and the library. The connector keeps all of it under one working directory, `simulator-artio-*` in the temporary folder, created when the runtime starts, and removes that directory when the runtime is closed, and when a start fails part-way. A run ended by its duration, by a stop signal, or by a session that could not log on all close the runtime and so remove it. A process killed outright cannot, and leaves its directory.

The engine's and the library's monitoring files are placed there explicitly. Left to Artio's defaults they go to `fix-engine` and a new `fix-library-<id>` directory in the temporary folder, which nothing removes.

An engine log directory the caller supplies (`BootstrapConfig.engineLogDir`) is the caller's. Artio empties it when the engine starts, and the connector leaves it and its contents in place when it closes. Everything else still goes to the working directory.

### R-16 — Execution-report quantities and prices are whole numbers, or the report is refused

`LeavesQty` (151), `CumQty` (14), `LastQty` (32), and `LastPx` (31) are FIX decimals. The simulator works in whole units and integer ticks (R-07, R-11), so each is read as the whole number it is, whatever scale it was written with: `100`, `100.0`, and `100.00` are the same quantity.

A value with a non-zero fractional part cannot be represented. The report carrying it is not delivered with the value rounded or misread: the whole report is dropped, counted as an inbound decode failure, and logged at ERROR with the raw message. The same happens when one of these fields is not a number, and when `LeavesQty` or `CumQty`, which every execution report must carry, is absent. `LastQty` and `LastPx` may be absent and are then delivered as 0. This is the rule R-11 applies to market-data prices and sizes, and one piece of code applies both.

A dropped report is not recovered: the agent does not learn of that fill or state change, and its record of the order is wrong until a later report for the same order corrects it. The decode-failure count is what shows it happened; the integration tests assert it is zero.

These four are the only decimal fields the connector reads on the order path. An `OrderCancelReject` carries none.

### R-17 — A runtime that loses its media driver says so, and closes within a bound

Added by T-0066. When the FIX runtime's Aeron clients give its media driver up for dead (Aeron's driver timeout, 10 s; it happens when the machine sleeps for longer, or the driver dies), nothing can be sent or received again. The bootstrap notices, through the error handler it gives Artio (`ErrorHandlerFactory`, which keeps Artio's own error log), logs at ERROR that the runtime lost its media driver and that a machine sleeping causes it, and tells every listener once (`ArtioConnectorBootstrap.onRuntimeLost`; `MarketLink.onLost` for a run). A run told so stops in order and fails with that reason (F-008), writing its report as far as it got.

Closing the runtime is bounded: the library, the engine, and the media driver are each closed on a daemon thread and waited for at most 15 s. Before T-0066, closing an engine whose agents had died with the driver waited for ever in `FramerContext.startClose`, and a run that had ended never exited (found by T-0058 after an 18-hour hang). A close that does not finish is abandoned with an ERROR naming the part; the working directory is still removed. Artio's own agent threads of an abandoned engine (`Framer`, `[Indexer,Indexer,GapFiller]`, `[Error Printer,DuplicateEngineChecker]`) are not daemon threads and outlive the close. The command line ends with `System.exit`, so a command still exits; a long-running `serve` keeps them until it stops. They are not interrupted by name, since in one JVM another engine's threads have the same names. The market project's note on its own process after a sleep is M-10 of [F-010's market-requests.md](../010-scenario-bundles/market-requests.md).

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|--------------|
| AC-01 | A fresh `ArtioMarketConnector` starts in state `NEW`. | Unit |
| AC-02 | Calling `connect()` transitions to `CONNECTING`; on successful logon of all constituent sessions, transitions to `READY` and emits a `SessionStateEvent(READY)`. | Unit |
| AC-03 | Calling `submit(Order)` when the connector is `READY` succeeds and returns a non-null `ClOrdId`. | Unit |
| AC-04 | Calling `submit(Order)` when the connector is `NEW`, `CONNECTING`, `DEGRADED`, `STOPPING`, `STOPPED`, or `FAILED` throws `ConnectorNotReadyException`. | Unit |
| AC-05 | An inbound `ExecutionReport` from the market is delivered to the agent's mailbox as an `ExecutionReportEvent` with the correct `ClOrdId`. | Unit (mocked Artio inbound handler) |
| AC-06 | An inbound `MarketDataIncrementalRefresh` is delivered as a `MarketDataEvent` carrying the affected instrument. | Unit (`ArtioInboundSessionHandlerMarketDataTest`) |
| AC-07 | A session-level disconnect signal transitions the connector to `DEGRADED` and emits a `SessionStateEvent(DEGRADED)`. | Unit |
| AC-08 | Re-logon after a `DEGRADED` transition restores `READY` and emits a `SessionStateEvent(READY)`. | Unit |
| AC-09 | `disconnect()` triggers `STOPPING`, awaits logout acks, and transitions to `STOPPED`. | Unit |
| AC-10 | In split mode, the connector owns exactly two `Session` references (one for OE, one for MD). | Unit |
| AC-11 | An inbound `MarketDataSnapshotFullRefresh` is delivered as a `MarketDataEvent` carrying every bid and ask level, including empty sides and multi-level depth. | Unit (`InboundMarketDataDecoderTest`) |
| AC-12 | Incremental add / change / delete entries and trade prints update the per-instrument book, and each resulting event carries the full post-update book. | Unit (`InboundMarketDataDecoderTest`) |
| AC-13 | A malformed market-data message is dropped, leaves the book unchanged, and does not stop later messages from decoding. | Unit |

| AC-14 | `replace(ReplaceRequest)` when `READY` sends one `OrderCancelReplaceRequest` on the OE session and returns a new `ClOrdId`; in any other state, or under back-pressure, it throws `ConnectorNotReadyException`. | Unit (`ArtioCancelReplaceFlowTest`) |
| AC-15 | A 35=G is encoded with `ClOrdID`, `OrigClOrdID`, symbol, side, `OrdType`, the restated `OrderQty`, and `Price` (omitted for market orders). | Unit (`ArtioSessionSenderEncodingTest`) |
| AC-16 | Cancel and replace confirmations, including pending states, are delivered as `ExecutionReportEvent`s with the request's `ClOrdId` and the original order's `origClOrdId`, as carried on the wire. | Unit (`ArtioCancelReplaceFlowTest`) |
| AC-17 | An inbound `OrderCancelReject` is delivered as an `OrderCancelRejectEvent` identifying the request, the targeted order, and whether a cancel or a replace was rejected. | Unit (`ArtioCancelReplaceFlowTest`) |

| AC-18 | Every session call (`trySend`, `isActive`, `isConnected`, `startLogout`, `requestDisconnect`) is made holding the lock of the session's library, and no class outside the lock's two owners calls `trySend` or `FixLibrary.poll`. | Unit (`ArtioSessionSenderLockingTest`) |
| AC-19 | A transport exception during any outbound call reaches the caller as `ConnectorNotReadyException` with the original as cause. | Unit (`ArtioMarketConnectorTest`) |
| AC-20 | Two threads submitting concurrently through separate connectors, against the running poll thread, complete without any failure other than back-pressure. | Integration (`ConcurrentSendStressTest`) |
| AC-21 | A live order-entry session dropped by the market is re-established by the connector within its reconnect policy, and carries orders again. | Integration (`ReconnectSmokeTest`) |
| AC-22 | A reconnect task left over from an earlier, already-recovered drop does not count as an attempt in a later one. | Unit (`ReconnectorTest`) |
| AC-23 | After the market-data session is re-established, every active subscription is re-sent under a new `MDReqID`, and the connector reports `READY` only once market data has arrived for every re-subscribed instrument; none is re-sent when only the order-entry session dropped; in shared mode they are re-sent once. | Unit (`ArtioMarketConnectorResubscribeTest`) |
| AC-24 | A restored subscription that cannot be sent at all leaves the connector `DEGRADED` and drops the market-data session so reconnect retries; one that is never confirmed is reported to the agent as failed, after which the connector reports `READY`. | Unit (`ArtioMarketConnectorResubscribeTest`) |

| AC-25 | A first-time subscription with no market data is re-sent under a new `MDReqID` after the confirmation timeout, and never once confirmed; a multi-instrument subscription goes out as one request per instrument by default or as one request for all in `COMBINED` mode; in both modes each instrument is confirmed separately, only the silent ones are asked for again, a reject fails the whole, and a restore after a reconnect uses the same mode. | Unit (`ArtioMarketConnectorResubscribeTest`) |
| AC-26 | A subscription the market rejects, or that is still unconfirmed after the allowed requests, produces a `MarketDataSubscriptionFailedEvent` and is not sent or restored again. | Unit (`ArtioMarketConnectorResubscribeTest`) |
| AC-27 | A subscription sent straight after logon is served by the market on the first request, with nothing sent again, even with the market's market-data library slowed to one poll every 3 s. (Before the market's release 1.0.4 this request was lost, and AC-27 checked that a re-send recovered it.) | Integration (`FirstSubscribeSmokeTest`) |
| AC-28 | A runtime that is started and closed leaves no working directory, and its Aeron directory, engine logs, and the engine's and every library's monitoring files were inside it; a start that fails part-way leaves none either and no poll thread; an engine log directory the caller supplied is still there with its contents after close. However a run ends, the simulator's directories in the temporary folder are as they were before it. | Unit (`ArtioConnectorBootstrapLifecycleTest`), Integration (`ScenarioRunSmokeTest`) |
| AC-29 | For each of `LeavesQty`, `CumQty`, `LastQty`, and `LastPx`: a whole value and the same value written with trailing zeros are delivered as that number; a value with a non-zero fractional part, a value that is not a number, or a missing `LeavesQty` or `CumQty` drops the report, counts one decode failure, and leaves the handler reading later reports normally. A report mixing whole numbers written different ways is read correctly, and one fractional field among whole ones drops the whole report. | Unit (`ArtioInboundSessionHandlerExecutionReportTest`) |
| AC-30 | Each session's Logon carries the configured `HeartBtInt`, 30 by default; an interval outside 1 to 3600 seconds is refused. | Unit (`ArtioConnectorBootstrapLogonTest`) |
| AC-31 | `disconnect()` sends a `Logout` on each logged-on session and drops no connection; a session that is not logged on is closed without one; a session still connected when the logout timeout passes is dropped, and one whose `Logout` was answered is left alone. Against the market, both sessions of a disconnected connector close on the market's answer, well inside the timeout, and the market has no session of the agent's left. | Unit (`ArtioMarketConnectorTest`, `ArtioSessionSenderLockingTest`), Integration (`TopologyAEmbeddedMarketSmokeTest`) |
| AC-32 | A runtime whose media driver is lost under it reports so to its listeners, once, and to one added afterwards at once; it then closes within a bound, its poll thread stopped and its working directory removed. A run told its link was lost stops and fails with the reason, and writes its report. | Unit (`ArtioConnectorBootstrapLifecycleTest`, `ScenarioRunnerTest`) |
| AC-33 | A connector that cannot be made leaves no session at the market, with the bootstrap still open: when the market-data logon fails after order entry logged on, and when making the connector fails after both logons, each session that had logged on is logged out before the factory method throws, and the exception names the logon that failed; the same agent's connector can then be made on the same bootstrap. In shared mode a session that logged on is logged out the same way, and a logon that fails leaves no connection open. | Integration (`FailedLogonCleanupTest`) |
| AC-34 | The runtime runs the configured number of libraries, four by default, each polled by a thread of its own, and close stops every one; a number outside 1 to 64 is refused. Connectors are given the libraries in turn, and agents whose sessions belong to different libraries trade with each other. | Unit (`ArtioConnectorBootstrapLifecycleTest`), Integration (`TopologyAEmbeddedMarketSmokeTest`) |

## Configuration

The names in the first column are labels, not keys anyone can write: nothing reads a property of that name. Each row says what does set the value. Where it says "no file binding" the value is a default of `BootstrapConfig`, `ReconnectPolicy`, or `SubscriptionConfirmPolicy` that only code constructing the bootstrap can change, as in [architecture.md, section 8.5](../../system/architecture.md#85-settings-that-are-not-in-any-file); `ArtioMarketLink`, which the `run` command uses, takes the defaults except where a row names a deployment key.

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `simulator.connector.sessions.mode` | `split` / `shared` | `split` | Session topology per ADR-003. Chosen by which connector the bootstrap is asked for, and from a deployment file's `sessions.mode` ([F-009](../009-deployment-configuration/requirements.md)). |
| `simulator.connector.logon.timeout` | duration | `10s` | Time to wait for each logon to complete (R-05). `BootstrapConfig.logonTimeoutNanos`; no file binding. |
| `simulator.connector.logout.timeout` | duration | `5s` | Time to wait for the market's answer to a `Logout` before the connection is closed (R-09). `BootstrapConfig.logoutTimeoutNanos`; no file binding. |
| `simulator.connector.heartbeat-interval` | whole seconds, 1 to 3600 | `30s` | The `HeartBtInt` (108) each session proposes at logon (R-06). `BootstrapConfig.heartbeatIntervalSeconds`, and a deployment file's `sessions.heartbeat_interval`. |
| `simulator.connector.reconnect.enabled` | bool | `true` | Whether to auto-reconnect on unexpected disconnect. A `null` `BootstrapConfig.reconnectPolicy` disables it; no file binding. |
| `simulator.connector.reconnect.initial-backoff` | duration | `1s` | First backoff between reconnect attempts. `ReconnectPolicy`; no file binding. |
| `simulator.connector.reconnect.max-backoff` | duration | `30s` | Cap on exponential backoff. `ReconnectPolicy`; no file binding. |
| `simulator.connector.reconnect.max-attempts` | int ≥ 0 | `0` | `0` means unlimited; any positive value sets a hard cap before `FAILED`. `ReconnectPolicy`; no file binding. |
| `simulator.connector.subscription.confirm-timeout` | duration | `2s` | How long to wait for market data after a subscription request before sending it again. `SubscriptionConfirmPolicy`; no file binding. |
| `simulator.connector.subscription.max-requests` | int ≥ 1 | `3` | Requests per subscription, the first included, before it is reported as failed. `SubscriptionConfirmPolicy`; no file binding. |
| `simulator.connector.libraries` | int, 1 to 64 | `4` | How many Artio libraries the runtime runs, each with its own lock and poll thread (R-13). `BootstrapConfig.libraries`; no file binding. |
| `simulator.connector.subscription.request-mode` | `per-instrument` / `combined` | `per-instrument` | Whether a subscription to several instruments is one request each or one for all. Set through `BootstrapConfig.withSubscriptionRequestMode`, by the `run` command's `--md-requests`, and by a deployment file's `market.market_data_requests`. |

## Edge Cases

- **An order sent in the moments after an order-entry logon can be lost** (found in T-0075, 2026-10-22). The market's `standalone-venue.md` ("After a logon") says its order-entry engine hands a session to its library just after the Logon reply, and a message arriving in between is lost without a reject; it advises treating the first order as unconfirmed. The connector reports `READY` when its own side of the logon completes, so an order sent at once can fall in that window. In `ReconnectSmokeTest` (T-0071's first `verify`) the client logged on again at 22:28:57.448, the probe agent sent its order at once, and the market's library took the session at 57.470 and logged it on at 57.506; the order was never answered. Real runs meet the window after a reconnect, and at the start of a run, when the last agents to connect log on just before every agent is started. A lost order is held by its agent as working: a maker clears it at its next requote, whose replace the market answers unknown order (`CxlRejReason=1`, so the agent drops it as gone, F-002); an agent that sends an order and leaves it keeps it as working until the run ends. Not handled yet: the connector holding order entry until the market has answered something is T-0076. The test sends the order again after 3 s unanswered, as the market advises. Not the cause of [M-15](../010-scenario-bundles/market-requests.md#m-15--unknown-order-for-an-order-placed-seconds-earlier): the runs that showed it had no reconnects.
- **`submit()` from inside an inbound handler** — agent handler runs on the kernel's drain thread; `submit` is callable from there. The connector must be safe for outbound calls from the agent's drain thread while Artio's poll thread is dispatching inbound messages. Artio itself is single-threaded per library, so the connector serialises every library and session call on one lock (see R-13).
- **Connector loses a session mid-`submit`** — the submit is attempted; if Artio reports the session as not currently `LOGGED_ON`, the connector throws `ConnectorNotReadyException` and the agent sees the failure. The order is not buffered for later send.
- **Inbound message for a session that has dropped** — late-arriving messages on a disconnected session are dropped with a logged warning. Artio's session-store mechanism handles sequence-number recovery on reconnect.
- **Heartbeat-watchdog timeout while connector is `READY`** — Artio detects the missed heartbeat and disconnects the session. The connector receives the session-down callback and transitions to `DEGRADED`. Reconnect logic (if enabled) kicks in.
- **Incremental received before any snapshot** — the delta is applied to an empty book; the next 35=W corrects it.
- **Market-data session reconnects** — book state belongs to the Artio session, so a re-established session starts from empty books and is repopulated by the market's initial snapshot.
- **Order fills while a cancel is in flight** — the market rejects the cancel and the agent receives an `OrderCancelRejectEvent`.
- **`disconnect()` called twice** — second call is a no-op once the connector is `STOPPING` or `STOPPED`.
- **`connect()` called twice in a row** — second call returns immediately (idempotent) if the connector is already `CONNECTING` or `READY`.

## Out of Scope (v1)

- **Running `shared` session mode against a market** — `shared` is implemented (`ArtioConnectorBootstrap.createSharedConnector`, one session carrying order entry and market data) and unit-tested (`ArtioMarketConnectorSharedModeTest`), and a deployment file can ask for it. No test has run it against a market: the fixture market serves order entry and market data on separate ports.
- **Unsubscribing** — `subscribe` can be called at any time, but there is no unsubscribe. The FIX encoding for `SubscriptionRequestType=2` exists in `ArtioSessionSender`; nothing in `MarketConnector` calls it.
- **Multi-leg / multi-instrument single-order semantics** — orders are single-instrument single-side `NewOrderSingle` only.
- **Drop-copy session (Port C)** — out of scope per ADR-003 v1.
- **TLS** — the v1 connector connects over plain TCP. TLS configuration on the Artio initiator side is deferred.

## Dependencies

| Feature | Relationship |
|---------|--------------|
| [F-001 — DES kernel](../001-des-kernel/requirements.md) | The connector uses the kernel's simulated time for timestamping outbound orders. |
| [F-002 — Agent kernel](../002-agent-kernel/requirements.md) | The connector enqueues inbound events into the agent's mailbox via `AgentKernel.enqueue`. |

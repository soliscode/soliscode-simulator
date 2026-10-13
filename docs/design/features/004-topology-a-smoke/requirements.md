# Feature 004 — Topology A embedded-market smoke: Requirements

> See [design.md](design.md) for the design decisions and approach.

---

## Purpose

The Topology A smoke is the first end-to-end integration test where the simulator JVM embeds the sibling market application via Spring, the simulator's Artio FIX initiator opens a real FIX 4.4 session over loopback TCP to the market's QuickFIX/J order-entry acceptor, a `NoiseAgent` submits a `NewOrderSingle`, and the matching engine returns an `ExecutionReport` that is delivered to the agent's per-agent mailbox via the kernel.

This test exists to validate the connector path that F-003 (T-0015 / T-0016 / T-0017) built. Until this smoke lands, every line of the connector is exercised only by unit tests with stub `SessionSender` implementations and a mocked Artio runtime; the real FIX wire format, the actual logon handshake, the matching engine on the other side, and the inbound dispatch path have never been wired together.

## Rules

### R-01 — Simulator JVM embeds the market application

The smoke test runs the entire market application inside the same JVM as the simulator's agent kernel + Artio runtime. The market is launched via Spring Boot's `SpringApplicationBuilder` with `@ActiveProfiles("topology-a")` and a test-supplied YAML configuration. There is no second OS process; the simulator does not shell out and the test does not depend on a pre-running market.

### R-02 — Loopback TCP carries FIX 4.4

Even though the market and simulator share a JVM, agent-to-market traffic is real FIX 4.4 tag=value over loopback TCP — the simulator's Artio initiator opens a socket to the market's order-entry acceptor on `127.0.0.1`. No in-process bypass. The acceptor is QuickFIX/J on the market side and an Artio initiator on the simulator side; the wire is a normal FIX session.

### R-03 — Aeron MediaDrivers do not collide

The market application's Artio runtime (used for market-data FIX) and the simulator's `ArtioConnectorBootstrap` each launch their own embedded `MediaDriver` on distinct Aeron directories. The two Aeron domains do not share IPC channels and do not interfere with each other. The two Artio engines communicate only via TCP-FIX on the wire.

### R-04 — Port allocation is per-test

TCP ports for the market's order-entry acceptor, market-data acceptor, and drop-copy acceptor are allocated at test time using `new ServerSocket(0).getLocalPort()` to pick a free port, immediately closed, and passed as Spring properties to the market application before its context starts. The test does not bind any fixed port.

### R-05 — Session credentials are in the test fixture

The simulator agents log in with `SenderCompID` values derived from the agent IDs: `SIM_AGENT1.OE` and `SIM_AGENT1.MD` in split mode, and the same for `SIM_AGENT2` and `SIM_AGENT3`. Those CompIDs are declared in the test fixture YAML, `simulator-integration-test/src/test/resources/application-topology-a.yml`, under `market.firms[].sessions[]` (for `.OE`, each agent in a firm of its own) and `market.sessions.list[]` (for `.MD`, session-type `MARKET_DATA`). The fixture lists two instruments, `AAPL` and `MSFT`, with the same trading rules and a tick size of 1; most smokes trade only `AAPL`. The market's `PasswordAuthenticator` does not require a password when no hash is registered, so the smoke uses anonymous logon — sufficient for an integration smoke.

### R-06 — Async logon polling

`ArtioConnectorBootstrap.initiate(...)` no longer throws on a synchronously-null `reply.resultIfPresent()`. Instead the bootstrap drives the `Reply<Session>` to completion via its background polling thread, with a configurable timeout. On timeout or `Reply.State.ERRORED`, the bootstrap surfaces failure to the per-agent `ArtioMarketConnector` via `onFailure(...)`, which transitions the connector to `FAILED` and enqueues a `SessionStateEvent(FAILED)` into the agent's mailbox.

### R-07 — FixLibrary polling thread

The bootstrap owns a single per-JVM polling thread that drives `fixLibrary.poll(fragmentLimit)` in a hot loop until the bootstrap is closed. The thread is started lazily on first `ensureStarted()` and joined cleanly during `close()`. No agent code, no test code, and no scheduler thread polls the FixLibrary directly.

Shutdown is ordered so that no `poll` can run on a closed library. `close()` raises a flag and wakes the thread from its idle park; the loop leaves between two polls and the thread terminates; only then does `close()` close the `FixLibrary`, followed by the `FixEngine` and the `MediaDriver`. The thread is never interrupted, because an interrupt landing inside `poll` would surface as a poll failure. If the thread has not terminated within the join timeout (2 s), `close()` logs that at WARN as its own condition, closes the engine and driver, and leaves the library to the poll thread, which closes it as its last act and never polls again. `close()` is idempotent, is safe on a bootstrap that was never started, and cannot interleave with a start in progress; a closed bootstrap refuses to start.

### R-08 — Inbound dispatch decodes ExecutionReport

The bootstrap installs an Artio `SessionHandler` on every session it initiates. The handler decodes inbound `ExecutionReport` (35=8) messages via the generated Artio FIX 4.4 codec into an `ExecutionReportEvent` and routes the event to the correct `ArtioMarketConnector` via a per-bootstrap registry keyed on `session.id()` (the long ID Artio assigns). The connector then enqueues the event into the agent's mailbox via `MailboxSink.enqueue`, exactly as the unit-test path already simulates.

Inbound messages for unknown session IDs are dropped with a logged warning (defensive — should not happen during normal operation). Other inbound messages on the OE session are ignored for v1. Market data arriving on the MD session is decoded per R-11.

### R-09 — NoiseAgent submits orders

The walking-skeleton `NoiseAgent` is extended so its `onWakeup` handler builds an `Order` (random `Side`, configurable `OrderType`, fixed `quantity`, fixed `limitPriceTicks` for limit orders) and calls `MarketConnector.submit(order)`. The agent's `onExecutionReport` handler increments a per-agent fill counter exposed via a `receivedReports()` accessor. The smoke asserts on this counter.

### R-10 — Bounded test runtime + deterministic teardown

The smoke runs for a wall-clock window bounded by `Awaitility`, polling the agent's fill counter at a 100 ms cadence with a 10 s ceiling. On test exit (success, failure, or timeout), teardown executes strictly in this order:

1. Request stop of every registered agent (`AgentKernel.requestStop`).
2. Disconnect the connector (`MarketConnector.disconnect()` — graceful FIX Logout).
3. Close the Spring application context for the market.
4. Close the `ArtioConnectorBootstrap` (which closes the FixLibrary, FixEngine, MediaDriver in that order).

A failure in any teardown step is logged but does not mask the original test outcome.

### R-11 — Subscribed agents receive decoded market data

Both smoke agents subscribe to `AAPL` market data from `onStart` on their MD session: one in full-refresh mode (35=W), one in incremental mode (35=X, `MDUpdateType=1`). The fixture enables the market's incremental feed (`market.market-data.incremental.enabled: true`) so the second subscription is accepted. The orders the agents rest and match move the book, and the handler decodes the resulting messages into `MarketDataEvent`s per F-003 R-11. The smoke asserts that each agent receives at least one event for `AAPL` and that every level and trade it reports is at the single price the agents quote.

### R-12 — Cancel and cancel-replace round-trip

Four smokes drive a single scripted agent over the live OE session with no other order flow. The first rests a LIMIT buy below any offer, cancels it once the market acknowledges it, and asserts a `CANCELED` report that names both the cancel request and the original order with nothing left working. The second rests the same order, replaces its quantity, and asserts a `REPLACED` report naming the replacement and the original and carrying the restated quantity. The third and fourth cancel and replace an order the market has never seen, and assert the agent receives an `OrderCancelRejectEvent` whose request kind (cancel or replace) and reject reason (unknown order) are the ones the market sent.

### R-13 — Reconnect round-trip

A smoke has the market log out and disconnect an agent's live order-entry session mid-run, without stopping the agent. The connector must report `DEGRADED` to the agent, refuse a submit made in that window with `ConnectorNotReadyException`, re-establish the session by itself no sooner than its policy's initial backoff, return to `READY`, and then carry an order that the market acknowledges. The other agent's connector must stay `READY` throughout.

A second smoke has the market drop an agent's market-data session after the agent has subscribed. The connector must reconnect and restore the subscription by itself, reporting `READY` only once market data is arriving again: a book change made after that must reach the agent, which never subscribes a second time. The drop comes from the market, as in the order-entry smoke.

### R-14 — Self-match round-trip, and no undecodable messages

A smoke has one agent rest a LIMIT buy and then submit a LIMIT sell at the same price and size, with both orders on one account registered with the market. The market's self-match prevention (`CANCEL_BOTH`, keyed on account) must cancel both. The smoke asserts the agent receives a `CANCELED` report for each order with the right id, instrument, and side and with nothing left working, and that neither order is reported as traded.

Every Topology A smoke ends by asserting `ArtioConnectorBootstrap.inboundDecodeFailures()` is zero: nothing the market sent during the test was dropped because the simulator could not decode it.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|--------------|
| AC-01 | A test class `TopologyAEmbeddedMarketSmokeTest` exists in `simulator-integration-test`. | Source presence |
| AC-02 | The test starts the embedded market app via `SpringApplicationBuilder` with the `topology-a` profile and the test fixture YAML. | Test passes |
| AC-03 | The test allocates a free port for each of order-entry, market-data, and drop-copy, and wires those ports to the market via Spring properties. | Test passes |
| AC-04 | The test boots an `ArtioConnectorBootstrap` and creates a split-mode `MarketConnector` for one `NoiseAgent`. | Test passes |
| AC-05 | The connector achieves `READY` state within the logon timeout. | Test passes |
| AC-06 | The `NoiseAgent` submits at least one `NewOrderSingle` over the live FIX session. | Test passes (asserted on the agent's submitted-counter) |
| AC-07 | The market matching engine produces at least one `ExecutionReport` (`ExecType.NEW` is sufficient) which arrives at the agent's mailbox and is dispatched to `onExecutionReport`. | Test passes (asserted on the agent's received-reports counter via `Awaitility`) |
| AC-08 | Teardown runs in the order specified by R-10 without hanging. | Test passes |
| AC-09 | `mvn -pl simulator-integration-test -am verify` succeeds. | Build passes |
| AC-10 | Full `mvn clean install` succeeds across the reactor with zero Checkstyle / ErrorProne / NullAway regressions on previously-opted-in modules. | Build passes |
| AC-11 | An agent subscribed in full-refresh mode and an agent subscribed in incremental mode each receive at least one `MarketDataEvent` for `AAPL` from the embedded market. | Test passes (`subscribedAgentsReceiveDecodedMarketData`) |

| AC-12 | A resting LIMIT order is cancelled over the live FIX session and the agent receives the `CANCELED` confirmation correlated to the original order. | Test passes (`restingOrderIsCancelled`) |
| AC-13 | A resting LIMIT order's quantity is replaced over the live FIX session and the agent receives the `REPLACED` confirmation with the new quantity. | Test passes (`restingOrderQuantityIsReplaced`) |
| AC-14 | A cancel for an unknown order is rejected by the market and the agent receives the reject. | Test passes (`cancelOfUnknownOrderIsRejected`) |
| AC-15 | A replace for an unknown order is rejected by the market and the agent receives it as a rejected replace. | Test passes (`replaceOfUnknownOrderIsRejectedAsAReplace`) |

| AC-16 | After the market drops a live OE session, the connector goes `DEGRADED`, refuses submits, reconnects under its `ReconnectPolicy`, returns to `READY`, and the agent's next order is acknowledged. | Test passes (`ReconnectSmokeTest`) |

| AC-17 | An agent that crosses its own resting order, both on one account, receives a `CANCELED` report for each order and no trade. | Test passes (`selfMatchIsCancelledOnBothSides`) |
| AC-18 | No inbound message fails to decode during any smoke. | Test passes (asserted in teardown) |

| AC-19 | After an agent's market-data session drops and is re-established, a later book change reaches the agent through the subscription it made before the drop. | Test passes (`marketDataSubscriptionIsRestoredAfterMarketDataSessionDrops`) |

| AC-20 | An agent that subscribes before the market has acquired its market-data session still receives market data. | Test passes (`FirstSubscribeSmokeTest`) |

## Configuration

| Parameter | Default | Description |
|-----------|---------|-------------|
| `simulator.connector.logon.timeout` | `10s` | Time the bootstrap waits for `Reply<Session>` to complete before surfacing connector `FAILED`. Honors F-003 R-05. |
| `simulator.connector.poll.fragment-limit` | `10` | `fragmentLimit` argument to `fixLibrary.poll(...)` in the polling thread. |
| `simulator.connector.poll.idle-park-ns` | `1_000_000` (1 ms) | When `poll()` returned zero fragments, park the polling thread for this duration before the next call (BackoffIdleStrategy approximation for v1). |

## Edge Cases

- **Market fails to start**: `SpringApplicationBuilder.run(...)` throws on context-startup failure; the test surfaces this directly as a test failure (no special handling).
- **Port-allocation race**: another process binds the port between the test's `ServerSocket(0)` allocation and the market's bind. Unlikely on a single machine; the test is not retry-resilient to this and treats it as an environment failure.
- **Logon timeout**: the connector transitions to `FAILED` and the test fails on the `Awaitility.until(...)` assertion about the connector reaching `READY`.
- **No fill returned**: if the matching engine accepts the order but emits an `ExecType.NEW` `ExecutionReport` (no immediate fill against an empty book), the test still passes — `≥1 ExecutionReport` is the criterion, not `≥1 fill`. Distinguishing the two is a later test.
- **Aeron directory collision**: the bootstrap puts its Aeron directory inside its own working directory, `Files.createTempDirectory("simulator-artio-")`, so each test invocation has a unique one, removed when the bootstrap closes (F-003 R-15). The market's Aeron config in the fixture YAML uses its own default.
- **Teardown order inversion**: closing the bootstrap before the market closes its acceptor can hang Artio's library polling. Documented in R-10; the test enforces the order via try/finally chains.

## Out of Scope (v1 smoke)

- **Drop-copy session (35=8 to DC client)**: out of scope. The fixture configures a DC port purely so the market-app boots cleanly.
- **More than three agents**: the fixture market is configured with three agents, each in its own firm with its own pair of sessions, and the smokes use one, two, or all three. Runs with larger populations, and load tests, come later in the sizing story.
- **Accelerated time**: the smoke uses wall-clock time. Heartbeats are real-time. Accelerated-mode integration is a separate, larger story.
- **TLS**: out of scope (per F-003).
- **Topology B / C smokes**: separate stories (multi-process / multi-machine).

## Dependencies

| Feature | Relationship |
|---------|--------------|
| [F-001 — DES kernel](../001-des-kernel/requirements.md) | The smoke uses `DefaultScheduler` + `AgentKernel` to drive the agent. |
| [F-002 — Agent kernel](../002-agent-kernel/requirements.md) | Inbound `ExecutionReportEvent` enqueue uses the per-agent mailbox API. |
| [F-003 — MarketConnector](../003-market-connector/requirements.md) | The smoke is the integration test the F-003 design.md called out as the deferred load-bearing verification. |

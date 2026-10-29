# Feature 004 — Topology A embedded-market smoke: Design

## Summary

A single JUnit + Spring Boot + Awaitility smoke test in `simulator-integration-test` that drives the first real end-to-end FIX 4.4 round-trip between the simulator's Artio initiator and the market application's QuickFIX/J acceptor — both running inside the test JVM. The test exists to close the structural gap that F-003 (T-0015 / T-0016 / T-0017) explicitly deferred: until now, the connector code has been exercised only against `StubSessionSender`. This is where the real Artio runtime, the real wire format, the real session-layer authentication, and the real matching engine first meet.

To make the smoke pass, three structural pieces land here that F-003 left unfilled:

1. **`ArtioConnectorBootstrap` polling thread** — Artio's `FixLibrary` makes no progress unless something calls `poll(fragmentLimit)`. Today nothing does.
2. **Async logon polling** — `initiate(...)` throws if `reply.resultIfPresent()` returns null synchronously. It always does on a real Aeron+TCP path.
3. **Inbound Artio `SessionHandler`** — `ArtioMarketConnector.onExecutionReport(...)` is reachable from unit tests but no Artio code path invokes it today.

The fourth piece is the smoke test itself, plus the market-app integration plumbing (Maven dep, Spring profile, fixture YAML, port allocation).

## Scope

**In scope:**
- F-004 documentation (`requirements.md`, this file)
- `simulator-connector` polling thread + async logon + inbound `SessionHandler` with `ExecutionReport` decoder + inbound routing registry
- `simulator-agents-core` — `NoiseAgent` extended to actually submit orders via its `MarketConnector`
- `simulator-integration-test` — Maven dependency on `market-app`; topology-a YAML fixture; `TopologyAEmbeddedMarketSmokeTest`
- Free-port allocator helper for the test
- Lifecycle / teardown ordering
- Market-data subscription and inbound decoding assertion (added in T-0020, see "Market-data smoke")
- Cancel / cancel-replace / cancel-reject smokes (added in T-0021, see "Cancel and replace smokes")
- Reconnect smoke (added in T-0022, see "Reconnect smoke")
- Self-match smoke and the decode-failure assertion (added in T-0023, see "Self-match smoke")

**Out of scope:**
- Multi-agent smoke
- Accelerated time
- TLS
- Drop-copy session decoding

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| Do simulator and market share an Aeron MediaDriver? | No — each runs its own embedded MediaDriver with separate Aeron directories. | They communicate only over TCP-FIX on the wire. Sharing the MediaDriver would couple their internal threading without buying anything; the wire format is FIX regardless. The two Aeron domains are internal-only to each side's Artio engine ↔ library comms. |
| Polling thread or test-driven `pollOnce()`? | Background polling thread, started lazily on `ensureStarted()`. | Production code is single-process; the polling thread is what production will use too. Exposing a `pollOnce()` for tests creates two code paths to keep in sync. The smoke uses `Awaitility` against side effects (state, fill counter) — no need to drive polling explicitly. |
| Where does inbound routing live? | A per-bootstrap `Map<Long, ArtioMarketConnector>` keyed on `session.id()`, populated when `initiate(...)` returns. | Artio's `SessionHandler` receives a `Session` reference on every callback; mapping by `session.id()` (a stable long set at logon) is O(1) and avoids holding the connector reference in a side-channel. The bootstrap is the natural owner because it owns the FixLibrary; the connector itself stays Artio-clean (`SessionSender` is the only Artio touchpoint per F-003). |
| One SessionHandler or one per session? | One bootstrap-level handler that demultiplexes by `session.id()`. | The Artio API gives the handler a `Session` argument on every callback. Allocating per-session handlers would add fan-out without saving any lookup work. |
| Does the smoke use the FIX 4.4 generated decoder for ExecutionReport? | Yes — the same exec-maven-plugin generation that F-003 wired in T-0017 also produced `ExecutionReportDecoder`. | Already on the classpath, already covered by the codec-generation pipeline. No need for hand-rolled OTF parsing. |
| Sync wait for logon or pure event-driven? | Sync wait with a deadline. `initiate()` polls the `Reply` (with `Thread.yield()`) until `Reply.isExecuting() == false` or the deadline elapses; on success returns the `Session`; on failure throws an `ArtioInitiationException`. The polling thread runs concurrently and makes the FixLibrary tick. | The agent kernel does not start submitting until the connector is `READY`. Blocking the caller of `createSplitConnector(...)` keeps the API synchronous to the agent's controller, which is the natural shape: "wire up an agent and tell me when its connector is ready". An event-driven variant is possible but adds state-machine complexity that the smoke does not need. |
| How does the test give the market a different port each run? | `DynamicPropertyRegistry` is not used (the test doesn't extend a Spring base class); instead, the test allocates ports first, then constructs a `Map<String, Object>` of property overrides and passes them via `SpringApplicationBuilder.properties(...)`. | Avoids depending on `@SpringBootTest` / `@DynamicPropertySource` machinery — the test stands alone. Property names match the market's `application-topology-a.yml` schema (`market.order-entry.port`, `market.market-data.port`, `market.drop-copy.port`). |
| Topology A profile or topology-a profile? | `topology-a` — the market's profile name uses a hyphen and that matches the `spring.profiles.group.topology-a` declaration in `application.yml`. | One source of truth: whatever the market declares is what the simulator activates. |
| Bcrypt password or anonymous logon? | Anonymous logon. The market's `PasswordAuthenticator.authenticate(senderCompId, plaintextPassword)` returns `true` when no hash is registered for that `SenderCompID`. The fixture YAML does not register any. | Bcrypt round-trip is unnecessary noise for a connectivity smoke; the password layer is exercised separately in market-side tests. |
| What instrument does the NoiseAgent trade? | `AAPL` (instrument id 1, tick size 1 in the fixture; 0.01 since T-0086, when prices on the wire became decimals). The fixture also lists `MSFT` (id 2), with the same rules, for the two-instrument smokes. | The agent's `Order.limitPriceTicks` is a wire-level integer, and with a tick size of 1 a price in ticks is the price on the wire. The first version of the fixture copied the market's tick size of 10000 and priced orders at `5_000_000`. |
| Test runs how long? | `Awaitility.atMost(10, SECONDS).pollInterval(100, MILLISECONDS)` between events; total wall-clock budget per test method ~30 s including market boot. | Market boot is the long pole. A 10 s logon ceiling plus a 10 s "first ER" ceiling plus 10 s teardown matches the market's own `TopologyASystemTest` cadence. |
| Where do test fixtures live? | `simulator-integration-test/src/test/resources/application-topology-a.yml`. | At the root of the test classpath under the profile's own name, so Spring loads it on top of the market's bundled `application.yml` when the `topology-a` profile is active. The first plan was a file `topology-a/market-config.yml` named through `spring.config.location`, which replaces the market's configuration instead of adding to it. |

## Implementation Approach

### Module changes

```
simulator-connector/
└── src/main/java/com/soliscode/simulator/connector/
    ├── ArtioConnectorBootstrap.java                 (extend: polling thread, async initiate, inbound handler)
    ├── ArtioInboundSessionHandler.java              (NEW — implements uk.co.real_logic.artio.library.SessionHandler)
    └── ArtioInitiationException.java                (NEW — initiator-side failure)

simulator-agents-core/
└── src/main/java/com/soliscode/simulator/agents/core/
    └── NoiseAgent.java                              (extend: takes MarketConnector; submits on wakeup)

simulator-integration-test/
├── pom.xml                                          (add market-app + Awaitility deps)
├── src/test/java/com/soliscode/simulator/integration/test/topologya/
│   ├── TopologyAEmbeddedMarketSmokeTest.java        (NEW)
│   └── FreePort.java                                (NEW — free-port allocator helper)
└── src/test/resources/
    └── application-topology-a.yml                   (NEW — minimal market fixture)
```

### Bootstrap polling thread + inbound dispatch

```java
public final class ArtioConnectorBootstrap implements AutoCloseable {

    private final AtomicReference<Thread> pollThread = new AtomicReference<>();
    private final Map<Long, ArtioMarketConnector> sessionRoutes = new ConcurrentHashMap<>();
    private final AtomicBoolean shutdownRequested = new AtomicBoolean();

    private void ensureStarted() {
        if (started.compareAndSet(false, true)) {
            // ...launch MediaDriver, FixEngine
            final LibraryConfiguration libCfg = new LibraryConfiguration()
                    .libraryAeronChannels(List.of("aeron:ipc"))
                    .sessionAcquireHandler((session, info) ->
                            new ArtioInboundSessionHandler(session, this::routeFor));
            fixLibrary = FixLibrary.connect(libCfg);

            // Polling thread — drives library.poll until close.
            final Thread t = new Thread(this::pollLoop, "simulator-artio-poll");
            t.setDaemon(true);
            pollThread.set(t);
            t.start();
        }
    }

    private void pollLoop() {
        while (!shutdownRequested.get()) {
            final int fragments = fixLibrary.poll(config.pollFragmentLimit);
            if (fragments == 0) {
                LockSupport.parkNanos(config.idleParkNanos);
            }
        }
    }
}
```

Inbound message dispatch routes via `session.id()`:

```java
final class ArtioInboundSessionHandler implements SessionHandler {

    private final LongFunction<ArtioMarketConnector> router;
    // ExecutionReportDecoder is package-private + reused; one per handler instance.
    private final ExecutionReportDecoder decoder = new ExecutionReportDecoder();
    private final AsciiBuffer asciiBuffer = new MutableAsciiBuffer();

    public Action onMessage(DirectBuffer buffer, int offset, int length, int libraryId,
                            Session session, int sequenceIndex, long messageType, ...) {
        if (messageType != EXECUTION_REPORT_MSG_TYPE) {
            return Action.CONTINUE;
        }
        final ArtioMarketConnector route = router.apply(session.id());
        if (route == null) {
            // Unknown session — log and drop.
            return Action.CONTINUE;
        }
        asciiBuffer.wrap(buffer);
        decoder.decode(asciiBuffer, offset, length);
        final ExecutionReportEvent event = toEvent(decoder, route);
        route.onExecutionReport(event);
        return Action.CONTINUE;
    }
}
```

`initiate(...)` becomes:

```java
private Session initiate(String senderCompId, SessionEndpoint endpoint, ArtioMarketConnector connector) {
    final Reply<Session> reply = fixLibrary.initiate(
            SessionConfiguration.builder()
                    .address(endpoint.host(), endpoint.port())
                    .senderCompId(senderCompId)
                    .targetCompId(endpoint.targetCompId())
                    .build());

    final long deadlineNs = System.nanoTime() + config.logonTimeoutNanos;
    while (System.nanoTime() < deadlineNs) {
        if (!reply.isExecuting()) {
            final Session result = reply.resultIfPresent();
            if (result != null) {
                sessionRoutes.put(result.id(), connector);
                return result;
            }
            throw new ArtioInitiationException(
                    "Logon failed for " + senderCompId + ": state=" + reply.state(),
                    reply.error());
        }
        Thread.yield();
    }
    throw new ArtioInitiationException("Logon timed out for " + senderCompId, null);
}
```

When `createSplitConnector(...)` catches an `ArtioInitiationException`, it surfaces `connector.onFailure(...)` and rethrows.

### NoiseAgent submit-on-wakeup

```java
public final class NoiseAgent extends Agent {

    private final MarketConnector connector;
    private final Random rng;
    private final double arrivalRateHz;
    private final long stopAfterWakeups;
    private final String instrument;
    private final long quantity;
    private final long limitPriceTicks;

    private final AtomicLong wakeupCount = new AtomicLong();
    private final AtomicLong submittedOrders = new AtomicLong();
    private final AtomicLong receivedReports = new AtomicLong();

    @Override
    public void onWakeup(WakeupContext ctx) {
        final long count = wakeupCount.incrementAndGet();
        if (connector.state() == MarketConnectorState.READY) {
            try {
                final Side side = rng.nextBoolean() ? Side.BUY : Side.SELL;
                connector.submit(new Order(instrument, side, OrderType.LIMIT,
                        TimeInForce.DAY, quantity, limitPriceTicks, null));
                submittedOrders.incrementAndGet();
            } catch (ConnectorNotReadyException e) {
                // back-pressure or transient state — count, swallow, re-schedule
            }
        }
        if (count < stopAfterWakeups) {
            scheduleNext();
        }
    }

    @Override
    public void onExecutionReport(ExecutionReportEvent e) {
        receivedReports.incrementAndGet();
    }
}
```

The first call site for this constructor is the smoke test itself. The existing kernel walking-skeleton smoke test (the one from T-0014) uses the old NoiseAgent that didn't take a connector — to keep it green a second constructor (no connector) or a `NullMarketConnector` test double is provided. The simpler path is: keep the connector-required constructor as the only one, and update the walking-skeleton smoke to pass a null-pattern connector.

### Smoke test shape

```java
final class TopologyAEmbeddedMarketSmokeTest {

    private @Nullable ConfigurableApplicationContext marketContext;
    private @Nullable ArtioConnectorBootstrap bootstrap;
    private @Nullable AgentKernel kernel;
    private @Nullable ForkJoinPool fjp;

    @BeforeEach
    void startMarketAndConnector() {
        final int oePort = FreePort.allocate();
        final int mdPort = FreePort.allocate();
        final int dcPort = FreePort.allocate();
        marketContext = new SpringApplicationBuilder(MarketApplication.class)
                .profiles("topology-a")
                .web(WebApplicationType.NONE)
                // application-topology-a.yml is loaded by the profile. Ports go in as
                // command-line arguments, which outrank the profile file.
                .run("--market.order-entry.port=" + oePort,
                     "--market.market-data.port=" + mdPort,
                     "--market.drop-copy.port=" + dcPort);

        // Wait for OE acceptor to bind.
        Awaitility.await().atMost(15, SECONDS).until(() -> portIsOpen("127.0.0.1", oePort));

        bootstrap = new ArtioConnectorBootstrap(BootstrapConfig.defaults());
        fjp = new ForkJoinPool(2);
        final DefaultScheduler scheduler = new DefaultScheduler();
        kernel = new AgentKernel(scheduler, fjp);
        scheduler.start();

        final AgentId agentId = new AgentId("SIM_AGENT1");
        final MarketConnector connector = bootstrap.createSplitConnector(
                agentId, kernel, kernel,
                new SessionEndpoint("127.0.0.1", oePort, "MARKET"),
                new SessionEndpoint("127.0.0.1", mdPort, "MARKET"));
        connector.connect();

        Awaitility.await().atMost(10, SECONDS)
                .until(() -> connector.state() == MarketConnectorState.READY);

        final NoiseAgent agent = new NoiseAgent(agentId, connector,
                new Random(42), /* rateHz */ 10.0,
                /* stopAfter */ 5L, "AAPL", 100L, 5_000_000L);
        kernel.register(agent);

        this.agent = agent;
        this.connector = connector;
    }

    @Test
    void executionReportRoundTrip() {
        Awaitility.await().atMost(10, SECONDS)
                .pollInterval(100, MILLISECONDS)
                .until(() -> agent.receivedReports() >= 1);

        assertThat(agent.submittedOrders()).isPositive();
        assertThat(agent.receivedReports()).isPositive();
    }

    @AfterEach
    void teardown() {
        if (agent != null) kernel.requestStop(agent.id(), "test-end");
        if (connector != null) connector.disconnect();
        if (marketContext != null) marketContext.close();
        if (bootstrap != null) bootstrap.close();
        if (fjp != null) fjp.shutdownNow();
    }
}
```

Since T-0077 `TopologyAFixture` gives the market port 0 for order entry, market data, and drop copy, and reads the ports it bound from its readiness file. A port found free with `FreePort` beforehand was once taken before the market bound it, under load, and the market-data logon failed.

### Market-data smoke

`NoiseAgent` takes an optional `MarketDataSubscriptionRequest`. When one is supplied it calls `connector.subscribe(...)` from `onStart` and counts the `MarketDataEvent`s delivered to `onMarketData`, exposing `receivedMarketData()` and `lastMarketData()`. The events do not influence its orders.

`subscribedAgentsReceiveDecodedMarketData` gives agent 1 a full-refresh subscription and agent 2 an incremental one, runs the same two-agent order flow as the trade smoke, and awaits at least one event on each agent. Because every order is priced at `ORDER_PRICE_TICKS`, the test also asserts that all reported levels and the last trade carry that price — a decoder that misread prices or sides would fail it.

The embedded market must share this build's Spring Boot major version, because `market-app` is booted on the integration-test classpath. The root POM tracks the market's `spring.boot.version`, leaves Micrometer and Jackson to the Boot BOM, and the fixture's `spring.autoconfigure.exclude` entries use the class names of that Boot version.

### Cancel and replace smokes

`ScriptedAmendAgent` (test sources) is a small agent with a fixed script. From `onStart` it rests one LIMIT buy at a price far below the price the noise agents quote. When the `NEW` report for that order arrives in `onExecutionReport` it issues the cancel or replace, so all order traffic runs on the kernel's drain thread as a production agent's would. It records every report and cancel reject for the test thread to read. Two further scripts skip the resting order and cancel or replace an id the market has never seen.

Agent registration moved out of `@BeforeEach`: the setup now stops at two `READY` connectors, and each test registers the agents it needs. The amend smokes register only the scripted agent, on `SIM_AGENT1`'s connector, so the book holds nothing but its order and it cannot match.

### Shared fixture and the concurrent-send stress test

`TopologyAFixture` (test sources) holds what every Topology A test needs: the embedded market booted on free ports and opened, the Artio bootstrap, the kernel and scheduler, and one `READY` connector per simulator agent. It also owns the R-10 teardown order. `TopologyAEmbeddedMarketSmokeTest` and `ConcurrentSendStressTest` both start from it.

`ConcurrentSendStressTest` (T-0025) runs two threads, one per connector, each submitting 20,000 one-lot orders on opposite sides at one price as fast as back-pressure allows, while the poll thread runs. It fails on any submit failure other than back-pressure and checks both connectors are still `READY`. Before sends and polls were serialised it failed within seconds with `IndexOutOfBoundsException` from `Session.trySend`. The market rejects part of the flow on its exposure limit; that is irrelevant to the test, which is about the send path.

### Reconnect smoke

`ReconnectSmokeTest` starts the fixture with a short reconnect policy (500 ms initial backoff, 2 s cap, 5 attempts) and registers a `ReconnectProbeAgent` on agent 1's connector. The drop comes from the market: `TopologyAFixture.dropSessionFromMarket` calls the market's `ArtioMarketAcceptor.disconnectSession`, which logs the client out and closes the connection, as a venue would.

The probe agent does its work in `onSessionState`, on the kernel's drain thread. On `DEGRADED` it tries to submit and records the `ConnectorNotReadyException`; on the `READY` that follows it submits a resting LIMIT buy and records the id. The test then asserts, in order: the agent was told `DEGRADED`; the submit in that window was refused with the connector observed `DEGRADED`; the connector is `READY` again within the first attempt's budget and not before the initial backoff; the post-reconnect order is acknowledged with a `NEW` report; and agent 2's connector never left `READY`. The order is sent once. The connector reports `READY` only once the market has answered its check of order entry ([F-003 R-18](../003-market-connector/requirements.md), T-0076), so the order cannot fall in the instant after the logon in which the market loses messages (M-16); T-0075 had the test send it again after 3 s, which T-0076 removed, since a resend would hide a connector that let that instant through.

#### Market-data session

`marketDataSubscriptionIsRestoredAfterMarketDataSessionDrops` registers a `NoiseAgent` that subscribes to `AAPL` once, from `onStart`, and a second agent to take the other side's execution reports. The scheduler is not run, so neither trades by itself. After the first snapshot arrives, the test drops agent 1's market-data session and waits for `DEGRADED` and then `READY`. `READY` here already implies market data has arrived on the restored subscription, and the wait allows for a re-send, because the market sometimes loses the first re-sent request (seen once in about four runs before the connector waited for confirmation). It then rests a buy through agent 2's connector and asserts that agent 1's latest market-data event shows that bid. The old session is gone and the agent has not subscribed again, so only the connector's restored subscription can deliver it.

The drop comes from the market: `TopologyAFixture.dropMarketDataSessionFromMarket` calls the market's `MdArtioSessions.disconnectSession`. Market-data sessions belong to a separate Artio library in the market, so they have their own registry and their own hook, distinct from the `ArtioMarketAcceptor.disconnectSession` the order-entry smoke uses. Before its release 1.0.4 the market dropped anything a client sent between its logon and that library acquiring the session, which is the loss the connector's wait-for-market-data was first written for.

### First-time subscription smoke

`FirstSubscribeSmokeTest` checks that a subscription sent the moment a connector is `READY` is served. Before the market's release 1.0.4 the market dropped what a client sent between its logon and its market-data library first noticing the session, and the test showed the connector's re-send recovering the lost request. Since 1.0.4 the market hands each session to its library at logon (T-0064), and the test checks the opposite: nothing is lost and nothing is sent again.

It starts the fixture with `TopologyAFixture.startWithoutConnectors`, which boots the market but logs no agent on, and slows the market's market-data library to one poll every 3 s (`market.artio.market-data.library-poll-idle-ms`), the setting under which the loss used to be all but certain. It then opens agent 1's connector and at once registers a `NoiseAgent` that subscribes from `onStart`, a millisecond or two after the logon. The confirmation timeout is 10 s, longer than the slowed market takes to answer, and the test asserts that market data for `AAPL` arrives before it and that `ArtioMarketConnector.subscriptionResends()` is zero.

### Self-match smoke

The market decides two orders are a self-match by comparing their accounts, and treats an order with no account as never matching itself. The simulator's other smokes send no `Account` (tag 1), so they never reach the self-match path — including the two-agent trade smoke, whatever firms its agents belong to. To reach it, `selfMatchIsCancelledOnBothSides` first registers an account under agent 1's firm (`TopologyAFixture.createAccount`, through the market's `MembershipService`), and `SelfMatchAgent` puts that account on both of its orders: a resting LIMIT buy from `onStart`, then, when that is acknowledged, a LIMIT sell at the same price and size.

With `self-match-prevention: CANCEL_BOTH` the market answers with a `CANCELED` report for each order and no fill. The test asserts both reports' ids, instruments, and sides, and that no report of type `TRADE`, `FILL`, or `PARTIAL_FILL` arrived.

Both reports must also carry `LeavesQty=0`: a cancelled order has nothing left working. The market once reported the cancelled quantity there for the resting order; it fixed that after this smoke exposed it, and the smoke now holds it to the fix.

`ArtioConnectorBootstrap.inboundDecodeFailures()` counts every inbound message dropped as undecodable, across all sessions. The smoke class asserts it is zero in teardown, so every smoke, not only this one, fails if the market sends something the simulator cannot read.

### Agent behaviours smoke and fixture additions

`AgentBehavioursSmokeTest` belongs to F-005 and is described there; it needed three additions to the fixture, which any Topology A test can use:

- **A third agent.** The YAML registers `SIM_AGENT3` in a third firm, and `TopologyAFixture.connector3()` opens its connector on first use.
- **An independent fill ledger.** `FillLedger` sits between the connectors and the kernel's mailboxes and totals each agent's fills from the raw reports, so a test can check an agent's own position against a figure the agent did not compute.
- **Paced running.** `TopologyAFixture.runPaced` advances simulated time in small steps and holds each step until the wall clock has covered the same span. The scheduler alone runs as fast as it can, which is fine for an agent that only sends, but an agent that reacts to the market would fire every wakeup before one report came back.

### Fixture YAML shape

`simulator-integration-test/src/test/resources/application-topology-a.yml` is a minimal copy of the market's own `application-topology-a.yml` with:

- `market.firms[]` holding three firms, one for each of `SIM_AGENT1.OE`, `SIM_AGENT2.OE`, and `SIM_AGENT3.OE`
- `market.sessions.list[]` holding `SIM_AGENT1.MD`, `SIM_AGENT2.MD`, and `SIM_AGENT3.MD`, of session-type `MARKET_DATA`
- The standard topology-a defaults (in-memory store, persistence off, metrics off, ports set to `0` then overridden by Spring properties)
- Two instruments, `AAPL` (id 1) and `MSFT` (id 2), with a tick size of 1
- `market.market-data.incremental.enabled: true`, so an `MDUpdateType=1` subscription is accepted
- Three agents, `SIM_AGENT1` to `SIM_AGENT3`, each with an order-entry session in its own firm and a market-data session

The market's own existing topology-a defaults are sourced via `spring.config.import` to keep the fixture minimal.

## Data Flow

```mermaid
sequenceDiagram
    participant T as TopologyAEmbeddedMarketSmokeTest
    participant M as MarketApplication (Spring)
    participant B as ArtioConnectorBootstrap
    participant C as ArtioMarketConnector
    participant K as AgentKernel
    participant A as NoiseAgent
    participant FE as Market QFJ FIX acceptor
    participant FI as Simulator Artio FIX initiator

    T->>M: SpringApplicationBuilder.run(topology-a)
    M->>FE: bind OE acceptor on port P
    T->>B: new ArtioConnectorBootstrap(defaults)
    T->>B: createSplitConnector(agent, kernel, mailbox, P, Q)
    B->>FI: FixLibrary.initiate(SessionConfiguration to 127.0.0.1:P)
    FI->>FE: TCP connect, FIX Logon (35=A)
    FE-->>FI: Logon (35=A)
    B->>C: route session.id → connector
    T->>K: kernel.register(noiseAgent)
    K->>A: onStart, scheduleNext
    Note over A: scheduler fires wakeup
    A->>C: submit(Order)
    C->>FI: Session.trySend(NewOrderSingleEncoder)
    FI->>FE: FIX 35=D
    FE-->>FI: FIX 35=8 ExecutionReport(NEW)
    FI->>B: SessionHandler.onMessage(35=8)
    B->>C: connector.onExecutionReport(event)
    C->>K: enqueue(agentId, event)
    K->>A: drain → onExecutionReport, increment counter
    T->>T: Awaitility receivedReports() >= 1 → pass
```

## Error Handling

| Condition | Behavior |
|-----------|----------|
| Market context fails to start | `SpringApplicationBuilder.run(...)` throws; test fails fast. |
| Logon times out | `ArtioConnectorBootstrap.initiate` throws `ArtioInitiationException`; `createSplitConnector` wraps with `connector.onFailure(...)` so the agent observes `FAILED`; the test's `Awaitility` on `READY` fails with a clear timeout message. |
| `Session.trySend` returns negative (back-pressure / not LoggedOn), or throws | `ArtioSessionSender.send` returns false or throws; either way the connector throws `ConnectorNotReadyException`; `NoiseAgent.onWakeup` counts the failure and re-schedules. The agent may still hit the `≥1 ER` criterion on a later wakeup. |
| Inbound `ExecutionReport` for an unknown `session.id()` | `ArtioInboundSessionHandler` logs at WARN and drops. |
| Teardown order inverted (bootstrap closed before market context) | Documented constraint; the smoke teardown enforces the right order via sequential `@AfterEach` statements. |
| Polling thread cannot stop within the join timeout | `close()` logs a WARN naming the condition, closes the engine and media driver, and hands the library close to the poll thread. A poll thread that was waiting for the library lock re-checks the shutdown flag once it gets the lock and exits without polling. |
| Polling thread throws | The thread logs at ERROR, records the exception (`pollFailure()`), and exits; `close()` joins normally. An orderly shutdown never takes this path. The bootstrap is one-shot per test, so a poll-thread crash effectively fails subsequent FIX traffic — Awaitility will time out on `READY`. |

## Open Questions

- **Where should the polling-thread fragment limit + idle park be configurable from?** They are fields of `BootstrapConfig` with defaults, settable only in code. The deployment file (F-009) is the natural home and does not carry them yet.
- **Should the smoke also assert that the order produced a fill (`ExecType.TRADE`)?** Resolved: it does. The first smoke still asserts only that an execution report of any type comes back (AC-07). Later smokes in the same class cross two agents' orders and assert the trades, and the agent smokes built on the fixture (F-005 to F-009) assert fills, positions, and traded quantities.

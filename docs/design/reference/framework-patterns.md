# Framework Patterns

How each library is used in the simulator, with short excerpts from the code. This is a
guide to what is there, not to what the libraries can do.

Related: [dependency-management.md](dependency-management.md) for versions,
[java-conventions.md](java-conventions.md) for code style,
[build-and-test.md](build-and-test.md) for running things.

| Library | Used in | For |
|---------|---------|-----|
| [Artio and Aeron](#artio-and-aeron) | `simulator-connector` | FIX sessions to the market |
| [Agrona](#agrona) | `simulator-agents-core`, `simulator-connector` | Allocation-free maps, buffers |
| [JCTools](#jctools) | `simulator-kernel` | Agent mailboxes |
| [Jackson YAML and JSON Schema](#jackson-yaml-and-json-schema) | `simulator-config` | Loading scenario and deployment files |
| [SLF4J](#slf4j-logging) | Kernel, agents, connector, app | Logging |
| [JUnit 6, AssertJ, Awaitility, Mockito](#test-libraries) | Tests | Testing |
| [Spring Boot](#spring-boot) | `simulator-integration-test` only | Booting the embedded market |

## Artio and Aeron

All Artio code is in `simulator-connector`. The rest of the system sees only the
`MarketConnector` interface from `simulator-agent-api`. Design background:
[ADR-003](../system/decisions/003-market-connectivity.md) and
[F-003 Market connector](../features/003-market-connector/design.md).

### Who does what

| Class | Role |
|-------|------|
| `ArtioConnectorBootstrap` | One per process. Owns the embedded Aeron `MediaDriver`, the Artio `FixEngine`, several `FixLibrary`s (four by default), each with its own poll thread and lock, and the timer thread. Creates connectors |
| `ArtioMarketConnector` | One per agent. Implements `MarketConnector`. Holds the connector state machine and turns agent requests into `FixOutboundMessage` values. Contains no Artio calls |
| `SessionSender` | The seam between the two: `send`, `isLoggedOn`, `isConnected`, `logout`, `requestDisconnect`, `compId` |
| `ArtioSessionSender` | The real `SessionSender`. Wraps one Artio `Session` and the generated encoders |
| `ArtioInboundSessionHandler` | One per Artio session. Artio's `SessionHandler` callback. Decodes inbound messages and hands events to the right connector |
| `InboundMarketDataDecoder` | Decodes market-data messages and keeps the per-instrument books |
| `Reconnector` | Schedules reconnect attempts with backoff when a session drops |

Because `ArtioMarketConnector` talks only to `SessionSender`, most connector tests run
without Artio at all, using `StubSessionSender`.

### Bootstrap

The runtime starts on first use, when the first connector is created, and stops on
`close()`. Start-up, from `ArtioConnectorBootstrap.startIfNeeded`:

```java
final Path work = Files.createTempDirectory("simulator-artio-");
final Path aeronDir = work.resolve("aeron");
final MediaDriver.Context driverCtx = new MediaDriver.Context()
        .aeronDirectoryName(aeronDir.toString())
        .threadingMode(ThreadingMode.SHARED)
        .dirDeleteOnStart(true)
        .dirDeleteOnShutdown(true);
mediaDriver = MediaDriver.launchEmbedded(driverCtx);
```

Everything the runtime writes is under that one working directory, which `close()` and a
failed start remove (F-003 R-15). Set a file location on an Artio or Aeron configuration
only to a path inside it.

Then the engine and the library, both on the `aeron:ipc` channel and both pointed at the
driver's directory:

| Setting | Value | Why |
|---------|-------|-----|
| `libraryAeronChannel` / `libraryAeronChannels` | `aeron:ipc` | Engine and library are in the same process |
| `logFileDir` | `BootstrapConfig.engineLogDir`, or `engine-logs` in the working directory | Nothing persists between runs |
| `monitoringFile` (engine and library) | `engine-monitoring` and `library-monitoring` in the working directory | Artio's defaults are `fix-engine` and a new `fix-library-<id>` directory in the temporary folder, which nothing removes |
| `logInboundMessages`, `logOutboundMessages` | `false` | Without message logging Artio does not start an Aeron Archive client, which would need configuration the simulator does not carry |
| `deleteLogFileDirOnStart` | `true` | Start clean |
| `lookupDefaultAcceptorfixDictionary` | `true` | Uses the bundled FIX 4.4 dictionary from `artio-session-codecs`, which avoids "No FIX Dictionary specified" at engine start |
| `sessionAcquireHandler` | A lambda returning a new `ArtioInboundSessionHandler` | One handler per session |

After `FixLibrary.connect`, start-up waits until `isConnected()` is true before
returning, because `initiate` throws until the library has attached to the engine.

`BootstrapConfig` is a record with `defaults()` and wither methods:

| Field | Default |
|-------|---------|
| `engineLogDir` | `null`, meaning the bootstrap's working directory, removed on close |
| `pollFragmentLimit` | 10 |
| `idleParkNanos` | 1 ms |
| `logonTimeoutNanos` | 10 s |
| `reconnectPolicy` | `ReconnectPolicy.defaults()`, `null` disables reconnect |
| `subscriptionConfirmPolicy` | `SubscriptionConfirmPolicy.defaults()` |
| `subscriptionRequestMode` | `PER_INSTRUMENT` |
| `libraries` | 4, each with its own lock and poll thread (T-0062) |

### The poll threads

A `FixLibrary` does nothing unless it is polled. The bootstrap runs several libraries in its
one engine, and gives each a daemon thread, `simulator-artio-poll-0`, `-1`, and so on, that
polls it in a loop and parks briefly when there was nothing to do:

```java
while (!shutdownRequested.get()) {
    if (poll() == 0) {
        LockSupport.parkNanos(config.idleParkNanos);
    }
}
```

Every inbound callback in `ArtioInboundSessionHandler` for a library's sessions runs on that
library's thread, from inside `poll`. Each library reads the engine's whole inbound stream and
skips, after reading only the header, what belongs to another library. So does all the session traffic Artio sends on its own, such as heartbeats.

A second daemon thread, `simulator-artio-timer`, is a single-threaded scheduled executor.
It runs reconnect attempts and market-data subscription confirmation checks on wall-clock
time.

### The library locks

An Artio `FixLibrary` and its `Session`s support only one thread at a time, and all of a
library's sessions share one outbound publication. Three kinds of thread need a library:
its poll thread, the thread creating connectors, and the agents' drain threads sending
orders. So each library has one lock, held in the bootstrap's private `Library` class, and
every use of the library or one of its sessions holds it:

```java
private final ReentrantLock lock = new ReentrantLock(true);
```

Each connector is given the next library in turn, and both its sessions belong to it. A send
therefore waits only for its own library's poll and its own library's other senders. With one
library for 84 agents, the scheduler thread spent almost all its time waiting for the lock
(T-0062).

- **Fair**, so a sender waits for at most the poll in progress instead of racing a loop
  that releases and immediately retakes the lock.
- **Reentrant**, because `poll` runs inbound handlers that may themselves send.

The poll loop takes it around each `poll` and re-checks the shutdown flag once inside:

```java
lock.lock();
try {
    got = System.nanoTime();
    if (shutdownRequested.get()) {
        return 0;
    }
    fragments = fixLibrary.poll(config.pollFragmentLimit);
    return fragments;
} finally {
    lock.unlock();
    lockTimes.poll(got - asked, System.nanoTime() - got, fragments);
}
```

`ArtioSessionSender` is handed its session's library lock at construction and takes it around
`trySend`, `isActive`, `isConnected`, `startLogout`, and `requestDisconnect`. Encoding happens inside the lock too, so
the sender's pre-allocated encoders are covered:

```java
libraryLock.lock();
try {
    result = session.trySend(encode(message));
} finally {
    libraryLock.unlock();
}
```

`initiate`, reading the `Reply`, `isConnected`, and closing the library take it as well.
Polls and sends record how long they waited for the lock and held it (`LibraryLockTimes`,
read through `ArtioConnectorBootstrap.libraryLockTimes()`), which the scale harness reports.

The lock exists because without it a send from an agent's thread interleaved with the
poll thread or another agent's send and corrupted the shared publication, which showed up
as an `IndexOutOfBoundsException` inside `Session.trySend`. That is task T-0025
([issue #25](https://gitlab.com/soliscode/soliscode-simulator/-/issues/25)). Two tests keep it in place:
`ArtioSessionSenderLockingTest` checks the lock is held inside each session call and that
no other class in the connector calls `trySend` or `poll`, and the integration test
`ConcurrentSendStressTest` sends from two threads against the live poll thread.

**Rule for new code:** never call a method on `FixLibrary` or `Session` outside
`ArtioConnectorBootstrap` and `ArtioSessionSender`, and never without the lock.

### Initiating a session

`FixLibrary.initiate` returns a `Reply<Session>` that its library's poll thread completes. The
calling thread waits on it with a deadline, then switches on the outcome:

```java
final SessionConfiguration cfg = SessionConfiguration.builder()
        .address(endpoint.host(), endpoint.port())
        .senderCompId(senderCompId)
        .targetCompId(endpoint.targetCompId())
        .build();
final Reply<Session> reply = initiate(lib, cfg);

final long deadlineNs = System.nanoTime() + config.logonTimeoutNanos;
while (isExecuting(reply) && System.nanoTime() < deadlineNs && !shutdownRequested.get()) {
    LockSupport.parkNanos(POLL_PARK_NANOS);
}
```

Anything other than `COMPLETED` with a session becomes an `ArtioInitiationException`.

Session names follow the agent id. In split mode an agent has two sessions,
`<agentId>.OE` for order entry and `<agentId>.MD` for market data
(`SessionRole.OE_SUFFIX`, `MD_SUFFIX`). In shared mode it has one, named by the agent id.
Inbound messages are routed back to their connector through a
`ConcurrentHashMap<Long, ArtioMarketConnector>` keyed on `Session.id()`. The entry is
removed on disconnect so the map does not grow across reconnects.

### Generated encoders

The encoders are generated from `FIX44.xml` (see
[build-and-test.md](build-and-test.md#fix-codec-generation)). They are mutable
flyweights. `ArtioSessionSender` keeps one of each as a field, and resets and refills it
for every message:

```java
static void populateCancel(final OrderCancelRequestEncoder encoder,
                           final FixOutboundMessage.OrderCancel c) {
    encoder.reset();
    encoder.clOrdID(c.clOrdId().value())
            .origClOrdID(c.origClOrdId().value())
            .side(c.side().wireValue())
            .transactTime(nowFixTimestamp());

    encoder.instrument().symbol(c.instrument());
    encoder.orderQtyData().orderQty(c.quantity(), 0);
}
```

Points to know:

- **Components are nested encoders.** `Symbol` is set through `encoder.instrument()`,
  `OrderQty` through `encoder.orderQtyData()`.
- **Decimals take a value and a scale.** `orderQty(n, 0)` puts the integer on the wire as
  it is; `price(digits, scale)` writes `digits / 10^scale`, so a price is sent as the
  ticks times the tick's digits at the tick's scale (`PriceGrid.Tick.priceDigits`, T-0086).
- **Repeating groups.** `mDEntryTypesGroup(n)` returns the first entry, and `next()`
  advances to the following one:

  ```java
  var entry = encoder.mDEntryTypesGroup(entryCount).mDEntryType('0');  // BID
  entry = entry.next().mDEntryType('1');                               // OFFER
  ```

- **Sending.** `Session.trySend(encoder)` returns a negative number for back-pressure or
  a session that is not logged on. The sender returns `false`, and the connector turns
  that into `ConnectorNotReadyException`.
- **The populate methods are package-private and static** so that
  `ArtioSessionSenderEncodingTest` can encode into a `MutableAsciiBuffer` and decode the
  bytes back with the matching generated decoder, with no session involved.

Session-level fields such as CompIDs, sequence numbers, and sending time are Artio's job.
The code sets only application fields.

### Generated decoders

Inbound messages arrive in `SessionHandler.onMessage` as a `DirectBuffer` with an offset
and length. The handler compares `messageType` with each decoder's `MESSAGE_TYPE`
constant, wraps the buffer, and decodes:

```java
asciiBuffer.wrap(buffer);
// Artio decoders keep optional-field flags across decode calls
// unless reset, so a stale OrigClOrdID / LastQty / Text would leak
// from the previous report.
erDecoder.reset();
erDecoder.decode(asciiBuffer, offset, length);
```

- **Always `reset()` before `decode()`.** This was a real bug: without the reset, an
  `OrigClOrdID` from one execution report appeared on the next report that omitted it.
- **Check `hasX()` before reading an optional field**:
  `d.hasLastQty() ? FixDecimals.wholeNumber(d.lastQty(), "LastQty (32)") : 0L`.
- **Strings are `char[]` plus a length**: `new String(d.clOrdID(), 0, d.clOrdIDLength())`.
- **Decimals are `DecimalFloat`: digits and a scale.** Never read `value()` alone as the
  number: `100.5` has `value()` 1005. `FixDecimals.wholeNumber` converts one to a `long`,
  applying the scale, and throws on a non-zero fraction, on a field that is absent, and on
  one that is not a number. Every inbound decimal goes through it.
- **Never let an exception escape the callback.** Each decode is wrapped in
  `catch (final RuntimeException e)`. A message that fails to decode is counted, logged
  with its raw text (SOH shown as `|`), and dropped. `inboundDecodeFailures()` exposes the
  count, and six of the nine integration test classes assert it is zero, most of them in
  their teardown.
- **Return `Action.CONTINUE`.** Message types the handler does not know are accepted and
  ignored.

Market data is decoded in two passes: read the whole message from the Artio decoder into
reusable primitive scratch arrays and validate it, then apply it to the book. A malformed
message is rejected before the book is touched.

### Shutdown

`close()` is idempotent. It sets a flag, shuts the timer executor down, wakes every poll
thread with `LockSupport.unpark`, and joins each for up to two seconds. Only once a poll
thread has ended is its library closed, so no poll can run on a closed library. The threads
are never interrupted, because an interrupt landing inside `poll` would look like a poll
failure. If a poll thread does not stop in time, the engine and driver are closed anyway
and that poll thread closes its library itself when it exits. The engine and the media
driver are closed last. This ordering is task T-0024 ([issue #24](https://gitlab.com/soliscode/soliscode-simulator/-/issues/24)), tested by
`ArtioConnectorBootstrapLifecycleTest` against a real driver, engine, and library.

### Where Aeron shows

Aeron is used only as Artio's transport. The code touches three Aeron types:
`MediaDriver` and `ThreadingMode` in the bootstrap, and
`ControlledFragmentHandler.Action` as the return type of the session handler callbacks.
There is no Aeron publication or subscription written by hand. The Aeron control plane
described in the ADRs is not built.

## Agrona

Two uses.

**Collections for agent state** in `simulator-agents-core`, so that agents do not allocate
on every event ([ADR-002](../system/decisions/002-concurrency%20model.md)):

```java
private static final int NOT_AN_INSTRUMENT = -1;
private final Object2IntHashMap<String> instrumentIndex = new Object2IntHashMap<>(NOT_AN_INSTRUMENT);
...
public final int indexOf(final String instrument) {
    return instrumentIndex.getValue(instrument);
}
```

The constructor argument is the value returned for a missing key, and `getValue` returns
a primitive `int`, so a lookup does not box. `OrderTracker` uses
`Object2ObjectHashMap<ClOrdId, TrackedOrder>` for its two order lookups.

The pattern around the maps matters as much as the maps: resolve a symbol to an `int`
index once, then keep everything per instrument in primitive arrays indexed by it
(`PositionBook`, the book arrays in `TradingAgent`). Pool mutable objects that would
otherwise be created per order (`OrderTracker.pool`).

**Buffers at the Artio boundary** in `simulator-connector`: `DirectBuffer` is the type
Artio hands to `onMessage`. Artio's own `MutableAsciiBuffer` wraps it for the decoders.
Tests build inbound messages with `new UnsafeBuffer(bytes)`.

Agrona uses `sun.misc.Unsafe` and JDK internals, which is why test JVMs are started with
`--sun-misc-unsafe-memory-access=allow` and the `--add-exports` flags.

## JCTools

One use: the agent mailboxes in `AgentKernel`. Each registered agent gets two lanes, an
`MpscUnboundedArrayQueue<Event>` that grows for must-deliver events and a bounded
`MpscArrayQueue<Event>` for best-effort ones:

```java
final AgentSlot slot = new AgentSlot(
        agent,
        new MpscUnboundedArrayQueue<>(mustDeliverCapacity),
        new MpscArrayQueue<>(bestEffortCapacity));
```

| Aspect | How it is done |
|--------|----------------|
| Producers | Any thread: the Artio poll thread delivering reports, the scheduler thread, other agents' threads |
| Consumer | Exactly one at a time, guaranteed by a per-agent `AtomicBoolean` guard taken with `compareAndSet(false, true)` |
| Lane choice | `event.isMustDeliver()` picks the lane. Execution reports are must-deliver, market data is best-effort |
| Drain order | Must-deliver first, then best-effort |
| Full best-effort lane | Drop the oldest: `poll()` the head, count the overflow, `offer` the new event |
| Must-deliver lane | An `MpscUnboundedArrayQueue`: `offer` always succeeds, so an event is never dropped and its producer never waits. `size()` after each offer feeds the backlog high-water mark, a one-time warning, and the ceiling past which the agent is failed |
| After release | The drain re-checks both lanes and resubmits itself if a producer raced the release |

```java
if (slot.running.compareAndSet(false, true)) {
    fjp.execute(() -> drain(slot));
}
```

The drain runs on a `ForkJoinPool` the caller supplies. Scheduled wakeups are different:
they run inline on the scheduler thread, taking the same guard, so that simulated time
advances one event at a time. Background:
[ADR-004](../system/decisions/004-agent-architecture.md) and
[F-002 Agent kernel](../features/002-agent-kernel/design.md).

Only `offer`, `poll`, `isEmpty`, `size`, and `clear` are used. The queues are `Mpsc`, although the
kernel's `package-info.java` and the root POM's comment still say `Spsc`.

## Jackson YAML and JSON Schema

`simulator-config` loads `scenario.yaml` and `deployment.yaml`
([ADR-009](../system/decisions/009-scenario-configuration-model.md),
[F-007](../features/007-scenario-configuration/design.md),
[F-009](../features/009-deployment-configuration/design.md)). The two loaders,
`ScenarioLoader` and `DeploymentLoader`, share their plumbing in the package-private
`Documents` class.

### Three steps

1. **Parse** the YAML into a Jackson tree.
2. **Validate** the tree against a JSON Schema shipped in the module.
3. **Resolve**: check what a schema cannot, apply defaults, convert units, and build the
   immutable model record.

Steps 2 and 3 both run even when step 2 finds problems, and every problem goes into one
list. A bad file is rejected once, with everything wrong with it.

### Parsing

One shared `ObjectMapper` over a `YAMLFactory`, with duplicate keys treated as errors:

```java
private static final ObjectMapper YAML = new ObjectMapper(
        YAMLFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build());
```

Jackson is used for the tree model only: `YAML.readTree(yaml)` returns a `JsonNode`. There
is no data binding, no `@JsonProperty`, and no annotated model classes. The model records
(`Scenario`, `Deployment`) are plain Java, built by hand from the tree. A parse error is
reported with its line and column, taken from `JsonProcessingException.getLocation()`.

### Validating

Schemas are JSON Schema Draft 2020-12, in
`simulator-config/src/main/resources/schemas/`: `scenario.schema.json`,
`deployment.schema.json`, and one file per agent kind under `agents/`. They are loaded
from the classpath once, into a static field:

```java
static JsonSchema schema(final String fileName) {
    return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
            .getSchema(SchemaLocation.of("classpath:schemas/" + fileName));
}
```

Validation returns a set of `ValidationMessage`. Each becomes a `Problem(location,
message)`:

```java
for (final ValidationMessage message : SCHEMA.validate(root)) {
    problems.add(describe(message, root));
}
```

`Documents.locationOf` turns the validator's `$.a.b[0]` into `a.b[0]`. `describe` in each
loader replaces the validator's wording where it would be obscure, keyed on the location
and on `message.getType()`, the schema keyword that failed. An unsupported
`schema_version`, an unknown agent kind, and parts of ADR-009 this version leaves out each
get a plain sentence.

### Resolving

The third step reads the tree leniently with `path(...)`, which never returns `null`, and
treats a node of the wrong type as absent, because the schema has already reported it:

```java
final String pattern = sessions.path("name_pattern").asText(Deployment.DEFAULT_NAME_PATTERN);
```

It adds problems only for what it alone can see, such as a population naming an
instrument that does not exist, or a price that is not a whole number of ticks.

### Reporting

If the list is not empty the loader throws `ScenarioException` or `DeploymentException`,
which carries all the problems and formats them into its message:

```java
public record Problem(String location, String message) {
    @Override
    public String toString() {
        return location.isEmpty() ? message : location + ": " + message;
    }
}
```

Both loaders have the same two entry points: `load(Path)` for a file and
`parse(String source, String yaml)` for text, where `source` is the name used in
messages. Tests mostly call `parse` with an inline text block. A model instance can only
come from its loader, so an instance is always valid.

## SLF4J logging

Hand-written code logs through the SLF4J API. The declaration is always the same:

```java
private static final Logger LOG = LoggerFactory.getLogger(AgentKernel.class);
```

Calls use `{}` placeholders, never string concatenation, and pass an exception as the
last argument so its stack trace is logged:

```java
LOG.error("Agent {} threw handling {}; continuing", slot.agent.id(), event.getClass().getSimpleName(), t);
```

| Level | Used for | Example |
|-------|----------|---------|
| `error` | Something is wrong and needs a person: an agent's handler threw, a message could not be decoded, the poll thread died | `"Artio polling thread exiting due to exception"` |
| `warn` | Something was dropped or degraded and the run carries on | `"Dropping event for unknown agent {}: {}"` |
| `info` | Lifecycle milestones: sessions starting and dropping, a run starting and ending | `"Scenario {}: {} agents connected; starting"` |
| `debug` | Per-event detail: lifecycle transitions, back-pressure return codes | `"Agent {} → {}"` |

There is no logging on the per-event path above `debug`, and no `trace` logging or
`isDebugEnabled` guards in the code.

`System.out` and `System.err` are banned by Checkstyle outside `simulator-cli` and
`simulator-integration-test`. `SimulatorCli` writes its results and problems to the
`PrintStream`s it is given, which makes it testable with byte-array streams. It does not
use a logger.

**Backends.** No module ships a logging configuration file. Tests in the kernel, agents,
connector, and integration-test modules get `slf4j-simple` at test scope. The
command-line tool gets Logback, which arrives through `spring-boot-starter`; that is why
the starter is kept, though nothing uses Spring.
`simulator-agent-api` and `simulator-config` do not log at all, and
`simulator-agent-api` has no logging dependency.

## Test libraries

Conventions for naming and structure are in
[java-conventions.md](java-conventions.md#tests). This section is about the libraries.

### JUnit

Version 6.0.3 throughout ([dependency-management.md](dependency-management.md#junits-version)).

Plain Jupiter: `@Test`, `@BeforeEach`, `@AfterEach`, and parameterised tests where one
check applies to several inputs.

```java
@ParameterizedTest
@MethodSource("oneOfEachEvent")
void anErrorInAnyKindOfHandlerCounts(final Event event) {
```

```java
@ParameterizedTest
@EnumSource(SubscriptionRequestMode.class)
void eachMarketSettlesAtItsOwnFundamentalValue(final SubscriptionRequestMode requestMode) {
```

Temporary files use `@TempDir`, as a method parameter or a field:

```java
@Test
void shouldLoadFromAFile(@TempDir final Path directory) throws IOException {
```

Not used: `@Nested`, `@DisplayName`, `@Disabled`, `@Tag`, `@Timeout`, JUnit extensions,
and the Spring test framework. Integration tests run under Surefire like the rest.

Fixtures that own resources implement `AutoCloseable` and are closed in `@AfterEach`.
The integration tests' teardown asserts before it closes, in a `try`/`finally`:

```java
@AfterEach
void stop() {
    final TopologyAFixture f = fixture;
    if (f == null) {
        return;
    }
    try {
        assertThat(f.inboundDecodeFailures()).as("inbound messages that failed to decode").isZero();
    } finally {
        f.close();
    }
}
```

### AssertJ

The only assertion library. Statically imported: `assertThat`, `assertThatThrownBy`,
`assertThatCode`, `catchThrowableOfType`, `within`.

```java
assertThat(heldDuringSend[0]).as("lock held inside trySend").isTrue();
assertThatThrownBy(() -> sender.send(ORDER)).isInstanceOf(IndexOutOfBoundsException.class);
```

- `.as("...")` describes any assertion whose failure would not explain itself. It accepts
  format arguments: `.as("%s: duplicate fill reports", agent.id())`.
- Chain related checks on one subject: `assertThat(text(err)).contains("cannot run").contains("valid.yaml")`.
- To examine a thrown exception's contents, catch it with `catchThrowableOfType` and
  assert on the result. `ScenarioLoaderTest` does this to check the list of problems.
- Floating-point comparisons use `isCloseTo(x, within(tolerance))`.

### Awaitility

Used only in `simulator-integration-test`, where the market answers on its own threads.
It is the replacement for `Thread.sleep`, which Checkstyle rejects in test code.

```java
Awaitility.await("connector READY for " + agentId)
        .pollDelay(Duration.ZERO)
        .atMost(15, TimeUnit.SECONDS)
        .pollInterval(50, TimeUnit.MILLISECONDS)
        .until(() -> c.state() == MarketConnectorState.READY);
```

- **Always name the wait.** The alias is what appears when it times out.
- **Always give `atMost` and `pollInterval` explicitly.** Typical values are 5 to 20
  seconds and 10 to 100 milliseconds.
- **Wait for a state, then assert.** The usual shape is to await the condition that means
  the system has settled, then make the real assertions with AssertJ.
- `Awaitility` is called through its class name, not statically imported.

Unit tests do not need it. They drive simulated time by hand
(`scheduler.runUntil(...)`, `ManualClock.advanceTo(...)`), so nothing is asynchronous. Where
a test must wait on a real thread and Awaitility does not fit
(`ArtioConnectorBootstrapLifecycleTest` in the connector, which does not have Awaitility
on its classpath, and the helper thread in `ScenarioRunSmokeTest`), it uses a
`LockSupport.parkNanos` loop with a deadline.

### Mockito

Used only in `simulator-connector`, in three test classes, and only for Artio's `Session`,
which cannot be constructed in a test. Called through the class name:

```java
session = Mockito.mock(Session.class);
Mockito.when(session.trySend(ArgumentMatchers.any(Encoder.class))).thenAnswer(invocation -> {
    heldDuringSend[0] = lock.isHeldByCurrentThread();
    return 1L;
});
```

There are no `@Mock` or `@InjectMocks` annotations, no Mockito JUnit extension, and no
`verify` calls. Everything else is faked by hand with a small class next to the tests:

| Fake | Module | Stands in for |
|------|--------|---------------|
| `StubSessionSender` | connector | `SessionSender`. Records what was sent, with switches for logged-on, back-pressure, and failure |
| `CapturingMailboxSink` | connector | `MailboxSink`. Collects delivered events |
| `FakeKernelHandle` | connector | `KernelHandle` with a settable time |
| `DeterministicScheduler` | connector | `ReconnectScheduler`. Runs timer tasks when the test says |
| `FakeConnector`, `FakeKernel` | agents-core | `MarketConnector` and `KernelHandle` for agent tests |
| `RecordingTradingAgent` | agents-core | A `TradingAgent` that records its hook calls |
| `ManualClock` | controller | `SimulationClock` moved by hand |
| `FillLedger` | integration-test | A `MailboxSink` that totals fills on their way to the kernel |

Prefer writing a fake against one of the narrow interfaces (`SessionSender`,
`MarketConnector`, `MailboxSink`, `KernelHandle`, `SimulationClock`, `MarketLink`,
`WallClockPacer.WallClock`) to mocking a class.

## Spring Boot

### Where it is used

In exactly one place: `TopologyAFixture` in `simulator-integration-test` boots the
sibling market, which is a Spring Boot application, inside the test JVM.

```java
final ConfigurableApplicationContext market = new SpringApplicationBuilder(MarketApplication.class)
        .profiles("topology-a")
        .web(WebApplicationType.NONE)
        .run(marketArgs(oePort, mdPort, dcPort, extraMarketArgs));

market.getBean(MarketStateManager.class).open();
```

- The profile makes Spring load `application-topology-a.yml` from the test classpath on
  top of the market's own `application.yml`.
- Ports are passed as command-line arguments, which outrank the profile file.
  `SpringApplicationBuilder.properties(...)` would not, since those are default
  properties.
- The test reaches into the context with `getBean` for the handful of market beans it
  needs: to open the market, drop a session, check a session was acquired, create an
  account.
- The context is closed in the fixture's `close()`, before the simulator's own Artio
  runtime.

This is plain programmatic Spring Boot. There is no `@SpringBootTest`, no
`@ActiveProfiles`, and no Spring test runner. More in
[build-and-test.md](build-and-test.md#the-embedded-market).

### Where it is not used

Everywhere else. The simulator itself is plain Java wired by constructors:

- `simulator-app` and `simulator-cli` declare Spring Boot starters in their POMs, but no
  class in either imports anything from Spring. There is no `@SpringBootApplication`
  class, no `application.yml`, and no bean. `SimulatorMain.main` is an ordinary `main`
  that parses its own arguments and calls `ScenarioRunner`.
- Object graphs are assembled by hand: `ScenarioRunner.run` builds the scheduler, thread
  pool, and kernel, `LocalScenario.assemble` builds the agents and the fundamental engine,
  and collaborators are passed as constructor arguments or small functional interfaces
  (`ScenarioAgents.ConnectorSource`, `Function<ArtioMarketLink.Address, MarketLink>`).
- Configuration is not Spring configuration. It is the YAML files read by
  `simulator-config`, described above.
- The library modules must stay Spring-free. Checkstyle rejects imports of `@Component`,
  `@Service`, `@Repository`, `@Bean`, `@Autowired`, and `@Scheduled` outside
  `simulator-app`, `simulator-cli`, and `simulator-integration-test`, and rejects
  `javax.inject` and `jakarta.inject` everywhere.

The root POM still imports the Spring Boot BOM for every module. Its job is version
management: it decides the versions of Jackson, SLF4J, and Micrometer, and keeps them
equal to what the embedded market expects. See
[dependency-management.md](dependency-management.md#how-versions-are-managed).

Spring Boot Actuator and Micrometer are declared (`simulator-app`, `simulator-metrics`)
for the observability design in [ADR-010](../system/decisions/010-observability.md), and
nothing uses them yet.

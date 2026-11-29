# Java Conventions

The conventions the simulator's Java code follows, as found in the source. Where a
convention is enforced by a tool, the tool and rule are named. Where it is only a habit
of the code, that is said too.

Related: [build-and-test.md](build-and-test.md) for how the gates run,
[framework-patterns.md](framework-patterns.md) for library usage,
[dependency-management.md](dependency-management.md) for versions.

## Language level

- Java 25 (`maven.compiler.release` is `25` in the [root POM](../../../pom.xml)).
- Sealed interfaces, records, pattern-matching `switch`, and text blocks are used freely.
- No preview features are used in the source. The Surefire `argLine` passes
  `--enable-preview` to test JVMs, but the compiler is not configured with it.
- 4-space indentation, no tabs, lines at most 120 characters, files at most 2000 lines,
  no trailing whitespace, newline at end of file. All enforced by Checkstyle.

## Packages and classes by module

Every module has one package, `com.soliscode.simulator.<module name with dots>`. The
integration tests add one sub-package, `topologya`. Package names are all lowercase
(Checkstyle `PackageName`).

| Module | Package | Types in `src/main` |
|--------|---------|---------------------|
| `simulator-api` | `com.soliscode.simulator.api` | Reserved: no sources (T-0156) |
| `simulator-agent-api` | `com.soliscode.simulator.agent.api` | `Agent` (abstract base), `AgentDriver`, `AgentId`, `ClOrdId`, `KernelHandle`, `MailboxSink`, `MarketConnector`, `MarketConnectorState`, `LifecycleState`, `SessionMode`. Events: sealed `Event` with `WakeupEvent`, `MarketDataEvent`, `ExecutionReportEvent`, `OrderCancelRejectEvent`, `MarketDataSubscriptionFailedEvent`, `SessionStateEvent`, `MarketEvent`, `PrivateSignal`, `ControlEvent`, `StopEvent`. Handler contexts: `InitContext`, `StartContext`, `WakeupContext`, `StopContext`. Requests: `Order`, `CancelRequest`, `ReplaceRequest`, `MarketDataSubscriptionRequest`. FIX enums: `Side`, `OrderType`, `TimeInForce`, `ExecType`. `ConnectorNotReadyException` |
| `simulator-kernel` | `com.soliscode.simulator.kernel` | `AgentKernel`, `Scheduler`, `DefaultScheduler`, `ScheduleHandle`, `WallClockPacer` |
| `simulator-agents-core` | `com.soliscode.simulator.agents.core` | `TradingAgent` (abstract), `LiquidityProviderAgent`, `LiquidityTakerAgent` (abstract), `MarketMakerAgent`, `MomentumAgent`, `NoiseAgent`, `ValueAgent`, `RfqRequesterAgent`, `RfqDealerAgent`, `ScenarioAgents`, `OpenOrder`, and the package-private `OrderTracker` and `PositionBook` |
| `simulator-connector` | `com.soliscode.simulator.connector` | `ArtioConnectorBootstrap`, `ArtioMarketConnector`, `ArtioSessionSender`, `SessionSender`, `FixOutboundMessage`, `Reconnector`, `ReconnectPolicy`, `ReconnectScheduler`, `SessionRole`, `SubscriptionConfirmPolicy`, `SubscriptionRequestMode`, `ArtioInitiationException`, and the package-private `ArtioInboundSessionHandler` and `InboundMarketDataDecoder`. Generated FIX codecs are in `com.soliscode.simulator.connector.artiogen` (see [build-and-test.md](build-and-test.md#fix-codec-generation)) |
| `simulator-config` | `com.soliscode.simulator.config` | `Scenario`, `ScenarioLoader`, `ScenarioException`, `Deployment`, `DeploymentLoader`, `DeploymentException`, `AgentKind`, `KindParameters`, `SeedSource`, and the package-private `Documents` and `Durations` |
| `simulator-controller` | `com.soliscode.simulator.controller` | `FundamentalEngine`, `FundamentalParameters`, `ScenarioFundamentals`, `SimulationClock`, and the package-private `FundamentalProcess` |
| `simulator-app` | `com.soliscode.simulator.app` | `ScenarioRunner`, `LocalScenario`, `MarketLink`, `ArtioMarketLink`, `RunSummary`, `StopSignal`, `ScenarioRunException`, and the package-private `FillTally` |
| `simulator-cli` | `com.soliscode.simulator.cli` | `SimulatorMain` (the entry point), `SimulatorCli` |
| `simulator-control` | `com.soliscode.simulator.control` | Reserved: no sources (T-0156) |
| `simulator-metrics` | `com.soliscode.simulator.metrics` | Reserved: no sources (T-0156) |
| `simulator-report` | `com.soliscode.simulator.report` | Placeholder: `package-info.java` only |
| `simulator-dashboards` | `com.soliscode.simulator.dashboards` | Reserved: no sources (T-0156) |
| `simulator-integration-test` | `com.soliscode.simulator.integration.test` | No main sources (T-0156). The tests are in `src/test`, package `...integration.test.topologya` |

Some `package-info.java` and POM descriptions run ahead of the code. Names they mention
that do not exist as classes today: `AgentFactory`, `LatencyApplier`,
`ExecutionAlgoAgent`, `EventTimeline`, `AgentRegistry`, `MarketLauncher`,
`SimulatorAeronRegistry`. The kernel's `package-info.java` also says the mailbox is a
JCTools `SpscArrayQueue`, but `AgentKernel` uses `MpscArrayQueue`.

## Naming

| Element | Convention | Enforced by |
|---------|------------|-------------|
| Types | PascalCase, no `I` prefix, no `Impl` suffix | Checkstyle `TypeName` (pattern is PascalCase only, the prefix and suffix are convention) |
| Methods | camelCase | Checkstyle `MethodName`, and `TestMethodName` for test methods |
| Parameters, locals, fields | camelCase | `ParameterName`, `LocalVariableName`, `MemberName` |
| Constants | `UPPER_SNAKE_CASE` | `ConstantName` |
| Loggers | `private static final Logger LOG` | `ConstantName` also allows `log`, but every logger in the code is `LOG` |
| Accessors | Record style, no `get` prefix: `agent.id()`, `connector.state()`, `scheduler.currentTime()` | Convention |
| Units in names | Suffix the unit: `delayNanos`, `limitPriceTicks`, `POLL_JOIN_TIMEOUT_MS`, `errorWindowNanos` | Convention |
| Exceptions | `<Subject>Exception`, unchecked, `final`, with `serialVersionUID` | Convention |

### Constructor parameters end in `Arg`

Checkstyle's `HiddenField` is on with its default settings, so a parameter may not have
the same name as a field of its class, constructors and setters included. The code's
answer is to suffix constructor parameters with `Arg`:

```java
public ArtioSessionSender(final Session sessionArg, final String compIdArg, final Lock libraryLockArg) {
    this.session = Objects.requireNonNull(sessionArg, "session");
    this.compId = Objects.requireNonNull(compIdArg, "compId");
    this.libraryLock = Objects.requireNonNull(libraryLockArg, "libraryLock");
}
```

This holds across modules, enums included (`Side(final char wireValueArg)`), and in test
helpers. The message passed to `requireNonNull` is the plain field name, without `Arg`.

Ordinary method parameters keep natural names unless they would hide a field. Where they
would, the code picks a different word rather than adding `Arg`:

- `TrackedOrder.fill(final long newCumQty, final long newLeavesQty)`
- `Scenario.instrument(final String instrumentId)`, because the record has an `id` component
- `BootstrapConfig.withReconnectPolicy(final @Nullable ReconnectPolicy policy)`

Record canonical parameters are the component names, which is allowed. Records validate in
a compact constructor.

## `final` parameters, fields, and classes

- **Parameters** of methods, constructors, `catch` clauses, and for-each loops are `final`
  (Checkstyle `FinalParameters`). Abstract and interface method parameters are not, and
  neither are lambda parameters or try-with-resources variables.
- **Local variables** are declared `final` wherever they are not reassigned. This is a
  habit of the code, no rule enforces it.
- **Fields** are `private final` unless they have to change. Mutable fields are the
  exception and usually carry a comment saying which thread touches them. There are no
  public static non-final fields.
- **Classes** are `final` unless designed for extension. Checkstyle `FinalClass` forces
  it for classes with only private constructors. The extension points are explicit:
  `Agent`, `TradingAgent`, `LiquidityProviderAgent`, `LiquidityTakerAgent` are abstract,
  and `MarketMakerAgent`, `MomentumAgent`, `ValueAgent` are left non-final.
- **Utility classes** are `final` with a private constructor written `private Foo() { }`
  (`HideUtilityClassConstructor`). Examples: `ScenarioLoader`, `Documents`, `AgentDriver`.
- Visibility is as narrow as it can be. Classes used by one package are package-private
  (`ArtioInboundSessionHandler`, `OrderTracker`, `PositionBook`, `Documents`).
  Members exposed only for tests are package-private with a comment saying so, for
  example `ArtioConnectorBootstrap.libraryLock()`.

## Value types

- **Records** for immutable values: events, requests, contexts, configuration, results.
  Collections are defensively copied in the compact constructor, and invariants are
  checked there:

  ```java
  public MarketDataEvent {
      Objects.requireNonNull(instrument, "instrument");
      Objects.requireNonNull(bids, "bids");
      Objects.requireNonNull(asks, "asks");
      bids = List.copyOf(bids);
      asks = List.copyOf(asks);
  }
  ```

- **No arrays in records.** ErrorProne's `ArrayRecordComponent` is an error in the
  modules where ErrorProne runs, and no record anywhere in the code has an array component.
- **"Wither" methods** on configuration records return a modified copy:
  `BootstrapConfig.withReconnectPolicy(...)`, `ScenarioRunner.Options.withStepNanos(...)`.
  A static `defaults()` gives the starting point.
- **Sealed interfaces** for closed sets: `Event`, `FixOutboundMessage`, `KindParameters`.
  Each has an explicit `permits` list (Checkstyle `SealedShouldHavePermitsList`), and
  consumers use an exhaustive `switch` with no `default` branch, so adding a variant is a
  compile error until every consumer handles it (`Agent.accept`, `ArtioSessionSender.encode`).
- **Enums that mirror FIX** carry the wire value and a lookup: `Side.BUY('1')`,
  `wireValue()`, `Side.fromWire(char)`. The same shape is used for `OrderType`,
  `TimeInForce`, and `ExecType`.
- **Nested types** group a type with what belongs to it: `MarketDataEvent.DepthLevel`,
  `ScenarioException.Problem`, `ArtioConnectorBootstrap.SessionEndpoint` and
  `BootstrapConfig`, `Scenario.InstrumentSpec`, each agent's `Parameters` record.
- `AgentId` is a hand-written final class with `equals`, `hashCode`, and `toString`
  rather than a record. `ClOrdId` is a record.

Prices and quantities are `long` throughout: prices in integer ticks (`priceTicks`,
`limitPriceTicks`), quantities in shares, times in nanoseconds of simulated time. Only the
connector turns ticks into the decimal prices of the wire (`PriceGrid`, T-0086).

## Nullness

- Annotations are JSpecify's: `org.jspecify.annotations.Nullable` and `NullMarked`.
- Everything is non-null unless marked `@Nullable`. Four packages state this with
  `@NullMarked` in `package-info.java`:

  | Package | `@NullMarked` |
  |---------|---------------|
  | `com.soliscode.simulator.agent.api` | yes |
  | `com.soliscode.simulator.kernel` | yes |
  | `com.soliscode.simulator.connector` | yes |
  | `com.soliscode.simulator.config` | yes |
  | all others | no |

  NullAway runs on every module's main sources (T-0156), configured by soliscode-parent with
  `AnnotatedPackages=com.soliscode,org.soliscode`, so it treats all simulator code as annotated
  whether or not the package says `@NullMarked`. It runs in JSpecify mode: `Map.get`,
  `Map.remove`, `Deque.poll` and the like return `@Nullable`, so a lookup whose key is known to
  be present says so (`Objects.requireNonNull(map.get(id), ...)`) or is restructured so the value
  is in hand, and unboxing a `@Nullable` wrapper is a finding. An array that holds nulls is
  declared `@Nullable T[]`. Test sources are not checked.
- `@Nullable` goes on fields, parameters, return types, record components, and type
  arguments:

  ```java
  @Nullable private MediaDriver mediaDriver;
  public void requestStop(final AgentId target, final @Nullable String reason) { ... }
  private final LongFunction<@Nullable ArtioMarketConnector> connectorByLong;
  ```

  On a field or method the annotation leads the declaration, on a parameter it follows
  `final`.
- Constructor arguments that must not be null are checked with
  `Objects.requireNonNull(xArg, "x")`.
- A `@Nullable` volatile field is read once into a `final` local before it is tested and
  used. NullAway requires it, and it is also the correct way to read a volatile:

  ```java
  final Thread t = pollThread;
  if (t == null) {
      return true;
  }
  ```

- A "not found" result is `null` with a `@Nullable` return type (`OrderTracker.find`,
  `AgentKind.fromScenarioName`). `Optional` is not used.
- There is no `@SuppressWarnings` anywhere in the source.

## Javadoc and comments

- Doc comments are classic `/** ... */` Javadoc with `<p>` paragraphs, `{@code ...}`, and
  `{@link ...}`; `///` appears only on a few constants in three integration tests.
- The Javadoc gate (doclint `all`, warnings fail the build, since T-0156) requires a doc
  comment on every public and protected declaration in main code, enum constants and
  fields included, with `@param` for each parameter (and each record component), `@return`
  unless void, and `@throws` for each declared exception. A public class declares and
  documents its constructor rather than leaving the default one.
- Every Java file, main and test, starts with the copyright header:

  ```java
  /*
   * Copyright 2026 Evan Bergstrom
   * SPDX-License-Identifier: Apache-2.0
   */
  ```
- Every top-level type has a class comment. It says what the type is for, then its
  threading rule if it has one ("Not thread-safe. One instance per Artio session, owned by
  the library poll thread."), and cites the ADR, feature requirement, or task behind a
  non-obvious choice (`ADR-004`, `F-002 R-08`, `T-0025`).
- Records document their components with `@param` tags in the record's comment.
- Methods get a comment when the name does not say everything. Trivial accessors are left
  bare. One-line comments use the single-line form: `/** Signed position: positive long, negative short. */`.
- Inline comments explain why, not what, and often record what would go wrong otherwise.
- Long classes are divided with banner comments of this form:
  `// ---- Drain loop -------------------------------------------------------`
- `TODO` is allowed. `FIXME:`, `HACK:`, and `XXX:` fail Checkstyle (`TodoComment`).
- Empty blocks need a comment (`EmptyBlock` with `option=text`). An empty `catch` is only
  allowed if the variable is named `expected`, `ignore`, or `ignored`.

## Imports

Checkstyle `ImportOrder` sets the groups, each separated by a blank line and sorted
alphabetically within the group:

1. `java`
2. `javax`
3. `jakarta`
4. `net`
5. `org`
6. `com`
7. `quickfix`
8. anything else, which in practice is `io.aeron` and `uk.co.real_logic`
9. static imports, last

```java
import java.util.concurrent.locks.Lock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.connector.artiogen.builder.NewOrderSingleEncoder;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
```

No wildcard imports (`AvoidStarImport`), no unused or redundant imports. `javax.inject`
and `jakarta.inject` are banned outright. Six Spring annotations (`@Component`,
`@Service`, `@Repository`, `@Bean`, `@Autowired`, `@Scheduled`) may be imported only in
`simulator-app`, `simulator-cli`, and `simulator-integration-test`. No file imports any of
them today.

Static imports are used in tests for AssertJ's `assertThat` family and nowhere in
production code. `Mockito` and `Awaitility` are called through the class name.

## Class layout

Checkstyle `DeclarationOrder` fixes the order: static fields, then instance fields, then
constructors, then methods, each by descending visibility. Constructors are kept together
(`ConstructorsDeclarationGrouping`). Nested types usually go last, but `InnerTypeLast` is
off. One top-level type per file, named after the file.

Other structural rules that show in the code: braces on every `if`, `else`, `for`,
`while`, and `do` (`NeedBraces`), `} else {` and `} catch (...) {` on one line
(`RightCurly`), `@Override` wherever it applies (`MissingOverride`), uppercase `L` on long
literals (`UpperEll`), at most four checked exceptions in a `throws` clause.

## Data structures

| Where | Structure | Why |
|-------|-----------|-----|
| Agent trading state (`TradingAgent`, `PositionBook`, `MomentumAgent`, `ValueAgent`) | Primitive arrays indexed by the agent's instrument index: `long[] position`, `long[][] bidPrices`, `int[] bidLevels`, `double[] estimate` | Updating state on a fill or market-data event allocates nothing ([ADR-002](../system/decisions/002-concurrency%20model.md)) |
| Symbol to instrument index (`TradingAgent`) | Agrona `Object2IntHashMap<String>` with a missing value of `-1` | Open addressing, no boxing |
| Working orders (`OrderTracker`) | Two Agrona `Object2ObjectHashMap<ClOrdId, TrackedOrder>` lookups, a dense `TrackedOrder[]` with swap-remove, and an array-backed pool of reusable `TrackedOrder` objects | No allocation once the tracker has grown to the agent's peak number of working orders |
| Agent mailboxes (`AgentKernel`) | Per agent, a JCTools `MpscUnboundedArrayQueue<Event>` for the must-deliver lane (chunks of 1024) and an `MpscArrayQueue<Event>` of 1024 for the best-effort lane | Lock-free, several producer threads and one consumer. Best-effort is bounded and drops its oldest. Must-deliver must never drop or block, so it grows |
| Scheduler queue (`DefaultScheduler`) | `java.util.concurrent.PriorityBlockingQueue` ordered by `(when, sequence)`. Cancellation is a flag checked at dequeue | Any thread may schedule, one thread runs |
| Agent registry, session routing | `ConcurrentHashMap` (`AgentKernel.agents`, `ArtioConnectorBootstrap.connectorBySessionId`) | Read from several threads |
| Market-data decode scratch (`InboundMarketDataDecoder`) | Reusable primitive arrays grown on demand: `byte[] entryType`, `long[] entryPrice`, `char[] symbol` | Steady-state decoding allocates only the returned event and its level lists |
| Outbound FIX encoders, inbound decoders | One pre-allocated instance per sender or handler, `reset()` before each use | Artio's flyweight model |
| Counters read across threads | `AtomicLong`, `LongAdder`, `AtomicBoolean` | Never `volatile x++`, which ErrorProne's `NonAtomicVolatileUpdate` rejects |
| Everything else | Plain `java.util`: `ArrayList`, `LinkedHashMap` where file order matters, `List.copyOf` and `List.of` for immutables | Configuration and assembly code is not on the hot path |

The hot-path rule is tested: `TradingAgentTest.shouldNotAllocateWhenApplyingReportsAndMarketData`
measures thread-allocated bytes while applying fills and market-data updates.

## Threading idioms

- A class comment says which thread owns the object's state. Agent state needs no locks,
  because the kernel runs one handler at a time per agent: what another thread reads is
  published (atomic, or written with release and read with acquire, T-0155), and the rest
  is plain fields.
- Locks are taken with `lock()` followed immediately by `try { ... } finally { unlock(); }`.
- Waiting is `LockSupport.parkNanos(...)` in a deadline loop. `Thread.sleep` is not used
  anywhere, in production or test code.
- `InterruptedException` handlers restore the flag with `Thread.currentThread().interrupt()`.
- Code that runs other people's code catches `Throwable` at the boundary, logs it, and
  carries on: `AgentKernel.dispatch`, `DefaultScheduler.runUntil`.
- Threads the code creates are named (`simulator-artio-poll`, `simulator-artio-timer`,
  `simulator-shutdown`) and, in the connector, daemon.

## Errors and validation

- Arguments are validated in the constructor and rejected with
  `IllegalArgumentException`. The message states the rule and the offending value:
  `"stepNanos must be positive, was: " + stepNanosArg`.
- Wrong state is `IllegalStateException`.
- Domain failures have their own unchecked exception: `ConnectorNotReadyException`,
  `ArtioInitiationException`, `ScenarioException`, `DeploymentException`,
  `ScenarioRunException`.
- The configuration loaders collect every problem before throwing, so one attempt reports
  them all. See [framework-patterns.md](framework-patterns.md#jackson-yaml-and-json-schema).
- `System.out` and `System.err` are banned in all code, by Checkstyle in main and test
  sources and by the architecture rule `noStandardStreams` in main classes. `SimulatorCli`
  takes its `PrintStream`s as parameters; `SimulatorMain` opens them on the process's file
  descriptors (`FileDescriptor.out`, `FileDescriptor.err`).

## Tests

- **Location and package.** Tests are in the same package as the code they test, under
  `src/test/java`, so they can reach package-private members.
- **Class names.** `<Subject>Test` for unit tests. A subject with several test classes
  adds what is covered: `ArtioMarketConnectorReconnectTest`,
  `ArtioSessionSenderLockingTest`, `AgentKernelFailureTest`. Integration tests are
  `<Scenario>SmokeTest`, plus `ConcurrentSendStressTest`.
- **Visibility.** Every test class and test helper is package-private and `final`:
  `final class AgentKernelSmokeTest`. Test methods are package-private `void`.
- **Method names.** camelCase, no underscores. About two thirds start with `should`
  (`shouldHoldLibraryLockWhileSending`, `shouldRejectTruncatedMessage`). The rest read as
  a sentence about the subject (`aSecondErrorWithinTheWindowFailsTheAgent`,
  `validateShouldListEveryProblemAndExitNonZero`). Checkstyle's `TestMethodName` holds a
  test method to plain camelCase, with no underscores.
- **Structure.** Arrange, act, assert, separated by blank lines. Fixtures are built in
  `@BeforeEach` and released in `@AfterEach`. There are no `@Nested` classes, no
  `@DisplayName`, and no `@Disabled` tests.
- **Assertions.** AssertJ only. Assertions that could be unclear on failure carry a
  description: `assertThat(lock.isLocked()).as("lock released after send").isFalse()`.
- **No `Thread.sleep`.** Checkstyle fails any file under `src/test` containing
  `Thread.sleep` (rule id `NoThreadSleepInTests`). Tests wait with Awaitility in the
  integration tests, or avoid waiting altogether by driving simulated time by hand.
- **Deterministic time.** Unit tests do not use the wall clock. They advance a
  `DefaultScheduler` with `runUntil(...)`, or use a hand-moved clock: `ManualClock`
  (controller), `DeterministicScheduler` (connector), or a `WallClockPacer.WallClock`
  the test supplies.
- **Hand-written test doubles first.** Most tests use small fakes that live beside them:
  `FakeConnector`, `FakeKernel`, `FakeKernelHandle`, `StubSessionSender`,
  `CapturingMailboxSink`, `RecordingTradingAgent`. Mockito is used only in
  `simulator-connector`, and only to stand in for Artio's `Session` class.
- **Test data.** YAML under test is usually an inline text block. Files that tests load
  are in `src/test/resources/scenarios` and `src/test/resources/deployments`. Temporary
  files use JUnit's `@TempDir`.
- **Tests that guard structure.** A few tests read source or POM files to hold an
  architectural rule in place: `ArtioSessionSenderLockingTest.onlyTheLockOwnersTouchTrySendAndPoll`
  scans the connector's sources, and `FundamentalEngineTest.agentCodeHasNoRouteToTheEngine`
  checks that the agent modules' POMs do not depend on `simulator-controller`.
- **Test code is checked.** Checkstyle runs on test sources with the same rules as main
  sources, and a test method is kept under the same complexity limits (cyclomatic 15,
  NPath 500). ErrorProne and NullAway skip `src/test`.

## How the static-analysis rules shape the code

| Rule | Tool | What it makes the code look like |
|------|------|----------------------------------|
| `HiddenField` | Checkstyle | Constructor parameters end in `Arg` |
| `FinalParameters` | Checkstyle | `final` on every parameter, `catch` variable, and for-each variable |
| `DeclarationOrder` | Checkstyle | Statics, fields, constructors, methods, in that order |
| `ImportOrder`, `AvoidStarImport`, `UnusedImports` | Checkstyle | The import layout above |
| `HideUtilityClassConstructor`, `FinalClass` | Checkstyle | `final` utility classes with `private Foo() { }` |
| `NoSystemOutErr` | Checkstyle | Logging through SLF4J everywhere; the command line writes to the streams it is given |
| `NoThreadSleepInTests` | Checkstyle | Awaitility or simulated time in tests |
| `NoSpringAnnotationsOutsideApp` | Checkstyle | Library modules stay free of Spring |
| `UncommentedMain` | Checkstyle | `main` only in classes named `*Main` or `*Application`: `SimulatorMain` |
| `CyclomaticComplexity`, `NPathComplexity`, `MethodLength` | Checkstyle | Long parsing and decision methods split into named private steps (T-0156) |
| `CopyrightHeader` | Checkstyle | The header at the top of every Java file |
| `noStandardStreams`, `noPackageCycles` and the other architecture rules | ArchUnit | No `System.out` or `System.err` in main classes; packages that do not use each other in a cycle |
| `SealedShouldHavePermitsList` | Checkstyle | Explicit `permits` on every sealed type |
| `NullAway` | ErrorProne | `@Nullable` on everything that can be null, copy-to-local before a null test, `requireNonNull` in constructors |
| `ArrayRecordComponent` | ErrorProne | `List` components, copied with `List.copyOf`, never arrays |
| `NonAtomicVolatileUpdate` | ErrorProne | `AtomicLong` and `LongAdder` for shared counters |
| `UnusedVariable` | ErrorProne | A value that must be received and ignored is assigned to a local named `unused`, as in `ArtioConnectorBootstrap.scheduleOnTimer` |
| `UnnecessarilyFullyQualified`, `RedundantControlFlow`, `BooleanLiteral` | ErrorProne | Imports instead of inline qualified names, no trailing `return` or `continue`, no `Boolean.TRUE` |

The ErrorProne rows apply to every module's main sources, where every other ErrorProne
check runs too, warnings included. See [build-and-test.md](build-and-test.md#static-analysis-gates)
for how the gates are switched on and which flags must not be used to get past them.

## Formatting

There is no formatter configuration in the repository. `.settings/` is in `.gitignore`,
and the Eclipse preference files present in a working copy hold compiler settings only.
Layout beyond what Checkstyle enforces follows the surrounding code: continuation lines
are indented 8 spaces or aligned with the opening parenthesis, and long parameter lists
put one parameter per line.

# Build and Test

How to build the simulator, run its tests, and get through its static-analysis gates.
All commands run from the repository root.

Related: [dependency-management.md](dependency-management.md),
[java-conventions.md](java-conventions.md),
[framework-patterns.md](framework-patterns.md).

## Prerequisites

| Need | Detail |
|------|--------|
| JDK 25 | The compiler is set to `--release 25`. |
| Maven | No wrapper is checked in, use an installed `mvn`. |
| The sibling market project, installed | The integration tests depend on a release of `com.soliscode:market-app`, the version `market.version` in the root POM gives (0.1.35), which comes from the market project checked out beside this one at `../market` and installed into `~/.m2` by its release script. See [The embedded market](#the-embedded-market). Nothing else needs it. |
| A release of the webui framework, and its shell built | `simulator-admin-ui` builds against a release of the framework, `com.soliscode.webui:*:${webui.version}` (0.1.3, set in the root POM), which Maven takes from the framework's local release repository, `~/.soliscode/maven-repo`, through a `webui-release` profile in `~/.m2/settings.xml` (the block is in the framework's `docs/consuming/README.md`, section 1). `AdminUiBrowserTest` in `simulator-integration-test`, which runs in every `verify`, runs the release's monolith, `webui-monolith-app:${webui.version}`, which the build copies to `target/webui/`, and serves the release's browser shell, built for the monolith on port 8090 in the release's source checked out from its tag at `~/.soliscode/webui-src/<version>` (`webui.dir`): see [The webui framework](#the-webui-framework). It fails naming the release and the commands for whichever is missing. Nothing is read from a webui checkout. |
| Google Chrome, and ports 8090 and 4174 free | `AdminUiBrowserTest` drives the admin interface in headless Chrome through Playwright for Java, which uses the installed Chrome and downloads no browser. The shell's gateway port is fixed when it is built, so the monolith runs on 8090 and the shell on 4174. |

No database, broker, or container is needed. Every test runs in a single JVM.

## Commands

| Goal | Command |
|------|---------|
| Compile everything and run the gates, without running tests | `mvn -Djacoco.check.skip=true -DskipTests install` |
| Build and test everything, integration tests included | `mvn -pl simulator-integration-test -am verify` |
| One module and what it depends on, with tests and the coverage check | `mvn -pl <module> -am install` |
| One module alone, against upstream jars already installed | `mvn -pl <module> install` |
| Checkstyle errors for one module | `mvn -pl <module> validate` (the parent's execution is `soliscode-checkstyle`, the simulator's `simulator-rules`) |
| One integration test class | `mvn -pl simulator-integration-test -Djacoco.check.skip=true -Dtest=<TestClass> -Dsurefire.failIfNoSpecifiedTests=false test` |
| Run the command-line tool | `mvn -q -pl simulator-cli exec:java -Dexec.mainClass=com.soliscode.simulator.cli.SimulatorMain -Dexec.args="validate path/to/scenario.yaml"` |

Notes on these:

- `-DskipTests` skips running tests but still compiles them, so type errors in test code
  are caught. That is why it is acceptable and `-Dmaven.test.skip=true` is not.
- The full run with integration tests takes roughly six to eight minutes.
- `simulator-integration-test` is the last module in the graph, so `-pl
  simulator-integration-test -am` builds every module that has code.
- "One module alone" uses whatever versions of the upstream modules are in `~/.m2`. If you
  changed an upstream module, install it first or use `-am`.
- `-Djacoco.check.skip=true` skips only the coverage threshold check. See [Coverage](#coverage).

## What runs in each phase

| Phase | What happens | Where configured |
|-------|--------------|------------------|
| `validate` | The enforcer and its gate guards, Checkstyle (the parent's rules, then the simulator's), and the licence gate, on every module. | The parent; `simulator-rules` in the root POM |
| `initialize` | JaCoCo `prepare-agent` puts its agent in front of `argLine`, which the root POM sets to the test JVMs' flags (`simulator.test.jvm.flags`). | The parent; the root POM's properties |
| `generate-sources` | In `simulator-connector` only: the FIX codecs are generated and added as a source root. | `simulator-connector/pom.xml` |
| `compile` | `javac --release 25`, with ErrorProne and NullAway on main sources in every module. | The parent, profile `error-prone` |
| `test` | Surefire runs the JUnit tests. The integration tests run here too: they are ordinary Surefire tests. | The parent |
| `prepare-package` | The architecture rules (ArchUnit), as a Surefire execution of their own. | The parent, profile `architecture` |
| `integration-test` | Failsafe runs any `*IT` class: today `PluginJarIT` in `simulator-admin-ui`, after `package` has built the jar it checks. Its JVM gets `soliscode.failsafe.argLine`, the same flags. | The parent, profile `soliscode-integration-test` |
| `verify` | The Javadoc gate, then JaCoCo's report and its `check`. | The parent |

## Module graph

Fifteen modules, all children of the root POM (`com.soliscode:simulator:0.1.0-SNAPSHOT`,
packaging `pom`). Arrows point from a module to what it depends on. Dotted arrows are
test-scope dependencies.

```mermaid
graph TD
    agentapi[simulator-agent-api] --> api[simulator-api]
    kernel[simulator-kernel] --> agentapi
    config[simulator-config] --> agentapi
    connector[simulator-connector] --> agentapi
    agentscore[simulator-agents-core] --> agentapi
    agentscore --> config
    agentscore -.-> kernel
    controller[simulator-controller] --> agentapi
    controller --> config
    controller --> control[simulator-control]
    metrics[simulator-metrics] --> control
    report[simulator-report] --> control
    app[simulator-app] --> kernel
    app --> agentscore
    app --> connector
    app --> config
    app --> controller
    app --> metrics
    cli[simulator-cli] --> app
    cli --> config
    cli --> report
    it[simulator-integration-test] -.-> cli
    it -.-> app
    it -.-> connector
    it -.-> kernel
    it -.-> agentscore
    it -.-> controller
    it -.-> config
    it -.-> marketapp[market-app, sibling project]
    adminui[simulator-admin-ui] -.-> webui[webui framework release, provided]
    dashboards[simulator-dashboards]
```

| Module | State | Contents |
|--------|-------|----------|
| `simulator-api` | Placeholder | No sources (T-0156). Meant for shared domain types. |
| `simulator-agent-api` | Implemented | The agent base class, events, requests, and the `MarketConnector`, `KernelHandle`, and `MailboxSink` interfaces. No tests of its own. |
| `simulator-kernel` | Implemented | Scheduler, per-agent mailboxes, agent lifecycle, wall-clock pacing. |
| `simulator-agents-core` | Implemented | `TradingAgent` and the six agent kinds a scenario can name, the two RFQ kinds among them (T-0087). |
| `simulator-connector` | Implemented | FIX connectivity over Artio. Generates the FIX codecs. |
| `simulator-config` | Implemented | Scenario and deployment YAML loaders and their JSON Schemas. |
| `simulator-controller` | Partly implemented | The fundamental-value engine. The rest of the controller is not written. |
| `simulator-app` | Partly implemented | Runs a scenario in one process (`ScenarioRunner`, `LocalScenario`). It declares Spring Boot starters, kept by decision for logging and for the application the ADRs intend, but contains no Spring application. |
| `simulator-cli` | Implemented | `SimulatorCli` with `validate` and `run`. |
| `simulator-control` | Placeholder | No sources (T-0156). Meant for control-plane SBE schemas. |
| `simulator-metrics` | Placeholder | No sources (T-0156). |
| `simulator-report` | Placeholder | `package-info.java` only. |
| `simulator-dashboards` | Placeholder | No sources (T-0156). No dashboards, no test. |
| `simulator-integration-test` | Implemented | End-to-end tests against the embedded market. No main sources (T-0156). |

Two layering rules are held in place by tests rather than by the build:
`simulator-agents-core` and `simulator-agent-api` must not depend on
`simulator-controller` (`FundamentalEngineTest.agentCodeHasNoRouteToTheEngine`), and only
`ArtioConnectorBootstrap` and `ArtioSessionSender` may call `trySend` or
`FixLibrary.poll` (`ArtioSessionSenderLockingTest`).

## FIX codec generation

`simulator-connector` generates its FIX 4.4 encoders and decoders at build time. Nothing
generated is checked in: `.gitignore` excludes `**/generated-sources/`.

| Item | Value |
|------|-------|
| Generator | Artio's `uk.co.real_logic.artio.dictionary.CodecGenerationTool`, run as a forked `java` process by `exec-maven-plugin` (3.7.0, from the parent), execution `generate-fix-codecs`, phase `generate-sources` |
| Input | `simulator-connector/src/main/resources/fix/FIX44.xml` |
| Output directory | `simulator-connector/target/generated-sources/codec/` |
| Output package | `com.soliscode.simulator.connector.artiogen`, set by the system property `fix.codecs.parent_package`. Encoders are in `.artiogen.builder`, decoders in `.artiogen.decoder`, field enums in `.artiogen` itself. The name is what the parent's coverage and architecture gates leave out (T-0156) |
| Classpath | The module's compile classpath, which supplies the tool through `artio-codecs` |
| JVM flags | `--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED`, `--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED`, `--sun-misc-unsafe-memory-access=allow` |
| Added to the build by | `build-helper-maven-plugin` 3.6.0, execution `add-generated-codec-sources` |

The generator runs on every build of the module. The generated code is exempt from the
gates: the connector's Checkstyle configuration excludes `**/generated-sources/**` and
`**/codec/**`, and ErrorProne is given `-XepDisableWarningsInGeneratedCode` and an
excluded-paths pattern covering `generated-sources`.

To change which FIX messages or fields are available, edit `FIX44.xml` and rebuild the
module. The hand-written code imports only a handful of the generated classes:
`NewOrderSingleEncoder`, `OrderCancelRequestEncoder`, `OrderCancelReplaceRequestEncoder`,
`MarketDataRequestEncoder`, `ExecutionReportDecoder`, `OrderCancelRejectDecoder`,
`MarketDataSnapshotFullRefreshDecoder`, `MarketDataIncrementalRefreshDecoder`,
`MarketDataRequestRejectDecoder`, and in tests the decoders matching the four encoders.

An IDE needs `target/generated-sources/codec` on the source path. Run
`mvn -pl simulator-connector -am generate-sources` or any full build first if the IDE
reports the `codec` package missing.

There is no SBE code generation, and no module has SBE schemas.

## Static-analysis gates

The build inherits [soliscode-parent](https://gitlab.com/soliscode/soliscode-parent) 0.1.19 (T-0156),
the shared SolisCode build, which sets Java 25, every plugin version, and the gates below. Each gate is
fixed in the parent so that no property, flag or child configuration turns it off or narrows it: a
child's attempt fails the build at `validate` with a message naming the parent's "What a child cannot
change" (its `docs/design/reference/build-and-test.md`), and so does `-Dcheckstyle.skip=true`, which the
parent's execution ignores. A finding from any gate is treated as a compile error. The rules below
restate the "Static-Analysis Gates" section of [`CLAUDE.md`](../../../CLAUDE.md), which is the
authority; the parent's user guide (`docs/guide/` in its repository) explains each gate and its
messages.

### What runs where

| Gate | Phase | Modules | What |
|------|-------|---------|------|
| Enforcer | `validate` | All | Java 25 and Maven 3.9 or later; dependency convergence and `requireUpperBoundDeps` (every scope); no duplicate classes; no dynamic versions; banned artifacts: `commons-logging`, `log4j:log4j`, JUnit 4 and Vintage, Joda-Time, `javax.*` Java EE APIs, the `system` scope. A guard execution also refuses a child's change to any gate's configuration |
| Checkstyle (plugin 3.6.0, engine 13.4.2) | `validate` | Every module with main or test sources | The parent's rules (`soliscode/checkstyle.xml` in `soliscode-build-tools`), main and test sources: the copyright header, naming (test methods too, plain camelCase), imports, `final` parameters, no hidden fields, no `System.out`/`System.err`, no `Thread.sleep` in tests, and per method cyclomatic complexity at most 15, NPath at most 500 and length at most 200 lines |
| Checkstyle, the simulator's rules | `validate` | The same | [`config/checkstyle/simulator-rules.xml`](../../../config/checkstyle/simulator-rules.xml), execution `simulator-rules`: no `javax.inject`/`jakarta.inject`, and Spring's stereotype, `@Bean`, `@Autowired` and `@Scheduled` only in `simulator-app`, `simulator-cli` and `simulator-integration-test` |
| Licences | `validate` | Every module with main or test sources | Every dependency, in every scope, transitive ones included, names an OSI-approved licence in its POM |
| ErrorProne 2.52.0 and NullAway 0.14.3 | `compile` | Every module with a `.errorprone` file: all ten with main code, since T-0156 | Every ErrorProne check at its default severity, warnings included (`failOnWarning`), on main code (test sources are not checked); NullAway over `com.soliscode` and `org.soliscode`, in JSpecify mode (so `Map.get` and the like return `@Nullable`). Generated sources under `target/generated-sources` are left out |
| Architecture (ArchUnit) | `prepare-package` | Every module with main code | Eight rules on main classes in the `com.soliscode` packages: no package cycles, no standard streams, no `java.util.logging`, no generic exceptions created, no field injection, no Joda-Time, no use of another package's `internal` package, no test code in main |
| Javadoc | `verify` | Every module with main code | doclint `all` with `failOnWarnings`, `show` protected: every public and protected declaration has a doc comment, with its `@param`, `@return` and `@throws` |
| Coverage (JaCoCo 0.8.16) | `verify` | Every module with main code | Line coverage at least the module's own `jacoco.minimum.coverage`, set in its POM, and at most 3 missed complexity units in any one method. Skipped with `-Djacoco.check.skip=true` |

A module opts in to ErrorProne and NullAway by having an empty file named `.errorprone` in its root
directory, as the parent requires of every module with main code; ErrorProne needs the JDK compiler
packages opened in Maven's own JVM, which [`.mvn/jvm.config`](../../../.mvn/jvm.config) does. To see
which modules are opted in:

```bash
ls -a simulator-*/.errorprone
```

Every Java file starts with the copyright header (the user's decision on T-0156):

```java
/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
```

The simulator adds no Checkstyle suppression, no `@SuppressWarnings` on main code, and no exclusion
from any gate. Two consequences of the parent's rules shaped the code:

- The command line's entry point is `com.soliscode.simulator.cli.SimulatorMain`, since Checkstyle allows
  a `main` method only in a class named `*Main` or `*Application`; it opens standard output and standard
  error on the process's file descriptors and passes them to `SimulatorCli.execute`, which writes only to
  the streams it is given, so no class uses `System.out` or `System.err` (the user's decision on T-0156).
- `commons-logging`, which `spring-core` 7 depends on, is excluded from the one managed `spring-core`
  entry in the root POM, and `jcl-over-slf4j` carries its API to SLF4J at run time in `simulator-app`
  (the user's decision on T-0156, as the market did in its T-0475).

### Definition of done

Before calling any Java change complete:

1. Run `mvn -pl <touched-modules> -am validate compile`, with `-am` so upstream modules
   are validated too. If the change spans many modules, run
   `mvn -Djacoco.check.skip=true -DskipTests install` from the root instead.
2. Confirm zero new violations and zero new warnings. Passing unit tests is not a
   substitute, since most violations are caught before tests run.
3. A violation in code you did not touch is not a reason to skip a gate. See below.

To count ErrorProne findings in a build log, count the lines that carry its documentation
link. Findings are printed without a `[WARNING]` prefix, so searching for that misses them:

```bash
mvn -Djacoco.check.skip=true -DskipTests install 2>&1 | tee build.log
grep -c 'errorprone.info' build.log
```

### Flags that are never acceptable

None of these may be used without the user's explicit approval in the current session.
Approval given for one task does not carry over to another.

| Flag or construct | Why it is prohibited |
|-------------------|----------------------|
| `-Dcheckstyle.skip=true` | Silently locks in style debt, and later tasks inherit the shortcut. |
| `-Derrorprone.severity=WARN` | Demotes NullAway findings from gating errors to silent warnings. |
| `-Dmaven.test.skip=true` | Skips test compilation, which hides real type errors. `-DskipTests` only skips execution and is fine. |
| `<SuppressionSingleFilter>` for a specific source file | Per-file Checkstyle exemptions accrete forever. Reach for them last. |
| `@SuppressWarnings("NullAway")` or `@SuppressWarnings("checkstyle:...")` on production code | The same. Acceptable on tests only where the rule truly does not apply, such as `@TempDir` initialisation. |

The parent fixes every gate's configuration, so the first two flags have nothing to act on
here (the parent's Checkstyle execution sets `skip` false, and its compiler arguments are fixed).
The prohibition stands regardless: do not add a way to demote or narrow a check. The parent's own
list of flags never to use (its `build-and-test.md`, "Flags never to use") applies too: among them
deactivating its profiles (`-P '!checkstyle-main'` and the like).

### When a gate fires on code you did not touch

1. Stop and tell the user which gate, which file, and how many violations.
2. Offer three options: (a) fix in line, (b) file a focused clean-up task (a GitLab issue),
   (c) accept a narrow, time-boxed suppression.
3. The default recommendation is (b). If (c) is chosen, the suppression must be paired
   with a filed task whose acceptance criteria include removing it.

### A new module

Give it an empty `.errorprone` file in its root (the marker files are tracked in git), the
copyright header on each Java file, a doc comment on each public and protected declaration, and
build it; every gate applies to it from its first commit.

## Unit tests

Surefire 3.6.1 runs JUnit tests in every module that has them. Every test JVM, Surefire's and
Failsafe's, in every module, gets the flags in the root POM's `simulator.test.jvm.flags` (T-0156),
through `argLine` (Surefire, where JaCoCo's `prepare-agent` puts its agent in front) and
`soliscode.failsafe.argLine` (the parent's Failsafe execution, which runs without the agent):

```
--enable-preview --sun-misc-unsafe-memory-access=allow -XX:+EnableDynamicAgentLoading -Xshare:off
--add-exports java.base/jdk.internal.ref=ALL-UNNAMED --add-opens java.base/jdk.internal.misc=ALL-UNNAMED
--add-opens java.base/sun.nio.ch=ALL-UNNAMED --add-opens java.base/java.lang.reflect=ALL-UNNAMED
--add-opens java.base/java.lang=ALL-UNNAMED
```

The unsafe-memory flag and `jdk.internal` openings are for Agrona; `sun.nio.ch` is for Artio's
`FixEngine`, which the connector's lifecycle tests and the embedded market start; `java.lang` and
`java.lang.reflect` are for Spring's reflection in the embedded market. Until T-0156 the connector
and the integration tests each replaced the line with their own; one set for every module is what
the parent's coverage guard allows (it refuses a plain `<argLine>` that would drop the agent).

Run one class or method in a module with the usual Surefire selectors:

```bash
mvn -pl simulator-connector -Djacoco.check.skip=true -Dtest=ReconnectorTest test
mvn -pl simulator-kernel -Djacoco.check.skip=true -Dtest='AgentKernelFailureTest#aSecondErrorWithinTheWindowFailsTheAgent' test
```


## Integration tests

`simulator-integration-test` holds the end-to-end tests, all in the package
`com.soliscode.simulator.integration.test.topologya`. Each test starts the whole market
application inside the test JVM, logs the simulator's agents on over real FIX sessions on
loopback, and runs agents against it. Background is in
[F-004 Topology A smoke](../features/004-topology-a-smoke/design.md).

| Test class | Covers |
|------------|--------|
| `TopologyAEmbeddedMarketSmokeTest` | Order round-trips, market data, cancel and replace |
| `ReconnectSmokeTest` | Session drops and recovery |
| `FirstSubscribeSmokeTest` | A market-data request lost at first subscribe |
| `PostLogonWindowTest` | What the market answers in the instant after an order-entry logon, from a FIX client of the test's own |
| `OrderAtReadyTest` | An order sent the moment a connector is `READY`, after a logon and after a reconnect, is answered |
| `OrderEntryCheckResendTest` | The connector's check of order entry sent again before the market answers |
| `ClOrdIdsNeverRepeatTest` | No ClOrdID sent twice by a connector made again, or by two runs against one market |
| `ConcurrentSendStressTest` | Two threads sending through separate connectors against the live poll thread |
| `AgentBehavioursSmokeTest` | Market maker, momentum, and noise agents from a scenario file |
| `FundamentalValueSmokeTest` | Price discovery around the fundamental value |
| `TwoInstrumentSmokeTest` | Two instruments, both market-data request modes |
| `ScenarioRunSmokeTest` | `ScenarioRunner` and the `run` command end to end |
| `DeploymentSmokeTest` | Running under a deployment file |

### The embedded market

The market is a separate project, expected at `../market`. The integration-test POM
depends on it as an ordinary Maven artifact at test scope:

```xml
<dependency>
    <groupId>com.soliscode</groupId>
    <artifactId>market-app</artifactId>
    <version>${market.version}</version>
    <scope>test</scope>
</dependency>
```

`market.version` is set in the root POM to one of the market's releases (1.0.2 from
T-0056, 1.0.10 from T-0064, 1.0.13 from T-0068, the first whose parent POM names a webui release rather than its snapshot, 0.1.13 from T-0069, the same build renumbered: the market's releases `1.0.N` became `0.1.N` on 2026-10-20, its T-0268, so that versions starting `1.` are kept for public releases, 0.1.19 from T-0072, whose venue's memory is bounded for continuous running, as it is from 0.1.17, 0.1.22 from T-0079, the first to publish its settings, and 0.1.23 from T-0083, whose reports reach the session layer through a journal, so that a burst leaves none unanswered, 0.1.24 from T-0086, which holds prices to 9 decimals and takes instrument prices as decimal strings, and 0.1.27 from T-0087, whose RFQ is standard FIX 4.4 and invites every logged-on dealer to an instrument with no dealer list, and 0.1.28 from T-0131, which answers a `QuoteStatusRequest` with a session's open requests and quotes and what its disconnect ended, and 0.1.30 from T-0119, which takes RFQ lists, a request naming the dealer firms it asks, and every line of a list the same ones, 0.1.31 from T-0122, which names the dealer on each quote it shows a client under full disclosure, and 0.1.32 from T-0124, which trades a two-way request on the side the requester names, 0.1.33 from T-0134, a build-only release on soliscode-parent 0.1.8 and webui 0.1.2, with no change a caller sees, and 0.1.35 from T-0136, whose FIXT.1.1 market-data sessions log on with ResetSeqNumFlag=Y (soliscode/soliscode-market#455; 0.1.34 adds binary order entry, off by default, whose `market.order-entry.fixp.*` settings the bundles set or leave out)). Maven resolves it, and the market modules it pulls in at the same version, from
`~/.m2`. A release gets there when the market project's release script installs it; the
releases, and what each changes for a caller, are listed in `../market/RELEASES.md`.
**Moving to a new release of the market:**

1. Read what the release's entry in `../market/RELEASES.md` changes for a caller, and its
   "Settings" section (from 0.1.22): the settings added, removed, renamed, or whose default
   changed.
2. Change `market.version`, and `launch.release` in every bundle under `scenarios/` that
   names one (`BundleReleasesTest` fails until they agree). `spring.boot.version` must equal
   the release's.
3. Run `validate` on each bundle that launches the market. It refuses each setting the new
   release lists that the bundle's `market.yaml` neither sets nor names under `left-out:`,
   with the release's default, and each it sets or names that the release does not have
   (F-010 R-06a). Decide each one for the bundle, and write the reason where it is not
   obvious: a new setting is set, often to the release's default, or left out with why; a
   gone one is removed. A setting whose default changed is already pinned, so the bundle's
   market does not change; read the release's reason and decide whether it should.
4. Do the same for the tests' `simulator-integration-test/src/test/resources/market/market.yaml`,
   which `UpCommandTest` and `AdminUiBrowserTest` launch with; those tests and
   `BundleReleasesTest.everyBundleThatLaunchesTheMarketSetsEverySetting` fail, listing the
   settings, until it and the bundles are brought up to date.
5. If `FixpSchemasMatchMarketTest` fails, the release changed one of the FIXP schemas (T-0138):
   copy it from the release's `market-session` jar (`sbe/`) into
   `simulator-connector/src/main/sbe/`, record its new checksum in `FixpSchemasTest` and the
   F-003 design ("Codecs and the schema files"), and move the code with it.
6. Run the full `verify`.

**The order-entry latency runs** (T-0138, F-003 AC-86) are on demand, about 15 minutes:
`mvn -pl simulator-integration-test -Djacoco.skip=true -Dlatency.run=true -Dsimulator.test.extra.flags=-Xmx4g -Dtest=OrderEntryLatencyTest -Dsurefire.failIfNoSpecifiedTests=false test`.
`simulator.test.extra.flags`, empty by default, follows the shared test flags in `argLine`; the
figures go to `simulator-integration-test/target/latency/order-entry.csv`, and the means over the
runs into the F-003 design's "Latency" table.

Besides embedding the market, the integration tests start it as a separate process
(`UpCommandTest`, T-0057), from the release's executable jar,
`~/.m2/repository/com/soliscode/market-app/<release>/market-app-<release>-boot.jar`. The
build passes `market.version` and the local repository to the tests as system properties.
The market's release script installs the jar with the rest. Until T-0056 the tests used the market's snapshot, whatever was last installed, which
changed under them several times a day.

[`TopologyAFixture`](../../../simulator-integration-test/src/test/java/com/soliscode/simulator/integration/test/topologya/TopologyAFixture.java)
does the embedding:

1. Allocates three free ports (order entry, market data, drop copy) by binding
   `ServerSocket(0)` and closing it (`FreePort`).
2. Boots the market with `new SpringApplicationBuilder(MarketApplication.class)
   .profiles("topology-a").web(WebApplicationType.NONE).run(args)`.
3. The `topology-a` profile makes Spring load
   [`application-topology-a.yml`](../../../simulator-integration-test/src/test/resources/application-topology-a.yml)
   from this module's test resources on top of the market's own configuration. Ports are
   passed as command-line arguments (`--market.order-entry.port=...`), because
   command-line arguments outrank the profile file. So are the market's readiness file
   (`market.readiness-file`), its Artio and Aeron working files (`market.work-dir`), its
   end-of-day output, and its drop-copy store, all in one `simulator-venue-*` directory in
   the temporary folder that the fixture removes when it closes (T-0064).
4. Opens the market for trading through its `MarketStateManager` bean. The market is started
   with `--market.clock.start=2026-01-05T12:00:00Z` and `--market.clock.anchor=<now>`, so its
   clock reads a fixed moment inside a trading day and runs at real speed from there, and
   the tests do not depend on the time of day they run at. Then waits with
   Awaitility for the readiness file, which the market writes once it takes logons
   (release 1.0.4). An open port is not that signal: the acceptors bind before recovery
   is complete.
5. Creates an `ArtioConnectorBootstrap`, an `AgentKernel` on a `DefaultScheduler`, and
   split-mode connectors for the agents, waiting for each to reach `READY`.
6. On `close()`: stops agents, disconnects connectors, closes the market's Spring
   context, closes the bootstrap, shuts the thread pool down, and removes the venue's
   directory.

What `application-topology-a.yml` configures:

- Four instruments, with prices as decimal strings (release 0.1.24): `AAPL` and `MSFT` on
  a tick of 0.01, which most smokes trade, and `NICKEL` and `BOND` on ticks of 0.05 and
  1/256 (`DecimalPricesSmokeTest`), whose highest prices, 100 and 1,000, a tick count sent
  as a price would exceed. The fixture's connectors price on the same ticks
  (`TopologyAFixture.PRICES`). MSFT alone has a full daily schedule with an opening cross at
  09:30:00 and its open at 09:30:01, for `TradingPhasesSmokeTest` (T-0088); every time is given,
  as release 0.1.24 does not default a missing one (the market's T-0338). The time zone is set to UTC, so that the fixture's clock,
  12:00 UTC, is inside the default trading day; release 0.1.24's default is New York.
  Its notional risk limits are off: no smoke tests them, and 0.1.24 refused a market order
  before the first trade while one was set (the market's T-0323, fixed in 0.1.25).
- Three firms (ids 10, 11, 12), one per agent, with order-entry sessions
  `SIM_AGENT1.OE`, `SIM_AGENT2.OE`, `SIM_AGENT3.OE`. Separate firms so that orders can
  cross without triggering self-match prevention.
- Three market-data sessions `SIM_AGENT1.MD` to `SIM_AGENT3.MD`. The market's CompID is
  `MARKET`.
- In-process transport, in-memory stores, persistence and metrics off, incremental market
  data on.
- `spring.autoconfigure.exclude` for the JDBC and JPA auto-configurations, by their Spring
  Boot 4 class names.
- `spring.config.import: classpath:application-features-full.yml`, a file this repository
  does not contain, so it has to be supplied by the market's jars.

The fixture knows three agents. A scenario file that asks for more fails in
`TopologyAFixture.assemble`.

### The webui framework

The admin interface (`simulator-admin-ui`, F-010) is built on the webui framework, a separate project. Since T-0068 the simulator uses one of its releases, named in the root POM:

```xml
<webui.version>0.1.3</webui.version>
<webui.dir>${user.home}/.soliscode/webui-src/${webui.version}</webui.dir>
```

A release (`0.1.N`, listed in the framework's `RELEASES.md` and tagged `v0.1.N`) never changes once published, so work in progress in the framework cannot break this build, as it did on 2026-10-16 when `AdminUiBrowserTest` followed the checkout at `../webui`. Three things come from the release:

1. **The jars.** `simulator-admin-ui` depends on `webui-datasource-spi` and `webui-common` (provided) and `webui-datasource-tck`, `webui-plugin-host`, and `webui-metadata` (test), all at `${webui.version}`. Releases are published to a Maven repository on this machine, `~/.soliscode/maven-repo`, not to `~/.m2`; Maven finds it through this profile in `~/.m2/settings.xml`, so that no POM here names a location:

   ```xml
   <profile>
     <id>webui-release</id>
     <repositories>
       <repository>
         <id>webui-release</id>
         <url>file://${user.home}/.soliscode/maven-repo</url>
         <releases><enabled>true</enabled></releases>
         <snapshots><enabled>false</enabled></snapshots>
       </repository>
     </repositories>
   </profile>
   ```

   with `<activeProfile>webui-release</activeProfile>`. Every release carries sources and javadoc jars, so an IDE shows the SPI's contracts without the old `-P consumer-artifacts` install.
2. **The monolith.** `simulator-integration-test` copies `com.soliscode.webui:webui-monolith-app:${webui.version}`, the release's executable jar, to `target/webui/` with `dependency:copy` in `process-test-resources`, and passes its path to the test as `webui.monolith.jar`. It is not a dependency, so it is never on the test classpath.
3. **The browser shell.** The shell is not a release artifact: its gateway URL is fixed when it is built. It is built from the release's source, checked out from the tag as a worktree of any webui checkout, never from what a checkout has on it (`buf` must be on the path):

   ```bash
   git -C ~/dev/soliscode-webui worktree add --detach ~/.soliscode/webui-src/0.1.3 v0.1.3
   cd ~/.soliscode/webui-src/0.1.3 && pnpm install --frozen-lockfile \
       && SC_CLIENT_VERSION=0.1.3 VITE_SWP_URL=ws://localhost:8090/swp pnpm build
   ```

   `AdminUiBrowserTest` serves `client/apps/demo/dist` there with that worktree's `vite preview`, and asks it over HTTP/1.1: 0.1.2's never answers the h2c upgrade an HTTP/2 client sends over plain http.

The data-source SPI version is separate from the release: `solis.spi.version` in `simulator-admin-ui/pom.xml` (0.5.0) is written into the plugin jar's manifest and must equal what `SimulatorDataSourcePlugin.descriptor()` returns, which `PluginJarIT` checks. Releases 0.1.2 and 0.1.3 carry SPI 0.6.0; a plugin loads on a host of the same major and an equal or later minor, so the plugin stays at 0.5.0, which it needs nothing beyond.

The action SPI has its own version too: `solis.action.spi.version` (1.0.0), written into the manifest as `SolisCode-Action-SPI-Version`, must equal `SimulatorCommandPlugin.ACTION_SPI_VERSION`, which `PluginJarIT` checks. Release 0.1.3 made it 1.0.0 (webui#355): `ActionPlugin` and `Plugin` moved from `com.soliscode.webui.plugin.spi` to `com.soliscode.webui.datasource.spi`, the service file with them, and the conformance kit from `com.soliscode.webui.datasource.spi.tck` to `com.soliscode.webui.test.datasource`. A 1.0 host refuses a 0.1.0 declaration and a jar that still ships `META-INF/services/com.soliscode.webui.plugin.spi.ActionPlugin`, which `PluginJarIT` also checks. A renamed resource stays in `target/classes` until the module is cleaned, so a checkout built against 0.1.2 still has the old file there; the shade plugin's filter leaves it out of the plugin jar, so a build without `clean` is safe (T-0135). The filter can go at the action SPI's next major.

**Moving to a new release** is a change to `webui.version`, after reading what the framework's `RELEASES.md` says changes for a caller, then the worktree and shell build above for the new tag, then the full `verify`. If the release changes the SPI version, `solis.spi.version` and the plugin's descriptor change with it; if it changes the action SPI version, `solis.action.spi.version` and `SimulatorCommandPlugin.ACTION_SPI_VERSION` do. `mvn dependency:tree` should show every `com.soliscode.webui` artifact at the new version.

## Coverage

JaCoCo 0.8.16 instruments every Surefire run and writes `target/jacoco.exec` and a report per
module at `verify`. The parent's `check` runs in every module with main code and has two rules:
line coverage of at least `jacoco.minimum.coverage`, and at most 3 missed complexity units
(branches) in any one method, both under the module's own tests (the integration tests count for
nothing). Each such module sets `jacoco.minimum.coverage` in its POM, as the parent requires (it
fails `validate` without one): what its tests reached on the green build of T-0156, rounded down.
Raise it as the tests grow; never lower it to get a change through. Passing
`-Djacoco.check.skip=true` skips the check everywhere; it is the parent's one switch, and skips
nothing else. The install gate passes it because it runs no tests; a build that runs tests does not.

| Module | `jacoco.minimum.coverage` |
|--------|---------------------------|
| `simulator-agent-api` | 0.55 |
| `simulator-kernel` | 0.95 |
| `simulator-config` | 0.95 |
| `simulator-agents-core` | 0.96 |
| `simulator-connector` | 0.94 |
| `simulator-controller` | 0.99 |
| `simulator-report` | 0.97 |
| `simulator-app` | 0.91 |
| `simulator-cli` | 0.88 |
| `simulator-admin-ui` | 0.93 |

The generated FIX codecs are not in the connector's coverage figures, nor checked by the
architecture rules: both of the parent's gates leave out any class in a package with a part named
`generated`, `artiogen` or `jmh_generated`, and the codecs are generated into
`com.soliscode.simulator.connector.artiogen` (and `.artiogen.fix50sp2`) for that reason, as the
market's are. Until T-0156 the package was `...connector.codec`; the parent refuses a child's own
excludes. Artio also marks every generated class with an annotation named `Generated`, which JaCoCo
leaves out in any case.

## Running the command-line tool

There is no executable jar and no launcher script. `spring-boot-maven-plugin` is
version-managed in the root POM but no module applies it. Run the tool's main class
through Maven after an install:

```bash
mvn -Djacoco.check.skip=true -DskipTests install
mvn -q -pl simulator-cli exec:java \
    -Dexec.mainClass=com.soliscode.simulator.cli.SimulatorMain \
    -Dexec.args="validate path/to/scenario.yaml"
```

Commands, from `SimulatorCli`'s usage text:

```
simulator validate <scenario.yaml> [<deployment.yaml>]
simulator run <scenario.yaml> <deployment.yaml> [--step-ms <n>]
simulator run <scenario.yaml> --host <host> --oe-port <port> --md-port <port>
              [--market-comp-id <id>] [--session-prefix <text>] [--first-session <n>]
              [--step-ms <n>] [--md-requests per-instrument|combined]
```

| Exit status | Meaning |
|-------------|---------|
| 0 | The scenario is valid, or the run completed |
| 1 | A file is invalid, or the run could not start |
| 2 | The command line is wrong |

`validate` reads the files and connects to nothing. `run` needs a market that is already
up. It probes the market's ports first and fails with a message naming the port if one
does not answer. Details are in
[F-008 Running a scenario](../features/008-running-a-scenario/requirements.md) and
[F-009 Deployment configuration](../features/009-deployment-configuration/requirements.md).

`run` and `up` start Artio and Aeron inside the Maven JVM, which needs the flags F-008
gives for `MAVEN_OPTS`. `run` has been run this way against a market started by hand
(T-0060):

```bash
MAVEN_OPTS="--enable-preview --sun-misc-unsafe-memory-access=allow -XX:+EnableDynamicAgentLoading \
    --add-exports java.base/jdk.internal.ref=ALL-UNNAMED --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
    --add-opens java.base/sun.nio.ch=ALL-UNNAMED" \
mvn -q -pl simulator-cli exec:java -Dexec.mainClass=com.soliscode.simulator.cli.SimulatorMain \
    -Dexec.args="run path/to/scenario.yaml --host 127.0.0.1 --oe-port <port> --md-port <port>"
```

Standard output holds only the run summary. The tool's log goes to standard error: the
simulator's packages at INFO, every library at WARN. `-Dsimulator.log.level=DEBUG` and
`-Dsimulator.log.libraries=INFO` on the `mvn` line raise them without rebuilding, and
`-Dlogback.configurationFile=<file>` replaces the configuration altogether
([F-008 R-13](../features/008-running-a-scenario/requirements.md)). The configuration is
`simulator-cli/src/main/resources/com/soliscode/simulator/cli/logging.xml`, applied by
`SimulatorMain.main` only, so the tests that call `SimulatorCli.execute` keep their own
logging. `CommandLineOutputTest` runs `main` in a JVM of its own against the embedded
market and checks both streams.

Example scenario and deployment files are in
`simulator-integration-test/src/test/resources/scenarios/` and `.../deployments/`, and in
`simulator-config/src/test/resources/`.

## Known pitfalls

| Symptom | Cause | What to do |
|---------|-------|------------|
| ErrorProne findings seem absent from the log | They print with an `errorprone.info` link and no `[WARNING]` prefix | Count them with `grep -c 'errorprone.info'` |
| The compile fails with `IllegalAccessError: class com.google.errorprone.BaseErrorProneJavaCompiler … cannot access class com.sun.tools.javac.api.BasicJavacTask` | `.mvn/jvm.config` is missing or was changed: ErrorProne runs in Maven's own JVM | Restore it: its ten lines are the parent's guide's, "Getting started" |
| `validate` fails with "The … gate's execution … was changed by this project's configuration" | A module's POM configures a plugin the parent fixes (an `<argLine>`, Checkstyle `<excludes>`, a compiler argument) | Remove that setting; the message names what the parent fixes |
| `requireUpperBoundDeps` fails after a version bump | A dependency now asks for a newer version of something the root POM or a BOM pins | Raise the pin to the version the message names, with a comment saying who asks for it, as the root POM does for Agrona, SLF4J and the embedded market's Gson, Guava and PostgreSQL driver |
| JaCoCo warnings "execution data does not match" after a `-DskipTests` build | Classes were recompiled but the old `jacoco.exec` from an earlier test run is still there | Ignore. They are not code warnings |
| The JaCoCo report step fails with "Unknown block type" | An interrupted integration run left a corrupt `simulator-integration-test/target/jacoco.exec` | Delete that file and run again |
| The disk fills, and builds and tests fail for no reason in the code (`No space left on device`) | Until T-0048 the connector left a `simulator-artio-*` directory of about 40 MB in the temporary folder at every start, some 2.5 GB for each full `verify`. It now removes what it writes, and a full `verify` leaves nothing. Directories from before the fix, and from a run that was killed, stay | Delete `simulator-artio-*` and `simulator-aeron-*` in the temporary folder (`echo $TMPDIR`) while no simulator is running. `artio-engine-*`, `artio-session-*`, and `aeron-*` there come from runs of the market project. `fix-library-*` came from both: any Artio library left to its defaults makes one, as the simulator's did before the fix |
| Spurious logon timeouts in integration tests | The machine went to sleep during the run | Keep the machine awake and re-run |
| The compile fails with `NoSuchFieldError: ... JCCompilationUnit does not have member field ... endPositions` from `com.google.errorprone` | Maven runs on a newer JDK than 25, which ErrorProne does not support. Homebrew's `mvn` takes `JAVA_HOME` if set and `openjdk` (27 on 2026-11-16) if not, so a shell that does not read `~/.zshrc` (a script, an IDE, an agent's tool) gets 27 | Put `export JAVA_HOME=/opt/homebrew/opt/openjdk@25` in `~/.mavenrc`, which Maven's launcher reads whatever shell starts it (done on the development machine, 2026-11-17); `mvn -v` names the JDK |
| Aeron's `DriverTimeoutException` (keepalive age above the timeout) in a test or a run | The machine slept, even briefly for maintenance on battery | Keep it awake (`caffeinate -dimsu <command>`), on power, and re-run |
| Integration tests cannot resolve `market-app` or market classes | The sibling market's jars are not in `~/.m2` | Install the market project from `../market` |
| The embedded market fails at Spring context start-up | The market's Spring Boot version differs from this build's `spring.boot.version` | Make the root POM's `spring.boot.version` match the market's, and check the `spring.autoconfigure.exclude` class names in `application-topology-a.yml`. This happened when the market moved from Boot 3 to Boot 4 |
| Integration tests behave differently after pulling the market project | The market jars in `~/.m2` are snapshots, so whatever was last installed is what runs | Reinstall the market, then re-run |
| Every integration test that sends an order fails, and the log shows `Instrument not available for trading: CL` or `Order type not permitted in current market phase: PRE_OPEN` | The market acts by the time of day: started outside trading hours it closes the instruments and runs the end of day | `TopologyAFixture` gives the market a fixed clock (`market.clock.start`, `market.clock.anchor`). Check that those two arguments are still passed and that the market still reads them |
| A port is already in use in an integration test | `FreePort` releases the port before the market binds it, so another process can take it in between | Re-run. Treated as an environment failure |
| `InaccessibleObjectException` or `IllegalAccessError` from Agrona, Aeron, or Artio in a test | The test JVM lacks an `--add-opens` or `--add-exports` | Add it to `simulator.test.jvm.flags` in the root POM, which every module's Surefire and Failsafe JVM gets. Never set a plain `<argLine>` in a plugin's configuration: it drops JaCoCo's agent |
| The IDE cannot find `com.soliscode.simulator.connector.artiogen` | Generated sources are not checked in | Build the connector once and add `target/generated-sources/codec` as a source root |
| A stale upstream class in a single-module build | `-pl <module>` without `-am` uses the upstream jars in `~/.m2` | Add `-am`, or install the upstream module first |
| `PluginJarIT` fails with "one shaded -plugin jar in target/ … Expected size: 1 but was: 2" | The simulator's version changed (T-0069: `1.0-SNAPSHOT` to `0.1.0-SNAPSHOT`) and the jars of the old version are still in `target/` | Delete the old version's jars from `simulator-*/target/`, or build once with `clean` |

## What the build does not have

- No CI configuration is checked in.
- No OWASP dependency check: the parent's is on request only (`-P dependency-check`), and the simulator adds no gate of its own.
- No Maven wrapper.
- No packaging beyond plain jars: no executable jar, no container image, no assembly.
- No code formatter step.

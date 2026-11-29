# Dependency Management

Every library the simulator uses, at which version, in which modules, and why. Also how
versions are controlled and how the build depends on the sibling market project.

Related: [build-and-test.md](build-and-test.md),
[framework-patterns.md](framework-patterns.md).

## How versions are managed

Versions come from three places, in this order of precedence (T-0156):

1. **The root POM's `dependencyManagement`.** It lists each library the simulator pins with a
   property in `<properties>` (`artio.version`, `jctools.version`, and so on), and the fifteen
   simulator modules at `${project.version}`. A module declares only `groupId` and `artifactId`.
2. **The BOMs it imports**, in order: SLF4J's (`slf4j.version`, 2.0.19, ahead of Spring Boot's
   2.0.18, since the parent's ArchUnit asks for 2.0.19), then Spring Boot's
   (`spring-boot-dependencies` at `spring.boot.version`). Between two imported BOMs the earlier one
   decides. Jackson, Micrometer, Spring, Logback, JUnit, Mockito and Awaitility get their versions
   from Spring Boot's.
3. **[soliscode-parent](https://gitlab.com/soliscode/soliscode-parent) 0.1.19**, the root POM's
   parent: every build plugin's version, and the versions of what it manages that the two above do
   not (AssertJ 3.27.7, JSpecify 1.0.1, Commons Math 3.6.1, ArchUnit). Its own `junit-bom` import
   (6.1.3) loses to Spring Boot's (6.0.3), which the root POM imports.

Rules that follow:

- **An entry in `dependencyManagement` wins over every BOM**, inherited or imported. The parent
  manages `jackson-databind` 2.x at `jackson.version`, which would move databind alone away from the
  rest of the Jackson 2 family Spring Boot manages; the root POM sets `jackson.version` to Spring
  Boot 4.1.1's `jackson-2-bom.version` (2.21.5) so the family stays one version. Micrometer is not
  pinned, so Spring Boot's own auto-configuration, which the embedded market relies on, gets the
  versions it expects.
- **A property alone does nothing** unless something reads it: the root POM imports Spring Boot's
  BOM, it does not inherit from `spring-boot-starter-parent`, so a property such as
  `logback.version` changes nothing.
- **The enforcer's `requireUpperBoundDeps`** (from the parent) fails the build when a dependency
  asks for a newer version than the one managed, in any scope. Each pin raised for it says in a
  comment who asks: Agrona 2.4.1 (Artio and Aeron), SLF4J 2.0.19 (ArchUnit), and, for the embedded
  market at test scope, Gson 2.14.0, Guava 33.6.0-jre and the PostgreSQL driver 42.7.14.
- **Banned artifacts** (the parent's enforcer): `commons-logging`, which `spring-core` 7 depends on,
  is excluded from the one managed `spring-core` entry (at `spring.framework.version`, Spring Boot
  4.1.1's 7.0.9), and `org.slf4j:jcl-over-slf4j` carries its API to SLF4J at run time in
  `simulator-app` (the user's decision on T-0156). `javax.annotation-api`, which the embedded
  market's etcd client brings, is excluded from `market-app` in `simulator-integration-test`, as the
  market excludes it.

The versions are meant to track the market project's, which builds on the same parent.

## Runtime and compile dependencies

"Version" is the version in the root POM where the root POM pins it. Where the Spring
Boot BOM supplies it, the column says so and gives the version found on the test
classpath of the most recent build, as recorded in the Surefire reports.

| Library | Coordinates | Version | Declared by | Why |
|---------|-------------|---------|-------------|-----|
| Artio | `uk.co.real-logic:artio-core`, `artio-codecs`, `artio-session-codecs` | 0.177 | `simulator-connector` | The FIX engine for agent-to-market sessions ([ADR-003](../system/decisions/003-market-connectivity.md)). `artio-codecs` also supplies the code generator. `artio-session-codecs` supplies Artio's default FIX dictionary, without which the engine cannot start |
| Aeron | `io.aeron:aeron-client`, `aeron-driver` | 1.51.0 | `simulator-connector` (since T-0051; the same jars `artio-core` brings) | Artio's transport. The connector starts an embedded `MediaDriver` and imports `io.aeron` classes |
| Agrona | `org.agrona:agrona` | 2.4.1 | `simulator-agents-core`, `simulator-connector`, `simulator-control` (placeholder) | Primitive and open-addressing maps for agent state, and `DirectBuffer` at the Artio boundary |
| JCTools | `org.jctools:jctools-core` | 4.0.5 | `simulator-kernel` | Bounded lock-free queues for the per-agent mailboxes ([ADR-004](../system/decisions/004-agent-architecture.md)) |
| Jackson | `com.fasterxml.jackson.core:jackson-core`, `jackson-databind`, `com.fasterxml.jackson.dataformat:jackson-dataformat-yaml` | From the Boot BOM (2.21.5) | `simulator-config` (all three), `simulator-app` (all three), `simulator-admin-ui` (`jackson-core`, `jackson-databind`, shaded into the plugin jar), `simulator-report` (`jackson-databind`, `jackson-dataformat-yaml`, unused), `simulator-dashboards` (placeholder, `jackson-databind` at test scope) | Parsing `scenario.yaml`, `deployment.yaml`, and `market.yaml` ([ADR-009](../system/decisions/009-scenario-configuration-model.md)), and the JSON the orchestrator service and the admin interface exchange. `jackson-core` is declared where its classes are imported (T-0051) |
| networknt JSON Schema validator | `com.networknt:json-schema-validator` | 1.5.2 | `simulator-config` | Validating configuration files against the schemas in `src/main/resources/schemas` |
| SLF4J API | `org.slf4j:slf4j-api` | From the SLF4J BOM (2.0.19) | `simulator-kernel`, `simulator-agents-core`, `simulator-connector`, `simulator-app` (since T-0051), `simulator-integration-test` (test scope) | The logging API for all hand-written code |
| JSpecify | `org.jspecify:jspecify` | 1.0.1, from the parent | Every module except `simulator-dashboards`. `simulator-integration-test` at test scope (since T-0051) | `@Nullable` and `@NullMarked`, read by NullAway |
| Spring Boot starters | `org.springframework.boot:spring-boot-starter`, `spring-boot-starter-actuator`, `spring-boot-starter-webmvc` | 4.1.1 | `simulator-app` (all three), `simulator-cli` (`spring-boot-starter`) | The first two kept by decision in T-0046, with the reason in each POM: the starter supplies Logback, the logging backend the command-line tool prints through. `spring-boot-starter-webmvc` is the orchestrator service's HTTP server (T-0065). A starter has no classes of its own, so the analysis reports each as unused |
| Spring Framework and Boot, imported directly | `org.springframework:spring-beans`, `spring-context`, `spring-web`; `org.springframework.boot:spring-boot`, `spring-boot-autoconfigure`, `spring-boot-web-server` | From the Boot BOM (7.0.9, 4.1.1) | `simulator-app` (all six), `simulator-cli` (`spring-context`, `spring-boot-web-server`) | The orchestrator service (`OrchestratorApplication`, `OrchestratorController`) and `serve`. Declared in T-0051; before, they arrived only through the starters. `spring-boot-web-server` is imported only by `simulator-app`'s tests but is declared at compile scope there: the service needs it at run time, and a test-scope declaration would take it off the run-time class path |
| Micrometer | `io.micrometer:micrometer-core`, `micrometer-registry-prometheus` | From the Boot BOM (1.17.1) | `simulator-metrics` (placeholder) | Declared for metrics that have not been written ([ADR-010](../system/decisions/010-observability.md)). No code uses it |
| Apache Commons Math | `org.apache.commons:commons-math3` | 3.6.1, from the parent | `simulator-report` | Declared while the module was a placeholder. The report was built in T-0058 without it; no code uses it |
| Apache Commons CSV | `org.apache.commons:commons-csv` | 1.11.0 | `simulator-report` | Declared while the module was a placeholder. The report was built in T-0058 without it (`ReportWriter` writes its CSV itself); no code uses it |

Because `simulator-app` depends on `simulator-metrics` and `simulator-cli` depends on
`simulator-report`, the Micrometer and Commons jars are on the application and
command-line classpaths even though nothing calls them.

## Test dependencies

| Library | Coordinates | Version | Declared by | Why |
|---------|-------------|---------|-------------|-----|
| JUnit Jupiter | `org.junit.jupiter:junit-jupiter`, `junit-jupiter-api`, `junit-jupiter-params` | 6.0.3, for every JUnit artifact, from the Spring Boot BOM. See [JUnit's version](#junits-version) | `junit-jupiter`: every module except `simulator-control` and `simulator-metrics`. `junit-jupiter-api`: every module that has tests. `junit-jupiter-params`: `simulator-kernel`, `simulator-connector`, `simulator-integration-test` | Test framework, including parameterised tests and `@TempDir`. The aggregate brings the engine the tests run on; the tests import from the API and params artifacts, declared beside it since T-0051 |
| AssertJ | `org.assertj:assertj-core` | 3.27.7, from the parent | The same modules | All assertions |
| Mockito | `org.mockito:mockito-core` | From the Boot BOM (5.23.0) | `simulator-connector` | Mocking Artio's `Session` class |
| Awaitility | `org.awaitility:awaitility` | From the Boot BOM (4.3.0) | `simulator-integration-test` | Waiting for asynchronous conditions without `Thread.sleep` |
| SLF4J Simple | `org.slf4j:slf4j-simple` | From the SLF4J BOM (2.0.19) | `simulator-kernel`, `simulator-agents-core`, `simulator-connector`, `simulator-integration-test` | A logging backend so test output shows log lines |
| Spring Boot | `org.springframework.boot:spring-boot` | 4.1.1 | `simulator-integration-test` | `SpringApplicationBuilder`, to boot the embedded market |
| The market | `com.soliscode:market-app`, `market-api`, `market-session` | 0.1.35, `market.version` in the root POM | `simulator-integration-test` | The system under test's counterpart. `market-api` and `market-session` are imported by `TopologyAFixture` and declared since T-0051. See below |
| The webui framework | `com.soliscode.webui:webui-datasource-spi`, `webui-common` (provided); `webui-datasource-tck`, `webui-plugin-host`, `webui-metadata` (test) | 0.1.3, `webui.version` in the root POM | `simulator-admin-ui` | The admin interface's plugins (T-0065). A release, from the framework's local release repository (T-0068); see below. The plugin jar shades in Jackson and nothing of the framework. |
| Simulator modules at test scope | `simulator-kernel` | project version | `simulator-agents-core` | Agent tests that need a real kernel |

`simulator-integration-test` declares every simulator module it uses at test scope:
`simulator-agent-api`, `simulator-kernel`, `simulator-agents-core`, `simulator-controller`,
`simulator-config`, `simulator-app`, `simulator-cli`, `simulator-connector`,
`simulator-report`, and `simulator-admin-ui`, whose shaded plugin jar `AdminUiBrowserTest`
loads. It also declares, at test scope, the Spring and SLF4J artifacts its tests import
(`spring-boot`, `spring-context`, `spring-boot-web-server`, `slf4j-api`), and JSpecify.

## Managed but not used

These have an entry in the root POM that no module's code uses today. They are listed so
that nobody assumes they are in play.

| Entry | Kind | Status |
|-------|------|--------|
| `simulator-cli`, `simulator-app` and the other module entries | `dependencyManagement` | Used wherever one module depends on another. `simulator-dashboards` and `simulator-integration-test` have no entry because nothing depends on them |

T-0156 removed the entries the parent made redundant: `error_prone_annotations`, the
plugin versions, and `spring-boot-maven-plugin`, which no module applied.

## Build plugins and tools

Every plugin's version comes from soliscode-parent 0.1.19, which also fixes the gates'
configuration ([build-and-test.md](build-and-test.md#static-analysis-gates)).

| Tool | Version | Role |
|------|---------|------|
| `maven-compiler-plugin` | 3.16.0 | `--release 25`, with ErrorProne and NullAway in Maven's own JVM (`.mvn/jvm.config`) |
| `maven-surefire-plugin` | 3.6.1 | Runs all tests, integration tests included, and the architecture rules |
| `maven-failsafe-plugin` | 3.6.1 | Runs `*IT` classes: `PluginJarIT` in `simulator-admin-ui` |
| `maven-checkstyle-plugin`, Checkstyle | 3.6.0, 13.4.2 | The parent's rules and `simulator-rules`, at `validate` |
| `maven-enforcer-plugin` | 3.7.0 | The dependency rules and the gate guards |
| `license-maven-plugin` | 2.6.0 | The licence gate |
| ErrorProne, NullAway | 2.52.0, 0.14.3 | Compile-time checks in every module |
| `maven-javadoc-plugin` | 3.12.0 | The Javadoc gate |
| `jacoco-maven-plugin` | 0.8.16 | Coverage agent, report, and check |
| `flatten-maven-plugin` | 1.8.0 | Writes `.flattened-pom.xml` beside each POM (git-ignored) |
| `exec-maven-plugin` | 3.7.0 | Runs Artio's FIX codec generator in `simulator-connector` |
| `maven-dependency-plugin` | 3.11.0 | Unpacks Artio's FIXT.1.1 dictionary; copies the webui monolith for the browser test |
| `build-helper-maven-plugin` | 3.6.0, set in `simulator-connector/pom.xml` | Adds the generated codecs as a source root |
| `maven-shade-plugin` | 3.6.0, set in `simulator-admin-ui/pom.xml` | Builds the admin interface's plugin jar |

The last two are the only versions set outside the parent: it manages neither plugin.

## Versions that must move together

| Group | Rule | Source |
|-------|------|--------|
| Artio 0.177, Aeron 1.51.0, Agrona 2.4.1 | Change all three together. The root POM's comment says mismatched versions cause silent data corruption | Root POM properties |
| The same three, and the market's | The simulator and the embedded market run in one JVM in the integration tests, so there is one copy of each library on the classpath. The market project's root POM pins the same three versions today | `../market/pom.xml` |
| `spring.boot.version` and the market's Spring Boot version | Must match. `market-app` is booted on the integration-test classpath, with this build's BOM deciding the versions of Spring and everything the BOM manages | [F-004 design](../features/004-topology-a-smoke/design.md) |
| soliscode-parent and the market's | The market builds on the same parent. Moving to a new parent release is a task, which fixes every finding of its gates | The root POM's `<parent>` |

## The sibling market project

The simulator trades against the Electronic Market, a separate Maven project expected in
the directory `../market`, beside this repository. The two are connected in exactly one
place: `simulator-integration-test/pom.xml` depends on
`com.soliscode:market-app:${market.version}` at test scope, a release of the market (0.1.35).

What that means in practice:

- **It is not part of this reactor.** Maven resolves `market-app` and the market modules
  it depends on from the local repository, `~/.m2/repository/com/soliscode/`. They are
  there only if the market project has been installed on this machine.
- **It is a release.** The market installs numbered releases (`0.1.N`, listed in its
  `RELEASES.md`), and the simulator names one in `market.version`. The market's working
  copy and its `0.1-SNAPSHOT` can change at any time without affecting the simulator's
  tests; taking a new release is a deliberate change here. Until T-0056 the tests used the
  snapshot, which another session reinstalled module by module while measurements ran.
- **Only the integration tests need it.** Every other module builds and tests without the
  market. Production code has no compile-time dependency on any market class. The
  simulator talks to the market over FIX, and the command-line tool connects to a market
  that is already running.
- **It brings its own dependency tree.** Spring Boot, the market's persistence
  libraries (Flyway, the PostgreSQL driver), Chronicle Queue, and a second major version
  of Jackson all arrive on the
  integration-test classpath through `market-app`. Versions the Boot BOM manages are
  decided by this build's BOM import, which is why `spring.boot.version` has to match the
  market's.
- **The tests reach into it.** `TopologyAFixture` imports market classes directly
  (`MarketApplication`, `MarketStateManager`, `ArtioMarketAcceptor`, `MdArtioSessions`,
  `MembershipService`), so a rename in the market breaks compilation of the integration
  tests here.

When the market project changes its Spring Boot version, the fix here has three parts, as
happened in the move from Boot 3.5 to 4.1 recorded in
T-0020 ([issue #20](https://gitlab.com/soliscode/soliscode-simulator/-/issues/20)): set `spring.boot.version` to match, keep
Micrometer and Jackson unpinned so the BOM manages them, and update the
`spring.autoconfigure.exclude` class names in `application-topology-a.yml`.

## The webui framework

The admin interface's plugins (`simulator-admin-ui`, F-010) are built against the webui framework, another separate project, at one of its releases: `webui.version` in the root POM, 0.1.1 from T-0068, 0.1.2 from T-0134 and 0.1.3 from T-0135. Before that the module used `0.1.0-SNAPSHOT`, whatever `mvn -P consumer-artifacts install` in `../webui` had last put in `~/.m2`, and `AdminUiBrowserTest` ran the monolith and shell built in that checkout, so changes in progress there broke this build.

- **It is a release, from its own repository.** The framework publishes releases (`0.1.N`, one version for every artifact, listed in its `RELEASES.md` and tagged `v0.1.N`) to a Maven repository on this machine, `~/.soliscode/maven-repo`. A `webui-release` profile in `~/.m2/settings.xml` names that repository, so the POMs here name only the version; [build-and-test.md](build-and-test.md#the-webui-framework) has the block. When the releases move to a shared registry, only that profile changes.
- **The framework's jars are provided or test-scoped.** `webui-datasource-spi` and `webui-common` are supplied by the monolith that loads the plugin; the conformance kit, plugin host, and metadata validator are for tests. `webui-plugin-host` brings `webui-expr` and `webui-transport-spi` at the same version.
- **The monolith and the shell are the release's too.** The integration tests copy `webui-monolith-app:${webui.version}` out of the repository and serve a shell built from the release's tag (`webui.dir`, `~/.soliscode/webui-src/<version>`).
- **The SPI has its own version.** `solis.spi.version` (0.5.0) in `simulator-admin-ui/pom.xml` is the data-source SPI's, independent of the release, and must equal the plugin's descriptor; `solis.action.spi.version` (1.0.0 from release 0.1.3) is the action SPI's, and must equal the command plugin's.
- **Do not inherit `webui-parent`.** The framework's BOM manages only some of its modules, so each artifact is declared at `${webui.version}`.

## JUnit's version

Every JUnit artifact, on every module's test classpath, is at 6.0.3, the version the Spring
Boot BOM manages. Until T-0156 the root POM imported `org.junit:junit-bom` at `junit.version`
ahead of Spring Boot's; T-0156 dropped that pin, since the parent manages JUnit too. The
parent imports `junit-bom` 6.1.3, but the BOMs the root POM imports win over the parent's, so
JUnit now moves with `spring.boot.version`. To take the parent's JUnit instead, the root POM
would import `junit-bom` again ahead of Spring Boot's.

6.0.3 was chosen in T-0046 because it is what the tests were already running on. Before,
the root POM pinned only the `junit-jupiter` aggregate, at 5.11.0, while the API, engine,
params, and platform artifacts came from the Spring Boot BOM at 6.0.3: two versions on one
classpath, with the engine at the newer.

## Removed in T-0046

| Entry | Why it went |
|-------|-------------|
| `com.lmax:disruptor` 3.4.4 (property and managed entry) | No module used it, and the code does not route inbound events through a Disruptor ([architecture.md, section 9](../system/architecture.md#9-where-the-adrs-and-the-code-differ)). It comes back with a feature that needs it |
| `uk.co.real-logic:sbe-tool` 1.37.1 (property, managed entry, plugin entry) | No module declared it and there are no SBE schemas. See [Known wrinkles](#known-wrinkles) for what the managed entry had been doing |
| `chronicle.queue.version`, `log4j2.version`, `slf4j.version` | Properties with no managed entry: they pinned nothing. SLF4J and Logback are managed by the Spring Boot BOM |

Resolved versions across every module were compared before and after: two changed, the
`junit-jupiter` aggregate (5.11.0 to 6.0.3) and `sbe-tool` (1.37.1 to 1.38.1).

## Declared where used

Every artifact whose classes a module's main or test sources import is declared by that
module (T-0051), at the scope it is used in, with the two exceptions in the Spring row
above: a jar imported only by tests but needed at run time stays at compile scope. It is
checked with the dependency plugin's analysis. The plugin version the build resolves by
default, 3.7.0, cannot read Java 25 class files, so the check names a newer one:

```bash
mvn -Djacoco.check.skip=true -DskipTests install \
    org.apache.maven.plugins:maven-dependency-plugin:3.9.0:analyze
```

It reports no "used undeclared" dependency. It does report declared dependencies as
unused, all left in place:

| Module | Reported unused | Why it stays |
|--------|-----------------|--------------|
| Every module with tests | `junit-jupiter` | The aggregate brings the JUnit engine, which the tests run on but do not import |
| `simulator-api`, `simulator-control`, `simulator-controller`, `simulator-metrics` | `jspecify`, and `simulator-control` and `simulator-api` where declared | The placeholder modules' place in the module graph ([architecture.md, section 3](../system/architecture.md)). `simulator-controller` is built, but no class of it uses a JSpecify annotation yet; the declaration is kept so that one can |
| `simulator-agent-api`, `simulator-api`, `simulator-dashboards` | `assertj-core`, and `jackson-databind` in `simulator-dashboards` | Test dependencies of modules with few or no tests, kept for the next test |
| `simulator-control` | `agrona` | Placeholder |
| `simulator-metrics` | `micrometer-core`, `micrometer-registry-prometheus` | Placeholder for ADR-010's metrics |
| `simulator-report` | `simulator-control`, `jackson-databind`, `jackson-dataformat-yaml`, `commons-math3`, `commons-csv` | Declared while the module was a placeholder. T-0058 built the report without them. Removing them changes what reaches `simulator-cli`'s class path, so it is a decision of its own and not taken here |
| `simulator-agents-core` | `simulator-kernel` (test) | No test uses a real kernel today |
| `simulator-connector` | `artio-session-codecs` | Supplies Artio's default FIX dictionary, loaded at run time; the engine does not start without it |
| `simulator-app` | `simulator-metrics`, the three Spring Boot starters, `spring-boot-web-server` | The starters: see the Spring row. `simulator-metrics`: the module graph. `spring-boot-web-server`: compile scope for run time, as above |
| `simulator-cli` | `spring-boot-starter`, `simulator-connector` | The starter supplies Logback. `simulator-connector` is imported only by tests and is on the run-time class path through `simulator-app` either way |
| `simulator-integration-test` | `simulator-admin-ui` (test) | Orders the reactor so the plugin jar is built before `AdminUiBrowserTest` loads it |

The declarations added in T-0051 changed no resolved artifact, version, or scope: the
resolved dependency lists of all fifteen modules (`dependency:list` with test scope) were
compared before and after and are identical.

## Known wrinkles

- **SBE is not pinned and differs from the market's.** No module declares `sbe-tool`. The
  jar arrives through Artio, at the version Artio 0.177 asks for, 1.38.1. The market
  project pins 1.37.1, and until T-0046 a managed entry here held the jar at that version
  too. The entry was removed by decision, so this is the one place where the simulator's
  Artio stack is not at the market's version. If an SBE or Artio fault ever appears only
  on the simulator's side, restore the pin first.
- **Two logging backends on the integration-test classpath.** `slf4j-simple` is declared
  there, and Logback arrives through the Spring Boot starters. SLF4J picks one and warns
  about the other.

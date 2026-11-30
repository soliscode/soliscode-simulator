# Market Simulator — Constitution

This is the first document to read. It says what the simulator is for, what it does and does not do, the quality bar it is held to, the isolation rules the build depends on, the mistakes to avoid, and how we know it works. [architecture.md](architecture.md) then says how it is put together, [domain-model.md](domain-model.md) defines the concepts and their state machines, and [api-contracts.md](api-contracts.md) gives the contracts at each boundary field by field.

## 1. How to read this document

The design is written down in ten Architecture Decision Records (ADRs) under [decisions/](decisions/). Every one of them has the status "Proposed", and together they describe a much larger system than has been built. The feature documents under [../features/](../features/) describe what has actually been built, and are kept in step with the code.

Every table and section here therefore carries a status:

| Marker | Meaning |
|--------|---------|
| **Built** | In the repository, with tests. |
| **Partly built** | Some of it is in the repository. The entry says which part. |
| **Designed** | Described in an ADR only. There is no code for it. |

Where an ADR and the code disagree, the code and the feature documents say what exists and the ADR says what was intended. The known disagreements are listed in [architecture.md, section 9](architecture.md#9-where-the-adrs-and-the-code-differ).

## 2. What the system is

The simulator is an agent-based electronic market simulator. An **agent** is a program that plays one market participant: it receives market data and reports on its own orders, and it sends orders. The simulator runs a population of agents against a real market implementation, the **market under test**, which is the sibling `market` project in the directory beside this repository.

The simulator does not contain a matching engine. Each agent connects to the market as an independent FIX client, FIX 4.4 unless its deployment gives its population's market data FIX 5.0 SP2 over FIXT.1.1 (T-0136), or its order entry FIXP 1.1 with SBE (T-0138, [ADR-011](decisions/011-binary-order-entry-fixp.md)), so the market sees the same traffic it would see from real participants. FIX (Financial Information eXchange) is the standard text protocol for order entry and market data.

```mermaid
flowchart LR
    Operator["Operator or test"] -->|"scenario.yaml, deployment.yaml"| Sim["Simulator process"]
    Sim -->|"FIX over TCP, orders and subscriptions"| Market["Market under test, sibling project"]
    Market -->|"FIX over TCP, execution reports and market data"| Sim
    Sim -->|"run summary on stdout"| Operator
```

The rest of this document uses these terms:

| Term | Meaning |
|------|---------|
| Scenario | A YAML file that says what runs: instruments, their fundamental value processes, and populations of agents. |
| Deployment | A YAML file that says where it runs: the market's address and how each agent's FIX sessions are named. |
| Simulated time | A `long` count of nanoseconds since the start of the run. It is the only clock agents see. |
| Kernel | The part of the simulator that owns simulated time, delivers events to agents, and guarantees each agent handles one event at a time. |
| Connector | An agent's one route to the market. It turns the agent's calls into FIX messages and the market's FIX messages into events. |
| Fundamental value | A per-instrument "true worth" process that the market does not know. Chosen agents observe it privately and with noise. |
| Controller | The component that owns everything agents must not see directly, starting with fundamental value. In the ADRs it is a separate process. Today it is a module that runs in the same process as the agents. |
| Topology | How the simulator and market are laid out across processes and machines: A, B, or C. See [architecture.md, section 4](architecture.md#4-deployment-topologies). |

## 3. Goals

| ID | Goal | Status | Source |
|----|------|--------|--------|
| G-1 | Exercise the market's real FIX surface. Every agent is a separate FIX counterparty, so the market's session layer, sequence numbers, heartbeats, and pre-trade checks run their real code. | **Built** | [ADR-003](decisions/003-market-connectivity.md), [F-003](../features/003-market-connector/requirements.md), [F-004](../features/004-topology-a-smoke/requirements.md) |
| G-2 | Produce order flow from a mixed agent population, so prices emerge from agents trading and not from a script. | **Partly built**: four agent kinds of the twelve ADR-005 names (it counts eleven), and two RFQ kinds it does not name (T-0087). | [ADR-005](decisions/005-agent-taxonomy.md), [F-005](../features/005-agent-behaviours/requirements.md), [F-006](../features/006-fundamental-value/requirements.md) |
| G-3 | Give prices an anchor: a fundamental value per instrument that informed agents trade toward. | **Partly built**: the process and private observations exist. Jumps driven by market events do not. | [ADR-006](decisions/006-valuation-model.md), [F-006](../features/006-fundamental-value/requirements.md) |
| G-4 | Describe a run in configuration, not code. One scenario file runs unchanged under different deployments. | **Partly built**: scenario and deployment files exist with a subset of the ADR's blocks. Blocks not implemented are refused, never ignored. | [ADR-009](decisions/009-scenario-configuration-model.md), [F-007](../features/007-scenario-configuration/requirements.md), [F-009](../features/009-deployment-configuration/requirements.md) |
| G-5 | Run from the command line: validate a configuration, run it to its duration or until interrupted, shut down in order, report what happened. | **Built** | [F-008](../features/008-running-a-scenario/requirements.md) |
| G-6 | Let new agent kinds be added by extending one base class, without changing the kernel. | **Partly built**: the `Agent` base class is the extension point. The `ServiceLoader` registration in ADR-004 does not exist, so a new kind also needs changes in `simulator-config` and `ScenarioAgents`. | [ADR-004](decisions/004-agent-architecture.md), [F-007 design, open questions](../features/007-scenario-configuration/design.md) |
| G-7 | Scale to thousands of agents across processes and machines. | **Designed** | [ADR-002](decisions/002-concurrency%20model.md) |
| G-8 | Inject exogenous events (news, earnings, halts) and model informed trading on them. | **Designed** | [ADR-007](decisions/007-event-model.md) |
| G-9 | Model per-agent latency while guaranteeing no agent gets public market data earlier than its peers by accident. | **Designed** | [ADR-008](decisions/008-information-model.md) |
| G-10 | Report metrics and per-run statistics that show whether a run produced realistic market behaviour. | **Designed**: the only output today is a printed run summary. | [ADR-010](decisions/010-observability.md) |
| G-11 | Run faster than real time. | **Designed**: the `run` command refuses `time_mode: ACCELERATED`. | [ADR-001](decisions/001-time-model.md), [F-008 R-05](../features/008-running-a-scenario/requirements.md) |

## 4. Scope

### 4.1 In scope and built

| Capability | Where |
|------------|-------|
| Discrete-event scheduler with nanosecond simulated time, bounded and run-until-stopped modes | `simulator-kernel`, [F-001](../features/001-des-kernel/requirements.md) |
| Per-agent mailboxes, one-event-at-a-time delivery, agent lifecycle, failing an agent whose handlers keep throwing | `simulator-kernel`, [F-002](../features/002-agent-kernel/requirements.md) |
| Pacing simulated time against the wall clock | `simulator-kernel` (`WallClockPacer`), [F-008 R-05](../features/008-running-a-scenario/requirements.md) |
| FIX connector: FIX 4.4 order entry and market data, and FIX 5.0 SP2 market data over FIXT.1.1, chosen by population in the deployment (T-0136); order entry, cancel, cancel-replace, market-data subscription and decoding, the market's trading status (SecurityStatus, and asking for it), RFQ on both sides (T-0087), split and shared session modes, reconnect with backoff, subscription confirmation and restore | `simulator-connector`, [F-003](../features/003-market-connector/requirements.md) |
| Trading-state base class (orders, position, profit and loss, market view, trading phase) and six agent kinds: market maker, momentum, noise, value, each able to act on the market's trading phases, and an RFQ requester and dealer (T-0087) | `simulator-agents-core`, [F-005](../features/005-agent-behaviours/requirements.md), [F-006](../features/006-fundamental-value/requirements.md) |
| Ornstein-Uhlenbeck fundamental value per instrument, private noisy observations | `simulator-controller`, [F-006](../features/006-fundamental-value/requirements.md) |
| Scenario and deployment files, JSON Schema validation, opt-in seed | `simulator-config`, [F-007](../features/007-scenario-configuration/requirements.md), [F-009](../features/009-deployment-configuration/requirements.md) |
| `validate` and `run` commands, orderly shutdown, run summary | `simulator-app`, `simulator-cli`, [F-008](../features/008-running-a-scenario/requirements.md) |
| End-to-end tests against the market embedded in the test JVM | `simulator-integration-test`, [F-004](../features/004-topology-a-smoke/requirements.md) |

### 4.2 In scope, designed, not built

None of the following has code. Modules reserved for some of it exist and hold no sources (T-0156).

| Capability | ADR | Reserved module |
|------------|-----|-----------------|
| Scenario bundles: a scenario as a directory of data, parameters relative to each instrument's price, an orchestrator that starts the market as a separate process, and a per-instrument report. This one has a feature document and filed tasks, not only an ADR | [003](decisions/003-market-connectivity.md), [009](decisions/009-scenario-configuration-model.md), [F-010](../features/010-scenario-bundles/requirements.md) | `simulator-report` (empty) for the report |
| Topology B and C, any multi-process run, placing agents across processes | [002](decisions/002-concurrency%20model.md), [003](decisions/003-market-connectivity.md), [009](decisions/009-scenario-configuration-model.md) | none |
| A separate controller process, and the Aeron control plane between it and agent processes | [002](decisions/002-concurrency%20model.md), [008](decisions/008-information-model.md) | `simulator-control` (empty) |
| Control events (halt, resume, reload) and the controller admin API | [009](decisions/009-scenario-configuration-model.md) | `simulator-control` (empty) |
| Market event timeline, scripted events, stochastic event generators | [007](decisions/007-event-model.md) | `simulator-controller` (not started) |
| Latency model and parity groups | [008](decisions/008-information-model.md) | `simulator-kernel` (not started) |
| Metrics, per-run report bundle, dashboards | [010](decisions/010-observability.md) | `simulator-metrics`, `simulator-report`, `simulator-dashboards` (all empty) |
| Accelerated time | [001](decisions/001-time-model.md), [003](decisions/003-market-connectivity.md) | none |
| Launching and supervising the market ("managed market") | [003](decisions/003-market-connectivity.md), [009](decisions/009-scenario-configuration-model.md) | `simulator-controller` (not started) |
| Agent kinds `ZeroIntelligenceAgent`, `MeanReversionAgent`, `InformedAgent`, `NewsTraderAgent`, `TwapAgent`, `VwapAgent`, `PovAgent`, `IcebergAgent`, and the `ExecutionAlgoAgent` base | [005](decisions/005-agent-taxonomy.md) | `simulator-agents-core` (not started) |
| Agent registration through `ServiceLoader` (`AgentFactory`) and per-kind schemas supplied by the kind | [004](decisions/004-agent-architecture.md), [009](decisions/009-scenario-configuration-model.md) | none |
| TLS to the market, drop-copy session, unsubscribing from market data | [003](decisions/003-market-connectivity.md), [F-003 out of scope](../features/003-market-connector/requirements.md) | none |

### 4.3 Non-goals

These were considered and rejected in the ADRs. They are not planned.

| Non-goal | Why | Source |
|----------|-----|--------|
| A matching engine or exchange inside the simulator | The purpose is to test a real one. | [ADR-003](decisions/003-market-connectivity.md) |
| Bypassing FIX when the market shares the JVM | It would skip the session layer and pre-trade checks, the surface most worth exercising. | [ADR-003, Option A](decisions/003-market-connectivity.md) |
| A simulator-native wire protocol to the market | It would add a second inbound surface to the market and defeat goal G-1. | [ADR-003, Option C](decisions/003-market-connectivity.md) |
| Agent-to-agent messaging | All interaction between agents goes through the market. | [ADR-004](decisions/004-agent-architecture.md) |
| Scenarios written as code, or templated YAML | Configuration must stay declarative and checkable before a run. | [ADR-009, Options A and D](decisions/009-scenario-configuration-model.md) |
| Cross-instrument strategies and correlated fundamentals | Out of the starter set. An agent may trade many instruments but treats each independently. | [ADR-005](decisions/005-agent-taxonomy.md), [ADR-006](decisions/006-valuation-model.md) |
| Modelling why news happens | Events are exogenous inputs. | [ADR-007](decisions/007-event-model.md) |
| Monitoring the market under test | The market owns its own metrics. | [ADR-010](decisions/010-observability.md) |
| Reproducible runs by default | Reproducibility is opt-in through a scenario seed. A seed fixes the random numbers, not the outcome against a live market, where message timing is not controlled. | [ADR-009](decisions/009-scenario-configuration-model.md), [F-007 R-08](../features/007-scenario-configuration/requirements.md) |
| Virtual threads | Removed from the design in favour of a `ForkJoinPool` and a per-agent guard. | [ADR-002](decisions/002-concurrency%20model.md) |

## 5. Constraints

| Constraint | Detail | Status |
|------------|--------|--------|
| Language and build | Java 25 (`maven.compiler.release` 25), Maven multi-module build rooted at the repository root. | **Built** |
| Wire protocol to the market | FIX tag=value over TCP, in every topology: FIX 4.4, and for a population whose deployment says so, FIX 5.0 SP2 market data over FIXT.1.1 (T-0136). | **Built** |
| FIX engine | Artio, on Aeron and Agrona. The three versions are pinned together in the root `pom.xml` (Artio 0.177, Aeron 1.51.0, Agrona 2.4.0) and must be changed together and kept in step with the market project. | **Built** |
| Market under test | A separate project. The simulator depends on it only in `simulator-integration-test`, at test scope, to embed it in tests. | **Built** |
| Spring Boot version | Tracks the market's, because the embedded market is booted on the integration-test classpath. | **Built** |
| Annotation-free libraries | Library modules contain no Spring annotations. See rule L-7. | **Built** |

## 6. Quality requirements

A requirement marked **Designed** is a target from an ADR that nothing in the repository measures yet. Do not quote it as a property of the system.

| ID | Attribute | Requirement | Status | How it is checked today |
|----|-----------|-------------|--------|-------------------------|
| Q-1 | Protocol fidelity | Every message between simulator and market is FIX over TCP, in the protocol the deployment gives the session (FIX 4.4, or FIX 5.0 SP2 over FIXT.1.1 for market data), including when both share a JVM. | **Built** | Every test in `simulator-integration-test` runs over loopback TCP. Each Topology A smoke asserts that no inbound message failed to decode ([F-004 R-14](../features/004-topology-a-smoke/requirements.md)). |
| Q-2 | Agent isolation | An agent handles one event at a time and needs no locks on its own state. | **Built** | Per-agent guard in `AgentKernel`. `AgentKernelSmokeTest`, [F-002 AC-06, AC-10](../features/002-agent-kernel/requirements.md). |
| Q-3 | Information isolation | No agent can read fundamental value. It receives only the observations sent to it. | **Built** | Module graph, checked by `FundamentalEngineTest.agentCodeHasNoRouteToTheEngine` ([F-006 R-06](../features/006-fundamental-value/requirements.md)). |
| Q-4 | No silent loss, outbound | An order, cancel, replace, or subscription is either handed to the FIX session or the caller gets an exception. The connector's own status requests (T-0088) are best-effort and logged. | **Built** | [F-003 R-13](../features/003-market-connector/requirements.md), `ArtioMarketConnectorTest`. |
| Q-5 | No silent loss, inbound | Execution reports and other "must-deliver" events are never dropped to make room. Only market data and wakeups may be. | **Built**. Overflow drops only from the best-effort lane. The must-deliver lane grows instead of dropping or blocking. An agent whose must-deliver backlog passes a ceiling (default 100,000) is failed as not draining, and events for it are then dropped and counted, as for any failed agent. | `AgentKernelBacklogTest`, [F-002 R-04](../features/002-agent-kernel/requirements.md). |
| Q-6 | Fault containment | An agent whose handlers throw twice within a window (default 10 simulated seconds) is taken out of service after cancelling its orders. The run continues. | **Built** | `AgentKernelFailureTest`, [F-002 R-08](../features/002-agent-kernel/requirements.md). |
| Q-7 | Session recovery | A dropped FIX session is re-established with exponential backoff (default 1 s rising to 30 s, unlimited attempts) and market-data subscriptions are restored before the agent is told it is ready. | **Built** | `ReconnectSmokeTest`, `ArtioMarketConnectorResubscribeTest`, [F-003 R-10, R-14](../features/003-market-connector/requirements.md). |
| Q-8 | Orderly shutdown | A run that started always stops agents, lets them cancel working orders, logs out every session, and exits 0, including after Ctrl-C. | **Built** | `ScenarioRunSmokeTest`, [F-008 R-07](../features/008-running-a-scenario/requirements.md). |
| Q-9 | Configuration safety | A configuration file is validated before anything connects. Every problem is reported at once with its place in the file. Unknown and unimplemented keys are refused. | **Built** | `ScenarioLoaderTest`, `DeploymentLoaderTest`, [F-007 R-02, R-03, R-10](../features/007-scenario-configuration/requirements.md). |
| Q-10 | Repeatability | With a scenario seed, every random stream (fundamental paths, each agent's choices) is the same on every run. | **Built** for the random streams. Not a guarantee of identical outcomes against a live market. | `ScenarioAgentsTest`, `ScenarioFundamentalsTest`, [F-007 R-08](../features/007-scenario-configuration/requirements.md). |
| Q-11 | Time fidelity | In wall-clock mode simulated time keeps step with real time in steps of 50 ms by default, and catches up after a slow step. | **Built** | `WallClockPacerTest`, [F-008 R-05](../features/008-running-a-scenario/requirements.md). |
| Q-12 | Allocation discipline | Updating an agent's trading state from a report or market-data event allocates nothing in steady state. | **Built** for `TradingAgent` state. | `TradingAgentTest`, [F-005 R-08](../features/005-agent-behaviours/requirements.md). |
| Q-13 | Scale | 100 to 500 agents per process, thousands of agents per run. | **Designed**. The largest population run against a market is three agents, the number of sessions the test market is configured for. | [ADR-002](decisions/002-concurrency%20model.md), [F-007 design, open questions](../features/007-scenario-configuration/design.md) |
| Q-14 | Public-data parity | Agents in the same parity group receive the same public event at the same simulated time. | **Designed** | [ADR-008](decisions/008-information-model.md) |
| Q-15 | Observability | Live metrics per process and a per-run report with stylised-fact statistics. | **Designed** | [ADR-010](decisions/010-observability.md) |
| Q-16 | Code quality gates | Checkstyle, ErrorProne, and NullAway findings fail the build. | **Built**: every gate runs on every module, from soliscode-parent (T-0156). See section 8. | soliscode-parent, the root `pom.xml`. |

The coverage gate is in effect (T-0156): each module with main code sets its own line-coverage minimum, `jacoco.minimum.coverage` in its POM (what its tests reached when it was set, rounded down: 0.55 in `simulator-agent-api`, 0.88 to 0.99 in the rest), and no method may miss more than 3 complexity units under the module's own tests.

## 7. Isolation rules

These are the rules the module structure exists to enforce. A change that breaks one is a design change and needs an ADR, not a code review comment. The "Enforced by" column says what actually stops a violation today. "Convention" means nothing does.

| ID | Rule | Why | Enforced by | Status |
|----|------|-----|-------------|--------|
| L-1 | The simulator reaches the market only over the FIX Trading Community's published protocols (FIX, FIXT, FIXP with SBE), through `MarketConnector` ([ADR-011](decisions/011-binary-order-entry-fixp.md), 2026-11-29). No module other than `simulator-integration-test` depends on any market artifact, and that one only at test scope. | G-1. A second path to the market would be a path the tests do not cover. | Module poms, for the market artifacts and for the transports (only `simulator-connector` declares Artio, and only it generates SBE codecs). Which protocols the connector speaks is its registry, `WireProtocol`: FIX 4.4, FIX 5.0 SP2 over FIXT.1.1, and FIXP 1.1 with SBE (T-0138) are built. That every protocol in it is a published one is convention. | **Built** |
| L-2 | The agent modules (`simulator-agent-api`, `simulator-agents-core`) do not depend on `simulator-controller`. | Q-3. An agent that cannot be handed the fundamental engine cannot read it. | `FundamentalEngineTest.agentCodeHasNoRouteToTheEngine` reads both poms and fails if the dependency appears. | **Built** |
| L-3 | `simulator-app` is the only production module that depends on both `simulator-agents-core` and `simulator-controller`. It is where the two halves meet in a single process. | Keeps L-2 true while still allowing a one-process run. | Module poms. `simulator-cli` and `simulator-integration-test` reach both through `simulator-app` or at test scope. | **Built** |
| L-4 | Agent code never sees Artio, Aeron, or SBE codec types (generated, or `sbe-tool`'s), ([ADR-011](decisions/011-binary-order-entry-fixp.md)). Those imports appear only in `simulator-connector`. | The FIX engine and the binary codecs can change without touching agents, and agents can be unit-tested with a fake connector. | Module poms: only `simulator-connector` declares Artio, which brings the SBE tool, and only it generates SBE codecs (T-0138). `simulator-agents-core` depends on Agrona for its collections only. | **Built** |
| L-5 | An agent's only outbound surfaces are its `MarketConnector` and its `KernelHandle` (simulated time, and wakeups for itself alone). It has no reference to another agent, to the scheduler, to the kernel, or to the controller, and cannot schedule a wakeup for another agent. | Agents interact only through the market ([ADR-004](decisions/004-agent-architecture.md)). | Constructor signatures and L-2. Each agent has its own `KernelHandle`, whose `scheduleWakeup` takes no agent, and the kernel is not a `KernelHandle`: `AgentKernelWakeupTest` fails if a method of the handle takes an agent id or the kernel becomes one. `AgentDriver` is public for the kernel's use and agent code must not call it: convention. | **Built** |
| L-6 | Nothing calls an agent's handlers except the kernel. Producers (the connector, the fundamental engine) call `MailboxSink.enqueue` and nothing else. | Q-2. The per-agent guard only works if there is one way in. | `simulator-connector` and `simulator-controller` depend on `simulator-agent-api`, which holds `MailboxSink`, and not on `simulator-kernel`. | **Built** |
| L-7 | Library modules are free of Spring annotations. Spring wiring belongs to `simulator-app` and `simulator-cli`. | Libraries stay usable and testable without a container. | Checkstyle rule `NoSpringAnnotationsOutsideApp` bans the common Spring annotation imports outside `simulator-app`, `simulator-cli`, and `simulator-integration-test`. `javax.inject` and `jakarta.inject` are banned everywhere. Production code uses Spring only in `simulator-app`: the orchestrator service (`app.service`, T-0065), and `MarketConfiguration`'s use of Spring Boot's `ConfigurationPropertyName` to match `market.yaml`'s keys as the market binds them (T-0153), which is no wiring. | **Built** |
| L-8 | All use of an Artio `FixLibrary` or `Session` holds that library's lock. There are several libraries, each with its own lock (T-0062). | Artio is single-threaded per library. Unserialised sends corrupted its encoder (task T-0025). | `ArtioSessionSenderLockingTest` fails the build if any class other than `ArtioSessionSender` and `ArtioConnectorBootstrap` calls `trySend` or `FixLibrary.poll`. | **Built** |
| L-9 | A scenario file never mentions topology, session mode, hosts, or ports. Those belong to the deployment file. | G-4. One scenario runs under any deployment. | The scenario JSON Schema refuses unknown keys. | **Built** |
| L-10 | No code uses `System.out` or `System.err`. Libraries log; the command line writes only to the streams `SimulatorMain` opens on the process's file descriptors and hands to `SimulatorCli`. | Output belongs to the command, not to libraries. | Checkstyle rule `NoSystemOutErr` and the architecture rule `noStandardStreams` (T-0156). | **Built** |
| L-11 | The controller is the only producer of market events and private signals, and it is never on the trading path. | [ADR-002](decisions/002-concurrency%20model.md), [ADR-007](decisions/007-event-model.md). | Today only by L-2: `FundamentalEngine` is the one producer of `PrivateSignal`, and nothing produces a `MarketEvent` or `ControlEvent`. | **Partly built** |
| L-12 | Market data travels only over FIX, and controller traffic only over the control plane. The two never share a transport. | [ADR-008](decisions/008-information-model.md). | Nothing. There is no control plane. | **Designed** |

The module dependency graph these rules produce is drawn in [architecture.md, section 3](architecture.md#3-modules).

## 8. Static-analysis gates

Static analysis is a gate. A finding is treated as a compile error, not as advice.

| Gate | Scope | How it runs | Status |
|------|-------|-------------|--------|
| Every gate | The build inherits soliscode-parent 0.1.19 (T-0156), which fixes each gate below so that no property or child configuration turns it off. | The details are in [build-and-test.md](../reference/build-and-test.md), "Static-analysis gates". | **Built** |
| Enforcer | Every module. | `validate`: dependency convergence and upper bounds, banned artifacts (`commons-logging`, Java EE `javax.*`, JUnit 4, Joda-Time), no duplicate classes. | **Built** |
| Checkstyle | Every module, main and test sources; generated FIX codecs are outside the source directories it reads. | `validate`: the parent's rules, then `config/checkstyle/simulator-rules.xml` (the isolation rules of section 7). | **Built** |
| Licences | Every dependency, every scope. | `validate`: an OSI-approved licence named in its POM. | **Built** |
| ErrorProne and NullAway | Every module's main sources (each of the ten with main code has a `.errorprone` file); generated sources are excluded. | `compile`: every check at its default severity, warnings included; NullAway over `com.soliscode`, in JSpecify mode. | **Built** |
| Architecture (ArchUnit) | Every module's main classes. | `prepare-package`: no package cycles, no standard streams, no generic exceptions created, and five more. | **Built** |
| Javadoc | Every module's main sources. | `verify`: doclint `all`, warnings fail the build. | **Built** |
| JaCoCo coverage check | Every module with main code (the ten that have it). | `verify`: line coverage of at least the module's `jacoco.minimum.coverage`, and at most 3 missed complexity units in any method. | **Built** |

Rules for working with the gates are in the repository's `CLAUDE.md`: which Maven flags are never acceptable, and what to do when a gate fires on code you did not touch.

Checkstyle rules a new contributor meets first: parameters are `final`, lines are at most 120 characters, no star imports, a class with only static members hides its constructor, a `main` method is flagged unless its class name ends in `Main` or `Application`, every Java file starts with the copyright header, a method's cyclomatic complexity is at most 15 and its NPath complexity at most 500, and tests may not call `Thread.sleep`.

## 9. Anti-patterns

Each of these has either been rejected in an ADR or has already caused a defect here.

| Anti-pattern | Do this instead | Source |
|--------------|-----------------|--------|
| Calling an agent handler directly from a connector callback, a timer, or a test helper that stands in for the kernel. | Enqueue an event through `MailboxSink`. | Rule L-6, [F-003 R-08](../features/003-market-connector/requirements.md) |
| Using an Artio session from an agent thread without its library's lock. | Go through `ArtioSessionSender`. | Rule L-8, [F-003 design, thread model](../features/003-market-connector/design.md) |
| Giving an agent a reference to the fundamental engine, or adding a "peek" method for a perfectly informed agent. | Subscribe it with zero observation noise. It is still told the value on the engine's schedule. | Rule L-2, [ADR-006](decisions/006-valuation-model.md) |
| Overriding a raw event handler in a `TradingAgent` subclass. | The handlers are `final`. Use the hooks (`onFill`, `afterMarketData`, and so on) so order and position tracking cannot be skipped. | [F-005 design](../features/005-agent-behaviours/design.md) |
| Scheduling the next wakeup at the end of `onWakeup`, after code that can throw. | Schedule it in a `finally`. An agent that throws before rescheduling goes silent and is never failed, because failing needs a second error. | [F-002 design, open questions](../features/002-agent-kernel/design.md), [F-005 edge cases](../features/005-agent-behaviours/requirements.md) |
| Taking a fill's size from the report's last-quantity field. | Use the increase in cumulative quantity, so a repeated report counts once. | [F-005 R-04](../features/005-agent-behaviours/requirements.md) |
| Assuming the market's reports arrive in order. | Follow [F-005 R-06](../features/005-agent-behaviours/requirements.md): a fill can arrive under a pending request's id, and a cancel reject can arrive before the fill that caused it. | [F-005 R-06](../features/005-agent-behaviours/requirements.md) |
| Moving both of a market maker's quotes in one step without regard to its own orders on the other side. | `LiquidityProviderAgent.quote` holds the trailing side clear of the agent's own standing price. The agents send no account, so the market's self-match prevention does not protect them. | [F-008 R-09](../features/008-running-a-scenario/requirements.md) |
| Treating a subscription as in effect because `subscribe` returned. | It is in effect when market data arrives. The connector retries and tells the agent if it fails. | [F-003 R-14](../features/003-market-connector/requirements.md) |
| Ignoring a configuration key the code does not implement. | Refuse it with a message. A scenario must never run with part of it silently dropped. | [F-007 R-10](../features/007-scenario-configuration/requirements.md), [F-009 R-07](../features/009-deployment-configuration/requirements.md) |
| Putting topology, ports, or session names in a scenario file. | They belong in the deployment file. | Rule L-9 |
| Using wall-clock time in agent logic. | Use `KernelHandle.currentTime()`. Only the connector's reconnect and subscription timers run on the wall clock, because a dropped TCP session is a real-time event. | [ADR-001](decisions/001-time-model.md), [F-003 R-10](../features/003-market-connector/requirements.md) |
| Suppressing a static-analysis finding to get a build through. | Fix it, or raise it. See `CLAUDE.md`. | Section 8 |
| Describing something from an ADR as existing. | Check the feature documents and the code. Most of the ADRs' surface is not built. | Section 1 |

## 10. Success criteria

### 10.1 Met today

Each criterion names the test that demonstrates it. All of them run against the market embedded in the test JVM and reached over FIX on loopback.

| Criterion | Demonstrated by |
|-----------|-----------------|
| An agent logs on, sends an order, and receives the market's execution report through its mailbox. | `TopologyAEmbeddedMarketSmokeTest` |
| Cancel, cancel-replace, and their rejections round-trip with the right order identifiers. | `TopologyAEmbeddedMarketSmokeTest` ([F-004 R-12](../features/004-topology-a-smoke/requirements.md)) |
| A session the market drops is re-established, and a market-data subscription survives the drop. | `ReconnectSmokeTest` |
| A subscription sent before the market is ready for it still takes effect. | `FirstSubscribeSmokeTest` |
| An order sent the moment a connector is `READY`, after a logon or a reconnect, is answered: the market cannot lose it in the instant after the logon. | `OrderAtReadyTest` ([F-003 R-18](../features/003-market-connector/requirements.md)) |
| Concurrent sends from two agents against the running poll thread do not corrupt the FIX session. | `ConcurrentSendStressTest` |
| A market maker, a momentum agent, and a noise agent form a two-sided book and trade. Each agent's tracked position equals the fills the market reported to it, and positions net to zero. | `AgentBehavioursSmokeTest` |
| A market that opens far from fundamental value is traded to it by value agents and held near it, in one instrument and in two at once. | `FundamentalValueSmokeTest`, `TwoInstrumentSmokeTest` |
| The `run` command runs a scenario for its duration, trades, prints a summary, exits 0, and leaves no session logged on. A market that is not listening, or a session that cannot log on, fails the run with exit 1 before any agent starts. | `ScenarioRunSmokeTest` |
| One scenario file runs unchanged under two different deployment files. | `DeploymentSmokeTest` |
| Every gate of soliscode-parent passes on every module: the enforcer, Checkstyle, the licences, ErrorProne and NullAway, the architecture rules, Javadoc, and coverage. | The build. |

### 10.2 Not yet met

These are the ADRs' criteria for the full system. None has a test, because none has an implementation.

| Criterion | Blocked on |
|-----------|------------|
| The same scenario runs in Topology A, B, and C. | Controller process, control plane, process placement. |
| A run with the reference population (one market maker, 100 value, 25 momentum, 5000 noise agents) reproduces the standard stylised facts of real markets. | Scale work, and the report of ADR-010 to measure it. |
| A scripted earnings event moves fundamental value, informed agents trade ahead of it, and the price reaction is reported. | Event timeline (ADR-007), `InformedAgent`, `NewsTraderAgent`. |
| Two agents in one parity group never receive the same public event at different simulated times. | Latency model (ADR-008). |
| Every run produces a self-contained report bundle. | ADR-010. |
| A run can be halted, resumed, and have events injected while it is going. | Control events (ADR-009). |
| A 30-day scenario runs in hours. | Accelerated time (ADR-001, ADR-003). |

# Market Simulator — Architecture

This document says how the simulator is put together: its tiers, its modules and what each holds, the deployment topologies, the main data flows, the threading model, and the configuration files. Read [constitution.md](constitution.md) first for the goals, the scope, and the isolation rules this structure exists to enforce.

## 1. Built and designed

The design is recorded in eleven ADRs under [decisions/](decisions/): ADRs 001 to 010, all with status "Proposed", which describe a multi-process, multi-machine system; and ADR-011, "Accepted" (2026-11-29, T-0138), binary order entry over FIXP 1.1 with SBE, which is built. What has been built is one process. Each section and table below marks its content:

| Marker | Meaning |
|--------|---------|
| **Built** | In the repository, with tests. |
| **Partly built** | Some of it is in the repository. The entry says which part. |
| **Designed** | Described in an ADR only. There is no code for it. |

The short version of what exists today:

- One simulator process. It holds the scheduler, the agents, the fundamental value engine, and the FIX connector.
- It connects over FIX 4.4 on TCP to a market that someone else has started, or that `up` starts; a population's market data may instead be FIX 5.0 SP2 over FIXT.1.1, as its deployment says (T-0136).
- The only output is a summary printed at the end of the run.

Section 9 lists every place found where an ADR says one thing and the code does another.

## 2. Tiers

[ADR-002](decisions/002-concurrency%20model.md) divides the system into three tiers.

| Tier | Responsibility in the design | What exists today | Status |
|------|------------------------------|-------------------|--------|
| 1. Agent process | A JVM hosting a population of agents, their FIX sessions, a local scheduler, and a `ForkJoinPool` that runs agent logic. Many such processes per run. | One such process per run. It also hosts tier 2's code. | **Built**, single process only |
| 2. Simulation controller | A separate process that distributes configuration, launches agent processes, owns fundamental value and market events, and aggregates metrics. Never on the trading path. | A module, `simulator-controller`, holding the fundamental value engine. It runs inside the agent process. Nothing else of the controller exists. | **Partly built** |
| 3. Market under test | The sibling `market` project, reached over FIX. | Unchanged from the design. The simulator contains none of it. | **Built** (as an external system) |

The design connects tiers 1 and 2 with a **control plane**: SBE-encoded messages over Aeron, carrying configuration, clock signals, market events, private signals, and metrics. SBE (Simple Binary Encoding) is a binary message format, and Aeron is a messaging transport. **Designed**: there is no control plane. Aeron is present only because Artio, the FIX engine, uses it internally between its engine and library.

```mermaid
flowchart TB
    subgraph T2["Tier 2, controller"]
        FE["FundamentalEngine, Built"]
        ET["EventTimeline, Designed"]
        AR["AgentRegistry and MarketLauncher, Designed"]
        RP["Metrics aggregation and reports, Designed"]
    end
    subgraph T1["Tier 1, agent process"]
        K["Kernel, scheduler and mailboxes, Built"]
        AG["Agents, Built"]
        CN["FIX connector, Built"]
    end
    subgraph T3["Tier 3, market under test"]
        MK["Market FIX acceptors, separate project"]
    end
    FE -->|"PrivateSignal, in-process call today, control plane in the design"| K
    ET -.->|"MarketEvent, Designed"| K
    K --> AG
    AG --> CN
    CN -->|"FIX over TCP"| MK
    MK -->|"FIX over TCP"| CN
    CN --> K
```

Today tiers 1 and 2 are the same operating-system process. The boundary between them is kept by the module graph: see rule L-2 in [constitution.md, section 7](constitution.md#7-isolation-rules).

## 3. Modules

The repository root is a Maven multi-module project, `com.soliscode:simulator`, with fifteen modules.

### 3.1 What each module holds

| Module | Holds today | Status |
|--------|-------------|--------|
| `simulator-api` | No sources (T-0156); its POM description says what it is reserved for. Reserved for domain types shared across tiers. | **Designed** (empty) |
| `simulator-agent-api` | The agent programming interface. `Agent` (abstract base with thirteen overridable handlers), the sealed `Event` hierarchy, `LifecycleState`, `KernelHandle` (simulated time and wakeups), `MailboxSink` (how producers deliver events), the `MarketConnector` interface with its request and state types (`Order`, `CancelRequest`, `ReplaceRequest`, `MarketDataSubscriptionRequest`, `MarketConnectorState`, `SessionMode`), and `AgentDriver` (the kernel's access to an agent). | **Built** |
| `simulator-kernel` | `Scheduler` and `DefaultScheduler` (the discrete-event scheduler), `AgentKernel` (per-agent mailboxes, the per-agent guard, lifecycle, the failure rule), `WallClockPacer`. | **Built**. The `LatencyApplier` of ADR-008 is **Designed**. |
| `simulator-connector` | The FIX connector: FIX 4.4, and FIX 5.0 SP2 market data over FIXT.1.1 (T-0136), each session in the protocol `WireProtocol`, the registry of the build's protocols, names for it. `ArtioConnectorBootstrap` (one Aeron `MediaDriver` and Artio `FixEngine` per JVM, several `FixLibrary`s, each with its poll thread and its lock, the timer thread), `ArtioMarketConnector` (one per agent), `ArtioSessionSender` (outbound encoding), `ArtioInboundSessionHandler` and `InboundMarketDataDecoder` (inbound decoding and per-instrument books), `Reconnector` with `ReconnectPolicy`, `SubscriptionConfirmPolicy`, `SubscriptionRequestMode`. FIX codecs are generated at build time from `src/main/resources/fix/FIX44.xml`, and the FIX 5.0 SP2 codecs from Artio's FIXT.1.1 session dictionary and `src/main/resources/fix/FIX50SP2.xml` (T-0136). Binary order entry over FIXP 1.1 with SBE application messages (T-0138): the simulator's own FIXP initiator, in `com.soliscode.simulator.connector` beside the Artio classes (`FixpRuntime`, its I/O loops, `FixpSession`, `FixpSessionSender`, the application schemas behind `FixpApplication`), with SBE codecs generated from `src/main/sbe/fixp-session.xml` and `oe-sbe-v1.xml` into `com.soliscode.simulator.connector.fixp.sbe.{session,oe}.generated` ([F-003](../features/003-market-connector/design.md), "FIXP 1.1 order entry"). | **Built**, FIXP order entry included (T-0138). TLS, drop copy, and unsubscribe are **Designed**. |
| `simulator-agents-core` | `TradingAgent` (order tracking, position and profit and loss, market view) with `OrderTracker`, `PositionBook`, `OpenOrder`. The behavioural bases `LiquidityProviderAgent` and `LiquidityTakerAgent`. Six kinds: `MarketMakerAgent`, `MomentumAgent`, `NoiseAgent`, `ValueAgent`, and the RFQ kinds `RfqRequesterAgent` and `RfqDealerAgent` (T-0087), on `ValueEstimates`. `ScenarioAgents`, which builds agents from a loaded scenario. | **Partly built**: six kinds. `ExecutionAlgoAgent` and eight further kinds from [ADR-005](decisions/005-agent-taxonomy.md) are **Designed**. |
| `simulator-config` | `Scenario` and `Deployment` (immutable models), `ScenarioLoader` and `DeploymentLoader` (Jackson YAML, then JSON Schema, then cross-checks, then expansion of instrument tables and relative parameters), `BundleLoader` for a scenario bundle, `ScenarioWriter` for a scenario written out in full, `KindParameters`, `AgentKind`, `SeedSource`, and the JSON Schemas under `src/main/resources/schemas/`. | **Partly built**: a subset of ADR-009's blocks. See section 8. |
| `simulator-controller` | `FundamentalEngine`, `FundamentalProcess` (Ornstein-Uhlenbeck, with jumps and a varying volatility if asked for), `FundamentalParameters`, `SimulationClock` (the engine's own view of time), `ScenarioFundamentals` (builds the engine from a scenario). | **Partly built**. `EventTimeline`, `AgentRegistry`, `MarketLauncher`, and report aggregation are **Designed**. |
| `simulator-control` | No sources (T-0156); its POM description says what it is reserved for. Reserved for the control-plane SBE schemas. | **Designed** (empty) |
| `simulator-metrics` | No sources (T-0156); its POM description says what it is reserved for. | **Designed** (empty) |
| `simulator-report` | The per-instrument report of a run (F-010 R-08, T-0058): `MarketTape`, a mailbox sink that records each instrument's book and trades from the events the agents receive, `Report` and `InstrumentLine`, `ReportWriter` (CSV and a summary in the run directory), and `ReportSettings`; for RFQ, `RfqTape`, and `RecordingConnector`, which wraps an agent's connector to tell the tape what the agent sends (#116). | **Built**: the report of F-010, its RFQ part by #116. ADR-010's report is **Designed**. |
| `simulator-dashboards` | No sources (T-0156); its POM description says what it is reserved for. | **Designed** (empty) |
| `simulator-app` | Assembling and running a scenario in one process. `LocalScenario` (engine plus agents from a scenario), `ScenarioRunner` (the run itself), `MarketLink` and `ArtioMarketLink` (opening an agent's sessions), `StopSignal`, `FillTally`, `RunSummary`. The package `app.market`: `MarketConfiguration` (the one class that knows the market's configuration format), `MarketSettings` (the settings a launched release lists in its jar, which a bundle's `market.yaml` must cover, T-0079), and `MarketProcess` (the market's jar run as a child process). The package `app.orchestrator`: `BundleRun`, `RunState`, `RunStatus` (a run of a bundle from nothing to nothing, F-010). The package `app.service`: `RunService`, `OrchestratorController`, and `OrchestratorApplication`, the orchestrator service behind the admin interface, the simulator's one Spring application (Spring Boot web, T-0065). | **Built**. Everything but `app.service` is plain Java, except that `MarketConfiguration` matches `market.yaml`'s keys with Spring Boot's `ConfigurationPropertyName`, the class the market binds them with (T-0153); no Spring wiring outside `app.service`. |
| `simulator-cli` | `SimulatorCli`, with the `validate`, `run`, `up`, and `serve` commands, and `SimulatorMain`, its entry point and the only `main` method in main code (T-0156). | **Built**. `report` and `stitch` from the `pom.xml` description are **Designed**. |
| `simulator-admin-ui` | The admin interface's webui plugins (T-0065): `SimulatorDataSourcePlugin` (tables) and `SimulatorCommandPlugin` (commands), built as a shaded `-plugin` jar the webui monolith loads, and the application definition in `webui/`. Depends on no simulator module: it reaches `serve`'s HTTP API only. Builds against a local install of the webui framework. | **Built** |
| `simulator-integration-test` | End-to-end tests. `TopologyAFixture` boots the market's `MarketApplication` inside the test JVM with the `topology-a` profile, on free ports, and connects agents to it over loopback. Nine test classes build on it or drive the CLI against it. | **Built** |

Each module's `pom.xml` description and `package-info.java` say what the module holds today; a reserved module has no sources (T-0156), and its description says "reserved for" (T-0046). Keep them so when a module gains or loses something.

### 3.2 Module dependencies

Drawn from the `<dependencies>` of each module's `pom.xml`. Solid arrows are compile-scope dependencies on other simulator modules. Dotted arrows are test-scope.

```mermaid
flowchart TD
    cli["simulator-cli"]
    app["simulator-app"]
    agents["simulator-agents-core"]
    controller["simulator-controller"]
    connector["simulator-connector"]
    kernel["simulator-kernel"]
    config["simulator-config"]
    agentapi["simulator-agent-api"]
    api["simulator-api, empty"]
    control["simulator-control, empty"]
    metrics["simulator-metrics, empty"]
    report["simulator-report, empty"]
    dash["simulator-dashboards, empty"]
    adminui["simulator-admin-ui, webui plugins"]
    webui["webui framework, sibling project"]
    it["simulator-integration-test"]
    market["market-app, sibling project"]

    cli --> app
    cli --> config
    cli --> report
    app --> kernel
    app --> agents
    app --> connector
    app --> config
    app --> controller
    app --> metrics
    agents --> agentapi
    agents --> config
    agents -.-> kernel
    controller --> agentapi
    controller --> control
    controller --> config
    connector --> agentapi
    kernel --> agentapi
    config --> agentapi
    agentapi --> api
    metrics --> control
    report --> control
    adminui -.->|"provided"| webui
    it -.-> cli
    it -.-> app
    it -.-> kernel
    it -.-> agents
    it -.-> controller
    it -.-> config
    it -.-> connector
    it -.-> market
```

`simulator-dashboards` depends on no other module.

What the graph guarantees:

| Property | Rule in [constitution.md](constitution.md#7-isolation-rules) |
|----------|------|
| No path from `simulator-agents-core` or `simulator-agent-api` to `simulator-controller`. | L-2 |
| `simulator-app` is the only production module above both `simulator-agents-core` and `simulator-controller`. | L-3 |
| Only `simulator-connector` declares Artio. | L-4 |
| `simulator-connector` and `simulator-controller` reach agents through `simulator-agent-api` (`MailboxSink`), not through `simulator-kernel`. | L-6 |
| Only `simulator-integration-test` depends on the market, at test scope. | L-1 |

### 3.3 Main third-party dependencies

Versions are properties in the root `pom.xml`.

| Library | Version | Used by | For |
|---------|---------|---------|-----|
| Artio (`artio-core`, `artio-codecs`, `artio-session-codecs`) | 0.177 | `simulator-connector` | FIX engine and codec generation. |
| Aeron | 1.51.0 | `simulator-connector`, through Artio | Transport between Artio's engine and library inside the process. |
| Agrona | 2.4.0 | `simulator-connector`, `simulator-agents-core` | Buffers, and allocation-free maps for trading state. |
| JCTools | 4.0.5 | `simulator-kernel` | The mailbox lanes: `MpscUnboundedArrayQueue` and `MpscArrayQueue`. |
| Jackson (YAML) and networknt `json-schema-validator` 1.5.2 | Jackson from the Spring Boot BOM | `simulator-config` | Parsing and validating configuration. |
| Spring Boot | 4.1.1 | Declared by `simulator-app` and `simulator-cli`; used by `simulator-app`'s orchestrator service (web MVC, T-0065) and by `simulator-integration-test` to boot the market | Version alignment with the market. |
| The webui framework | A release, `webui.version` in the root POM (0.1.3), from the framework's local release repository (T-0068) | `simulator-admin-ui`: its SPI and common types provided by the monolith, its conformance kit, plugin host, and metadata validator for tests | The admin interface (T-0065). `AdminUiBrowserTest` also runs the release's monolith and a shell built from its tag. |
| Micrometer, Commons Math, Commons CSV | managed in the root `pom.xml` or the Spring Boot BOM | Declared by the empty `simulator-metrics` and by `simulator-report`, which uses none of them yet. | **Designed** uses only. |
| LMAX Disruptor, SBE | not in the build | The ADRs give them roles (inbound routing, the control plane). Their entries were removed from the root `pom.xml` in T-0046. An SBE jar is still on the classpath, brought by Artio. | **Designed** uses only. |
| SBE tool (`sbe-tool`) | 1.38.1, brought by Artio's `artio-codecs`; not declared | `simulator-connector`, at build time | Generating the FIXP session and application codecs from their schemas (T-0138). The generated codecs need Agrona only. | **Built** |

## 4. Deployment topologies

The simulator takes its topology names from the market project, which defines three ways of deploying itself ([ADR-003](decisions/003-market-connectivity.md); the market's own description is in that project's `docs/system-design/system/architecture.md`). In all three the simulator's view of the market is the same: FIX over TCP to an order-entry port (Port A) and a market-data port (Port B), in the protocols the deployment gives each population (T-0136), and, for a population whose order entry is FIXP 1.1 (T-0138), the market's binary order-entry port in place of Port A; the rows say which the simulator speaks where.

| Topology | Market layout | Simulator layout in the design | Agent-to-market wire | Status |
|----------|---------------|--------------------------------|----------------------|--------|
| A | All market layers in one JVM. | The simulator JVM embeds the market application through Spring. Agents and market share a process. | FIX 4.4 over loopback TCP; a population's market data FIX 5.0 SP2 over FIXT.1.1 where its deployment says so (T-0136); a population's order entry FIXP 1.1 with SBE to a binary port where its deployment says so (T-0138) | **Partly built**: as a test fixture only. See 4.1. |
| B | Several market processes on one machine. | One or more simulator agent processes and a controller process on the same machine. | FIX 4.4 over loopback TCP | **Designed** |
| C | Market processes across machines. | Agent processes and a controller on machines other than the market's. | FIX 4.4 over the network | **Designed** |

Two further choices are independent of topology in the design:

| Choice | Values | Status |
|--------|--------|--------|
| Session mode: how many FIX sessions each agent has. | `split`: an order-entry session named `<agent>.OE` and a market-data session named `<agent>.MD`. This is the default. `shared`: one session named `<agent>` carrying both. | **Built**. `shared` is unit-tested but has never been run against a market, because the test market serves the two on separate ports ([F-003 out of scope](../features/003-market-connector/requirements.md), [F-009 design](../features/009-deployment-configuration/design.md)). |
| Who starts the market. | External: someone else starts it and the deployment gives its address (`connect_to`). Managed: the simulator launches it as a separate process and shuts it down (`launch`). | Both **Built**. Managed is done by `up` on a bundle, in the simulator's own process, not by a controller ([F-010](../features/010-scenario-bundles/requirements.md) R-05 to R-07, T-0057). |

### 4.1 What runs today

There are two arrangements, and neither is exactly a topology from ADR-003.

```mermaid
flowchart LR
    subgraph RUN["The run command"]
        subgraph SP["Simulator process"]
            S1["Scheduler, agents, fundamental engine, connector"]
        end
        subgraph MP["Market, started separately"]
            M1["FIX acceptors on Port A and Port B"]
        end
        S1 <-->|"FIX 4.4 over TCP"| M1
    end
    subgraph TEST["Integration tests"]
        subgraph TJ["One test JVM"]
            S2["Scheduler, agents, fundamental engine, connector"]
            M2["MarketApplication, Spring profile topology-a"]
            S2 <-->|"FIX 4.4 over loopback TCP"| M2
        end
    end
```

| Arrangement | Description | Where |
|-------------|-------------|-------|
| The `run` command | One simulator process connects to a market that is already running, at the address in the deployment file or on the command line. The simulator does not start, embed, or stop the market. The market may be on the same machine or another. | `SimulatorCli`, `ScenarioRunner`, `ArtioMarketLink` ([F-008](../features/008-running-a-scenario/requirements.md)) |
| The "Topology A" test fixture | `TopologyAFixture` boots the market's `MarketApplication` in the test JVM with the Spring profile `topology-a` and a test configuration file, on ports allocated at test time. The simulator's own Artio runtime and the market's each run their own Aeron `MediaDriver` in separate directories. They meet only on the TCP socket. | `simulator-integration-test` ([F-004](../features/004-topology-a-smoke/requirements.md)) |

A deployment file accepts `topology: A` or no topology at all, and refuses `B` and `C`. With `topology: A` it requires `market.connect_to`. This differs from ADR-009, which says Topology A is always an embedded, managed market and that pairing it with `connect_to` is an error. In the code, `A` means "one simulator process", and embedding the market is something only the tests do.

### 4.2 Designed topologies

For B and C the ADRs add, and nothing yet implements:

- a controller process that reads both configuration files, validates them, and sends each agent process its share ([ADR-009](decisions/009-scenario-configuration-model.md));
- `deployment.processes`, which places ranges of each population on named hosts ([ADR-009](decisions/009-scenario-configuration-model.md));
- an optional `MarketLauncher` in the controller that starts the market from its jar and waits for its FIX port ([ADR-003](decisions/003-market-connectivity.md)). For topology A this is built differently: `up` starts the market from the simulator's own process (`MarketProcess`, F-010);
- the control plane over Aeron: inter-process shared memory in B, UDP in C ([ADR-008](decisions/008-information-model.md));
- a sizing target of 100 to 500 agents per process, halved in split mode because each agent has two sessions ([ADR-002](decisions/002-concurrency%20model.md), [ADR-003](decisions/003-market-connectivity.md)).

## 5. Runtime structure of the one process

This section describes the objects that exist during a run and who owns them. **Built** throughout.

| Object | Count | Created by | Role |
|--------|-------|------------|------|
| `DefaultScheduler` | 1 | `ScenarioRunner` | A priority queue of tasks ordered by simulated time, then by insertion order. `runUntil(t)` runs every task due by `t` on the calling thread and sets the time to `t`. It has no notion of real time. |
| `WallClockPacer` | 1 | `ScenarioRunner` | Calls `runUntil` in steps (50 ms of simulated time by default) and parks until the wall clock has covered the same span. |
| `ForkJoinPool` | 1, two threads by default | `ScenarioRunner` | Runs mailbox drains. |
| `AgentKernel` | 1 | `ScenarioRunner` | Holds a slot per agent: two queues (a must-deliver lane that grows past its nominal 1024 entries, and a best-effort lane bounded at 1024), a guard flag, and error and backlog counters. Implements `MailboxSink`, and hands each agent a `KernelHandle` of its own (`handleFor`). |
| `FillTally` | 1 | `ScenarioRunner` | A `MailboxSink` that wraps the kernel and counts each agent's fills from the raw reports, for the run summary. |
| `FundamentalEngine` | 1 | `LocalScenario` | One Ornstein-Uhlenbeck process per instrument that declares one, and the list of observation subscriptions. Runs on a `SimulationClock`, which in one process is an adapter over the scheduler. |
| Agents | One per population member | `ScenarioAgents` | Each holds its `MarketConnector` and, once registered, its own `KernelHandle`. |
| `ArtioConnectorBootstrap` | 1 | `ArtioMarketLink` | The Artio runtime. Starts on first use. |
| `ArtioMarketConnector` | 1 per agent | The bootstrap | One or two FIX sessions, the connector state machine, pending and active subscriptions, a `Reconnector`. |

### 5.1 The agent lifecycle as built

`LifecycleState` has nine values: `NEW`, `INITIALIZING`, `CONNECTING`, `SUBSCRIBING`, `READY`, `DEGRADED`, `STOPPING`, `STOPPED`, `FAILED`. The kernel uses them as follows.

| Step | What the code does |
|------|--------------------|
| Before registration | `ScenarioRunner` opens every agent's FIX sessions and waits for each connector to report `READY`. Only then is any agent registered. |
| `AgentKernel.register` | Runs synchronously on the caller's thread: `INITIALIZING`, `onInit`, then `CONNECTING`, `SUBSCRIBING`, and `READY` in immediate succession, then `onStart`. The two middle states are passed through without waiting, because the connector is already up. An agent subscribes to market data itself, from `onStart`. |
| Running | Events are delivered in the order described in section 6. The kernel never moves an agent to `DEGRADED`, and does not pause delivery when a session drops. The agent learns of a drop from a `SessionStateEvent`, and its connector refuses sends until it recovers. |
| `requestStop` | `STOPPING`, then a `StopEvent` through the mailbox, `onStop`, then `STOPPED`. While `STOPPING`, only execution reports and cancel rejects already queued are still delivered. Once `STOPPED`, nothing is. A repeated request does nothing. |
| Failure | An error from `onInit` or `onStart` fails the agent at once. Later, a second handler error within the window of the previous one (10 simulated seconds by default) gives the agent its `onStop` once, clears its mailbox, and marks it `FAILED`. Events for a failed agent are counted and dropped. |

This is narrower than the state machine in [ADR-004](decisions/004-agent-architecture.md), which has the kernel drive `CONNECTING` and `SUBSCRIBING` asynchronously and pause delivery in `DEGRADED`. See section 9.

## 6. Data flows

### 6.1 A run from start to finish

**Built** ([F-008](../features/008-running-a-scenario/design.md), [F-009](../features/009-deployment-configuration/design.md)).

```mermaid
sequenceDiagram
    participant U as Operator
    participant C as SimulatorCli
    participant L as Loaders
    participant R as ScenarioRunner
    participant M as ArtioMarketLink
    participant K as AgentKernel
    participant P as WallClockPacer

    U->>C: run scenario.yaml deployment.yaml
    C->>L: load and validate both files
    L-->>C: Scenario and Deployment, or every problem found
    C->>L: fit the deployment to the scenario
    L-->>C: one session name per agent
    C->>M: connect, probing the market's ports
    C->>R: run(scenario, link, stop)
    R->>M: open sessions for every agent, wait for READY
    R->>K: register each agent, which starts it
    R->>R: start fundamental value observations
    R->>P: run(duration, stop)
    Note over P: steps of simulated time, paced to the wall clock
    P-->>R: simulated time covered
    R->>R: stop the fundamental engine
    R->>K: request stop for every agent, wait for STOPPED
    Note over K: each agent cancels its working orders in onStop
    R->>M: log out every session, close the Artio runtime
    R-->>C: RunSummary
    C-->>U: summary on stdout, exit 0
```

Points the diagram does not show:

- If a port does not answer or any session fails to log on, the sessions already opened are logged out and the command exits 1. No agent was started.
- A scenario with no `duration` runs until the process receives `SIGINT` or `SIGTERM`. A shutdown hook sets the `StopSignal`, waits for the run to finish its own shutdown, and ends the process with the run's exit status.
- Exit status is 0 for a valid file or a completed run, 1 for an invalid file or a run that could not start, and 2 for a wrong command line.

### 6.2 An order and its execution report

**Built** ([F-003](../features/003-market-connector/design.md), [F-005](../features/005-agent-behaviours/design.md)).

```mermaid
sequenceDiagram
    participant S as Scheduler thread
    participant A as Agent
    participant C as ArtioMarketConnector
    participant X as Artio session
    participant M as Market
    participant P as Poll thread
    participant K as AgentKernel
    participant F as ForkJoinPool worker

    S->>K: wakeup task falls due
    K->>A: onWakeup, inline, holding the agent's guard
    A->>C: submit(Order)
    C->>C: check state is READY, allocate ClOrdId
    C->>X: encode NewOrderSingle and trySend, holding its library's lock
    C-->>A: ClOrdId, or ConnectorNotReadyException
    X->>M: FIX 35=D on the order-entry session
    M-->>X: FIX 35=8 ExecutionReport
    P->>X: FixLibrary.poll, holding the same library's lock
    X->>P: onMessage
    P->>P: decode into ExecutionReportEvent
    P->>K: enqueue on the must-deliver lane
    K->>F: submit a drain if the guard was free
    F->>A: onExecutionReport, holding the agent's guard
    A->>A: TradingAgent updates order and position, then calls the kind's hooks
```

- `submit`, `cancel`, `replace`, and `subscribe` return as soon as the message is handed to Artio. They never wait for the market. If the connector is not `READY`, or Artio refuses the message, the caller gets a `ConnectorNotReadyException` and nothing is queued for later.
- The connector keeps no record of requests. The agent correlates a report with its order by `ClOrdId` and `OrigClOrdID`, in `TradingAgent`'s `OrderTracker`.
- A cancel or replace that the market refuses arrives as an `OrderCancelRejectEvent`, also must-deliver.

### 6.3 Market data

**Built** ([F-003 R-07, R-11, R-14](../features/003-market-connector/requirements.md)).

| Step | What happens |
|------|--------------|
| Subscribe | The agent calls `subscribe` from `onStart`. The connector sends FIX `MarketDataRequest` (35=V) on the market-data session: one request per instrument by default, or one for all instruments in `combined` mode. |
| Confirm | The subscription is pending until market data has arrived for every instrument in it. After 2 s without data the connector asks again for the silent instruments, up to 3 requests in all. If the market rejects it or the requests run out, the agent receives a `MarketDataSubscriptionFailedEvent`. |
| Receive | The poll thread decodes each snapshot (35=W) or incremental (35=X) message, applies it to a per-instrument book the connector keeps for that session, and enqueues one `MarketDataEvent` carrying the whole book after the update and the last trade. |
| Deliver | The event goes on the best-effort lane. If that lane is full the oldest event in it is dropped and counted. |
| Use | `TradingAgent` copies the book into its market view, then calls the kind's `afterMarketData` hook. |
| After a reconnect | The connector re-sends every subscription that was on the dropped session and stays `DEGRADED` until data arrives again. The agent does nothing. |

Each agent has its own market-data session and its own subscription, so the market sends each agent its own copy. This differs from [ADR-008](decisions/008-information-model.md), where the process receives each update once and fans it out to subscribed agents through a latency layer. **Designed**: that fan-out, the latency layer, and parity groups do not exist.

### 6.4 Fundamental value observations

**Built** for one process ([F-006](../features/006-fundamental-value/design.md)).

| Step | What happens | Thread |
|------|--------------|--------|
| Subscribe | `LocalScenario.startObservations` subscribes each `ValueAgent` to each instrument its population trades, with the population's noise and rate. The engine schedules the first observation one interval ahead. | Scheduler thread, before pacing starts |
| Fall due | The engine advances that instrument's process to the due time by drawing from its exact distribution over the gap, adds the subscriber's own Gaussian noise, enqueues a `PrivateSignal` on the must-deliver lane, and schedules the next. | Scheduler thread |
| Deliver | The agent's `onPrivateSignal` updates its estimate with a Kalman filter. | `ForkJoinPool` worker |
| Trade | On its next arrival the agent compares the best quotes with its estimate and may send an order. | Scheduler thread |

The process is computed only when a value is needed, so its cost follows the number of observations and not the passage of time.

**Designed**: in a multi-process run the controller would send each `PrivateSignal` to the addressee's process over the control plane ([ADR-006](decisions/006-valuation-model.md), [ADR-008](decisions/008-information-model.md)). `FundamentalEngine.applyJump` exists and nothing calls it, because the event timeline that would drive it does not exist.

### 6.5 Flows that are designed only

| Flow | Design | ADR |
|------|--------|-----|
| Market events | The controller keeps a lazy timeline fed by scripted events and stochastic generators. Each event is delivered to informed agents first, applied to fundamental value, then delivered publicly. Agents receive it in `onMarketEvent`. | [007](decisions/007-event-model.md) |
| Control events | Halt, resume, stop, reload, and clock advance, broadcast to every agent process and delivered in `onControl`. | [009](decisions/009-scenario-configuration-model.md) |
| Latency | Each delivery to an agent is delayed by a per-agent base latency plus jitter, drawn once per parity group so that members of a group see the same event at the same time. | [008](decisions/008-information-model.md) |
| Metrics | Each agent process publishes Micrometer snapshots to the controller, which aggregates them and writes a report bundle per run. | [010](decisions/010-observability.md) |

The handlers `onMarketEvent` and `onControl` and the event types `MarketEvent` and `ControlEvent` exist in `simulator-agent-api`. Nothing produces either event.

## 7. Threading model

**Built.** One process, with the following threads. Thread names in code font are set by the simulator and can be found in a thread dump.

| Thread | Count | Started by | What runs on it |
|--------|-------|------------|-----------------|
| Scheduler thread: the thread that calls `WallClockPacer.run`. In the `run` command this is the JVM's main thread. | 1 | The JVM | Before pacing: loading configuration, opening sessions, `register` (so every agent's `onInit` and `onStart`). During pacing: every scheduled task, which means agent wakeups and fundamental value observations. After pacing: shutdown. |
| `ForkJoinPool` workers | 2 by default (`ScenarioRunner.Options.kernelThreads`) | `ScenarioRunner` | Mailbox drains: agent handlers for execution reports, cancel rejects, market data, failed subscriptions, trading status, session state, private signals, and stop. |
| `simulator-artio-poll-0`, `-1`, ... (daemon) | One per library, 4 by default | `ArtioConnectorBootstrap` | Its library's `FixLibrary.poll` in a loop, parking 1 ms when idle. Inside `poll`: Artio's own session traffic, inbound decoding for the library's sessions, and `MailboxSink.enqueue`. It never runs an agent handler. |
| `simulator-artio-timer` (daemon) | 1 | `ArtioConnectorBootstrap` | Reconnect attempts and subscription-confirmation checks, on wall-clock time. |
| `simulator-fixp-io-0`, `-1`, ... (daemon), **Built** (T-0138) | 2 by default, only once a population's order entry is FIXP | `FixpRuntime`, made by `ArtioConnectorBootstrap` | A selector over its FIXP connections: connecting, every read and its decoding, the session messages it answers or sends (keepalive, retransmit requests, terminates), flushing what a send left pending, the sessions' timers, and `MailboxSink.enqueue`. It never runs an agent handler and holds no lock while it enqueues. |
| `simulator-shutdown` | 1, only while the JVM is shutting down | `SimulatorMain.main` | The shutdown hook: requests a stop and waits up to 150 s for the run to end. |
| Artio and Aeron internal threads | Set by those libraries | `FixEngine.launch`, `MediaDriver.launchEmbedded` | The FIX engine's socket and framing work, and the Aeron media driver, which the simulator configures in `ThreadingMode.SHARED`. The simulator neither names nor directly uses these threads. |

In the integration tests the same JVM also holds the embedded market's threads.

### 7.1 The two guarantees

**One event at a time per agent.** Each agent has a guard, an `AtomicBoolean`. Whoever wins a compare-and-set on it may run the agent's handlers, and nobody else may until it is released.

- A producer on any thread calls `enqueue`: it offers the event to the right lane and, if it wins the guard, submits a drain to the `ForkJoinPool`. If it loses, a drain is already running and will pick the event up.
- A drain takes events until both lanes are empty, must-deliver lane first, releases the guard, and checks the lanes once more in case a producer arrived in between.
- A wakeup is different. The scheduler thread takes the guard and runs `onWakeup` itself, inline, then drains whatever else is in the mailbox before releasing. If the guard is held, the wakeup is enqueued like any other event.

So an agent's handlers run on the scheduler thread or on a pool worker, never on two threads at once, and agent state needs no locks. What other threads read while the run is going is published (T-0155): the agents' counters are atomic, and their per-instrument figures (position, P&L, phase, best prices, estimates) are written with release and read with acquire, each on its own. The rest, the working orders above all, is the handlers' alone: `ScenarioRunner` reads an agent's working orders only once `AgentKernel.isDone` says its handlers are done for good. The kernel sets that after the agent's last handler, which its state does not always mean: an agent failed for its backlog is `FAILED` at once, while it may still be inside one. F-005's design lists which is which.

Wakeups run inline because simulated time must advance one event at a time, each handler finishing before the next task fires. Events from the market arrive between those steps and do not have a simulated time of their own: the connector stamps them with the scheduler's current time when it enqueues them.

**One thread at a time in each Artio library.** An Artio `FixLibrary` and all its sessions share one outbound publication and are not thread-safe. `ArtioConnectorBootstrap` runs several libraries in its one engine (four by default, T-0062) and gives each a fair, reentrant lock of its own, held:

- by the library's poll thread around each `poll`;
- by any agent thread (scheduler or pool worker) around each send on one of the library's sessions, inside `ArtioSessionSender`;
- by the timer thread and the session-opening thread around `initiate` on the library.

Each connector is given the next library in turn, and both its sessions belong to it, so one poll thread reads all of an agent's inbound messages, in order. A send waits only for its own library's poll and its own library's other senders.

Each lock is fair so that a sender waits for at most one poll. It is reentrant, so code that already holds it, such as a session callback running inside `poll` that restores a subscription, can send without deadlocking. A test fails the build if any other class calls `trySend` or `FixLibrary.poll` (rule L-8).

**One lock per FIXP connection, taken last** (Built, T-0138). A FIXP order-entry session uses no Artio library. Its connection's write lock guards its encoders and its pending output, and is held by a sending thread (the agent's, the timer's) or its I/O thread only to encode and write one frame; nothing else is taken while it is held, so it may be taken under a library's lock and under none. What the I/O thread reads is its alone. A connector with order entry on FIXP and market data on FIX has its sessions read by two threads, so its fills and its market data are each in order, not in one order across both ([F-003](../features/003-market-connector/design.md), "FIXP 1.1 order entry").

**One lock of the connector's own, taken after the library's.** Each `ArtioMarketConnector` guards its trading-status state with `tradingStatusLock` (T-0088, [F-003](../features/003-market-connector/design.md)), which the poll thread, the agent's thread and the timer thread all take. The order is always the library's lock first, then `tradingStatusLock`, never the reverse: the poll thread takes it while holding the library's lock, inside `poll`, and nothing is sent, so no library's lock is taken, while it is held. The agent's thread takes it, lets it go, and only then sends.

### 7.2 Consequences worth knowing

| Consequence | Detail |
|-------------|--------|
| A slow handler on the scheduler thread delays simulated time. | Wakeups and observations run there, and a wakeup that sends waits there for its library's lock. The pacer does not wait after a step that overran, so the run catches up, but everything due in that step was late. A run that falls more than a second behind the wall clock logs a warning, and its summary says how far behind it fell (T-0062). |
| Two clocks are in use. | Agent logic and the fundamental engine run on simulated time. Reconnect backoff and subscription confirmation run on the wall clock. In wall-clock mode they advance together. Accelerated time would separate them. |
| Simulated time moves while a pool worker is in a handler. | `currentTime()` read twice in one handler can differ. |
| Shutdown order matters. | `ArtioConnectorBootstrap.close` signals every poll thread, waits for each to end, and only then closes its library; then the engine and the media driver. A poll thread is never interrupted. |

### 7.3 Designed, not built

[ADR-002](decisions/002-concurrency%20model.md) and [ADR-004](decisions/004-agent-architecture.md) describe an LMAX Disruptor between Artio and the mailboxes, and a single-producer mailbox. Neither exists: the poll thread enqueues straight into multi-producer queues. See section 9.

## 8. Configuration

### 8.1 The files

| File | Says | Read by | Status |
|------|------|---------|--------|
| Scenario file, any name, conventionally `scenario.yaml` | What runs: instruments, fundamental value processes, agent populations, duration, seed. | `ScenarioLoader` in `simulator-config` | **Partly built** |
| Deployment file, conventionally `deployment.yaml` | Where it runs: the market's address, session mode, session names. | `DeploymentLoader` in `simulator-config` | **Partly built** |
| Instrument table, named by the scenario, conventionally `instruments.csv` | One row per instrument: its symbol, price, and figures the scenario's parameters may read ([F-010](../features/010-scenario-bundles/requirements.md) R-03). | `ScenarioLoader` | **Built** |
| Scenario bundle: a directory of `scenario.yaml`, `deployment.yaml`, and, when used, the instrument table and `market.yaml` | One scenario as a whole, checked together ([F-010](../features/010-scenario-bundles/requirements.md) R-02). | `BundleLoader` in `simulator-config` | **Partly built**: `market.yaml` is checked and not yet used |
| `schemas/scenario.schema.json`, `schemas/deployment.schema.json`, `schemas/agents/*.schema.json` in `simulator-config/src/main/resources/` | The shape of the two files (JSON Schema, Draft 2020-12). One schema per agent kind for its `parameters`, and `agents/forms.schema.json` for the forms a per-instrument parameter takes. | The loaders | **Built** |
| `config/checkstyle/simulator-rules.xml` | The simulator's own Checkstyle rules, beside soliscode-parent's: the Spring confinement and `javax`/`jakarta.inject` isolation rules of [constitution.md, section 7](constitution.md#7-isolation-rules) (T-0156). | The build | **Built** |
| `simulator-connector/src/main/resources/fix/FIX44.xml` | The FIX 4.4 dictionary the codecs are generated from. | The build | **Built** |
| `simulator-connector/src/main/resources/fix/FIX50SP2.xml` | The standard FIX 5.0 SP2 dictionary, cut to the market-data messages by `tools/fix-dictionaries/trim.py`; with Artio's FIXT.1.1 session dictionary, the source of the FIX 5.0 SP2 codecs (T-0136). | The build | **Built** |
| `simulator-connector/src/main/sbe/fixp-session.xml`, `fixp-session.NOTICE.md`, `oe-sbe-v1.xml`; `NOTICE` at the root | The FIXP 1.1 session schema, unmodified, with its attribution (CC BY-ND 4.0), and the market project's order-entry schema, each with its checksum; the source of the SBE codecs (T-0138). Not in the jar. | The build | **Built** |
| `simulator-integration-test/src/test/resources/application-topology-a.yml` | The embedded market's configuration for tests: instruments, firms, and the three agents' sessions. | The test fixture | **Built** (test only) |
| `simulator-integration-test/src/test/resources/scenarios/*.yaml`, `deployments/*.yaml` | Working examples of both files, used by the smokes. | Tests | **Built** (test only) |

Both configuration files are loaded the same way: parse YAML with Jackson (a repeated key is an error), validate against the schema, then check in Java what a schema cannot express. A file that fails is refused with every problem found, each with its path in the file. Unknown keys are refused.

In the design the controller reads both files and agent processes never see the YAML ([ADR-009](decisions/009-scenario-configuration-model.md)). Today the one process reads both.

### 8.2 The scenario file

Full key tables are in [F-007 requirements, Configuration](../features/007-scenario-configuration/requirements.md).

| Block | Built | Designed, and refused if present |
|-------|-------|----------------------------------|
| `schema_version` | Must be `1`. | |
| `scenario` | `id`, `description`, `seed`, `duration` (a simulated time such as `30s` or `6h30m`, or `ongoing` or absent for run-until-stopped), `time_mode`. | `time_mode: ACCELERATED` passes validation and is refused by `run`. |
| `instruments[]` | `id`, `asset_class`, `tick_size`, `starting_price`, and an optional `fundamental` block (`kappa`, `sigma_s`, `r_bar`, `initial_value`, `reflection`). Prices are written as prices and held as whole ticks. | |
| `populations.<name>` | `kind` (one of `MarketMakerAgent`, `MomentumAgent`, `NoiseAgent`, `ValueAgent`, `RfqRequesterAgent`, `RfqDealerAgent`), `count`, `instruments` (`ALL`, `EXPLICIT([...])`, `WHERE(column=value)`, or a YAML list), `instruments_per_agent`, `parameters`, `private_signal` (required for `ValueAgent`), `market_data.depth`, `phases`. | `latency`, `market_event_subscription`, `overrides`, the `MATCH(...)` selector, `market_data.trades`, `market_data.incremental`. |
| `events`, `event_generators`, `controls` | Accepted only when empty. | Any content. |
| `observability`, `extends` | | Refused as unknown keys. |

A small scenario, cut down from `scenarios/short-run.yaml` in the integration-test resources:

```yaml
schema_version: 1
scenario:
  id: short-run
  duration: 5s
instruments:
  - id: AAPL
    starting_price: 100
populations:
  market_maker:
    kind: MarketMakerAgent
    count: 1
    instruments: ALL
    parameters: { half_spread_ticks: 2, quote_size: 100, max_skew_ticks: 5, inventory_limit: 1000 }
  noise:
    kind: NoiseAgent
    count: 1
    instruments: ALL
    parameters: { wakeup_rate_hz: 10, order_size: 40 }
```

**Seed.** `scenario.seed` is optional. With one, `SeedSource` derives an independent random stream for each instrument's process and each agent from the seed, a stream name, and an index, so adding a population does not shift another's stream. Without one, every generator is seeded by the JVM and runs differ ([F-007 R-08](../features/007-scenario-configuration/requirements.md)).

### 8.3 The deployment file

Full key tables are in [F-009 requirements, Configuration](../features/009-deployment-configuration/requirements.md).

| Key | Built | Designed, and refused if present |
|-----|-------|----------------------------------|
| `schema_version` | Must be `1`. | |
| `deployment.topology` | `A`, or absent. | `B`, `C`. |
| `deployment.sessions` | `mode` (`split` or `shared`), `name_pattern` (default `SIM_AGENT{n}`, with placeholders `{n}`, `{population}`, `{index}`), `first_number`, `names` (explicit names for individual agents), `heartbeat_interval`, `status_requests` (`order_entry`, `market_data` or `none`: the session that asks each instrument's status, T-0088), `status_request_type` (`subscribe` or `snapshot`: whether it asks for changes, 263=1, or where each stands only, 263=0, T-0088). | |
| `deployment.market.connect_to` | `host`, `port_a` (order entry), `port_b` (market data, required in split mode and refused in shared mode), `comp_id` (default `MARKET`). Exactly one of this and `launch`. | `tls`. |
| `deployment.market.market_data_requests` | `per-instrument` (default) or `combined`. | |
| `deployment.market.launch` | `jar` or `release`, `settings`, `ready_timeout`, `stop_timeout`, `heap`, `comp_id`, `ports` ([F-010](../features/010-scenario-bundles/requirements.md) R-05, T-0057). Taken only by `up`. | |
| `deployment.controller`, `deployment.processes` | | Refused: multi-process placement. |

An agent's name is its id inside the simulator and the stem of its FIX `SenderCompID`. `Deployment.sessionNames(scenario)` fits a deployment to a scenario and refuses a pairing in which a named population does not exist, an index is out of range, or two agents would share a name. The market must already be configured to accept those session names. The simulator does not check this, and the sibling market accepts a logon from a name it does not know ([F-008 design, open questions](../features/008-running-a-scenario/design.md)).

The session-naming keys and `market_data_requests` are additions made by F-009. ADR-009 does not say how an agent is mapped to a session.

### 8.4 The command line

**Built** ([F-008](../features/008-running-a-scenario/requirements.md), [F-009 R-08](../features/009-deployment-configuration/requirements.md)). The entry point is the class `com.soliscode.simulator.cli.SimulatorMain`. There is no packaged executable or script.

```
simulator validate <scenario.yaml> [<deployment.yaml>] [--expand]
simulator validate <bundle directory> [--expand] [--market-config]
simulator up <bundle directory> [--step-ms <n>] [--runs <dir>]
simulator run <scenario.yaml> <deployment.yaml> [--step-ms <n>]
simulator run <scenario.yaml> --host <host> --oe-port <port> --md-port <port>
              [--market-comp-id <id>] [--session-prefix <text>] [--first-session <n>]
              [--step-ms <n>] [--md-requests per-instrument|combined]
```

`validate` connects to nothing. Given a directory it reads a scenario bundle ([F-010](../features/010-scenario-bundles/requirements.md)), and `--expand` prints the scenario written out in full. `run` does not take a bundle; `up` does (**Built**, F-010 R-07): it starts the market when the bundle's deployment launches it, runs the scenario, and stops everything it started, with the run's files in a run directory. `--market-config` prints the configuration a launched market would be given. With a deployment file, `run` takes everything about the market and the sessions from the file and accepts only `--step-ms` beside it. Without one, the options are turned into an equivalent `Deployment` of split sessions, so there is a single path through the runner. The `report` and `stitch` commands of ADR-009 and ADR-010 are **Designed**.

### 8.5 Settings that are not in any file

These are set in code, with defaults. The feature documents give some of them property names beginning `simulator.`, but nothing binds those names to a file.

| Setting | Default | Where |
|---------|---------|-------|
| Mailbox lane capacity | 1024 per lane, nominal for the must-deliver lane | `AgentKernel` constructor |
| Must-deliver backlog ceiling | 100,000 events | `AgentKernel` constructor |
| Error window for failing an agent | 10 simulated seconds | `AgentKernel` constructor |
| Pool threads for agent handlers | 2 | `ScenarioRunner.Options` |
| Wait for agents to stop | 10 s | `ScenarioRunner.Options` |
| Pacing step | 50 ms, and `--step-ms` on the command line | `ScenarioRunner.Options` |
| Logon timeout | 10 s | `ArtioConnectorBootstrap.BootstrapConfig` |
| Logout timeout | 5 s | `BootstrapConfig` |
| Poll fragment limit, idle park | 10, 1 ms | `BootstrapConfig` |
| Reconnect backoff | 1 s rising to 30 s, unlimited attempts | `ReconnectPolicy.defaults()` |
| Subscription confirmation | 2 s, doubling, 3 requests, within 16 s (F-003 R-14) | `SubscriptionConfirmPolicy.defaults()` |

Three connector settings have moved to the deployment file: the heartbeat interval proposed at logon, `sessions.heartbeat_interval`, default 30 s, and the session that asks for each instrument's status, `sessions.status_requests`, default `order_entry`, with what it asks for, `sessions.status_request_type`, default `subscribe` (T-0088). The deployment file is the intended home for the rest of the connector settings ([F-009 design, open questions](../features/009-deployment-configuration/design.md)).

## 9. Where the ADRs and the code differ

The ADRs are proposals and were written before the code. This table lists each place found where the two disagree about something that has been built. Things the ADRs describe that have simply not been started are in [constitution.md, section 4.2](constitution.md#42-in-scope-designed-not-built) and are not repeated here.

| Topic | The ADR says | The code does | Where to look |
|-------|--------------|---------------|---------------|
| Wire protocol | FIX 4.4 tag=value over TCP for every session ([ADR-003](decisions/003-market-connectivity.md)); [ADR-011](decisions/011-binary-order-entry-fixp.md) adds FIXP 1.1 with SBE for order entry. | FIX 4.4, and FIX 5.0 SP2 over FIXT.1.1 for the market-data sessions of a population whose deployment says so (T-0136). FIXP 1.1 with SBE application messages for the order-entry sessions of such a population is **Built** (T-0138). | [F-003](../features/003-market-connector/requirements.md) R-32, R-33, [F-009](../features/009-deployment-configuration/requirements.md) R-11 |
| Inbound routing | An LMAX Disruptor carries inbound FIX events from Artio to agent mailboxes ([ADR-002](decisions/002-concurrency%20model.md), [ADR-004](decisions/004-agent-architecture.md)). | No Disruptor. The Artio poll thread decodes and enqueues directly. The Disruptor is not in the build. | `ArtioInboundSessionHandler`, `AgentKernel.enqueue` |
| Mailbox structure | One single-producer ring buffer per agent, default 1024 entries, with 25% reserved for must-deliver events ([ADR-004](decisions/004-agent-architecture.md)). | Two multi-producer queues per agent: a must-deliver lane that grows past a nominal 1024 entries (`MpscUnboundedArrayQueue`) and a best-effort lane bounded at 1024 (`MpscArrayQueue`). The feature design explains why: there are several producers ([F-002 design](../features/002-agent-kernel/design.md)). | `AgentKernel` |
| Delivery order | Events are delivered in arrival order across kinds, with no priority lane ([ADR-004](decisions/004-agent-architecture.md)). | A drain empties the must-deliver lane before taking from the best-effort lane. An execution report can overtake market data that arrived before it. [F-002 design](../features/002-agent-kernel/design.md) states this choice. | `AgentKernel.poll` |
| Must-deliver overflow | The producer blocks. A must-deliver event is never dropped ([ADR-004](decisions/004-agent-architecture.md)). | The event is never dropped and the producer never blocks: the lane grows, and an agent whose backlog passes a ceiling is failed. Blocking would deadlock a poll thread, which holds its library's lock, against an agent waiting for that lock to send ([F-002 R-04 and design](../features/002-agent-kernel/design.md)). | `AgentKernel.enqueue` |
| Wakeups | A wakeup is enqueued into the mailbox like any other event ([ADR-004](decisions/004-agent-architecture.md)). | A wakeup is dispatched inline on the scheduler thread, under the agent's guard. It goes to the mailbox only if the guard is held. | `AgentKernel.scheduleWakeup`, `deliverInline` |
| Failure rule | Two consecutive errors within a window fail an agent ([ADR-004](decisions/004-agent-architecture.md)). | A second error within the window of the previous one fails it, whatever succeeded in between. The feature document explains why ([F-002 R-08](../features/002-agent-kernel/requirements.md)). | `AgentKernel.handleHandlerError` |
| Lifecycle | The kernel drives `CONNECTING` and `SUBSCRIBING` as real phases and pauses delivery in `DEGRADED` ([ADR-004](decisions/004-agent-architecture.md)). | The connector is connected before the agent is registered. The kernel passes through `CONNECTING` and `SUBSCRIBING` at once and never sets `DEGRADED`. | `AgentKernel.register`, section 5.1 |
| Handlers | Nine handlers, ten with `onPrivateSignal` ([ADR-004](decisions/004-agent-architecture.md), [ADR-006](decisions/006-valuation-model.md)). The ADR-004 table was later amended to add two more. | Thirteen: the ten, plus `onOrderCancelReject`, `onMarketDataSubscriptionFailed` and `onTradingStatus` (T-0088). [F-002 R-06](../features/002-agent-kernel/requirements.md) lists them. | `Agent` |
| Where `MarketConnector` lives | `simulator-agent-api` depends on the connector's API, and `simulator-agents-core` depends on `simulator-connector` ([ADR-004](decisions/004-agent-architecture.md), [ADR-005](decisions/005-agent-taxonomy.md)). | The `MarketConnector` interface is in `simulator-agent-api`. `simulator-connector` depends on `simulator-agent-api`, and `simulator-agents-core` does not depend on `simulator-connector` at all. | Module poms |
| Extension mechanism | New kinds register through `ServiceLoader` with an `AgentFactory`, and supply their own parameter schema ([ADR-004](decisions/004-agent-architecture.md), [ADR-009](decisions/009-scenario-configuration-model.md)). | No `AgentFactory` exists. The six kinds are an enum in `simulator-config` and a `switch` in `ScenarioAgents`. | `AgentKind`, `ScenarioAgents` |
| Wall-clock mode | The scheduler is anchored to `System.nanoTime()` ([ADR-002](decisions/002-concurrency%20model.md)). | The scheduler knows nothing of real time. `WallClockPacer` drives it in steps and waits between them. | `WallClockPacer` |
| Topology A | The simulator JVM embeds the market, and `connect_to` with Topology A is rejected ([ADR-003](decisions/003-market-connectivity.md), [ADR-009](decisions/009-scenario-configuration-model.md)). | `topology: A` requires `connect_to`. Only the tests embed the market. | Section 4.1 |
| Session names | `AGENT0001.OE` and `AGENT0001.MD` by convention, allocated by the controller ([ADR-003](decisions/003-market-connectivity.md)). | `SIM_AGENT1.OE` and `SIM_AGENT1.MD` by default, from the deployment file's pattern. | `Deployment` |
| Reconnect | Artio attempts the reconnect ([ADR-003](decisions/003-market-connectivity.md)). | Artio does not reconnect an initiator. The connector's `Reconnector` does it ([F-003 R-10](../features/003-market-connector/requirements.md)). | `Reconnector` |
| Artio version | 0.168 ([ADR-003](decisions/003-market-connectivity.md)). | 0.177. | Root `pom.xml` |
| Market-data fan-out | One subscription per process, fanned out to agents ([ADR-008](decisions/008-information-model.md)). | One market-data session and one subscription per agent. | `ArtioMarketConnector` |
| Fundamental process step | An Euler step of 1 ms by default, with a lazy closed form as an optimisation ([ADR-006](decisions/006-valuation-model.md)). | The exact closed form only. There is no step size, except that a varying volatility (T-0073) is held over steps of a fiftieth of its half life, at most 10 s, with the value exact within each. | `FundamentalProcess` |
| Reproducibility | "No reproducibility requirement" ([ADR-005](decisions/005-agent-taxonomy.md), [ADR-006](decisions/006-valuation-model.md), [ADR-007](decisions/007-event-model.md)), and opt-in by seed ([ADR-009](decisions/009-scenario-configuration-model.md)). | Opt-in by `scenario.seed`, as ADR-009 says. | `SeedSource` |
| Scenario parameters | Examples use basis points (`spread_bps`, `threshold_bps`) and `EXPLICIT`, `ALL`, `MATCH` selectors ([ADR-009](decisions/009-scenario-configuration-model.md)). | Parameters are in ticks. `MATCH` is refused. Of ADR-009's example scenarios only the minimal one loads ([F-007 requirements](../features/007-scenario-configuration/requirements.md)). | `schemas/` |
| `simulator-app` | A Spring Boot application ([ADR-003](decisions/003-market-connectivity.md), [ADR-009](decisions/009-scenario-configuration-model.md)). | Plain Java, except the orchestrator service (`app.service`, T-0065), a small Spring Boot web application started by `serve`, and `MarketConfiguration`'s use of Spring Boot's `ConfigurationPropertyName` to match `market.yaml`'s keys as the market binds them (T-0153); scenarios are still run by plain Java. | `simulator-app` |

## 10. Further reading

| Topic | Document |
|-------|----------|
| Time and the scheduler | [ADR-001](decisions/001-time-model.md), [F-001](../features/001-des-kernel/design.md) |
| Concurrency and tiers | [ADR-002](decisions/002-concurrency%20model.md), [F-002](../features/002-agent-kernel/design.md) |
| Connectivity, topologies, session modes | [ADR-003](decisions/003-market-connectivity.md), [F-003](../features/003-market-connector/design.md), [F-004](../features/004-topology-a-smoke/design.md) |
| The agent base class and lifecycle | [ADR-004](decisions/004-agent-architecture.md), [F-002](../features/002-agent-kernel/requirements.md) |
| Agent kinds | [ADR-005](decisions/005-agent-taxonomy.md), [F-005](../features/005-agent-behaviours/design.md) |
| Fundamental value | [ADR-006](decisions/006-valuation-model.md), [F-006](../features/006-fundamental-value/design.md) |
| Market events | [ADR-007](decisions/007-event-model.md) |
| Information channels and latency | [ADR-008](decisions/008-information-model.md) |
| Scenario and deployment configuration | [ADR-009](decisions/009-scenario-configuration-model.md), [F-007](../features/007-scenario-configuration/design.md), [F-009](../features/009-deployment-configuration/design.md) |
| Running a scenario | [F-008](../features/008-running-a-scenario/design.md) |
| Observability | [ADR-010](decisions/010-observability.md) |
| Binary order entry, FIXP 1.1 with SBE | [ADR-011](decisions/011-binary-order-entry-fixp.md), [F-003](../features/003-market-connector/design.md) |
| Domain concepts and state machines | [domain-model.md](domain-model.md) |
| FIX messages field by field, the agent API, file formats, command line | [api-contracts.md](api-contracts.md) |
| Code conventions, build, dependencies, library usage | [../reference/](../reference/) |
| Delivery history | The GitLab issues of [soliscode/soliscode-simulator](https://gitlab.com/soliscode/soliscode-simulator/-/issues), issue #N being task T-N; the board they were migrated from is in [docs/archive/](../../archive/) |

ADR-003: Market Connectivity
Status: Proposed
Deciders: TBD
Date: 2026-05-22
Depends on: ADR-001 (DES time model), ADR-002 (multi-process concurrency)

Context
ADR-002 fixes Artio as the FIX engine inside each agent process. This ADR specifies how the simulator actually connects to the market under test: the deployment topology vocabulary, the wire protocol surface, the Artio Library/Engine split, the structure of FIX sessions per agent (order entry vs. market data), and the role of SBE.

The market under test is the sibling [`../../../../market`](../../../../market) project. Its session layer accepts FIX 4.4 over TCP, validates orders in `PreTradeValidator`, and forwards them to a matching layer via an internal pluggable transport (`InProcessTransport`, `SocketTransport`, or `HighPerfTransport` over Aeron). The internal binary codec (`SbeCodec`) is a market-internal concern; the simulator never sees it. The wire format between simulator and market is FIX text. See market [ADR-004 Transport and Codec](../../../../market/docs/system-design/system/decisions/004-transport-and-codec.md), [ADR-008 Session Layer Design](../../../../market/docs/system-design/system/decisions/008-session-layer-design.md), and the market's [architecture.md](../../../../market/docs/system-design/system/architecture.md) for topology definitions.

The market defines three deployment topologies and the simulator must support all three with the same agent code:

- **Topology A — Single Process.** All market layers run in one JVM; the market's internal Transport between layers is `InProcessTransport` (no encoding). No persistence. Intended for development, testing, and simulation.
- **Topology B — Multi-Process, Single Machine.** Session, Sequencer, and Matching each run in their own market process on one host; market-internal transport is `SOCKET` or `HIGH_PERF` (Aeron IPC). Durable command log. Active-passive standby matching process.
- **Topology C — Multi-Machine.** Session, Sequencer, Matching, and market-data processes may run on different hosts; market-internal transport is `SOCKET` or `HIGH_PERF` (Aeron over UDP). Multiple session-layer instances may run in parallel.

Inside the market, the topology choice governs only the *internal* transport between market layers. The external client interface — the simulator's view — is FIX over TCP in all three topologies, with at minimum two acceptor ports (Port A for order entry, Port B for market data), optionally a Port C for drop copy. The market enforces cross-port message-type rejection by default (AC-FS-14, AC-FS-15), but a future market configuration may collapse order entry and market data onto a single shared session. The simulator must be configurable both ways so it can be run against whatever session topology the market exposes.

Three things must therefore be true of the simulator's connector layer: (a) each agent looks to the market like an independent FIX counterparty with its own `SenderCompID` so that the session layer, sequence numbers, heartbeats, and pre-trade checks exercise their real code path; (b) thousands of FIX sessions per process must be achievable without thread-per-session blowup; (c) the same agent code must run unchanged across all three market topologies and across both shared-session and split-session configurations.

Survey of Existing Simulators

ABIDES (JPM, 2019) — Agents exchange messages through an in-process kernel modelled on NASDAQ ITCH/OUCH semantics but never marshalled to a wire protocol. There is no real exchange to connect to. This is the dominant academic approach because the simulator and the exchange are the same artefact, and it sidesteps connectivity entirely. The cost is that ABIDES cannot validate any real exchange implementation: timing pathologies in a FIX session, sequence-number desync after a disconnect, or pre-trade-check rejections are simply not modelled. [GitHub](https://github.com/jpmorganchase/abides-jpmc-public), [arXiv](https://arxiv.org/abs/1904.12066)

MAXE (Oxford-Man) — Same shape as ABIDES: a message-driven C++ kernel where the exchange and the agents are objects in the same process. Customisable matching rules but no wire protocol. [GitHub](https://github.com/maxe-team/maxe)

Stockyard (INFORMS WSC 2017) — In-process but speaks real NASDAQ protocols (ITCH for market data, OUCH for order entry) at the API boundary. Software architecture introduces a configurable network-latency matrix so that even though messages are not actually serialised to a socket, the latency profile of a real deployment is reproduced. Half a step toward over-the-wire realism, and notably distinguishes order entry (OUCH) from market data (ITCH) as separate channels. [INFORMS PDF](https://www.informs-sim.org/wsc17papers/includes/files/092.pdf)

SHIFT (Stevens Institute, 2020) — Genuinely multi-process. A C++ matching engine, a brokerage center, and arbitrary numbers of trader clients (desktop, web, C++ API) run as separate OS processes and speak FIX over TCP. SHIFT is the closest architectural analogue to what we are building. The price of that realism is operational: SHIFT requires running and coordinating multiple long-lived processes for any non-trivial scenario, with no equivalent of an in-process "Topology A" for inner-loop development. [Stevens FSC](https://fsc.stevens.edu/high-frequency-trading-simulation-system/), [arXiv](https://arxiv.org/abs/2002.11158)

DBSE (Bristol, 2019) — A cloud-native multi-machine extension of the BSE simulator. Implements a subset of FIX over TCP/UDP and launches exchange and trader processes in geographically separate cloud zones to study real planetary-scale latency. Demonstrates that thousands of FIX-speaking agents across machines is operationally feasible. Topology C analogue. [arXiv](https://arxiv.org/abs/1909.12926)

DistributedATS (open-source) — Production-style architecture rather than a simulator per se, but informative: FIX gateways accept FIX from clients and re-emit business events as DDS topic publications consumed by separate matching-engine processes. Confirms that splitting order entry and market data onto separate gateway endpoints is a common production pattern, not just a NASDAQ convention. [GitHub](https://github.com/mkipnis/DistributedATS)

Commercial FIX simulators (FIXSIM, PhiFIX, Esprow ETP, B2BITS) — These target FIX conformance testing for buy-side firms, not multi-agent market simulation. They simulate the *exchange* to a small number of *client systems* — the inverse of our problem. They do, however, consistently model order-entry and market-data sessions as configurable: a tester chooses whether a given client uses one session or two. [FIXSIM](https://www.fixsim.com/fix-simulator), [PhiFIX](https://www.phifix.com/products/fix-simulator/), [Esprow ETP](https://www.esprow.com/products/fix-testing/fix-exchange-simulator.php), [B2BITS](https://www.b2bits.com/trading_solutions)

Artio (Real Logic) — The FIX engine itself, not a simulator. Critical for this decision because Artio is the only Java-side FIX engine designed to manage thousands of sessions in a single JVM without thread-per-session. Sessions are pure data; a small NIO thread pool drives all socket I/O; a single timer wheel manages all heartbeats. The Engine/Library split lets sessions roam between application processes and survive application restarts. Multiple `Session` objects per `FixLibrary` instance is the supported scaling axis. [Artio Session Management wiki](https://github.com/artiofix/artio/wiki/Session-Management)

Real exchanges (CME, NASDAQ, ICE) — All run separate FIX sessions for order entry and market data, on separate ports, with cross-port message rejection. This is the industry norm and the market's default. The simulator's default configuration must therefore be "split sessions"; "shared session" is an opt-in mode for use against a market configured the same way.

Options Considered

Option A: In-process bypass for Topology A, FIX-over-TCP for B and C
In Topology A, where simulator and market run in the same JVM, agents bind directly to a market-internal API (e.g. an `OrderEntryService` injected by Spring) and skip the FIX session layer entirely. In Topology B/C agents use Artio FIX over TCP.
Pros: Topology A is maximally fast — no socket, no codec, no FIX state machine.
Cons: Topology A bypasses the FIX session layer, pre-trade validation, sequence-number handling, and heartbeat behaviour — exactly the surface a market-simulator most wants to exercise. Two implementations of the connector to keep in sync. Whole classes of bugs invisible in the inner-loop topology where developers spend the most time. Symmetric with the trap ABIDES falls into and incompatible with the market's stated Topology A purpose ("development, testing, and simulation" — meaning simulation of clients, not of a private API).

Option B: One FIX-only connector across all three topologies, configurable session structure (Recommended)
Agent code targets a single `MarketConnector` backed by an Artio `FixLibrary` instance. Every agent uses FIX always — same session state machine, same logon, same heartbeats, same pre-trade-check round-trip — regardless of topology. What changes between topologies is only the OS-level wiring beneath Artio:

- **Topology A**: simulator JVM embeds the market application. Agents talk to the market's session-layer FIX acceptor over loopback TCP (127.0.0.1). Same FIX 4.4 wire format; only the network hop is the loopback driver, not a NIC.
- **Topology B**: simulator process(es) run on the same machine as the market processes. Agents talk to the market's session-layer acceptor over loopback or local-bridge TCP. Multiple market processes (session/sequencer/matching) coexist; the agent only ever sees the session-layer port.
- **Topology C**: simulator processes run on different machines than the market processes. TCP over the network to the market's session-layer host(s). If the market runs multiple session-layer instances (Topology C parallel sessions), agents are assigned to specific session-layer hosts by configuration.

Session structure is a second, orthogonal configuration axis:

- `split` (default, matches market default): each agent owns two FIX sessions — one to Port A for order entry, one to Port B for market data. Two `SenderCompID`s per agent, two `Session` objects, but the agent's view is a single `MarketConnector` that fans messages to the right session by message type.
- `shared`: each agent owns a single FIX session that carries both order entry and market data on the same port. Only valid against a market configured to accept order entry and market data on the same acceptor.

Pros: One code path for agent logic and for the FIX session state machine. The FIX session layer is exercised in every topology, including Topology A. Session-structure is a config switch invisible to agent code; the same scenario runs in shared and split modes. Maps the simulator's three deployment topologies onto the market's three deployment topologies one-to-one — same vocabulary, same operational mental model.
Cons: Topology A is not as fast as direct API binding would be; loopback TCP plus FIX parsing is in the path (low microseconds per message). Acceptable: developer iteration time is dominated by JVM startup and scenario warm-up, not per-message latency. In split mode, an agent owns two sessions, doubling its session-count footprint on the market — this needs to be reflected in agent-process sizing.

Option C: A non-FIX simulator protocol
Design a simulator-native protocol (e.g. SBE-over-Aeron) for agent-to-market communication, bypassing FIX entirely. The market would gain a new transport. Most existing academic simulators effectively do this.
Pros: Lowest possible per-message overhead. Aligns with the high-perf transport already in the market.
Cons: Adds a major new surface to the market — a non-FIX inbound transport with its own authentication, sequencing, recovery semantics, and pre-trade-check integration. Defeats the simulator's primary purpose, which is to exercise the market's FIX surface at realistic scale. Rejected.

Decision
Adopt Option B: one FIX-only connector across all three topologies (A, B, C), with session structure configurable as `split` (default) or `shared`.

Topology mapping
The simulator inherits the market's three-topology vocabulary verbatim. `simulator.topology` takes one of three values:

| Simulator topology | Market topology | Simulator process layout | Agent-to-market wire |
|--------------------|-----------------|---------------------------|----------------------|
| `A` | A (single process) | Simulator JVM embeds market application via Spring; agents are objects in the same JVM | Loopback TCP, FIX 4.4 |
| `B` | B (multi-process, single machine) | Simulator runs as one or more separate processes on the same machine as the market processes | Loopback TCP, FIX 4.4 |
| `C` | C (multi-machine) | Simulator processes run on hosts different from the market hosts | TCP over network, FIX 4.4 |

`simulator.topology` must match the market's deployed topology. The simulation controller (ADR-002 Tier 2) validates this against the market's deployment manifest at scenario startup and refuses to launch if they disagree.

External vs. managed market
Across all three topologies, the market under test can be reached in one of two deployment-time modes. The wire-level behavior — FIX 4.4 over TCP to the market's session-layer acceptor(s) — is identical between the two; the difference is who owns the market's process lifecycle.

- **External market**: the operator (or an external orchestrator: docker compose, Kubernetes, a CI fixture, a long-running staging environment) starts the market independently of the simulator. The simulator's deployment.yaml declares only how to *reach* the market — host(s) and port(s). The simulator's controller never touches the market's process lifecycle; on simulator shutdown, the market keeps running. This is the natural mode for shared dev environments, staging-against-production-like-market scenarios, and any long-lived demo where the market is a stable target.

- **Managed market**: the simulator's controller launches the market from market-project JARs and shuts it down at simulator scenario end. The deployment.yaml declares the market application JAR (or Maven coordinates), an *operator-supplied* market config YAML, JVM options, and a readiness probe. The simulator does not synthesize the market's configuration — it accepts a complete market-config YAML authored by the operator and hands it to the market launch command verbatim. This separation respects the market's ownership of its own configuration schema and avoids the simulator having to track the market's evolving config surface. Topology selection on the market side, persistence configuration, port assignments, TLS, session credentials, instrument catalogues — all of these live in the operator-supplied market config, not in the simulator. The full deployment-yaml schema for this mode is committed in ADR-009.

Topology A is necessarily managed: by definition the market is embedded in the simulator JVM via Spring, so its lifecycle is the simulator's lifecycle. Topology B and C support either mode by deployment configuration. The same scenario.yaml runs unchanged across both modes — only deployment.yaml differs.

Operationally: in managed mode the controller waits for the market's FIX acceptor to be ready (TCP-probe on the configured port with a configurable timeout) before launching agent processes. On shutdown, the controller drives the ordered sequence agent-STOP → wait for orders to settle → market-shutdown → final report. In external mode none of this orchestration applies; agents start as soon as the simulator confirms it can reach the configured market endpoint, and on shutdown only the simulator's own processes are touched.

This decision is intentionally minimal: the connector, the session state machine, the agent code, the controller's per-process orchestration of *agents*, and the metrics surface are all unchanged. The only new responsibility is an optional `MarketLauncher` component in the controller that knows how to spawn-and-supervise a market process from JARs. The implementation details (subprocess management, log forwarding, readiness probing, supervision of crashes) are deferred to the deployment feature spec.

Connector
Each agent owns a logical `MarketConnector`. The connector wraps either one or two Artio `Session` objects (per session-structure mode below) and exposes a narrow API to agent code: `submit(order)`, `cancel(orderId)`, `onMarketData(handler)`, `onExecutionReport(handler)`. The agent never sees Artio types directly; the connector translates between domain types and Artio's flyweight encoders. One `FixLibrary` instance per JVM hosts all sessions for all agents in that process.

Session structure
`simulator.sessions.mode` takes one of two values:

- `split` (default): each agent owns two FIX sessions — `<senderCompId>.OE` connecting to the market's order-entry acceptor (Port A), and `<senderCompId>.MD` connecting to the market's market-data acceptor (Port B). The connector dispatches order-entry messages (`NewOrderSingle`, `OrderCancelRequest`, `OrderCancelReplaceRequest`, `ExecutionReport`, etc.) on the OE session and market-data messages (`MarketDataRequest`, `MarketDataSnapshotFullRefresh`, `MarketDataIncrementalRefresh`) on the MD session. Cross-port messages received on the wrong session are surfaced as errors to the agent; the market's own `BusinessMessageReject` enforcement is the authoritative check.
- `shared`: each agent owns a single FIX session connecting to the market's combined acceptor. The connector routes both order-entry and market-data messages through this session. Only valid against a market configured with a combined acceptor port.

The default is `split` because that is the market's default and the industry norm. `shared` is an opt-in mode for testing alternative market configurations.

Sessions per process
Target 100–500 agents per JVM, per ADR-002. In `split` mode this means 200–1000 FIX sessions per JVM, since each agent owns two. Artio is designed for this — sessions are data, not threads; a small NIO thread pool drives I/O; one timer wheel handles all heartbeats — but the doubling matters for sizing: an agent process that hosts 500 agents in `split` mode hosts 1000 sessions, which is the realistic upper bound for one `FixLibrary`. Agents per process should be tuned down accordingly when running in `split` mode.

Session lifecycle
On agent start: the connector initiates Logon on each of its sessions (one in `shared` mode, two in `split`), awaits all Logon responses, then signals the agent `READY`. Heartbeats are entirely managed by Artio's timer wheel. On agent stop: graceful Logout on each session with configured timeout, then close. On unexpected disconnect of any session: Artio attempts reconnect with configurable backoff; the connector raises a per-session state stream (`READY` / `RECONNECTING` / `DISCONNECTED`) to the agent. In `split` mode, the connector additionally exposes an aggregate state: the agent is `READY` only when *both* sessions are `READY`; if either session is down, the agent is in a degraded mode and most agent decision logic will simply pause. Sequence number management is delegated to Artio on every session independently.

Wire format
FIX 4.4 tag=value, matching the market's session layer (market ADR-008). FIXP and SBE-over-FIX are out of scope; a future market migration to FIXP would be a separate joint ADR.

SBE in the simulator
SBE is *not* the simulator-to-market wire format. SBE appears in the simulator only on the control plane: the simulation controller broadcasts scenario configuration and exogenous events to agent processes as SBE-encoded messages over Aeron, and agent processes return metrics streams to the controller as SBE-encoded payloads over Aeron. This is consistent with the market's use of SBE for internal control- and event-stream payloads and keeps the trading path free of any non-FIX surface. The full SBE schema for the control plane is defined in ADR-009 (Scenario and Configuration Model) and ADR-010 (Observability).

Accelerated-time integration
In wall-clock mode (ADR-001), heartbeats, timeouts, and session timers all run in real time and Artio's timer wheel needs no modification. In accelerated mode, Artio's timer wheel must advance against the market's clock signal rather than `System.nanoTime`. Artio exposes its `EpochNanoClock` as a configurable injection point; we plug in a clock implementation driven by the controller's clock-broadcast events. This means that in accelerated mode the *entire* simulator — including FIX heartbeats — moves at the market's clock rate, which is the only consistent behaviour: a simulator that emits heartbeats on wall-clock cadence while issuing orders on simulation-clock cadence would deadlock the session layer at any non-trivial speedup. The market must also be configured to drive its own session-layer timers from the same configurable clock; that contract is the market's responsibility and is already documented in its session-layer design.

Consequences

A single connector implementation lives in a `simulator-connector` module. Agent modules depend only on its public API; they never import Artio types. This is the same isolation rule the market enforces between its `market-session` module and Artio.

`simulator.topology` (A/B/C) and `simulator.sessions.mode` (split/shared) are the two top-level deployment configuration axes. Every scenario YAML runs unchanged across all six (3×2) combinations. The scenario configuration must not refer to topology or session mode; only deployment configuration does.

Artio version is pinned to whatever the market is on (currently 0.168 per the market's dependency table). The Artio version, the Aeron version (for the control plane), and the Agrona version are all pinned together in a shared BOM at the root POM. Bumping any one of the three requires bumping all three in lockstep; this is the same rule the market enforces and the rationale is identical (Aeron client/media-driver version mismatch causes silent data corruption).

Per-agent FIX `CompID` allocation must be deterministic and unique. The simulation controller allocates `SenderCompID` values to agents at scenario startup and broadcasts the mapping as part of scenario configuration. In `split` mode the controller allocates two CompIDs per agent (`AGENT0001.OE` and `AGENT0001.MD` by convention), or a single base CompID with role suffixes managed by the connector. The market's session-layer authorization (per market ADR-008) must be configured to accept the simulator's session population at logon; the controller emits a session-credentials manifest that an operator loads into the market's `market_sessions` table before scenario startup.

Topology A specifically: the simulator JVM embeds the market application via Spring Boot. The market's `topology-a` Spring profile is activated; the simulator adds its own profile (`simulator-agents`) layered on top. Both pull from the same `market-app` JAR. JVM sizing must account for the combined heap of the market plus the simulator's agent population; agent counts in Topology A are necessarily lower than in B/C because of the shared heap. Topology A is intended for inner-loop iteration and small scenarios (single-digit to low-hundred agents), not for scale tests.

Topology C specifically: when the market runs multiple session-layer instances in parallel (sharded by instrument), the simulator's deployment configuration assigns each agent process to one or more session-layer hosts. Agents whose instrument set spans multiple shards will own multiple OE sessions in `split` mode — one OE session per session-layer host the agent talks to, plus its MD session(s). This pushes session counts up further and pulls agent-per-process counts down further. The controller validates the instrument-to-session-layer mapping against the market manifest at scenario startup.

The market's pre-trade-check layer is exercised on every order regardless of topology or session mode. Agent scenarios that deliberately submit malformed or out-of-band orders get a `Reject` or `ExecType=Rejected` via the FIX session, indistinguishable from the same flow with a human counterparty. Test scenarios should treat rejections as observable events, not as test failures.

The control-plane SBE schema is a downstream commitment: ADR-009 must specify the scenario-broadcast and clock-broadcast messages; ADR-010 must specify the metrics-stream messages. The schema lives under `simulator-control/src/main/resources/sbe/` and is generated at build time, mirroring how the market generates its own SBE codecs.

This decision directly shapes ADR-004 (Agent Architecture) by fixing the surface the agent owns: a synchronous-looking `MarketConnector` API, a per-session state lifecycle (`READY` / `RECONNECTING` / `DISCONNECTED`), an aggregate state for `split` mode, and the guarantee that the FIX sessions can stall under the agent's feet but never lie about their state.

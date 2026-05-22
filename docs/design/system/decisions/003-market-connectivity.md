ADR-003: Market Connectivity
Status: Proposed
Deciders: TBD
Date: 2026-05-22
Depends on: ADR-001 (DES time model), ADR-002 (multi-process concurrency)

Context
ADR-002 fixes Artio as the FIX engine inside each agent process. This ADR specifies how the simulator actually connects to the market under test: the wire protocol surface, the session topology, the Artio Library/Engine split, the role (if any) of SBE, and the relationship between single-machine and multi-machine deployments. It also fixes how the same simulator can run both as a sanity-test harness embedded next to the market and as a realistic distributed load generator, without two parallel code paths.

The market under test is the sibling [`../../../../market`](../../../../market) project. Its session layer accepts FIX 4.4 over TCP, validates orders in `PreTradeValidator`, and forwards them to a matching layer via an internal pluggable transport (`InProcessTransport`, `SocketTransport`, or `HighPerfTransport` over Aeron). The internal binary codec (`SbeCodec`) is a market-internal concern; the simulator never sees it. The wire format between simulator and market is FIX text. See market [ADR-004 Transport and Codec](../../../../market/docs/system-design/system/decisions/004-transport-and-codec.md) and [ADR-008 Session Layer Design](../../../../market/docs/system-design/system/decisions/008-session-layer-design.md).

Three things must be true at once: (a) each agent must look to the market like an independent FIX counterparty so that the session layer, sequence numbers, heartbeats, and pre-trade checks exercise their real code path; (b) thousands of FIX sessions per process must be achievable without thread-per-session blowup; (c) a developer must be able to run the entire stack (market + simulator) in a single JVM during inner-loop iteration without spinning up multi-process orchestration, and the agent code must not know which mode it is in.

Survey of Existing Simulators

ABIDES (JPM, 2019) — Agents exchange messages through an in-process kernel modelled on NASDAQ ITCH/OUCH semantics but never marshalled to a wire protocol. There is no real exchange to connect to. This is the dominant academic approach because the simulator and the exchange are the same artefact, and it sidesteps connectivity entirely. The cost is that ABIDES cannot validate any real exchange implementation: timing pathologies in a FIX session, sequence-number desync after a disconnect, or pre-trade-check rejections are simply not modelled. [GitHub](https://github.com/jpmorganchase/abides-jpmc-public), [arXiv](https://arxiv.org/abs/1904.12066)

MAXE (Oxford-Man) — Same shape as ABIDES: a message-driven C++ kernel where the exchange and the agents are objects in the same process. Customisable matching rules but no wire protocol. [GitHub](https://github.com/maxe-team/maxe)

Stockyard (INFORMS WSC 2017) — In-process but speaks real NASDAQ protocols (ITCH for market data, OUCH for order entry) at the API boundary. Software architecture introduces a configurable network-latency matrix so that even though messages are not actually serialised to a socket, the latency profile of a real deployment is reproduced. Half a step toward over-the-wire realism. [INFORMS PDF](https://www.informs-sim.org/wsc17papers/includes/files/092.pdf)

SHIFT (Stevens Institute, 2020) — Genuinely multi-process. A C++ matching engine, a brokerage center, and arbitrary numbers of trader clients (desktop, web, C++ API) run as separate OS processes and speak FIX over TCP. SHIFT is the closest architectural analogue to what we are building. The price of that realism is operational: SHIFT requires running and coordinating multiple long-lived processes for any non-trivial scenario. [Stevens FSC](https://fsc.stevens.edu/high-frequency-trading-simulation-system/), [arXiv](https://arxiv.org/abs/2002.11158)

DBSE (Bristol, 2019) — A cloud-native multi-machine extension of the BSE simulator. Implements a subset of FIX over TCP/UDP and launches exchange and trader processes in geographically separate cloud zones to study real planetary-scale latency. Demonstrates that thousands of FIX-speaking agents across machines is operationally feasible. [arXiv](https://arxiv.org/abs/1909.12926)

DistributedATS (open-source) — Production-style architecture rather than a simulator per se, but informative: FIX gateways accept FIX from clients and re-emit business events as DDS topic publications consumed by separate matching-engine processes. Generalised pub/sub between gateways and matching engines is a robust pattern when many FIX endpoints must talk to a smaller number of matching engines. [GitHub](https://github.com/mkipnis/DistributedATS)

Commercial FIX simulators (FIXSIM, PhiFIX, Esprow ETP, B2BITS) — These target FIX conformance testing for buy-side firms, not multi-agent market simulation. They simulate the *exchange* to a small number of *client systems*. The inverse of our problem. [FIXSIM](https://www.fixsim.com/fix-simulator), [PhiFIX](https://www.phifix.com/products/fix-simulator/), [Esprow ETP](https://www.esprow.com/products/fix-testing/fix-exchange-simulator.php), [B2BITS](https://www.b2bits.com/trading_solutions)

Artio (Real Logic) — The FIX engine itself, not a simulator. Critical for this decision because Artio is the only Java-side FIX engine designed to manage thousands of sessions in a single JVM without thread-per-session. Sessions are pure data; a small NIO thread pool drives all socket I/O; a single timer wheel manages all heartbeats. The Engine/Library split lets sessions roam between application processes and survive application restarts. [Artio Session Management wiki](https://github.com/artiofix/artio/wiki/Session-Management)

Options Considered

Option A: FIX-over-TCP only, every deployment
Every agent connects to the market over FIX 4.4 on a TCP socket, including in single-machine developer runs (via loopback). No in-process bypass exists.
Pros: One code path. Maximum realism; the FIX session layer is always exercised. Matches SHIFT and DBSE. Production-like for every test.
Cons: Slow inner loop — every developer run requires the market app and the simulator to be separate JVMs with TCP handshakes, even for trivial smoke tests. Loopback TCP is not free either — Linux loopback latency floor is ~10 µs round-trip, multiplied by every test agent.

Option B: Pluggable connector with a non-FIX in-process binding
Agent code targets a stable `MarketConnector` interface. One implementation drives Artio FIX over TCP for distributed deployment. A second implementation binds directly to the market's `InProcessTransport`, bypassing FIX entirely, for inner-loop testing. Selection is purely configuration.
Pros: Fast inner loop for development and CI smoke tests (no socket, no codec). Same agent code in both modes.
Cons: The in-process binding bypasses the FIX session layer — sequence numbers, heartbeats, logon, pre-trade checks at the session layer — so it cannot catch defects in any of that code. Two implementations of the connector to keep in sync. A category of bugs (session-layer regressions) is invisible to the fast inner-loop run, which is exactly where developers spend most of their time. Symmetric with the trap ABIDES falls into.

Option C: One connector, FIX-over-Artio always, two transports underneath (Recommended)
Agent code targets a single connector backed by an Artio `FixLibrary` instance. The connector is FIX always — same session state machine, same logon, same heartbeats, same pre-trade-check round-trip. What changes between modes is only the byte transport beneath Artio:
- **Embedded mode**: simulator JVM hosts both the market application and the agent population. Artio is configured with a `LOOPBACK_TCP` connector to the in-VM market, or alternatively with Artio's built-in shared-memory log archive that lets Library and Engine run colocated in a single JVM. The FIX session layer is fully exercised; only the OS networking stack is short-circuited.
- **Distributed mode**: agent processes run as independent JVMs on one or many machines. Artio uses ordinary TCP to reach the market. Multi-machine is just multi-process with a different host:port.

Pros: One code path for the connector, one for the session state machine. The FIX session layer is exercised in every deployment, including the fast inner loop. Maps directly to SHIFT's architecture but with the developer ergonomics of ABIDES/MAXE for inner-loop work. Distributed and embedded modes differ in deployment topology only.
Cons: Embedded mode is not as fast as direct in-process binding would be; loopback TCP is still in the picture (low microseconds, not nanoseconds). Acceptable: developer iteration time is dominated by JVM startup and scenario warm-up, not per-message latency.

Decision
Adopt Option C: one FIX-only connector backed by Artio, with embedded and distributed deployment modes differing only in the transport layer beneath Artio.

Connector
Each agent owns a logical FIX session toward the market. The connector wraps an Artio `FixLibrary` instance — one Library per JVM, hosting many `Session` objects — and exposes a narrow API to agent code: `submit(order)`, `cancel(orderId)`, `onMarketData(handler)`, `onExecutionReport(handler)`. The agent never sees Artio types directly; the connector translates between domain types and Artio's flyweight encoders.

Sessions per process
A single Artio `FixLibrary` instance is the only one we run per agent process. Sessions are owned by that Library. Per ADR-002, target 100–500 agents (and therefore 100–500 sessions) per process, tunable by configuration. Artio's design — sessions are data, not threads; a small NIO thread pool drives I/O; one timer wheel handles all heartbeats — is the only Java FIX engine where this is a reasonable target. Hard ceiling per process is governed by NIO selector throughput and heartbeat granularity, both empirically tunable.

Session lifecycle
On agent start: Library connects, Library initiates a Logon for the agent's session, awaits the market's Logon response, then signals the agent that its connector is `READY`. Heartbeats are entirely managed by Artio's timer wheel. On agent stop: graceful Logout, await ack with configured timeout, then close. On unexpected disconnect: Artio attempts reconnect with a configurable backoff; the connector raises a `DISCONNECTED → RECONNECTING → READY` state stream to the agent so the agent can decide what to do (most agents will simply stall their decision loop until READY; this is ADR-004's concern). Sequence number management is delegated to Artio.

Wire format
FIX 4.4 tag=value. This matches the market's session layer (market ADR-008) and avoids dragging FIXP/SBE-over-FIX into scope. Any future migration of the market to FIXP would be a separate ADR for both projects.

In-process vs. over-the-wire (embedded vs. distributed)
A single configuration key, `simulator.deployment.mode`, takes `embedded` or `distributed`. In `embedded`, the simulator process embeds the market application via Spring Boot and Artio targets loopback. In `distributed`, the simulator process is the simulator only; the market runs separately on one or more hosts. Scenario configuration, agent code, and the connector are identical across modes.

SBE in the simulator
SBE is *not* the simulator-to-market wire format. SBE appears in the simulator only on the control plane: the simulation controller broadcasts scenario configuration and exogenous events to agent processes as SBE-encoded messages over Aeron, and agent processes return metrics streams to the controller as SBE-encoded payloads over Aeron. This is consistent with the market's use of SBE for internal control- and event-stream payloads and keeps the trading path free of any non-FIX surface. The full SBE schema for the control plane is defined in ADR-009 (Scenario and Configuration Model) and ADR-010 (Observability).

Market-data feed
Reuse the FIX session for market data delivery (FIX `MarketDataSnapshotFullRefresh` / `MarketDataIncrementalRefresh`). This is the simplest and most realistic choice given that the market emits market data over its session layer too. Per-agent latency offsets, fanout topology, and selective subscription are deferred to ADR-008 (Information Model).

Accelerated-time integration
In wall-clock mode (ADR-001), heartbeats, timeouts, and session timers all run in real time and Artio's timer wheel needs no modification. In accelerated mode, Artio's timer wheel must advance against the market's clock signal rather than `System.nanoTime`. Artio exposes its `EpochNanoClock` as a configurable injection point; we plug in a clock implementation driven by the controller's clock-broadcast events. This means that in accelerated mode the *entire* simulator — including FIX heartbeats — moves at the market's clock rate, which is the only consistent behaviour: a simulator that emits heartbeats on wall-clock cadence while issuing orders on simulation-clock cadence would deadlock the session layer at any non-trivial speedup. The market must also be configured to drive its own session-layer timers from the same configurable clock; that contract is the market's responsibility and is already documented in its session-layer design.

Consequences

A single connector implementation lives in a `simulator-connector` module. Agent modules depend only on its public API; they never import Artio types. This is the same isolation rule the market enforces between its `market-session` module and Artio.

Embedded mode is the default for `mvn test` and for developer inner loops. Distributed mode is the default for any scenario marked as such in scenario configuration. Scenarios do not pick the mode; deployment configuration does. The same scenario YAML runs in both modes.

Artio version is pinned to whatever the market is on (currently 0.168 per the market's dependency table). The Artio version, the Aeron version (for the control plane), and the Agrona version are all pinned together in a shared BOM at the root POM. Bumping any one of the three requires bumping all three in lockstep; this is the same rule the market enforces and the rationale is identical (Aeron client/media-driver version mismatch causes silent data corruption).

Per-agent FIX `CompID` allocation must be deterministic and unique. The simulation controller allocates `SenderCompID` values to agents at scenario startup and broadcasts the mapping as part of scenario configuration. This is needed so the market's session-layer authorization (per market ADR-008) can be configured to accept the simulator's session population at logon.

The market's pre-trade-check layer is exercised on every order. Agent scenarios that deliberately submit malformed or out-of-band orders (e.g. fat-finger drills) get a `Reject` or `ExecType=Rejected` via the FIX session, indistinguishable from the same flow with a human counterparty. Test scenarios should treat rejections as observable events, not as test failures.

The control-plane SBE schema is a downstream commitment: ADR-009 must specify the scenario-broadcast and clock-broadcast messages; ADR-010 must specify the metrics-stream messages. The schema lives under `simulator-control/src/main/resources/sbe/` and is generated at build time, mirroring how the market generates its own SBE codecs.

This decision directly shapes ADR-004 (Agent Architecture) by fixing the surface the agent owns: a synchronous-looking `MarketConnector` API, a session-state lifecycle (`READY` / `RECONNECTING` / `DISCONNECTED`), and the guarantee that the FIX session can stall under the agent's feet but never lie about its state.

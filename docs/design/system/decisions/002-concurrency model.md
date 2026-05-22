ADR-002: Concurrency Model (Revised)
Status: Proposed
Deciders: TBD
Date: 2026-05-11
Depends on: ADR-001 (DES time model)
Supersedes: ADR-002 initial draft

Context
The simulator must scale to thousands of agents at real market volumes, across multiple processes and multiple machines, with agents communicating exclusively through the market. Each agent requires its own FIX session. The simulation must support wall clock time as the baseline, with faster-than-wall-clock as an optional mode driven by the market's configurable clock.
Within a single agent process, the concurrency model governs how agent decision logic is scheduled and executed, how FIX sessions are managed at scale, and how inbound market events are routed to agents.
Across processes and machines, the concurrency model governs how agent processes are launched, coordinated, and observed — but not how they communicate with each other, since all agent interaction flows exclusively through the market.

Survey of Existing Simulators
ABIDES — Single process, single-threaded event loop. Scales to tens of thousands of agents in simulation but all on one machine, with no real FIX connectivity. Not applicable at the distributed scale we require.
SHIFT (Stevens Institute) — Allows multiple automated traders to simultaneously connect to an exchange-like environment where they are able to asynchronously trade several financial assets at the same time. SHIFT uses a genuine multi-process architecture where each trader process connects independently to a central exchange over a network. This is the closest architectural analogue to our target design. arxiv
MAXE (Oxford-Man) — Supports native multi-threading for execution of separate simulation instances with possibly varying parameters in parallel. Parallelizes at the instance level, not the agent level within a single run. Useful precedent for process-level isolation. arXiv
Wheeler & Varner Scalable ABM (Cornell) — Leverages distributed computing to scale the number and complexity of simulated agents, with heterogeneous agents making decisions in parallel and their orders processed through a realistic continuous double auction matching engine. One of the few academic simulators to explicitly address distributed agent execution. arxiv
LMAX Artio — LMAX's open-source FIX engine, built on Agrona (the same library underpinning the Disruptor). Designed explicitly for high session counts with a non-blocking NIO model where session state is pure data, not threads. Heartbeats and session lifecycle are managed by a single timer wheel rather than per-session threads. This is the right foundation for managing thousands of FIX sessions within a single process.
LMAX Disruptor — A Business Logic Processor that can handle 6 million orders per second on a single thread, surrounded by Disruptors — a concurrency component that implements a network of queues that operate without needing locks. Used for intra-process event routing between the FIX engine and agent decision logic. Martin Fowler

Options Considered
Option A: Single Process, Thread Pool + Disruptor
All agents run in one JVM. Fixed thread pool for agent decision logic, Disruptor for event routing, Artio for FIX session management. No distribution.
Pros: Simple to deploy and operate. No distributed coordination problem.
Cons: Single JVM limits scale. No genuine network topology between agents and market. Does not meet the realism requirement.
Option B: Multi-Process, Single Machine
Multiple agent processes on one machine, each managing a subset of agents and their FIX sessions. A lightweight simulation controller orchestrates startup, shutdown, and configuration distribution.
Pros: Process isolation. Multiple JVMs share the machine's cores. Genuine process-level independence.
Cons: Still limited to one machine's resources. Loopback network is not realistic.
Option C: Multi-Process, Multi-Machine (Recommended)
Agent processes are distributed across multiple machines. Each process manages a population of agents and their FIX sessions, connecting to the market over the network. A simulation controller runs as a separate process and handles orchestration and metrics collection only — it is not on the trading path.
Pros: Genuine network topology. Unlimited horizontal scale — add machines to add agents. Process and machine isolation. Most realistic topology for correctness and throughput testing. Compelling for demo purposes.
Cons: Operational complexity — requires process lifecycle management across machines. Metrics aggregation across processes requires a collection layer.

Decision
Adopt Option C: Multi-Process, Multi-Machine architecture.
The architecture has three distinct tiers:
Tier 1: Agent Processes
Each agent process is an independent JVM managing a population of agents and their FIX sessions. Within the process:

Artio manages all FIX sessions. A small NIO thread pool handles all socket I/O across all sessions in the process. Session state is a data structure, not a thread. A single timer wheel manages all heartbeat timers across all sessions. This is the only viable approach for thousands of FIX sessions per process.
LMAX Disruptor routes inbound FIX messages from Artio to agent mailboxes. Each agent has a bounded mailbox. The Disruptor fanout delivers market data events to all subscribed agents with nanosecond-range routing latency.
ForkJoinPool executes agent decision logic. Each agent is an actor — it owns its state exclusively, processes one wakeup at a time via a per-agent guard, and submits orders back through Artio.
Local DES scheduler manages agent wakeup timing within the process. In wall clock mode this is anchored to System.nanoTime(). In accelerated mode it is driven by the market's configurable clock signal, received as a market event.

Tier 2: Simulation Controller
A single lightweight process responsible for:

Distributing scenario configuration to agent processes at startup
Launching and terminating agent processes (via SSH, container orchestration, or equivalent)
Aggregating metrics streams from all agent processes
Injecting exogenous events (news shocks, regime changes) by broadcasting to agent processes

The controller is not on the trading path. It never touches FIX messages or order flow.
Tier 3: Market Under Test
The existing FIX/SBE market implementation. Agent processes connect directly to it. The market is the sole synchronization point across all agents.

Time Model Integration
In wall clock mode: agent process schedulers are anchored to system time. Agents submit orders and react to market events in real time. No cross-process time synchronization is needed — the market provides the common time reference via its own timestamps.
In accelerated mode: the market's configurable clock drives simulated time. The simulation controller broadcasts the current simulated time to all agent processes. Agent schedulers advance based on this signal rather than system time. Since all agents coordinate exclusively through the market, and the market's clock is the shared time source, no distributed time synchronization protocol (e.g. Time Warp) is required.

Consequences

Agent process sizing — the number of agents per process should be tuned based on FIX session overhead and available cores. A starting point of 100–500 agents per process is reasonable, tunable via configuration.
Artio configuration — must be tuned for session count, buffer sizes, and heartbeat intervals. Off-heap buffers (via Agrona UnsafeBuffer) should be used for all FIX message construction to eliminate GC pressure on the hot path.
Controller-to-agent communication — a lightweight pub/sub channel (e.g. Aeron, or simple UDP multicast for configuration broadcast) is used. This channel carries only control and metrics traffic, never order flow.
Deployment — agent processes should be deployable as Docker containers or equivalent, with the simulation controller acting as an orchestrator. This enables scaling by adding container instances.
Observability — each agent process emits a metrics stream to the controller. Metrics are aggregated centrally. This is addressed in detail in ADR-010 (Observability).
Java 21 virtual threads are removed from the design. Artio's NIO model supersedes them for I/O. The ForkJoinPool handles CPU-bound decision logic.
This decision directly shapes ADR-003 (Market Connectivity), where the Artio-based FIX session design and SBE message encoding are specified in detail.
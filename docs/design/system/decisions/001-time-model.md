ADR-001: Time Model
Status: Proposed
Deciders: TBD
Date: 2026-05-11

Context
The time model is the most fundamental architectural decision in the simulator. It governs how simulated time advances, when agents are scheduled to act, and how events are ordered and processed. All other components — agent scheduling, concurrency, event processing, market connectivity — depend on this choice.
We are building a simulator that must:

Test correctness and throughput of a FIX/SBE electronic market implementation
Support realistic demo scenarios with emergent market behavior
Scale to real market volumes across multiple instruments
Run in Java on a high-performance runtime


Survey of Existing Simulators
Santa Fe Artificial Stock Market (1994) — The canonical early model. Used a synchronous discrete-time approach: all agents acted each period in a fixed sequence. Simple to reason about but produces artificial synchronization effects not present in real markets. Now considered too simplistic for microstructure research.
ABIDES (JP Morgan, 2019–present) — A general purpose multi-agent discrete event simulator where agents exclusively communicate through an advanced messaging system that supports latency models. ABIDES uses a pure discrete event simulation (DES) model. It currently enables the simulation of tens of thousands of trading agents interacting with an exchange agent, and supports configurable pairwise network latencies between each individual agent as well as the exchange. This is the most widely cited modern financial market simulator. GitHubGitHub
Stockyard (INFORMS WSC 2017) — An agent-based stock market simulator built using an asynchronous discrete event simulation framework, driven by real-world financial algorithms and protocols. It utilizes an order book bid and ask matching model and real-world exchange protocols, with pricing arising from the dynamics of matching orders in the order book. Informs-simACM Digital Library
PyMarketSim — Uses a hybrid approach: the simulation unfolds in discrete time steps, with each agent having a probability of arrival to the market at any given time step. It employs an efficient event-driven approach, focusing computational resources on time steps where market activity occurs, which significantly reduces runtime compared to a naive implementation that would process every time step regardless of activity. ACM Digital Library
SHIFT (Stevens Institute, 2020) — A highly realistic financial market simulation platform that allows multiple automated traders to simultaneously connect to an exchange-like environment, where they are able to asynchronously trade several financial assets at the same time. Agent states are updated at different times — not all agents are updated at every turn. arxiv
MAXE (Oxford-Man Institute) — A multi-agent exchange environment with a versatile message-driven architecture that offers the flexibility to simulate a range of different market rules and to study the effect of auxiliary factors such as delays on market dynamics. arxiv

Options Considered
Option A: Synchronous Discrete Time (Step-Based)
All agents act on each clock tick in a fixed or randomized sequence. The clock advances by a fixed increment regardless of whether activity occurred.
Pros: Simple to implement, easy to debug, deterministic ordering.
Cons: Produces artificial synchronization artifacts. All agents react to the same state simultaneously, which does not reflect real market asynchrony. Fixed tick size is an arbitrary parameter that distorts agent interaction patterns. Does not model latency naturally. Poor fit for high-throughput testing where throughput is measured in events-per-second rather than ticks.
Option B: Pure Discrete Event Simulation (DES)
A global priority queue (event queue) holds all future events sorted by timestamp. The simulation clock jumps from event to event. Each event may schedule further events. Agents are woken only when they have something to do.
Pros: Natural fit for asynchronous markets. Models latency explicitly as time between events. Computationally efficient — no wasted cycles on empty ticks. Used by ABIDES and Stockyard. Aligns with how the underlying FIX/SBE market actually operates. Supports Poisson arrival processes for agent order submission natively.
Cons: More complex to implement. Event queue becomes a concurrency bottleneck at scale unless carefully designed. Harder to parallelize naively.
Option C: Hybrid (Discrete Steps with Event-Driven Within-Step Resolution)
Outer loop is step-based; within each step, events are processed in timestamp order. Used by some commercial simulators as a compromise.
Pros: Easier to reason about at the macro level. Can batch agent decisions.
Cons: Retains the synchronization artifacts of step-based time at the macro level. Adds complexity without gaining the full benefits of either approach. Latency modeling is approximate.

Decision
Adopt Pure Discrete Event Simulation (Option B).
The event-driven model is the right choice for this simulator for the following reasons:

Alignment with the target system. The FIX/SBE market we are testing is inherently asynchronous and event-driven. The simulator's time model should match the system under test, so that timing pathologies in the market are observable rather than masked by artificial synchronization.
Latency modeling. Testing a real market implementation requires injecting realistic network latency between agents and the exchange. DES models latency as a first-class concept — an event scheduled N nanoseconds in the future. This is not possible with step-based time without gross approximation.
Throughput scalability. At real market volumes, the vast majority of nanoseconds contain no market activity. A step-based model wastes compute on empty ticks. DES advances only when events occur, making it far more efficient at scale.
Poisson arrival processes. The standard model for agent order arrival in microstructure research is a Poisson process (or Hawkes process for self-exciting behavior). These are naturally expressed as inter-arrival times in a DES framework.
Industry precedent. ABIDES, Stockyard, SHIFT, and MAXE all converge on event-driven or asynchronous discrete-event architectures for exactly these reasons.


Consequences

A priority queue (min-heap by timestamp) is the central data structure of the simulation engine. At scale this must be implemented with a concurrent, lock-minimizing data structure — e.g. a PriorityBlockingQueue as a baseline, with potential migration to a lock-free structure (e.g. based on ConcurrentSkipListMap) if queue contention becomes a bottleneck.
Simulation time is a long representing nanoseconds since market open. This provides sufficient resolution for realistic HFT-scale latency modeling without overflow.
Agent wakeup is modeled as a scheduled event. An agent computes its next action time (e.g. drawn from an exponential distribution for Poisson arrivals) and enqueues a wakeup event for itself.
Market events (fills, cancellations, market data updates) are also events in the queue, delivered to subscribed agents at their configured latency offset.
Wall-clock vs simulated time: In correctness testing mode the simulation runs as fast as possible (no wall-clock anchoring). In demo mode the simulation can be throttled to real-time or a configurable speedup factor.
This decision directly shapes ADR-002 (Concurrency Model), since the event queue is the primary shared data structure across threads.
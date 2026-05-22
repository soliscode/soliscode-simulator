ADR-005: Agent Taxonomy
Status: Proposed
Deciders: TBD
Date: 2026-05-22
Depends on: ADR-004 (Agent base class and lifecycle)

Context
ADR-004 fixed the `Agent` base class — handler set, lifecycle, mailbox, isolation, extensibility SPI. It deliberately said nothing about *which* agents the simulator ships with. This ADR fills that gap: the starter set of concrete agent kinds, the hierarchy under `Agent` that organises them, and the one-line behavioural contract each kind commits to.

The simulator's value depends on the realism of the agent population it produces. A scenario with only noise traders generates a price series with the wrong statistical properties — no fat tails, no volatility clustering, no realistic order-flow imbalance. A scenario with only market makers does not produce trades. A useful starter set must span enough strategy archetypes that scenarios composed from it reproduce the standard *stylised facts* of real markets (Cont 2001; Bouchaud, Farmer & Lillo 2009): heavy-tailed return distributions, slow decay of return-volatility autocorrelation, volume clustering, persistent order-flow autocorrelation. ABIDES's RMSC03 configuration — one market maker, 100 value traders, 25 momentum traders, 5000 noise traders — is treated by the literature as a reasonable minimum population to reproduce these facts.

Two further constraints are explicit:

- **Multi-instrument.** Per ADR-002 and ADR-004, an agent kind must not assume a single instrument. Most academic ABM kinds are written one-instrument; the taxonomy must lift this assumption either at the kind level or via the scenario configuration.
- **Reactivity to exogenous market events.** Per ADR-004's `onMarketEvent` addition, at least one starter kind exists specifically to demonstrate the news/earnings/macro path. Otherwise the `MarketEvent` infrastructure has no in-tree consumer and bit-rots.

ADR-006 (Valuation Model) will fix the fundamental-value process and the signals informed/value agents read; this ADR cannot enumerate value-agent internals without it. The treatment here is: ADR-005 commits the agent *kinds* and their behavioural contracts at a level abstract enough that ADR-006's valuation choice slots in cleanly.

Survey of Existing Simulators

ABIDES (JPM, 2019) — Ships with Exchange agent, Value agent (fundamentalist with private noisy observation of fundamental), Momentum agent (50-step vs 20-step moving-average crossover), Noise agent (random direction, fixed size, Poisson arrival), Market Maker agent (POV-style, posts size proportional to recent volume on each side at configurable spread). Standard config RMSC03 = 1 market maker + 100 value + 25 momentum + 5000 noise. ABIDES does not ship execution-algorithm agents (TWAP/VWAP) in the open-source release but the JPMC fork adds RL-execution agents externally. [ABIDES wiki](https://github.com/abides-sim/abides/wiki/RMSC03), [ABIDES — ZI agent](https://github.com/abides-sim/abides/blob/master/agent/ZeroIntelligenceAgent.py), [Sanderink survey](https://medium.com/@sanderink.ursina/when-ai-agents-trade-exploring-multi-agent-market-simulations-c1b93bc6c54c)

BSE (Bristol Stock Exchange) — Ships eleven trader types: GVWY (giveaway, quotes its limit), SHVR (shaves one tick off best), SNPR (sniper, waits and pounces), ZIC (zero-intelligence constrained, Gode-Sunder), ZIP (Cliff's adaptive ZI), MGD (modified Gjerstad-Dickhaut), GDX, AA (adaptive aggressiveness), RE, PRZI / PRSH / PRDE (parameterised ZI variants). BSE deliberately favours simple deterministic strategies (GVWY, SHVR, SNPR) as baselines and reserves the adaptive ones (ZIP, AA, GDX) for benchmarking. [BSE GitHub](https://github.com/davecliff/BristolStockExchange/blob/master/BSE.py), [Cliff 2018 BSE paper](https://arxiv.org/pdf/1809.06027), [TBSE](https://github.com/MichaelRol/Threaded-Bristol-Stock-Exchange/blob/master/BSE.py)

MAXE (Oxford-Man) — Ships Bouchaud's zero-intelligence agent, an impact-trader, and a generic interface for custom agents. Deliberately thin built-in set; treats the agent zoo as user-supplied. [MAXE GitHub](https://github.com/maxe-team/maxe)

Stockyard (INFORMS WSC 2017) — Built-in agents represent "real-world financial algorithms" but the paper does not enumerate a fixed taxonomy; the simulator emphasises that ITCH/OUCH protocol fidelity matters more than a canonical agent zoo. [INFORMS PDF](https://www.informs-sim.org/wsc17papers/includes/files/092.pdf)

SHIFT (Stevens Institute) — No built-in agent kinds. Each trader process is a user program; the platform supplies a C++ API for connecting and submitting orders. The agent zoo is entirely the responsibility of researchers using the platform. [Stevens FSC](https://fsc.stevens.edu/high-frequency-trading-simulation-system/)

Classical ABM literature

- **Gode & Sunder (1993)** — Zero-Intelligence-Constrained (ZI-C). Agents submit random orders constrained by their reservation price (budget); demonstrated that *market structure alone* (continuous double auction) extracts most allocative efficiency, with little contribution from agent intelligence. Foundational.
- **Chiarella & Iori (2002, 2009)** — Heterogeneous trading rules. Every agent is a weighted mixture of three components: fundamentalist, chartist, noise. Each agent has its own weights (and own time horizon). Chartism shown to be essential for generating volatility clustering and persistent autocorrelation in volume. [Chiarella-Iori paper](https://arxiv.org/pdf/0711.3581)
- **Lux & Marchesi (1999, 2000)** — Switching agent model. Agents are *either* noise traders or fundamentalists, and dynamically switch type based on relative profitability and opinion dynamics. Reproduces fat tails and volatility clustering. The model that established that switching dynamics, not heterogeneity alone, explain key stylised facts. [Lux 2000 microscopic models](http://e-m-h.org/Lux00.pdf)
- **Brock & Hommes (1998)** — Adaptive beliefs. Similar switching dynamics but with explicit performance measures driving belief revision.

Execution algorithm precedent

- **TWAP / VWAP / POV / Iceberg** are the standard institutional execution archetypes (Almgren & Chriss 2001; Kissell 2013) and appear in every commercial simulator and most academic ones used for execution research. ABIDES + RL has been used to train against TWAP as a benchmark (Hafsi & Vittori 2024). [Hafsi & Vittori](https://arxiv.org/html/2510.22206v1), [MultiAgentRL-LOB](https://arxiv.org/pdf/2006.05574)

Options Considered

Option A: Flat list of concrete kinds
Each kind is a direct subclass of `Agent`. No intermediate base classes. ABIDES does this — each agent kind is a Python class extending `TradingAgent`, which extends `FinancialAgent`, which extends `Agent`, but the practical taxonomy is flat.
Pros: Maximally simple. No inheritance traps. Each kind is independent and trivially testable.
Cons: Common helpers (managing open orders, tracking positions, two-sided quoting) get duplicated across kinds or end up in a single fat `TradingAgent` base. ABIDES suffers from the latter — `TradingAgent` accumulates everything anyone needs and becomes ~1000 lines.

Option B: Shallow hierarchical class tree (Recommended)
Two layers of intermediate base classes between `Agent` and the concrete kinds: a `TradingAgent` layer that captures everything-needed-to-place-orders (position tracking, open-order book, P&L accounting), and a behavioural layer that groups kinds by role (`LiquidityProviderAgent`, `LiquidityTakerAgent`, `ExecutionAlgoAgent`). Concrete kinds extend the appropriate behavioural base.
Pros: Common patterns live exactly once. Behavioural layer makes the taxonomy navigable — "this is a maker, that is a taker" is a class relationship, not a comment. Easy to add new concrete kinds. Easy for users to extend the behavioural base classes for their own kinds and gain the shared utilities for free.
Cons: Two layers of abstraction to keep tidy. Risk of behavioural-layer creep ("we need a `MarketMaker_With_Skew` so we extend the `MarketMakerAgent`"). Mitigated by keeping behavioural bases thin and well-documented.

Option C: Component / mixin composition (Chiarella-Iori in code)
Agents are composed at construction time from independently-implemented behavioural *components*: a fundamentalist component, a chartist component, a noise component, an inventory-management component, etc. Each component contributes to the agent's order decision; final action is a weighted blend. The taxonomy becomes a catalogue of components, not of agents.
Pros: Most expressive. Models the Chiarella-Iori three-component world natively. A single agent can mix fundamentalist and chartist beliefs with configurable weights.
Cons: Substantially more machinery — component contracts, composition rules, conflict resolution between components contributing different actions. Most concrete agent kinds become parameterisations of the same generic composed agent, which is the opposite of the "named kind with one-line contract" property we want for scenario authoring. Composition can be retrofitted later inside any individual kind without changing the taxonomy structure (a `ChiarellaIoriAgent` kind that internally composes three components is a single named kind). Rejected as the *structure* of the taxonomy; preserved as an implementation option for individual kinds.

Option D: Switching-agent meta-kind (Lux-Marchesi in code)
A single `SwitchingAgent` kind whose internal strategy changes based on performance / opinion dynamics. The taxonomy treats Lux-Marchesi-style switching as one named kind.
Pros: Captures an important academic result.
Cons: Premature without ADR-006's fundamental-value process to drive the switching. The user has explicitly stated reproducibility is not required (no seeded RNG mandate), so emergent-stylised-fact reproduction is best-effort rather than a primary goal of the starter set. Treat as a candidate for the second wave once a stable kernel and starter set exist. Not in scope for this ADR.

Decision
Adopt Option B: a shallow hierarchical class tree under `Agent` with a `TradingAgent` layer for common trading-state utilities and a behavioural layer for role grouping. Ship eleven concrete kinds across four behavioural categories.

Hierarchy

```
Agent (ADR-004)
└── TradingAgent (abstract; positions, open-order tracking, P&L accounting,
                  cancel-all-on-stop helper, multi-instrument routing)
    ├── LiquidityProviderAgent (abstract; two-sided quote management,
    │                            inventory-aware quote skew helper)
    │   └── MarketMakerAgent
    │
    ├── LiquidityTakerAgent (abstract; one-sided order construction,
    │                         arrival-process scheduling helper)
    │   ├── NoiseAgent
    │   ├── ZeroIntelligenceAgent
    │   ├── ValueAgent
    │   ├── MomentumAgent
    │   ├── MeanReversionAgent
    │   ├── InformedAgent
    │   └── NewsTraderAgent
    │
    └── ExecutionAlgoAgent (abstract; parent-order tracking, slicing schedule,
                             schedule-adherence accounting)
        ├── TwapAgent
        ├── VwapAgent
        ├── PovAgent
        └── IcebergAgent
```

`TradingAgent` is the only intermediate base class that holds non-trivial state. The behavioural bases (`LiquidityProviderAgent`, `LiquidityTakerAgent`, `ExecutionAlgoAgent`) hold only the helpers their concrete subclasses need; they do not impose required state on the subclass.

Concrete kinds — behavioural contracts

| Kind | One-line contract |
|------|------------------|
| `NoiseAgent` | Submits random-direction, fixed-size orders on Poisson arrivals; no view, no memory; the baseline against which every other kind is measured. |
| `ZeroIntelligenceAgent` | Gode-Sunder ZI-C: submits limit orders at random prices within a budget-derived band; provides liquidity by accident, not design. |
| `ValueAgent` | Computes a private noisy estimate of fundamental value (per ADR-006) and submits orders when market price diverges from estimate by more than its configured threshold; the fundamentalist archetype. |
| `MomentumAgent` | Compares a short moving-average to a long moving-average on each instrument; buys when short > long, sells when short < long; the chartist archetype. |
| `MeanReversionAgent` | Computes rolling mean and standard deviation per instrument; submits orders against deviations exceeding a configured z-score; complements `MomentumAgent`. |
| `InformedAgent` | Receives a `MarketEvent` payload carrying advance knowledge of an imminent fundamental jump (per ADR-006/007); trades aggressively in the implied direction before the news is public. The kind that demonstrates the simulator can model informed trading. |
| `NewsTraderAgent` | Reacts to `MarketEvent` (news, earnings, halt) within a configured response latency; trades based on a categorical reaction function (`POSITIVE_NEWS → BUY` etc.) configured per category. The kind that demonstrates `onMarketEvent` end-to-end. |
| `MarketMakerAgent` | Posts two-sided quotes on each instrument in its selector at configured spread; tracks per-instrument inventory independently and skews each instrument's quotes against its own inventory drift; cancels and repostures on each market-data update or wakeup, whichever is sooner. Designed to scale to `instruments: ALL` — a single instance of this kind can be the sole liquidity provider across the scenario's entire instrument universe. The principal liquidity provider. |
| `TwapAgent` | Slices a parent order evenly over a configured horizon; submits a child order on each tick of the internal schedule; the simplest execution algo. |
| `VwapAgent` | Slices a parent order according to a configured historical-volume curve for the instrument; weights the schedule toward expected high-volume periods. |
| `PovAgent` | Submits child orders sized as a configured percentage of observed real-time volume; participation-of-volume algo. |
| `IcebergAgent` | Maintains a small visible quantity on one side of the book; replenishes from a hidden parent quantity as visible portion fills. (Note: this is a *client-side* iceberg; the market's native iceberg semantics, if any, are an unrelated feature.) |

Each concrete kind has a documented parameter set (e.g. `MomentumAgent`'s `shortWindow`, `longWindow`, `wakeupRateHz`, `orderSize`, `instruments`). Parameter schemas are part of the kind's contract and are exposed to scenario configuration (ADR-009).

Why this set
The first six liquidity-taker kinds reproduce, between them, the agent zoo needed for the standard stylised facts: noise + zero-intelligence as background population, value + momentum + mean-reversion for the heterogeneous-belief structure, informed for asymmetric information experiments. `NewsTraderAgent` exercises the `onMarketEvent` path so the event infrastructure has an in-tree consumer. `MarketMakerAgent` is the only liquidity provider in the starter set, on the same logic as ABIDES — a single configurable market maker, possibly instantiated multiple times across instruments, suffices for the starter set; richer maker behaviours (latency arbs, statistical maker) are user extensions. The four execution algos are the canonical institutional set and let the simulator be used as an execution-research environment, which is one of the named target use cases.

This is a *starter* set. The taxonomy and the SPI are designed to make user-supplied kinds first-class, so research-specific agents (RL-trained executors, LLM-driven traders, custom maker variants) are added by extending the appropriate behavioural base and registering via `ServiceLoader` (ADR-004). The starter set establishes the patterns; it is not the catalogue.

Multi-instrument
Every concrete kind accepts an `InstrumentSelector` parameter declaring which instruments it operates on. The selector resolves to a concrete `Set<InstrumentId>` at scenario load time. Three forms are supported in the starter set:

- `EXPLICIT(set)` — an enumerated set of instrument ids (e.g. `[AAPL, MSFT]`).
- `ALL` — every instrument defined in the scenario. The agent operates on the full universe.
- `MATCH(pattern)` — instrument ids matching a glob or regex (e.g. `SPX_*`, `*.US`); resolved against the scenario's instrument catalogue at load time and frozen for the run.

`ALL` is a primary use case, not a corner. Real market makers commonly make markets in dozens or hundreds of names simultaneously from a single process; the `MarketMakerAgent` starter kind is expected to be configured with `instruments: ALL` in most scenarios, and the behavioural base must support this efficiently. A scenario with one `MarketMakerAgent` on `ALL` instruments plus many single-instrument liquidity takers is the canonical configuration for end-to-end stylised-fact runs. Liquidity takers (informed, momentum, news, etc.) may also use `ALL` — a portfolio momentum trader on every instrument in the scenario is a reasonable kind instance.

The default implementation in the relevant behavioural base treats instruments independently — each instrument carries its own indicator state, its own open-order book partition, its own arrival-process scheduler, its own inventory position. Memory and CPU footprint of an agent scale with `|instruments| × per-instrument-state-size`; the behavioural base is responsible for keeping per-instrument state compact (no per-instrument heap allocation on the hot path, intrinsic primitive maps over boxed maps, ring-buffer-based indicators). An agent's instrument set is fixed for the duration of the run — scenarios do not add or remove instruments under a running agent. If the scenario's instrument catalogue itself changes (a second-wave feature), the agent is restarted with the new resolution of its selector.

Cross-instrument strategies (pairs trading, basket arbitrage, index arbitrage) are explicitly *not* in the starter set. The contract distinguishes between *multi-instrument* (operates independently on each member of a possibly large set, including `ALL` — supported and expected) and *cross-instrument* (correlates decisions across instruments — explicitly out of scope). A market maker making markets in 200 names is multi-instrument, not cross-instrument: it treats each name independently with its own inventory and quote skew. Cross-instrument kinds are user extensions or a second-wave addition; they will require their own behavioural base since the per-instrument-independent assumption in `LiquidityTakerAgent` and `LiquidityProviderAgent` is load-bearing for the allocation discipline.

Consequences

The `simulator-agents-core` module ships `TradingAgent`, the three behavioural base classes, and the eleven concrete kinds. It depends on `simulator-agent-api` (the `Agent` SPI from ADR-004) and on `simulator-connector` (ADR-003). It is the largest module in the simulator by line count and the most likely to grow over time.

Each kind has its own configuration schema. ADR-009 must define how scenario YAML enumerates an agent population — at minimum a list of `{kind, count, parameters, instruments}` blocks. The schema for `parameters` is kind-specific and the simulator validates it at scenario load time using a per-kind Jackson DTO.

ADR-006 (Valuation Model) must define: the fundamental-value process per instrument, the form of private noisy observations of fundamental value that `ValueAgent` and `InformedAgent` receive, and how `MarketEvent`s impact the fundamental process (so `NewsTraderAgent` and `InformedAgent` have a consistent model for what news *means* to the price). The taxonomy here commits the agents; ADR-006 commits the signal they trade against.

ADR-007 (Event Model) must define the `MarketEvent` taxonomy in enough detail that `NewsTraderAgent`'s "categorical reaction function" has concrete categories to react to, and that `InformedAgent` has a defined channel for advance-knowledge events. The current ADR-005 commits to a `MarketEvent` *consumer*; ADR-007 must commit to the producer side.

ADR-008 (Information Model) must define which agent kinds see which market-data variants. In particular, `InformedAgent`'s advance-knowledge is delivered via `onMarketEvent` with appropriate scope filtering — but `InformedAgent` must *not* see public market data faster than other agents; its advantage is information, not latency. Latency parity across the public data path is an ADR-008 commitment.

ADR-009 (Scenario Model) must define how the agent population for a scenario is expressed and how scenarios compose populations from the eleven starter kinds (and user-supplied ones). The schema must support the three `InstrumentSelector` forms (`EXPLICIT(set)`, `ALL`, `MATCH(pattern)`) as a first-class field per agent block, since `instruments: ALL` is the canonical configuration for the market-maker block in most scenarios. The standard ABIDES-style population mix (e.g. RMSC03's 1+100+25+5000) is a natural reference target.

ADR-010 (Observability) must define per-kind metrics. Aggregate counters like "total orders submitted" are uniform across kinds; kind-specific metrics (e.g. `MarketMakerAgent.inventory`, `TwapAgent.schedule_adherence`) are emitted by the kind itself. The reporting layer aggregates per kind, per instrument, and per agent.

`TradingAgent`-layer utilities — position tracking, open-order book, P&L accounting — must be allocation-frugal once the kernel hot path runs; ADR-002's allocation discipline applies. This is a constraint on the implementation of `TradingAgent`, not on its public contract; concrete kinds need not be allocation-aware themselves. The per-instrument-independent state model is load-bearing for this discipline: per-instrument state is held in primitive-keyed maps over a stable `Set<InstrumentId>` resolved at scenario start, never in dynamically-grown collections. An agent with `instruments: ALL` over 500 names allocates its per-instrument state once at startup and reuses it for the duration of the run.

Process sizing under wide selectors: an agent with `instruments: ALL` is heavier than an agent with `instruments: [AAPL]` by a factor proportional to the per-instrument state size. ADR-002 and ADR-003 set "100–500 agents per process, doubled in split-session mode" as the target — that figure assumes mostly single-instrument agents. A scenario dominated by `ALL`-selector agents (e.g. one market maker with `instruments: ALL` over 500 names) consumes the per-process budget mostly via that one agent's state and its FIX-session count (per ADR-003 the agent still owns just one OE + one MD session under `split` mode regardless of the size of its instrument set). The simulation controller (ADR-009) computes per-agent footprint estimates from selector resolution at scenario load and rejects placement plans that exceed configured per-process limits.

The deliberate exclusions — switching agents (Option D), cross-instrument strategies, and the component-composition structural pattern (Option C) — are documented here so future contributors do not relitigate them. Each is a viable second-wave extension that can be added without changing this taxonomy: a `SwitchingAgent` is a new concrete kind under `LiquidityTakerAgent`; a `PairsTradingAgent` is a new concrete kind that simply declares a two-instrument set and correlates internally; a component-composed agent is one concrete kind whose internal implementation uses composition. None of them requires restructuring the hierarchy this ADR commits.

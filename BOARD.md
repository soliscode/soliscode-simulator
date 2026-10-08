# Simulator BOARD

Next task ID: T-0032

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0029

id: T-0029
feature: F-003 MarketConnector (market data)
component: simulator-connector + simulator-integration-test
tags: connector, market-data, subscription, race
blocked-by: []
created: 2026-10-08
updated: 2026-10-08

**A first-time market-data subscription must not be silently lost**

The market answers a client's Logon before its market-data library has acquired the session, and drops anything the client sends in between without a reject (documented on the market's `MdArtioSessions`). T-0028 guards the re-subscribe after a reconnect against this: the connector waits for market data on each restored instrument and re-sends until it arrives. A first-time `subscribe` has no such guard. An agent that subscribes from `onStart` the instant its connector reports `READY` can have its `MarketDataRequest` dropped, and then receives no market data for the whole run with nothing to tell it so. The smokes have not hit this, most likely only because the fixture opens a second connector before any agent starts, which gives the market time to acquire the first session.

Acceptance criteria:
- [ ] A subscription sent through `MarketConnector.subscribe` is tracked until market data arrives for each of its instruments
- [ ] If none has arrived for an instrument within a configured time, the connector re-sends that subscription under a new `MDReqID`, up to a configured number of times
- [ ] If the retries run out, the failure is logged at ERROR and surfaced to the agent — it is not left believing it is subscribed
- [ ] A subscription that is confirmed is never re-sent by this mechanism, and the retry timing follows the clock the reconnect backoff uses
- [ ] The first-time path and T-0028's restore path share one implementation of "sent but not yet confirmed"
- [ ] Unit tests cover: confirmed at once, confirmed after a retry, retries exhausted, several instruments confirmed separately, and a session drop while a first-time subscription is unconfirmed
- [ ] A test reproduces the loss against the embedded market — a subscribe sent before the market has acquired the session — and shows the agent still receives market data
- [ ] F-003 docs updated to describe the guarantee for first-time subscriptions
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0031

id: T-0031
feature: F-005 Agent behaviours (first slice)
component: simulator-agents-core + simulator-integration-test + docs
tags: agents, trading-agent, market-maker, momentum, feature-spec
blocked-by: []
created: 2026-10-08
updated: 2026-10-08

**Agent behaviours, first slice — `TradingAgent` base, a market maker, and a momentum trader**

The simulator can connect an agent to the market, but the only agent is `NoiseAgent`, a fixture that sends fixed-price orders and ignores what comes back. Nothing tracks an agent's orders, position, or P&L, and no agent reads market data to decide anything. ADR-005 designs a shallow hierarchy: a `TradingAgent` base holding the trading state every kind needs, three behavioural bases, and eleven concrete kinds. This task starts that work with the base and the first kinds that need nothing the simulator lacks.

In scope here: `TradingAgent`, `LiquidityProviderAgent`, `LiquidityTakerAgent`, `MarketMakerAgent`, `MomentumAgent`, and `NoiseAgent` moved onto the new base. Not in scope, because each needs infrastructure that does not exist yet or is its own piece of work: `ValueAgent` and `InformedAgent` (fundamental value and private signals, ADR-006), `NewsTraderAgent` (market events, ADR-007), the execution algos and their `ExecutionAlgoAgent` base (`TwapAgent`, `VwapAgent`, `PovAgent`, `IcebergAgent`), `ZeroIntelligenceAgent`, and `MeanReversionAgent`. Agents are constructed in code; scenario configuration (ADR-009) is also not in scope.

Acceptance criteria:
- [ ] `docs/design/features/005-agent-behaviours/requirements.md` and `design.md` exist, covering this slice and naming what later slices add
- [ ] `TradingAgent` tracks the agent's open orders from the execution reports and cancel rejects it receives: working quantity, filled quantity, and status per order, through submit, partial fill, fill, cancel, replace, and reject
- [ ] `TradingAgent` tracks position per instrument and realised and unrealised P&L, marked against the latest market data
- [ ] `TradingAgent` keeps its view correct across a connector reconnect: it does not double-count, and it reconciles orders the market cancelled on disconnect
- [ ] `MarketMakerAgent` posts a two-sided quote at a configured spread around the market, replaces its quotes as the market moves, and skews them against its inventory
- [ ] `MomentumAgent` computes a short and a long moving average from market data and trades in the direction of the short average relative to the long
- [ ] `NoiseAgent` extends the new hierarchy with no change to what the existing smokes observe
- [ ] Per-agent state updates allocate nothing in steady state beyond what the events themselves carry (ADR-002)
- [ ] Unit tests cover the order, position, and P&L tracking for every execution-report path above, and the quoting and signal logic of both new kinds, with no market or FIX session
- [ ] A Topology A smoke runs a market maker against momentum and noise agents on the embedded market and asserts: a two-sided book forms, trades occur, each agent's tracked position equals the sum of its fills, and positions across all agents net to zero
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

## In Progress

_(empty)_

## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

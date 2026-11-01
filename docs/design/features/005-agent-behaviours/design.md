# Feature 005 — Agent behaviours: Design

## Summary

`simulator-agents-core` gains the base of ADR-005's agent hierarchy and its first working kinds. `TradingAgent` tracks an agent's orders, position, P&L, and market view from the events the connector delivers. Two thin behavioural bases sit on it: `LiquidityTakerAgent` (arrival process, marketable orders) and `LiquidityProviderAgent` (two-sided quote management). `MarketMakerAgent` and `MomentumAgent` are the first kinds that decide anything; `NoiseAgent` moves onto the new base with its behaviour unchanged.

## Scope

**In scope (this slice):**
- `TradingAgent`, with `OrderTracker`, `PositionBook`, and the `OpenOrder` view
- `LiquidityTakerAgent`, `LiquidityProviderAgent`
- `MarketMakerAgent`, `MomentumAgent`
- `NoiseAgent` re-based, plus a market-order form
- Unit tests with a fake connector and kernel; a Topology A smoke with three agents

**Out of scope:** see requirements.md. In short: the value, informed, and news kinds, the execution algos, zero-intelligence and mean-reversion, scenario configuration, metrics, and recovery of fills lost during a disconnect.

## Derivation Notes

| Question | Decision | Why |
|----------|----------|-----|
| Where does trading state live? | In `TradingAgent` only, per ADR-005. The behavioural bases add helpers; `LiquidityProviderAgent` keeps the two quote references it manages and nothing else. | ADR-005 chose a shallow tree with one stateful base to avoid a fat base class accreting everything. |
| How does a subclass react to events? | `TradingAgent` implements `onExecutionReport`, `onOrderCancelReject`, `onMarketData`, and `onSessionState` as `final`, and calls hooks once its own state is updated: `onFill`, `onOrderClosed`, `onReconnected`, and `afterExecutionReport` / `afterOrderCancelReject` / `afterMarketData` / `afterSessionState`; since T-0088 also `onTradingStatus`, with the hook `afterTradingPhase`. | A subclass that overrode the raw handler could forget to call `super` and silently stop tracking. Final handlers make the tracking impossible to skip. |
| How is a fill's size determined? | From the increase in cumulative quantity. | A market may send a report twice after a reconnect. The cumulative figure makes that harmless. |
| How is allocation avoided? | Orders are pooled entries in Agrona open-addressing maps and a dense array; positions, costs, and book levels are primitive arrays indexed by instrument. | ADR-002. `HashMap` allocates a node per entry; Agrona's `Object2ObjectHashMap` does not. |
| What does the agent do after a reconnect? | Cancels everything and reads the answers. | The connector has no order-status query. A cancel is the one request whose answer says whether the order still exists. A market maker requotes anyway. |
| How does the market maker find fair value? | From the book with its own quotes removed. | A maker that marks to a mid containing its own skewed quotes moves its quotes, which moves the mid, and so on without end. |
| How is the momentum signal computed? | Two running sums over one ring buffer per instrument, compared by cross-multiplying. | No division, no per-sample allocation, and exact. |
| How does an agent learn the trading phase? | From the market's `SecurityStatus`, read by FIX 4.4's meaning into a `Phase` in the agent API (`TradingStatusEvent`), held per instrument by `TradingAgent` (R-14, T-0088). Not from the clock. | Decided with the user on 2026-10-30: the agents act on what the market says, so that a halt, a late open or a venue with other hours is followed without the agent knowing the schedule. A market that says nothing leaves them as before. |
| Do agents send an `Account`? | No. | The market keys self-match prevention on account. No agent here can cross itself: the maker's bid is always below its ask, and a taker has one order working at a time: an IOC in continuous trading, which leaves nothing resting, or, in a call, one auction order for the cross, sent only while it has nothing else working in the instrument. |

## Implementation Approach

### Class structure

```
Agent (simulator-agent-api)
└── TradingAgent                 orders, position and P&L, market view
    ├── LiquidityProviderAgent   quote(), externalBestBid/Ask(), inventorySkewTicks()
    │   └── MarketMakerAgent
    └── LiquidityTakerAgent      scheduleNextArrival(), take()
        ├── NoiseAgent
        └── MomentumAgent
```

`OrderTracker` and `PositionBook` are package-private parts of `TradingAgent`. `OpenOrder` is the public read-only view of a tracked order.

### Per-instrument settings

Each kind's `Parameters` record is one instrument's settings. A multi-instrument constructor takes the instrument list and a `Map<String, Parameters>` by symbol; `TradingAgent.perInstrument` lines the map up with the list, in the list's order, and throws if an instrument has no entry or an entry has no instrument. The kind keeps the result as an array indexed like every other per-instrument array, so reading a setting on the hot path is an array load.

The list stays separate from the map because the list fixes the instrument indices that the query methods take, and a `Map` has no dependable order.

`MarketMakerAgent` and `ValueAgent` have a second constructor taking one symbol and one `Parameters`. The earlier constructors, which applied one `Parameters` to a list of instruments, are gone: a maker in two instruments would have opened both at one reference price, and a value agent would have believed both worth the same. `MomentumAgent` keeps its shared-settings constructor, since windows, order size, and position limit are not prices.

Depth and requote interval are properties of the agent's one subscription and one timer, but they sit in the per-instrument record so that the single-instrument case stays one record. The agent takes the greatest depth and the shortest interval.

### Order tracking

`OrderTracker` holds each working order as a `TrackedOrder`, findable three ways:

- `byId` — the order's current `ClOrdId`;
- the `OrigClOrdID` a cancel or replace confirmation carries, looked up in `byId`;
- `byPendingRequest` — the id of a cancel or replace sent and not yet answered.

The third exists because the market can report a fill under the id of a request it is still processing. Finding the order that way applies the fill and nothing more; whether the request succeeded is learned only from its own answer.

A `TrackedOrder` returns to a pool when its order closes, and the working orders are also held in a dense array for iteration by index. An `OpenOrder` view is therefore live while the order works and must not be kept after `onOrderClosed`.

An order is "not to be touched" (`hasPendingRequest()`) while a request is in flight, and also once a cancel reject has said it is already finished but the report that finished it has not arrived. That second case is real: the market's reject and its fill report come from different components, and in the smoke the reject often arrives first. `isFinalReportDue()` is narrower: a cancel in flight, or that second case, but not a replace in flight, which leaves the order working. A run waits for the final reports of such orders before logging its sessions out (F-008, T-0077).

The wait is bounded. `TradingAgent.isStranded(order)` is true once an order has awaited its final report for `FINAL_REPORT_PATIENCE_NANOS`, two simulated seconds. This too is real: the F-006 smoke met a market defect in which the market refuses every request for an order as "already terminal" while the order is still resting in its book, so no final report ever comes. A stranded order stays in the tracker. `LiquidityProviderAgent` treats a stranded quote as no quote, and posts a new one beside it.

### Position and P&L

`PositionBook` keeps, per instrument, the signed position, the cost of the open position, realised P&L, and total bought and sold. A reducing fill releases cost in proportion; a fill that closes the position releases exactly what is left, so the integer division in a partial close cannot leave a residue across a round trip. Unrealised P&L takes the mark doubled — bid plus ask — so that a half-tick mid needs no fraction.

### Market view

`TradingAgent` copies each market-data event's levels into per-instrument arrays, up to ten per side, and keeps the last trade. The book includes the agent's own orders; `LiquidityProviderAgent.externalBestBid/Ask` skip a level whose size is no more than what the agent itself has working at that price, found with `TradingAgent.workingQuantityAt`. That counts every order of the agent's, not only the two quotes it manages: a stranded quote left in the book is still the agent's own, and a maker that took it for someone else's would chase it.

### Quote management

`LiquidityProviderAgent.quote(instrument, bidPrice, bidSize, askPrice, askSize)` first holds each target clear of the agent's own orders on the other side, so that the agent cannot trade with itself (F-008 R-09 and its design note), then compares each side's target with the working quote:

| Working quote | Target | Action |
|---------------|--------|--------|
| none | a size | new limit order |
| present, same price and size | — | nothing |
| present, different price or working size | a size | replace, restating total quantity as filled plus target |
| present | size zero | cancel |
| present, request in flight | anything | nothing; the caller tries again when the market has answered |

A quote that has filled completely counts as "none" at once, before its close is processed, so the fill handler can post its replacement.

### Market maker

On each trigger, for one instrument: fair value from the external book, else last trade, else the reference price; skew from position; bid and ask at fair value minus and plus the half spread, less the skew; each clamped to stay one tick inside any external quote on the other side, except in a call for an aware maker (T-0088); ask kept above bid; a side sized zero when the position limit forbids adding to it. Triggers are market data, fills, a periodic wakeup, and the connector becoming `READY`.

**Reading its own trades.** With nobody else quoting, the last trade is all the maker has, and the last trade is usually at one of its own quotes. Those quotes are shaded by the inventory skew: a maker long 500 with a five-tick skew offers three ticks *below* fair value. Taking that trade price as fair value, as the first version did, had a buyer lower the maker's fair value by three ticks, so its next ask was lower again, and it walked its own quotes down while being bought from until its inventory, and so its skew, had fallen. Short, it walked them up. The price overshot by about the size of the skew and then came back, which is what made the price-discovery smokes fail intermittently (T-0047).

The maker now keeps, per instrument, the skew built into its current quotes. On a fill it records the fill price and that price plus the skew, before requoting. `fairValue` then returns, when it falls back to the last trade: the recorded unshaded price if the last trade is at the price of its latest fill; the last trade plus the quoted skew if the last trade is at a price it has an order working at, which covers the trade print arriving before the fill report; and otherwise the last trade as it is. If a quote was held back from its target, by another quote or by the maker's own other side, the correction is off by the amount it was held back.

### Momentum

Each arrival samples the doubled mark of each instrument into a ring buffer of the long window's length. Two running sums give the short and long averages. The sample leaving the short window is the one taken `shortWindow` arrivals ago, read from the same ring. The signal is the sign of `shortSum * longWindow - longSum * shortWindow`.

### Trading phases

Built by T-0088 (R-14). `TradingAgent.onTradingStatus` is final, like the other handlers: it records the instrument's phase and, for an agent aware of phases, calls `afterTradingPhase`. A market may say nothing of an instrument in continuous trading (the market project's sends a new subscriber a status only for another phase), so `onMarketData` also counts a trade print seen arriving, a last trade that differs from the one before it, after the instrument's first market data, while it is taken to trade in its regular session or to be in a call, as trading since the last close; the first market data's last trade is a baseline, perhaps yesterday's. A print in a call is the cross, which changes nothing, since `TRADING` follows the opening cross and `CLOSED` the closing one, or, after a reconnect, the restored snapshot: the connector reports `READY` only once every restored subscription has had market data, and asks for the instruments' status only then, so the snapshot is held before the answer comes, and a session that dropped in the opening call and returns in the closing one takes the answer, a call following a call, for the close. `phase(i)` gives continuous trading for an agent that is not aware, so every kind's checks are the same either way. `LiquidityTakerAgent.take`, which value and momentum agents trade through, branches on the phase: an IOC as before in continuous trading, gated by `actsInContinuousTrading` (true in the regular session, a draw against `extendedHoursActivity` in extended hours); `auctionOrder` in a call; nothing otherwise. `NoiseAgent` asks `actsInContinuousTrading` before it sends. `MarketMakerAgent.requote` withdraws both quotes (`quote` with no prices) when halted, and sends nothing when closed; `fairValue` skips the external mid in a call, and `requote` does not keep the quotes inside the others' in a call, where they are orders gathering for the cross (a taker's order for it, priced at the maker's ask, would otherwise push the ask up a tick, and the cross would have nothing to trade); an aware agent sends nothing for an instrument until `phaseKnown`, the market's word or a wait of `PHASE_WAIT_NANOS`. The wait is simulated time and the answer comes in wall-clock time, so it can run out early in an accelerated run: `phaseKnown` marks each instrument it gives up on once, logs the agent's first as a warning, and counts them in an `AtomicInteger`, written only by the agent's handlers and read by `ScenarioRunner` for the summary (`RunSummary.AgentLine.phasesAssumed`, the total in `totalPhasesAssumed`, `phases-assumed=` on an agent's line and a sentence for the run when any were); `afterTradingPhase` requotes at once, so the change shows without waiting for the timer.

An auction order is a limit at the best opposite quote, or the last trade: in a call the book shows the orders gathered for the cross, which the order must meet to take part. The agent does not read the market's indicative price or imbalance (FIX 4.4 sends these as 326 values 5 to 16, which the agents take as news), and does not size the order to an imbalance.

### Reconnect

`onSessionState` notes `DEGRADED` and, on the next `READY`, calls `onReconnected`. The default clears any request that was in flight — it will never be answered — and cancels every working order, marking each as being reconciled. For a reconciled order a "too late" reject means the order finished while the session was down, and closes it; outside reconciliation the same reject means a report is on its way.

## Data Flow

```mermaid
sequenceDiagram
    participant M as Market
    participant C as MarketConnector
    participant K as Kernel mailbox
    participant T as TradingAgent
    participant S as Concrete kind

    S->>T: submit / cancel / replace
    T->>C: request
    C->>M: FIX
    M-->>C: ExecutionReport or OrderCancelReject
    C->>K: enqueue event
    K->>T: onExecutionReport (final)
    T->>T: update order, position
    T->>S: onFill, onOrderClosed, afterExecutionReport
    M-->>C: market data
    C->>K: enqueue event
    K->>T: onMarketData (final)
    T->>T: update market view
    T->>S: afterMarketData
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Connector refuses an order, cancel, or replace | The helper returns `null` or `false` and counts a send failure; nothing is tracked | The strategy decides whether to try again; a refused order must not appear to be working. |
| Fill report repeats one already counted | Ignored; counted as a duplicate | Cumulative quantity did not advance. |
| Fill for an order not tracked | Applied to the position; counted as an untracked fill | The position must reflect what the market did, and the count flags that something is off. |
| Report other than a fill for an order not tracked | Ignored; counted as an untracked report | Expected when a replace confirmation trails the fill that finished the order. |
| Cancel reject: unknown order | Order dropped; counted as gone at market | The market has no such order and no report is coming. |
| Cancel reject: too late, in normal running | Order kept, untouchable, until its final report | The fill or cancel report is in flight from another market component. |
| Cancel reject: too late, after a reconnect | Order dropped; counted as gone at market | Its final report was sent while the session was down. |
| An instrument with no settings, or settings for an instrument not traded | `IllegalArgumentException` at construction, naming the instrument | Otherwise it would show up much later as a quote at the wrong price. A spare entry is most likely a misspelt symbol. |
| Market data for an instrument the agent does not trade | Market view unchanged; the hook still runs | An agent may subscribe more widely than it trades. |

## Open Questions

- **Fills lost during a disconnect.** Answered by T-0082 for a market that keeps an order-entry session's numbers: a reconnect continues them, and the market resends what it sent while the session was down, so a fill made then reaches the agent (F-003 R-20). The agent still cancels its working orders on `READY` again: a request it sent just before the drop may not have reached the market, which Artio answers for with a gap fill, so nothing tells the agent its fate. Against a market that starts a session afresh at every logon, the fills are still lost; closing that would need an order-status or position query in the connector.
- **Stranded orders accumulate.** An order the market will neither finish nor let the agent cancel stays in the book at its old price for the rest of the run, and may fill there. Nothing removes it short of the market being fixed.
- **`workingQuantityAt` scans every working order.** Fine for an agent with a handful of orders; a maker quoting hundreds of instruments will want its orders indexed by instrument.
- **Reading agent state from other threads.** The query methods read plain fields. A reporter running alongside the agents will need the state published safely; ADR-010 should say how.
- **Order size and position limit are in shares.** Per-instrument settings let them differ by instrument, but nothing derives them from price. Sizing by notional would need a price to size against; scenario configuration (F-007) is the place to decide.
- **One arrival process per agent.** ADR-005 describes an arrival process per instrument. One per agent is simpler and equivalent for single-instrument agents; a many-instrument taker may want them independent.
- **Market-maker quote churn.** The maker replaces a quote on every change of target. A tolerance band or a minimum quote life would cut message traffic.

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

### RFQ

Built by T-0087 (R-15 to R-17).

**Class structure.**

```
TradingAgent                  RFQ sends, RFQ fills applied to the position (R-15)
├── RfqRequesterAgent         requests, chooses, accepts or passes (R-16)
└── RfqDealerAgent            prices, quotes, revises, withdraws, learns (R-17)
ValueEstimate                 the Kalman filter, taken out of ValueAgent, one per instrument
```

Neither kind sits on `LiquidityTakerAgent` or `LiquidityProviderAgent`: those bases are about orders on a book (marketable orders, two-sided quotes), and neither RFQ kind sends an order. The requester draws its own Poisson arrivals from its random stream, as `LiquidityTakerAgent.scheduleNextArrival` does.

**RFQ in `TradingAgent`.** Six protected send helpers wrap the connector's RFQ methods as the order helpers do: a `ConnectorNotReadyException` is caught and counted in `sendFailures()`, and the helper returns null (or false). Each registers the ids a fill may come under in `RfqFills`, a package-private part of `TradingAgent`: an Agrona `Object2LongHashMap` from id text to the `CumQty` applied so far (−1 for an id expected and not yet filled), with a ring of the latest 4,096 ids that evicts the oldest. Ids the kinds have finished with stay in it with their `CumQty`, so that a repeat of a fill, or a later part of one, arriving after a kind has ended its request is measured against what was applied and not added again (found in T-0087's code review: releasing them had a repeat applied twice); session numbering already drops a resend the session took in (F-003 R-20). `onExecutionReport` stays `final`. A report marked `previouslyQuoted`, or whose `ClOrdId` is in `RfqFills`, takes the RFQ branch before the order tracker: a fill (`TRADE`, `FILL`, `PARTIAL_FILL`) whose `CumQty` is above the one recorded applies the rise to `PositionBook` at `lastPriceTicks`, records the new `CumQty`, and calls `onRfqFill`; one at or below it is a repeat, counted. A `previouslyQuoted` fill under an id never registered (a market that fills under an id of its own) is applied by its `CumQty`, recorded, and counted as an RFQ fill all the same. Anything else is passed by. Both go on to `afterExecutionReport`. `onRfq` and `onBusinessReject` are not `final`: `TradingAgent` keeps no RFQ state they would update, so a kind that overrides them skips nothing of the base's. `rfqAnswersDue()`, empty in the base, is what the kinds override to say what they are owed at stop.

**The value estimate.** `ValueAgent`'s filter (predict to the observation's time along the instrument's Ornstein-Uhlenbeck process, then take the observation in with its noise) moves into a package-private `ValueEstimate`, one per instrument, which `ValueAgent`, `RfqRequesterAgent` and `RfqDealerAgent` each hold. `ValueAgent` behaves exactly as before; `ValueAgentTest` is unchanged. `estimate(i)` is `NaN` until the first observation, and both RFQ kinds act on an instrument only once it has one.

**Requester.** Per instrument it holds at most one `Request`: its `QuoteReqId`, side, size, when it was sent, the time it is to choose (`quote_wait` after sending, or `quote_gather` after the first quote if none had come by then), the acceptance's `ClOrdId` while one is unanswered, the quotes it has been shown (the market's `QuoteId`, price, live or not, in arrival order; a request draws at most a handful), and whether it has passed. Requests are found by instrument index and by `QuoteReqId`, and a quote by its `QuoteId` (`Object2IntHashMap`s to the instrument index). Wakeups: `"rfq-arrival"` for the arrival process, rescheduled in a `finally`, which also forgets requests past `request_timeout` and chooses again for a request whose acceptance or pass the connector refused; and `"rfq-choose"`, scheduled for each request's choosing time, which chooses for every open request whose time has come and that has no acceptance in flight (one tag serves all, and a wakeup for a request since ended finds nothing to do). Choosing sends `acceptQuote` for the best live quote within the cost, else `passQuote` naming the best live quote, or, with none live, the latest shown; with no quote ever shown it sends nothing. A refused send leaves the request as it was, to be chosen for again at the next arrival. Events, matched to the request by `QuoteReqId`, a quote by `QuoteId`, an acceptance by its `ClOrdId`:
- `QuoteEvent`: a quote shown, kept if tradeable and priced on its side; if the request had no choosing time pending, `quote_gather` from now.
- `QuoteStatusEvent` with a `QuoteId` it was shown: 6 or 7 marks that quote not live. Any other `QuoteStatusEvent` naming its request: 0 is the acknowledgement; 4, 6 or 7 ends the request; others are logged.
- `onRfqFill` under the acceptance's id, or under the request's own `QuoteReqId`: traded, ended.
- A `REJECTED` report under the acceptance's id, marked `previouslyQuoted` or not (FIX 4.4 makes `OrdType` optional): that quote marked not live, the acceptance cleared, and it chooses again at once.
- `QuoteRequestRejectEvent`: refused, ended. `BusinessRejectEvent` whose `refId` is the request's `QuoteReqId` or the acceptance's id: ended.
- After its pass, the request is ended on its side; what comes later finds nothing.

`rfqAnswersDue()` lists each acceptance in flight.

**Dealer.** Per invitation it holds a `Response`: the market's `QuoteReqId`, instrument, requester's side, size, when it was invited, and its quotes, in the order sent, the last being the one it means to be live, with a flag on each for withdrawn. `Response`s are found by `QuoteReqId`, and by every `QuoteId` of theirs until they end (an `Object2ObjectHashMap` each; RFQ rates are a few a second, so the boxing is no concern). A response waiting to be quoted has its own wakeup (`"rfq-quote:" + QuoteReqId`), at which it is priced and sent, or declined if the position has moved past the limit since. `"rfq-sweep"`, every 10 simulated seconds from the start and rescheduled in a `finally`, forgets responses past `request_timeout`. A new observation of an instrument's value reprices its live quotes (R-17), each revision adding a quote. Events, matched by `QuoteId` (`QuoteResponse` carries no `QuoteReqID` in FIX 4.4):
- `QuoteStatusEvent` for a quote of its: 0 acknowledged; 5 refused: if it was the latest and an earlier one is live, that one is the live one again, and the response is revised no more (`revisionsRefused`), otherwise the response ends; 6 removed, for its latest live quote: ended without outcome (a 6 for a quote it has since revised is ignored); 1 or 9 for a withdrawn one: ended.
- `QuoteResponseEvent` for a quote of its: 5 or 4 a loss if a quote was live (told apart from T-0123, R-23: "What a dealer learns" below), 3 or 6 no outcome; ended. One naming no quote of its is ignored.
- `onRfqFill` under one of its `QuoteId`s: a win, ended.
- `BusinessRejectEvent` naming one of its `QuoteId`s or `QuoteReqId`s: that message refused; a quote refused is handled as a 5.
The spread multiplier is one `double` per instrument, starting at 1. `rfqAnswersDue()` lists each withdrawn quote not yet answered.

**Reconnect** (Built, T-0131; R-18). `TradingAgent.onSessionState` keeps the `orderEntryReconnected` of the `READY` that ends a drop (F-003 R-25), and `onReconnected` reads it through `orderEntryReconnected()`. Both kinds override `onReconnected` (after the base's) and do nothing of RFQ's when it is false. When it is true:
- **`RfqRecovery`**, package-private, one per agent while a recovery runs:
  - It is made with the items the kind holds at that moment: the requester's open requests, the dealer's `Response`s.
  - It sends `requestQuoteStatus` for each of their instruments through a new `TradingAgent` helper. The helper returns the `QuoteStatusReqId` or null, and counts a refusal in `sendFailures()`.
  - It keeps the ids it asked under, the instrument of each, and each item's state: unsettled, or settled with its outcome.
  - The wakeup `"rfq-status"` is scheduled `status_wait` after the asks. At it, each item still unsettled is settled as not reported, and the recovery ends.
- **Routing.** `onRfq` gives a `QuoteStatusEvent` whose `statusRequest` is non-null to the recovery, and to nothing else.
  - If the id is one of the recovery's, it settles what the answer decides (R-18's rules, below). Otherwise it is ignored: an answer to an abandoned recovery, or one with no recovery running.
  - A 5 Rejected answer, a refused send, or a `BusinessRejectEvent` whose `refId` is one of its ids marks that instrument refused, and its items are settled as T-0087 did.
  - Every other event goes to the kind's handlers as now, recovery or not.
- **Held items.** While an item is unsettled, each place that would send about it skips it, and does it once the item is settled:
  - the requester's choosing;
  - the dealer's quoting, repricing and withdrawal of a quote made too large;
  - the sweep's timeout.

  A wakeup that finds its item unsettled does nothing, and settling schedules what is due (a `"rfq-choose"` at once if the choosing time has passed; a `"rfq-quote:"` for a dealer's re-answer). An event that ends an item while it is unsettled ends it as usual, counted neither recovered nor lost, and the recovery then settles it no further.
- **The requester's answers.**
  - **Classifying an answer:** a `QuoteId` it was shown means that quote; a price on the request's side means a quote not yet shown; anything else means the request its `QuoteReqID` names.
  - **Taken up:** the first 0 about the request or any of its quotes takes the request up, counted `requestsRecovered`. At take-up every quote in `shown` is made not live, and then each quote answered 0, at take-up or later, is made live, or, if tradeable, added to `shown`, not counted in `quotesShown` or `requestsQuoted`. A quote answered otherwise is made not live.
  - **Ended:** an answer 4, 6 or 7 about a request not yet taken up is noted, and nothing more. A 4, 6 or 7 about a request already taken up is handled as R-16 handles one, unasked: it ends the request as ended by the market, and counts no loss.
  - **At the end of the wait:** a request not taken up ends, counted `requestsLost` and `endedByMarket`, and its acceptance is dropped from `rfqAnswersDue()`.
- **The dealer's answers**, in R-18's order:
  - A 0 naming one of its `QuoteId`s settles at once: kept, counted `quotesRecovered` and `invitationsRecovered`.
  - An 11 about the invitation settles at once: ended, counted `quotesLost` if it had a live quote.
  - A 4, 6 or 7 about the invitation settles at once: ended, counted `invitationsLost`, and `quotesLost` if it had a live quote.
  - At the end of the wait, an invitation answered 0 with no quote answered 0 is taken up (`invitationsRecovered`). Its live quote is marked gone (`quotesLost`; neither live nor owed at stop), and the response is due again: a `"rfq-quote:"` wakeup is drawn as for a new invitation, the quote it sends counted `revised`, or `quoted` if it had never quoted. A response waiting for its first quote at the drop is quoted at its time, or at once.
  - Everything else ends, counted `invitationsLost`. A live quote not reported live is first withdrawn through `withdrawQuote` (`withdrawn`, `quotesLost`), and the response is forgotten at once, owing nothing at stop. If `withdrawQuote` returns false, the response is kept, with its quote still taken as live, for the next recovery.
- **A drop during the wait:** the recovery goes on. At a `READY` with `orderEntryReconnected`, a new recovery replaces it and asks about every item open then. The old one's ids are dropped, so its late answers are ignored. A `READY` without it leaves the running recovery as it is.
- **A stop during the wait:** `onStop` drops the recovery and passes and withdraws as now, over every item.
- **What the base still does.** `TradingAgent.onReconnected` still cancels working orders after any reconnect. The RFQ kinds send none. A fill is applied by the base whenever it comes.

The counts are fields with getters on each kind: `statusRequests` and `statusRefused` on both; `requestsRecovered` and `requestsLost` on the requester; `invitationsRecovered`, `invitationsLost`, `quotesRecovered` and `quotesLost` on the dealer. They feed the report's agreement test (`RfqReconnectSmokeTest`) and the unit tests; the run's summary does not print them.

Until T-0131 (Built, T-0087): at `READY` after `DEGRADED`, whichever session dropped, the requester passed on each open request with a quote shown, the dealer withdrew each live quote, and both forgot all they held.

**At stop.** `ScenarioRunner.awaitFinalReports` waits, beside the orders' final reports, for each id in a stopped agent's `rfqAnswersDue()`, within the same patience. `FinalReports` notes an id as answered by an execution report under it (a fill or a refusal; `previouslyQuoted` ones included), a `QuoteStatusEvent` naming it as a `QuoteId` with a status that ends it (1, 4, 5, 6, 7 or 9; not 0, an acknowledgement, after which a withdrawal may still be due), a `QuoteResponseEvent` naming it, or a `BusinessRejectEvent` whose `refId` it is (F-008 R-07). From T-0121 (R-22) it also notes a `QuoteStatusEvent`'s `responseId`, whatever its status, and a `QuoteEvent`'s `counter`: a counter's decline, expiry or refusal, and its re-quote. A counter whose only answer names the countered quote alone (a decline without the counter's id, or the quote's removal at its dealer's stop) is left to the patience. What a stopped agent is owed is `ScenarioRunner.dueOf`.

**Why the requester waits rather than taking the first quote.** With live presentation each quote can be taken as it comes, and a client on a dealer-to-client venue sees them arrive over a few seconds; taking the first would make the dealers' response times, not their prices, decide who wins. Waiting a fixed time and taking the best is what a client does, and it lets the hit ratio follow price.

**Lists** (T-0119, R-19).
- **The requester's state stays per instrument.** A list's lines are requests in their instruments' slots, each with `request[i]` the list's `QuoteReqId`, its own side, size, sending time, choosing time, quotes and acceptance, and `inList[i]` set. So choosing, accepting, passing, the timeout, the stop and the recovery run on a line exactly as on a single request, and an instrument is never on two of its requests at once. What changes is the lookup by id. `byRequest` maps a `QuoteReqId` to the instruments it holds (an `IntArrayList`, one for a single request), and an event is placed by its id: a single request's one slot, whatever instrument it names, as before lists; a list's line by its id and instrument, the slot of its instrument if that slot holds the id, else nothing. A report with no instrument is placed by its `QuoteID` if that is a line's own (`byLineQuote`, filled from each line's acknowledgement 0 whose `QuoteID` is no quote shown); else it is about the one slot of a single request, or every slot of a list. `byQuote` and `byAcceptance` are unchanged: a quote and an acceptance are each one line's. The recovery (R-18) holds each slot as an item under the key `QuoteReqId` + `'\u0000'` + the slot, with its instrument, so a list's lines are items of their own; `RfqRecovery` keeps the instrument of each and looks nothing up by the `QuoteReqId`, and the requester turns a key back into its slot with `instrumentOf`, checking that the slot still holds the key's request.
- **Sending.** `arrive` draws `rng.nextDouble() < share` before it picks; for a list it draws the length, picks that many free instruments by a partial Fisher-Yates shuffle of the free ones, chooses each side as a single request's (`within`), and calls the new `TradingAgent.requestQuoteList` helper, which returns null and counts a send failure as `requestQuote` does. The draws come from the agent's random stream in a fixed order, so a run with the same seed sends the same lists. With `share` 0 no extra draw is made, so a scenario without lists draws exactly what it drew before.
- **Choosing.** `chooseAt[i]` is set to `list_quote_wait` after the list for each line, and one `"rfq-choose"` wakeup is scheduled for the list; `chooseDue` already chooses every slot whose time has come.
- **Fills under the list's id.** A market that executes the best quote itself fills each line under the list's `QuoteReqID` (F-003 R-26), and lines' `CumQty` are each their own. So `TradingAgent`'s `requestQuoteList` helper registers in `RfqFills` the list's id and, for each line, the id and the line's instrument; `applyRfqReport` measures a fill by the id and instrument where that is registered, else by the id, as before. The key is built only once the agent has sent a list, so an order's report costs nothing more. A connector that sends no list (`MarketConnector.requestQuoteList`'s default) is counted as a send failure, so an agent on it goes on with single requests.
- **Counts.** Each count R-19 lists is a field beside the single request's, incremented where the single one is, by `inList[i]`.
- **The dealer's state per line.** `Response` keys become `QuoteReqId` + `'\u0000'` + instrument (the `"rfq-quote:"` wakeup tag carries the same key), so two lines of a list invited whole are two `Response`s. A `Response` keeps the event's `list`, and `byList` maps a list id to its open `Response`s, added at the invitation and removed at `end`. Every lookup of a response by its request goes by the key: the invitation's repeat check, the quote wakeup, and a status answer after a reconnect, by its `QuoteReqID` and instrument; the recovery's items are keyed by it too. Lookups by id alone (a business reject naming a `QuoteReqID`) become a scan of the responses under that id, rare enough that a scan costs nothing.
- **Pricing a line.** `priceFor(instrument, side, quantity)` stays for a single request and the tests. A line is priced by `priceFor(response)`, which computes the lots the skew uses as `position / skewLotSize` plus, over `byList`'s other responses for its list that are due to quote or have a live quote, `(their side == BUY ? −quantity : +quantity) / their skewLotSize` (the dealer sells to a buyer), and then the skew as before from those lots. Repricing at a new observation uses it too, so a line's quote moves as the list's other lines are won, passed on or end.
- **Why per line and not per list.** The market treats each line as a request of its own (each acknowledged, quoted, accepted, passed and ended alone, F-003 R-26), and so do the platforms: a list is a convenience for asking, not a single trade. Keeping the agents' state per line reuses every rule built and tested for single requests, recovery included, and the list is only what ties the lines' sending, choosing time and the dealer's skew together.

**Dealer selection** (Built, T-0122, R-20).
- **Where the panel comes from.** `ScenarioAgents.build(scenario, connectors, parties)` takes the party id of every agent, a `List<@Nullable String>` in the scenario's order (F-009 R-10; null for an agent with none). The run takes them from `ScenarioRunner.Options.parties` (`deployment::partyIds` from the command line, the bundle's deployment for `up`), and passes them through `LocalScenario.assemble`; a test gives its market's firm ids (the integration fixture's firms are 10 to 15, not the launched numbering). For a requester population with `panel_size`, it collects the party ids of every `RfqDealerAgent` agent, refuses the build if any is null (validation refuses it earlier, F-007 R-14), and draws each requester's panel with `seeds.random("panel:" + population, index)`: a partial Fisher-Yates shuffle of the dealers, the first `panel_size` in order. It passes the agent a `Panel(List<String> partyIds, double concentration, double recordWeight)`; `Panel.NONE` (empty) for a population without `panel_size`. The two-argument `build` passes no party ids and refuses a scenario with a panel.
- **The record.** `RfqRequesterAgent` keeps, per panel dealer by its index in the panel, `invitations` (a long) and `credit` (a double), and the relationship weight, 1 / (*d* + 1)^concentration for the dealer at index *d* (rank *d* + 1), computed once. `named[i]` holds the panel indexes a slot's request named (an `IntArrayList`, the same set on a list's lines), and `refusedByMarket[i]` whether the market refused it; `dealerNamed[d]` counts each request and line that named the dealer, as it is sent. `Shown` gains the quote's `dealer` (the panel index of `QuoteEvent.dealer`, or −1 for none or one outside the panel). `end(i)` settles the record before it clears the slot, unless `refusedByMarket[i]` is set or nothing was named: for each named dealer one invitation and its credit from its best price among `shown.get(i)` (live or not, since a removed quote was still a price shown) against the best of all of them, with scale `max(maxCostTicks, 1)`. The refusal paths (`QuoteRequestReject`, a business reject naming the request's id) set `refusedByMarket[i]` before they call `end`; a business reject naming an acceptance ends the request without refusing it, so the dealers' quotes count. The stop does not call `end`, so a request open at the stop counts for nothing.
- **Choosing whom.** `chooseDealers(min, max)`: weights `relationship[d] × pow((credit[d] + 1) / (invitations[d] + 2), recordWeight)` into a scratch array; *k* times, sum the weights of the dealers not yet taken afresh, draw `u = rng.nextDouble()`, walk to the dealer `u × total` lands on (the last with weight left, if rounding leaves `u × total` past the sum), and take it. With a total of 0, which the bound of 10 on both powers keeps from happening (the smallest weight is then about 10⁻²⁰ × 10⁻⁵⁰), it takes the `⌊u × left⌋`th of those left. *k* is drawn first (`min + rng.nextInt(max − min + 1)`, capped at the panel). The draws come after the arrival's own (side, list, line picks) so that a list's lines are known before its dealers are drawn, and are made only with a panel, so a scenario without one draws as before.
- **Sending.** `RfqRequest` carries the dealers (F-003 R-27), so `arrive` and `sendList` build each line with the drawn party ids; a list's lines share one list of them. Nothing else in the request's life changes: the market answers a named request as any other.
- **Why the client's own record, smoothed.** A client sees only its own requests, and the platforms give each client its dealers' response and hit rates on its own flow; a client choosing by them is what Riggs et al. find (past trading share, R-20). The +1/+2 smoothing (a uniform prior) keeps a new or unlucky dealer in the draw: with a raw rate a dealer that missed its first request would never be asked again. The record has no forgetting: a run is hours, and a client's view of its dealers does not turn over within a day.

**Two-way** (Built, T-0124, R-21).
- **The requester.** `RfqRequesterAgent.TwoWay(share, referenceSize, referenceBidOfferBps, sizePower, bidOfferPower)`, `TwoWay.NONE` for none, and `Parameters.bidOfferBps` per instrument (0 without two-way). In `arrive`, after the side and the dealers are drawn, only when `twoWay.share() > 0`: `rng.nextDouble() < chance(instrument)`, the chance computed once per instrument at construction (the size and bid-offer are fixed per instrument). A two-way request is sent with `RfqRequest.twoWay`; `side[i]` still holds the drawn side, and `askedTwoWay[i]` marks it, so every rule after the send, choosing, accepting with `side[i]`, passing, the timeout and the recovery, is the one-way request's, but one: `onQuote` ignores a quote for a two-way request without both prices, and so does an answer after a reconnect. `twoWaySent` counts at the send, `twoWayTraded` at the fill that ends it.
- **The dealer.** `Response.side` becomes `@Nullable`, null for two-way. `Settings` gains `quotesTwoWay` and `twoWayPremium` (its constructors without them, kept, give none). `onInvitation` declines a two-way invitation only without `quotesTwoWay`. `wouldBreach(r)` checks both sides for a two-way response. `priceFor(r)` returns a private `Priced(bid, offer)`, one side `NO_PRICE` for a one-way response; for a two-way one both, from `twoWayPrice(instrument, size, lots)` (the public `twoWayPriceFor(instrument, quantity)` gives a `TwoWayPrice` for the tests): the half spread as `price` computes it times (1 + premium), and the same skew; a one-way response is priced as before. `Sent` keeps the bid and the offer; `reprice` revises when either moves the threshold. In a list's skew, a two-way line adds no lots. `twoWayInvited` counts where `invited` does, for a two-way invitation, and `twoWayQuoted` where `quoted` does, at the first quote; a revision, or an answer again after a reconnect, counts in `revised` alone.
- **Why one size and the same skew.** The request has one size, and the market's `EXACT` takes each side at it; a two-way quote that the dealer skews by its inventory moves both prices together, so the side it wants to trade (the one that reduces its position) is the better priced, as practitioners describe (R-21's figures).

**Counters** (Built, T-0121, R-22).
- **The requester's state.** Per slot, beside the acceptance: `counter[i]` (the counter's `ClOrdId`, its `QuoteRespID`, while it is unanswered), `countered[i]` (the market's `QuoteId` it names), `counterUsed[i]` (set once a counter is sent, cleared at `end`), and `counterGoneAt[i]` (when its quote was reported removed, or `NONE`). `byCounter` maps a counter's id to its slot, as `byAcceptance` does.
- **The chance.** `RfqRequesterAgent.Counters(share, referenceSize, referenceBidOfferBps, sizePower, bidOfferPower, fraction)`, with `Counters.NONE`. Two arrays, computed once at construction as `twoWayChance` is: `counterChance[i]` at the instrument's `orderSize`, and `lineCounterChance[i]` at its `listOrderSize`. `Parameters` gains `counterMarginTicks` (0 without counters).
- **Choosing** (`choose(i)`). Its accept branch is unchanged. Before the pass, with `counters.share() > 0`, `!counterUsed[i]` and a best quote, it takes gap = how far the best price is past the limit (buying, `price − (estimate + cost)`; selling, `(estimate − cost) − price`). If 0 < gap ≤ `counterMarginTicks`, it draws `rng.nextDouble() < chance` and, on success, sends `counterQuote` through the new `TradingAgent` helper at `counterPrice(i, best.price)`. It returns without passing if the counter was sent.
  - `counterPrice`: limit + fraction × (price − limit); `floor` buying, `ceil` selling; then at most `price − 1` buying and at least `price + 1` selling, and at least 1.
  - A refused send leaves the request to be chosen for again at the next arrival, as a refused acceptance does, and `counterUsed` is not set.
  - The `TradingAgent` helper `counterQuote(quote, instrument, side, quantity, price)` returns the counter's `ClOrdId` or null, counting a refusal in `sendFailures()` (a connector without counters, `UnsupportedOperationException`, too), and registers the id in `RfqFills` as `acceptQuote` does, so a fill under it is applied as an RFQ fill whether or not the market marks it `previouslyQuoted`.
- **The re-quote's reach.** After a re-quote (`counterUsed[i]` set, the counter cleared), `choose` accepts the best live quote within the limit as before; else, if the best live quote is the re-quote (`Shown.requote`) and its gap past the limit is at most `counterMarginTicks`, it accepts it; else it passes.
- **The guards.** `chooseDue`, `chooseIfDue`, `onStop`'s pass and the recovery all treat `counter[i] != null` as they treat `acceptance[i] != null`. `rfqAnswersDue()` adds each counter.
- **Its answers**, placed by the counter's id, or by the countered quote's `QuoteId`:
  - `onRfqFill` looks the `ClOrdId` up in `byCounter` after `byAcceptance`: traded, and `countersAccepted`.
  - `onQuote` with `q.counter()` equal to the slot's counter: `countersRequoted`, the counter cleared, the quote kept, and `choose(i)` at once. Before it chooses, `choose` sees `counterUsed`, so it cannot counter again; a re-quote that ends in a trade counts `requotesTraded`, marked on its `Shown`.
  - `onQuoteStatus` about the countered quote while the counter is unanswered: 0 with `responseId` the counter's or none, `countersDeclined`, cleared, `choose` (a 0 naming another `responseId` is passed by); 6 or 7, the quote marked not live and `counterGoneAt[i]` set to now, with a `"rfq-choose"` wakeup `quote_gather` later. `chooseDue` ends a counter whose `counterGoneAt` is that far past (`countersRefused`) and then chooses.
  - A `QuoteStatusEvent` whose `responseId` is a counter's, with status 5: `countersRefused`, cleared, `choose`. `afterBusinessReject` checks `byCounter` before the request's ids, and `afterExecutionReport` takes a `REJECTED` report under a counter's id as it takes one under an acceptance's: `countersRefused`, cleared, `choose`.
  - Clearing a counter sets `counter[i]` and `counterGoneAt[i]` back to null and `NONE` and removes it from `byCounter`; `counterUsed[i]` stays set. `end(i)` clears all four.
- **The dealer's state.** `Response` gains `@Nullable Counter counter`: the countered `Sent`, the market's `responseId`, the price, the side it trades, its size (the event's, else the response's), whether the dealer has answered (and with what), and its wakeup tag `"rfq-counter:" + key`. `Parameters` gains `counterMinEdgeTicks` (`NaN`: none), `Settings` gains `counterRequoteProbability`.
- **Taking a counter** (`onOutcome`, `COUNTER`). It looks the quote up in `byQuote`, and declines at once (`declineCounter` helper, `countersDeclined`) when the quote is not `r.live()`, there is no price, no `responseId` (FIX 4.4 requires 693 on a `QuoteResponse`, and a re-quote could not name the counter without it) or estimate, the edge is `NaN`, or `wouldBreach(instrument, side, size)`. A second counter while `r.counter` is set, which the market does not send, is ignored and logged: declining it would end the first at the market. Otherwise it holds the counter and schedules the wakeup after a delay drawn as `scheduleQuote` draws its own. `countersReceived` counts every counter on a quote of its.
- **Answering** (at the wakeup, unless the counter has ended). On the counter's side: limit = estimate ± edge − skew(lots(r)), + selling, − buying; `lots` is R-19's, so a list's line counts the list's other lines.
  - Decline if `wouldBreach(instrument, side, size)` now, a trade since the counter came having moved its position.
  - Accept if the price is at or beyond the limit: `acceptCounter` helper, `countersAccepted`, and the counter kept, marked accepted; the countered quote's id is owed at stop (`rfqAnswersDue`), answered by its fill.
  - Else, with `rng.nextDouble() < counterRequoteProbability`, the re-quote price (`ceil(limit)` selling, `floor` buying, at least 1), if a tick or more better for the requester than the countered price: `send` with `DealerQuote.answering(responseId)`, `countersRequoted`, `revised`, added to `r.quotes` as a revision. On a two-way response, the other side is `twoWayPrice`'s, moved by a tick if it would cross.
  - Else `declineCounter`, `countersDeclined`. An accept, re-quote or decline the connector refuses counts as a send failure, nothing else is sent, and the counter is left to expire at the market.
  - A decline notes its quote (`Response.declined`, cleared by the next quote sent): a 5 about that quote after it is the decline refused (`counterAnswersRefused`), not the quote, which stands.
- **Holding the quote.** `reprice` skips a response whose counter is set, except to withdraw it for the limit, which clears the counter. `onQuoteStatus` about the countered quote: 0 before an answer, `countersExpired`, cleared; 5 after an answer, `counterAnswersRefused`, cleared, and the quote not marked refused. The fill (`onRfqFill`, a win as now), any `QuoteResponse` outcome and `end` clear it. `onReconnected` clears every counter not yet answered and marks its response `noRevisions` (as `revisionsRefused` does), so the quote is not revised again, only withdrawn. `onStop` withdraws every live quote as before, a countered one included; an accepted counter's quote id stays in `rfqAnswersDue()` until its fill.
- **Why the dealer waits its response delay.** A dealer's answer to a counter is a price decision like its quote, and the platforms give it seconds to make it (R-22's 10 s). A dealer that answered at once would make the counter a mechanical acceptance test. The same delay keeps one parameter for how quickly a dealer acts.
- **Why a 0 about the countered quote reads as the counter's end.** FIX 4.4 gives no status of its own for "your counter was declined". The market project's venue says it with `QuoteStatus` 0 (the quote stands) and the counter's `QuoteRespID`: the venue's convention, not FIX's, in which 0 is Accepted. With that venue a 0 about a live, acknowledged quote comes only so, so a 0 without the id is read the same way, for a venue that leaves the id off; a 0 naming another id is not. A venue that acknowledged counters with a bare 0 would need the rule changed (R-22).

**What a dealer learns** (Built, T-0123, R-23).
- **Settings.** `RfqDealerAgent.Settings` gains `coverWeight` (0 to 1; 1 when not given) and `priceWeight` (0 to 1; 0 when not given), checked in its constructor; the shorter constructors pass 1 and 0, so every caller before T-0123 learns as before.
- **What a quote keeps.** `Priced`, which each `Sent` holds, gains `halfSpread` (h, the ticks it was priced at from its estimate before the skew and rounding, after the size premium, the two-way premium and the multiplier) and `multiplier` (m_q, the multiplier then), set by `priceFor(Response)`. A revision keeps its own. A re-quote at a counter's limit (R-22) is priced from `counter_min_edge`, not the half spread, so it keeps no h (NaN), and a loss on it is learnt from as one without a price.
- **`onOutcome`.** For a `QuoteResponseEvent` 4 or 5 naming a quote `s = r.find(quote)` that is neither `withdrawn` nor `gone` (the latest, or an earlier one a revision in flight has not yet replaced at the market; a refused one the market would not name), it counts `lost` and `covered` (4) or `tradedAway` (5), then calls `learnLoss(r, s, a)`; for one naming a quote withdrawn or gone, `endedWithoutOutcome`. Before T-0123 it counted a loss whenever `r.live()` was non-null, whichever quote was named. `learnLoss`: with `learningRate` 0, nothing. With `priceWeight` above 0 and a price on the response, the side is `a.side()`, else `r.side`; if it has one, the quote named has a price there and an h, g = offer − price (a buy) or price − bid (a sell). If g ≥ 1 it computes m\* = m_q × max(0, h − g − 1) / h and sets m = clamp(min(m, m + `priceWeight` × (m\* − m))), counting `pricedLosses`: a loss never widens it. Otherwise it narrows by (1 − r) for a 5 and (1 − r × `coverWeight`) for a 4, as `learn` does now. `learn(instrument, true)` at a fill is unchanged.
- **Why a gap of a tick more.** The price the dealer would have needed to win is a tick better than the traded price: equal would have tied, and a tie is the chooser's to break: the Mini's clients choose (`EXPLICIT`) and take the earliest of equal quotes (R-16), and a venue choosing for them (the market project's `AUTO_BEST`) takes the quote received first. A dealer that lost by a tick (g = 1) is then taken to h − 2 ticks, which may be its whole half spread at the short end, where the table's spread is the two-tick floor: `price_weight` is the share it moves, so one loss does not take it all the way.
- **Why the traded-away rule stays multiplicative.** Without a price, all a loss says is the direction. The multiplicative step is what R-17 had, and keeping it as the default (`cover_weight` 1) leaves every scenario without the new keys as it was.

**Timers** (Built, T-0129, R-24).
- **The requester.** `Parameters` gains `responseWindowNanos` per instrument (0, none), and `Lists` gains `windowNanos` (0, none). The formula of R-24 is worked out once, by `KindParameters.Windows.windowNanos(size, bidOfferBps)` in `simulator-config` (F-007), which `ScenarioAgents` calls for each instrument, so the scenario's check of `request_timeout` and the agent's window cannot differ; the agent takes the window as given, as it takes `orderSize`. The constructor refuses a `requestTimeoutNanos` not longer than any instrument's window, or than the list's. In `arrive`, where the instrument's window is above 0, the request goes out as `RfqRequest.withWindow(window)`, and `open(..., window, ...)` and the wakeup take it in place of `quoteWaitNanos`; in `sendList`, with `lists.windowNanos()` above 0, every line `withWindow(...)`, and the list's wait is that in place of `lists.quoteWaitNanos()`. Without them both are as before, so nothing else of choosing changes. `onQuoteStatus` counts `quotesExpired` where it marks a shown quote not live for 7 (not for 6), the countered quote's path in `counterStatus` included. `windowsAsked` counts at the send, a list's lines each.
- **The dealer.** `Settings` gains `quoteLifeNanos` and `listQuoteLifeNanos` (0, none; a constructor without them kept). `Response` gains `closeAt`, the simulated time the invitation's window ends: `deliveredAt + windowNanos` from the `QuoteRequestEvent`, or `NONE` when it carries none. `scheduleQuote`, after drawing its delay as before, declines at once when `!r.reanswer`, `closeAt != NONE` and `now + delay >= closeAt` (`windowsMissed`, `passed`); otherwise as before, so an answer again after a reconnect is scheduled whatever the window. Every `DealerQuote` it sends (the quote, a revision, a two-way one, a re-quote on a counter, an answer again after a reconnect) goes through `TradingAgent`'s one `send`, which asks a hook, `quoteLifeNanos(quote)` (0 by default), and sends `quote.withLife(life)` when it is above 0. `RfqDealerAgent` overrides it: with a life l for the quote's response (the list's where it is a line), l + max(0, `closeAt` − now), or l where `closeAt` is `NO_CLOSE`; 0 with none. `TradingAgent.quotesTimed` counts each quote sent with a life, after the connector took it. `Sent` gains `expired`, set by `onQuoteStatus`'s `EXPIRED` for the quote it names and excluded from `live()`, as `withdrawn` and `refused` are; the response ends, counting `quotesExpired` for a quote that was live, when the quote was its live one or nothing is live after it.
- **Why the requester's window is fixed per instrument.** Its size per instrument is fixed (`order_size`), and so is the bid-offer, so a window that depends on nothing else is the same for each request; working it out once keeps `arrive` as it was and draws nothing. The agent is given it per instrument, as its other per-instrument figures, rather than the formula's inputs: the formula lives once, beside the scenario keys that give it.
- **Dealer choice moved out.** The requester's file reached Checkstyle's 2,000 lines with T-0129's changes, so its panel's weights and records (T-0122) moved, unchanged, into a package-private `RfqDealerChoice`: `choose(rng, min, max)` draws on the agent's own stream in the same order as before, and the agent tells it each invitation's credit (`invited(d, credit)`).
- **Why the dealer's life counts from the window's end.** A quote's `ValidUntilTime` that counted from the quote would make a dealer that answers early in a long window lapse before the client chooses at its end, so that the window's length rather than the price decided who traded. Counting from the end gives every dealer's quote the same time after it, which is what the client chooses in.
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

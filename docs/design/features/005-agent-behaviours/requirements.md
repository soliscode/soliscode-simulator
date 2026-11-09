# Feature 005 — Agent behaviours: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Purpose

Until this feature the simulator could connect an agent to the market but had no agent worth connecting: `NoiseAgent` sent fixed-price orders and ignored what came back, and nothing tracked an agent's orders, position, or profit. This feature starts the agent population ADR-005 designs. It is delivered in slices; this document covers the first and names what the later ones add.

## Rules

### R-01 — Every trading agent extends `TradingAgent`

`TradingAgent` is the single base class that holds trading state (ADR-005). It keeps, for the agent, its working orders, its position and P&L per instrument, and the latest market in each instrument. A concrete kind holds only what its own strategy needs.

### R-02 — Instruments are fixed at construction

An agent is constructed with the list of instruments it trades. The list does not change for the agent's life. All per-instrument state is sized from it once.

### R-02a — Settings are per instrument

Instruments trade at different price levels, so a kind's settings are given for each instrument it trades: a `MarketMakerAgent`, `MomentumAgent`, or `ValueAgent` trading several instruments takes one `Parameters` per instrument, keyed by symbol. Each instrument is quoted, sampled, estimated, and limited on its own settings.

- An agent cannot be constructed with an instrument's settings missing, or with settings for an instrument it does not trade. Either fails at construction with an `IllegalArgumentException` that names the instrument.
- A market maker and a value agent in one instrument are constructed with that instrument's symbol and one `Parameters`. Neither has a constructor that applies one `Parameters` to several instruments, because their settings include prices.
- A momentum agent's settings include no price, so it may still be given one `Parameters` for all its instruments.
- An agent has one market-data subscription and, for a market maker, one requote timer. Where instruments ask for different depths or intervals the agent uses the greatest depth and the shortest interval.
- `NoiseAgent` trades one instrument and is unaffected.

### R-03 — Working orders are tracked from the reports the agent receives

An order is tracked from the moment the connector accepts it until the market says it has finished. For each working order the agent knows its current id, side, price, total quantity, filled quantity, and working quantity. The tracking follows every report path:

| Report | Effect |
|--------|--------|
| `NEW`, `PENDING_NEW` | Working quantity confirmed. |
| `TRADE`, `FILL`, `PARTIAL_FILL` | Filled and working quantity updated, position updated; the order closes when nothing is left working. |
| `REPLACED` | The order continues under the replacement's id with the restated quantity and price. |
| `CANCELED`, `REJECTED`, `EXPIRED`, `DONE_FOR_DAY` | The order closes. |
| `OrderCancelReject` | The request is cleared and the order continues unchanged, except as R-06 says. |

A cancel or replace the agent has sent is "in flight" until the market answers it. An order with a request in flight is not sent another.

### R-04 — A fill is counted once

A fill's quantity is the increase in the order's cumulative filled quantity, not the report's own last-quantity field. A report that repeats a fill already counted changes nothing.

### R-05 — Position and P&L are kept at average cost

For each instrument the agent holds a signed position and the cost of that position. A fill that adds to the position adds to its cost. A fill that reduces it books the difference between the fill's value and the proportional cost as realised P&L. Unrealised P&L marks the open position at the market: the mid when both sides are quoted, otherwise the last trade. Amounts are in price ticks times shares.

### R-06 — The market's reports are not assumed to arrive in order

The market sends execution reports and cancel rejects from different internal components, and their relative order is not guaranteed. The agent therefore:

- finds an order by its current id, by the `OrigClOrdID` of a cancel or replace confirmation, or by the id of a request still in flight — a fill can be reported under any of them;
- does not treat a fill reported under a replace's id as acceptance of the replace, since the market can report such a fill and then refuse the replace;
- on a cancel reject saying the order is already finished ("too late"), keeps the order and waits for the fill or cancel report that finished it, sending it nothing more in the meantime;
- on a cancel reject saying the order is unknown, drops the order.

An order that has waited two simulated seconds for a final report that does not come is **stranded**. The market will accept no cancel or replace for it, so the agent cannot steer it. It stays tracked, so that a fill or cancel that does arrive later is counted, but strategies stop treating it as theirs to manage: a liquidity provider gives up a stranded quote and posts a fresh one.

### R-07 — After a reconnect the agent finds out which orders survived

Reports sent while a session was down may be lost. When the connector returns to `READY` after `DEGRADED`, the agent cancels every working order. Each cancel is answered: a confirmation closes an order that was still working, and a reject closes one the market had already finished. Fills that were lost with the session are not recovered (see Out of Scope).

### R-08 — Trading-state updates do not allocate

Applying an execution report, a cancel reject, or a market-data update to `TradingAgent`'s state allocates nothing once the agent has reached its peak number of working orders (ADR-002). Sending an order still creates the request object the connector's API takes.

### R-09 — Liquidity takers share an arrival process and one-sided order construction

`LiquidityTakerAgent` gives its subclasses a Poisson arrival process at a configured rate, and an order priced to trade at once against the best opposite quote and cancel any remainder. One arrival process drives all of an agent's instruments.

### R-10 — Liquidity providers share two-sided quote management

`LiquidityProviderAgent` keeps one bid and one ask per instrument and moves them to a target with the fewest messages: a new order where there is none, a replace where price or size changed, a cancel where a side is withdrawn. It offers a view of the market with the agent's own orders removed — all of them, including any that are stranded — and an inventory-skew calculation.

### R-11 — `MarketMakerAgent`

Posts a two-sided quote in each of its instruments, each independently:

- Fair value is the mid of the best bid and ask that are not its own; failing that the last trade; failing that a configured reference price.
- A last trade at one of its own quotes is read with the inventory skew taken back out. The quote was shaded away from fair value by the skew, so the price it traded at says where the maker was willing to trade, not what the instrument is worth. A buyer lifting the maker's ask therefore raises its fair value by the half spread, and a seller hitting its bid lowers it by the half spread, whatever the maker's position.
- Each quote sits a configured half spread from fair value, shifted against the position: lower when long, higher when short, by a configured amount per lot up to a cap.
- A quote never crosses another participant's quote, in continuous trading (in a call an aware maker's quotes may meet orders gathering for the cross, R-14).
- The side that would take the position past a configured limit is withdrawn.
- It requotes on every market-data update, on every fill, and on a periodic wakeup, and sends a message only when a target has changed.

### R-12 — `MomentumAgent`

On each arrival, samples the market price of each instrument into a short and a long simple moving average. Once the long window is full it buys when the short average is above the long, sells when below, and does nothing when equal. Each trade is one order of a fixed size against the best opposite quote, within a position limit in each direction.

### R-13 — `NoiseAgent` joins the hierarchy unchanged in behaviour

`NoiseAgent` extends `LiquidityTakerAgent`. Its existing constructors, counters, and behaviour are unchanged. A second form sends market orders instead of limit orders at a fixed price.

### R-14 — Agents can act on the market's trading phases

Added by T-0088 (2026-10-30), decided with the user for the NASDAQ bundles. An agent learns each of its instruments' phases from the `TradingStatusEvent`s the connector delivers (F-003 R-22) and, if it is aware of phases (`PhaseBehaviour`, set from the scenario's `phases` block, F-007), acts on them. An agent that is not aware, the default, takes every instrument to trade continuously, as before.

- **Phase held.** `TradingAgent` keeps each instrument's phase, continuous trading until the market says otherwise. An aware agent sends nothing for an instrument until the market has said its phase, or `PHASE_WAIT_NANOS`, two simulated seconds, have passed since it first asked without the market saying (`phaseKnown`), so that it does not quote or take a stock that is in fact closed or in a call before the answer to the connector's status request comes (F-003 R-22). The wait is in simulated time but the answer comes in wall-clock time, so a run at an accelerated rate *r* gives it only 2/*r* wall-clock seconds, while the connectors send one status request for each instrument each agent trades at the start. Each instrument an agent takes to trade because the wait ran out is counted once (`phasesAssumed()`), the first logged as a warning by the agent, and the run's summary, printed by `run` and `up` and written by `up` to `summary.txt`, gives the total and each agent's count (`phases-assumed=` on its line), so that a run whose agents traded instruments that may have been closed or in a call says so. A status that is news (`INFORMATION`) or unknown changes nothing. Which call it is: what the market says by 625 decides, `2` (or `1`, pre-trading) the opening, `4` the closing, `6` an intraday auction, which reopens the instrument. Without it, the agent infers: a call that follows a halt reopens the instrument, and one call following another keeps what it was; otherwise it is the closing call if the instrument has traded in its regular session since it was last closed, that is, the market said it was trading, or a trade was seen arriving (not the last trade in its first market data) while the agent took it to be trading or in a call, since a market may send no status for an instrument in continuous trading (the market project's does not, to a new subscriber). A trade seen in a call is the cross, or, after a reconnect, the restored market data, which comes before the answer to the status request, showing that the instrument traded while the sessions were down: sessions that drop in the opening call and come back in the closing call take it for the close, where without this the answer, a call following a call, would keep it the opening call. Extended hours do not count, and continuous trading in a pre-trading session (625 `1`) begins a new day as `CLOSED` does. The inference fails where a market sends no 625 and: an intraday call comes without a halt before it (taken for the close); continuous pre-market trading comes before the opening call (taken for the close; the market project is asked for 625 on its T-0336 and T-0340); or the day ends without `CLOSED` or pre-trading (the next opening call taken for the close), as does a reconnect across the close into the next day's opening call; a reconnect into a call that reopens the instrument after a halt the agent did not see is taken for the close if the instrument traded while the sessions were down, and for the opening call if not; and, as the agent starts taking an instrument to trade with nothing traded, an agent that first hears of an instrument in a call other than the opening one, as a run started in the closing call, takes it for the opening call. A status that reaches the agent after the trades it announces fails the same way: when the market's order entry lags its market data, the opening cross's trade can arrive while the agent still holds the opening call, which it then takes for the closing call (2 At the Close orders were refused at the open in a run of NASDAQ Regular on market 0.1.25, whose order entry lags, the market's [T-0346](https://gitlab.com/soliscode/soliscode-market/-/work_items/346)).
- **Liquidity takers** (`ValueAgent`, `MomentumAgent`, `NoiseAgent`) take liquidity only while an instrument trades continuously. In extended hours they act at a share of their arrivals, `extendedHoursActivity`. In a call a value or momentum agent sends, at an arrival on which it would have traded and with probability `callOrderProbability`, an order for the auction instead: TimeInForce At the Opening (2) in the opening call and At the Close (7) in the closing one, a limit at the best opposite quote, or the last trade if there is none, or a market order (`callOrderType`), one working at a time for an instrument. In a call that reopens the instrument it sends nothing: FIX 4.4 has no TimeInForce for that cross. A noise agent sends nothing in a call. Halted or closed, a taker sends nothing.
- **Market makers** keep quoting in a call, around the last trade rather than the other quotes, which would drift with nothing trading (T-0081 saw dealers do so), and without stepping outside the others' orders: in a call orders gather to meet in the cross, and a taker's order for it is priced at a maker's quote. They withdraw their quotes while an instrument is halted, and quote again in the call that reopens it, and when it trades. While it is closed their requotes send nothing, cancels included: a closed instrument takes neither, and the venue ends day orders at its close (`TradingAgent`'s cancels after a reconnect and at its stop are sent whatever the phase). In extended hours they quote as in the regular session.

### R-15 — RFQ trades are an agent's trades

Added by T-0087 (2026-11-01). An RFQ fill is not an order's: no tracked order carries its id. `TradingAgent` sends a kind's RFQ messages for it (`requestQuote`, `acceptQuote`, `passQuote`, `sendQuote`, `withdrawQuote`, `declineRequest`, each returning null or false and counting a send failure where the connector refuses it, as the order helpers do), and remembers the ids under which a fill may come: an acceptance's `ClOrdId`, each `QuoteId` it has sent, and each `QuoteReqId` (a venue that executes the best quote itself fills under the requester's `QuoteReqID`). A report is an RFQ report when it is marked `previouslyQuoted` (F-003 R-23) or names one of those ids. Its fill is applied to the position and P&L at its price, by the rise in `CumQty` under its id, as an order's is (R-04), so that a repeat changes nothing and is counted (`duplicateFillReports()`), and a market that fills a quote in parts is followed; it is counted in `rfqFills()`, not in `untrackedFills()`, and the hook `onRfqFill(instrument, side, quantity, priceTicks, clOrdId)` is called. The latest 4,096 ids are remembered, each with its `CumQty`. A fill for an instrument the agent does not trade is applied to nothing and counted (`untrackedFills()`), as for an order. Any other RFQ report (a refused acceptance) changes no state and reaches `afterExecutionReport` like every report. `TradingAgent` keeps nothing else of RFQ: the RFQ events (`onRfq`) and business rejects (`onBusinessReject`, counted in `businessRejects()`) are the kind's to handle.

**At stop.** Each RFQ kind says which answers it is owed (`rfqAnswersDue()`): an acceptance sent and not yet answered, and a quote withdrawn and not yet confirmed withdrawn or filled. A run waits for them before logging out, as it waits for orders' final reports (F-008, T-0077), so that the last RFQ trade is counted on both sides.

### R-16 — `RfqRequesterAgent`

Added by T-0087, decided with the user on 2026-11-01. A client that asks dealers for prices and trades with the best, as an asset manager does on a dealer-to-client venue.

- **When it asks.** At arrivals of a Poisson process (`request_rate_hz`, simulated time), it picks one of its instruments at random among those with no request of its own open and a value estimate, and asks for `order_size` on a side drawn at even odds, or the side that reduces its position where the other would take it past `max_position`. One request is open per instrument at a time, which a venue may require (the market project's does by default). No instrument free: the arrival passes.
- **What it knows.** Each instrument's value, estimated from its private observations of the fundamental value (`private_signal`, F-006) by the value agent's Kalman filter on the instrument's process, shared with the dealer. It does not read market data.
- **Choosing.** It keeps the live tradeable quotes shown for each request, ignoring one without a price on its side, and dropping one the market reports removed or expired. `quote_wait` after the request (simulated) it chooses: the best quote for its side (the lowest offer when buying, the highest bid when selling; the earliest of equals); it accepts if that price is within `max_cost` of its estimate (an offer at most the estimate plus `max_cost`, a bid at least the estimate less it), and passes on it otherwise. With no quote by then it waits, and `quote_gather` after the first quote that comes it chooses among those it has, so that quotes shown together, as a sealed presentation shows them when quoting closes, are chosen among and not taken one by one. With no quote at all it sends nothing: FIX 4.4 passes on a quote, and the market ends the request when its window closes.
- **Outcomes.** A fill ends the request, traded. A refused acceptance drops that quote, and it chooses again at once among those still live, passing if none is good enough. The market's end of the request ends it: a `QuoteStatusReport` for the request that is not about one of its quotes (no `QuoteID`, or one it was not shown) saying Canceled All (4), Removed from Market (6) or Expired (7); a `QuoteRequestReject`; a business reject naming the request or its acceptance. A pass it sent ends it on its side; a later word from the market about it is ignored. A request the market has not ended after `request_timeout` is forgotten and counted, so that a lost message cannot hold an instrument for the rest of the run.
- **Counts.** Sent, refused, quoted (at least one quote shown), quotes shown, accepted, traded, acceptances refused, passed (by it), expired or ended by the market, forgotten; for the report (#116).
- **Reconnect and stop.** After its order-entry session comes back, it asks the market where its open requests stand, takes up those the market says are still open, and ends only the rest (R-18). Until T-0131 it passed on each open request it had a quote for and forgot them all, at `READY` after a drop of either session. At stop it passes on each open request it has a quote for.
- **Phases.** It acts on no trading phase: a request made while the instrument is not in continuous trading is refused by the market (the market project's: 658 = 2) and counted. The scenario refuses `phases` for it: the agent subscribes to no market data, and the connector asks for an instrument's trading status with its market data (F-003 R-22), so an aware requester would never hear a phase. A run across a break, as #116's will, records how many requests the market refused for it.

### R-17 — `RfqDealerAgent`

Added by T-0087, decided with the user on 2026-11-01. A dealer answering clients' requests from its own book, as a primary dealer does on a dealer-to-client venue. Every logged-on dealer is invited to every request (the market project's venue cannot name dealers yet, soliscode/soliscode-market#311), so a dealer chooses for itself which to answer.

- **Answering.** For an invitation in an instrument it trades, one-way and tradeable, it quotes after a delay drawn from an exponential distribution of mean `response_time` (simulated), unless it passes: at random with `pass_probability`, or because a trade of the request's size would take its position past `inventory_limit`, or because it has no value estimate. A pass is sent as a decline (35=AG, Pass) and ends its part in the request at once. A two-way request, an indicative one, or one in an instrument it does not trade is declined at once. A quantity the market hides is taken as `reference_size`. An invitation repeated under a `QuoteReqID` it already holds is ignored.
- **Pricing.** It quotes the requester's side at its estimate of the value (the same filter as the requester's, R-16) plus, to a buyer, or less, to a seller, a half spread, shifted against its inventory: half spread = `half_spread` × (1 + `size_premium` × max(0, quantity / `reference_size` − 1)) × its spread multiplier; skew = min(`max_skew`, |position| / `skew_lot_size` × `skew_ticks_per_lot`), fractional, lowering both prices when it is long and raising them when short. The price is rounded to the tick in the dealer's favour (up for an offer, down for a bid), and is at least one tick.
- **Revising and withdrawing.** While its quote is live and unanswered it reprices at each new observation of the value: a price `requote_threshold` or more from the one quoted is sent as a revision; a quote that a trade since has made one past its inventory limit is withdrawn. A withdrawal ends its part when the market confirms it (`QuoteStatus` 1) or says the quote is gone (9), or when a fill crossing it arrives. A revision the market refuses (`QuoteStatus` 5) leaves the quote before it as the live one, if there was one, and the dealer revises that request no more: the refusal says the market takes no new quote on it now (the market project's refuses one once quoting has closed, "Quote window has closed"; T-0087's integration run found a dealer that went on revising sent a refused revision at every observation).
- **Learning the outcome.** A fill is a win; the market's `QuoteResponse` Done Away (5) or Cover (4) for a quote it had live is a loss; Expired (3) or Pass (6), or a `QuoteStatus` 6 (Removed from Market) for its live quote, or 5 (Rejected) for its first, ends its part with no outcome. A `QuoteResponse` naming no quote of its (a request it was invited to and had not quoted) changes nothing: the market will refuse its quote when it comes, which ends its part. With `learning_rate` above 0, each win widens its spread multiplier by that share and each loss narrows it by that share, within `spread_multiplier_min` and `spread_multiplier_max`; so a dealer that wins more than it loses quotes wider, and one that wins less quotes tighter. Losing dealers learn only Done Away (the market project's `done-away-notification`; cover and best price wait for soliscode/soliscode-market#314).
- **Counts.** Invited, quoted, passed, declined, revised, withdrawn, won, lost, ended without an outcome, quote refused, forgotten.
- **Reconnect and stop.** After its order-entry session comes back, it asks the market where the requests it was answering stand, keeps the quotes the market says are still live, answers again an invitation that is still open but whose quote is gone, and ends only the rest (R-18). Until T-0131 it withdrew each live quote and forgot every request, at `READY` after a drop of either session. A request the market has not ended after `request_timeout` is forgotten and counted. At stop it withdraws each live quote.
- **No hedging.** It carries what it trades and works it off through its skew; it trades in no order book (decided with the user on 2026-11-01). It acts on no trading phase (refused, as for the requester): the market invites only in continuous trading.
- **What is left out.** It does not know who asks (requests are anonymous, the market project's only model, soliscode/soliscode-market#313), how many others are asked, or the price it lost to.

### R-18 — RFQ after a reconnect: ask, take up what is open, end the rest

Added by T-0131 (2026-11-03), asked for by the user among the RFQ workflows FIX 4.4 has that the simulator did not. A client's or dealer's system that loses its connection resynchronises when it is back: it asks the venue where its requests and quotes stand, rather than abandoning them. FIX 4.4 asks with `QuoteStatusRequest` (35=a) and is answered with `QuoteStatusReport` (35=AI) (F-003 R-24).

- **When.** At `READY` after its order-entry session dropped and logged on again (in shared mode, the one session), as the connector says on the `SessionStateEvent` (F-003 R-25). RFQ messages travel on order entry, so a drop of the market-data session alone loses nothing of RFQ's, and the agent does nothing about RFQ then. A real system resynchronises after its order-entry connection comes back, and not otherwise. How often a session drops is the run's (F-008 R-15).
- **What it asks about.** The *items* it had open at that `READY`. For the requester, each request. For the dealer, each invitation it was answering, with its live quote if it had one. It sends one `QuoteStatusRequest` for each instrument with an item, and nothing if there is none. Asking by instrument is FIX 4.4's own way of asking about everything of the session's in it. The request has no `QuoteReqID` to ask by, and the requester has no `QuoteID` for a request without a quote. What comes later, such as a new invitation, is not an item and is handled as R-16 and R-17 have it.
- **Answers.** A `QuoteStatusReport` that carries the `QuoteStatusReqID` of one of its current asks is an *answer*, taken only by the recovery, never as a report sent unasked. One carrying an id it no longer asks under, from a recovery abandoned, is ignored. A report without one is taken as R-16 and R-17 have it, whatever the recovery is doing. An answer about nothing the agent holds is ignored.
- **Settled as the answers come.** Each item is settled by the first answer that decides it, as it arrives. Until it is settled, the agent sends nothing about it: no choice, acceptance, pass, quote, revision or withdrawal. Once settled, it goes on as R-16 or R-17 has it, and later events about it are taken as usual. FIX 4.4's answer has no count and no last-report flag. So `status_wait` (simulated) after the asks, the recovery ends, and what no answer settled is settled then as *not reported*.
- **The requester.** Each answer is about one of three things:
  - a quote it was shown, if its `QuoteID` is one;
  - a quote it was not shown, if it has a price on the request's side;
  - otherwise, the request its `QuoteReqID` names.
- The requester settles a request as follows:
  - **Taken up**, counted as recovered, at the first answer `ACCEPTED` (0) about the request or about any quote of it. A venue that reports only quotes (FIX 4.4 requires a `QuoteID` on every report; reporting the request itself is the market project's choice) still has the request taken up by its quotes.
    - From take-up, the request's live quotes are exactly those answered 0 so far, each later answer 0 adding one. A quote it held that no answer reports live is never chosen, since the venue reports every live one. A tradeable quote it was not shown is added as shown (an indicative one is ignored, as R-16 ignores it). It is not counted as a quote shown: the answer repeats what the venue shows, not a new quote.
    - A quote answered with any other status is not live.
    - It then chooses as R-16 has it: at once if its choosing time has passed and a quote is live, otherwise at its time.
    - An answer 4, 6 or 7 about a request already taken up is handled as R-16 handles the same report unasked: it ends the request as ended by the market, and is counted as no loss.
  - **Ended**, counted as lost and as ended by the market, at the end of the wait if no answer has taken it up, whether or not one answered 4 (Canceled All), 6 (Removed from Market) or 7 (Expired) about it. Such an answer does not end it at once: an answer that reports a removed quote without its prices, which FIX 4.4 allows, reads as one about the request, and a later 0 must still be able to take the request up. A request lost anyway costs only the wait. The market project's venue ends a requester's requests when its session drops, and says so (6, "Requester disconnected"). So against it, every request open at a drop is lost. A venue that keeps them has them taken up.
  - An acceptance in flight at the drop stays in flight while its request is taken up. Its answer is an execution report, which a venue keeps for a participant that is away (the market project's does, T-0237). If the request is ended, the acceptance is no longer owed at stop. A fill that comes for it is still applied, as R-15 has it.
- **The dealer.** An answer is about its quote if its `QuoteID` is one of its own, and otherwise about the invitation its `QuoteReqID` names. For each invitation, in this order:
  1. **A quote of its own answered 0:** that quote stays live. The quote is counted as recovered, and so is the invitation. Settled at that answer.
  2. **The invitation answered 11 (Pass):** ended, and the invitation counted neither way. A quote it had live is counted as lost, since no answer reported it live. Settled at that answer.
  3. **The invitation answered 4, 6 or 7:** ended, counted as lost, and so is its live quote if it had one: the request is over, and its quotes with it. Settled at that answer.
  4. **The invitation answered 0, and no quote of its answered 0, at the end of the wait:** taken up, counted as recovered. A quote it had live is counted as lost (the market project's venue withdraws a dealer's quotes at its disconnect where `rfq-cancel-on-disconnect` is on, its default, and reports them 6). Its old quotes are marked gone, neither live nor owed at stop. It answers the invitation again as R-17 answers a new one: after its response delay it prices and quotes under a new `QuoteID`, counted as a revision if it had quoted before and as quoted if it had not, or passes by its rules. Answers that come after an invitation is settled are ignored. An invitation that was waiting for its delay at the drop is quoted at its time, or at once if that has passed.
  5. **Anything else by the end of the wait** (nothing reported about the invitation, or only a quote of its answered other than 0): ended, counted as lost. A quote it had live that no answer reported live is withdrawn (35=Z), counted as withdrawn and as a quote lost, and the invitation is forgotten at once, owing nothing at stop. If the withdrawal cannot be sent (the session dropped again), the invitation is kept, so that the next recovery asks about it, so that a quote the venue still holds cannot be hit at a stale price. The venue answers 9 for one it has already withdrawn.

  Cases 4 and 5 wait for the end of the wait, because the venue's answer about the invitation and the one about its quote come as separate reports in no fixed order.
- **An item that ends otherwise before it is settled** (a fill, a `QuoteResponse`, a refusal, or a report unasked that ends it) ends as usual, and is counted as neither recovered nor lost. The exception is the dealer's withdrawal in case 5, which is counted lost.
- **A market that will not say.** For an instrument whose ask is refused (`QuoteStatus` 5 Rejected, a business reject of the 35=a, or the connector's `ConnectorNotReadyException`), the agent does with that instrument's items what it did before T-0131. The requester passes on a quote it holds, counted as passed; the dealer withdraws its live quote, counted as withdrawn. Each ends the item, counted as lost (not as ended by the market, which did not end it). A `QuoteStatus` 9 (Quote Not Found) naming one of its quotes is an answer about that quote. One naming a request it holds settles that request as not reported. One naming neither says nothing of its is open in the instrument, and every unsettled item there is settled as not reported. So a market without `QuoteStatusRequest` gives the behaviour of T-0087.
- **A drop during the wait.** The recovery goes on: answers that come still settle items, and the wait still ends. If order entry drops and comes back, a new recovery replaces it at that `READY`, and asks again about every item open then, settled or not: a second drop may have ended what the first settled. The old recovery's answers that come later are then ignored. A drop of market data alone leaves the recovery running as it was.
- **Stop during the wait.** The stop wins. The recovery is abandoned, and the agent passes and withdraws at stop as R-16 and R-17 have it, for every item, settled or not. The counts stand as they were at the stop.
- **Counts.**
  - Both kinds count their status requests sent and refused.
  - The requester counts requests recovered and lost.
  - The dealer counts invitations recovered, invitations lost, quotes recovered and quotes lost.

  They are the agent's own, read by the report's agreement test (F-010); the report counts recoveries and losses itself, and the run's summary gives the drops (F-008 R-15).
- **Scenario keys.** `status_wait` is one duration per agent, not per instrument. It covers every instrument asked about together, as `quote_wait` and `request_timeout` do, so it takes no column of the instrument table. The drop rate belongs to a connection, which spans the instruments, so it is a population key (F-008 R-15). Both are literal values, refused when invalid, and written back by `--expand`.

**The figure it uses, and where it comes from.** `status_wait` is 5 s of simulated time by default.
- The market answers within milliseconds of wall time. A run at time rate `r` sees that as `r` times as long in simulated time: at the Mini bundle's rate of 5, 100 ms of wall time is half a simulated second.
- A real system waits a few seconds for an answer before acting on what it has. No published figure was found for how long, so 5 s is an estimate, approximate, and the scenario may set it.
- It must be shorter than `request_timeout`; a scenario where it is not is refused.
- At a high time rate the wait can end before the answers come. The dealer's withdrawal of a quote not reported (case 5) keeps that from leaving a live quote it has forgotten.

**Times.** Both kinds wait in simulated time. The market's windows run on its clock, which a market a bundle launches runs at the scenario's rate (F-010), so the two agree; `request_timeout` must be longer than the market's longest window (the market project's caps a window at its configured `quote-window.max-timer-seconds`, 120 s by default), and defaults to 10 minutes.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|--------------|
| AC-01 | A submitted order is tracked with the right id, side, price, and quantities through acknowledgement, partial fill, and full fill. | Unit (`TradingAgentTest`) |
| AC-02 | Cancel and replace are followed to confirmation or reject; a second request is refused while one is in flight. | Unit (`TradingAgentTest`) |
| AC-03 | A repeated fill report is counted once. | Unit (`TradingAgentTest`) |
| AC-04 | Position, realised P&L, and unrealised P&L are right for long, short, reduced, closed, and reversed positions, including uneven partial closes. | Unit (`PositionBookTest`, `TradingAgentTest`) |
| AC-05 | Out-of-order reports are handled as R-06 requires: fill under a pending request's id, fill before a replace confirmation, fill before a replace refusal, "too late" reject before the fill. | Unit (`TradingAgentTest`) |
| AC-06 | After a reconnect every working order is cancelled; a confirmed cancel and a rejected one both close their order; a replayed fill is not double-counted. | Unit (`TradingAgentTest`) |
| AC-07 | Applying fills and market data allocates nothing in steady state, and a closed order's entry is reused. | Unit (`TradingAgentTest`) |
| AC-08 | The market maker quotes around the reference price, follows the market, ignores its own quotes when finding fair value, skews against inventory, restores a partly filled quote, withdraws a side at its limit, and does not cross another quote in continuous trading. When it is alone in the market and holding a position, a trade at its shaded quote moves its fair value by the half spread in the direction of the trade, whether the trade print or the fill report reaches it first, and a trade between others is taken at its price. | Unit (`MarketMakerAgentTest`) |
| AC-09 | The momentum agent does not trade before its long window fills, buys on a rising price, sells on a falling one, does nothing on a flat one, and respects its position limit. | Unit (`MomentumAgentTest`) |
| AC-10 | A market maker, a momentum agent, and a noise agent trade on the embedded market: a two-sided book forms, trades occur, each agent's tracked position equals the fills the market reported to it, and the three positions net to zero. | Integration (`AgentBehavioursSmokeTest`) |
| AC-11 | The existing Topology A smokes pass unchanged with `NoiseAgent` on the new base. | Integration (`TopologyAEmbeddedMarketSmokeTest`) |
| AC-12 | An order whose final report never arrives becomes stranded after two simulated seconds, stays tracked, and is still closed by a late report; a market maker replaces a stranded quote and does not mistake it for another participant's. | Unit (`TradingAgentTest`, `MarketMakerAgentTest`) |
| AC-13 | A market maker trading two instruments at very different price levels quotes each around its own reference price in its own size, follows one market without moving its quotes in the other, and skews and limits each on its own position. A momentum agent keeps each instrument's own windows and order size. | Unit (`MultiInstrumentAgentsTest`) |
| AC-14 | Constructing a market maker, momentum agent, or value agent with an instrument's settings missing, or with settings for an instrument it does not trade, fails with a message naming the instrument. | Unit (`MultiInstrumentAgentsTest`) |
| AC-15 | On the embedded market, with two instruments opened at different prices, one market maker quotes both, each at its own level. | Integration (`TwoInstrumentSmokeTest`) |
| AC-16 | An agent that is not aware of phases trades in any phase; an aware one holds the last phase, ignores news, unknown statuses and other instruments' statuses. An aware taker takes liquidity in continuous trading, sends nothing halted or closed, in a call sends a limit or market order At the Opening, or At the Close once the instrument has traded or the market says it is the closing call, at about the share of arrivals it is given and one at a time, and nothing in a call after a halt or that the market says is intraday; in extended hours it acts at its given share, and extended hours do not make the next call a closing one. An aware maker withdraws its quotes in a halt and quotes again when trading resumes, sends nothing while closed, and in a call holds to the last trade rather than the other quotes; an aware noise trader sends only in continuous trading. A probability or share outside 0 to 1, or an order type other than limit or market, is refused. | Unit (`PhaseAwareAgentsTest`) |
| AC-16a | An aware maker quotes nothing until told the phase, then quotes at once; told nothing, it quotes once two simulated seconds have passed; an aware taker sends nothing until told the phase, or until the two seconds pass. In a call an aware maker does not move its quotes away from an order for the cross priced at them, and one with inventory holds its quotes when one sits at the last trade. An instrument taken to trade because the two seconds passed is counted once for the agent (`phasesAssumed`), and the run's summary gives the counts. | Unit (`PhaseAwareAgentsTest`, `RunSummaryTest`) |
| AC-17 | On the embedded market, starting in an instrument's opening call, a phase-aware market maker and value trader built from a scenario: the maker quotes, the value trader's own order for the cross rests unfilled in the call, it trades in the opening cross, and both agents' positions equal what the market reported and net to zero. | Integration (`TradingPhasesSmokeTest`) |
| AC-18 | An RFQ fill moves the position and P&L at its price, by the rise in `CumQty` under its id, is counted as an RFQ fill and not as untracked, and reaches `onRfqFill` with its id; a repeat changes nothing and is counted; a quote filled in two parts counts both, and so does a requester or dealer whose request ended at the first; a fill under one of the agent's RFQ ids without `OrdType` `D` is an RFQ fill too; a refused acceptance changes nothing; an RFQ fill in an instrument not traded is counted untracked. The RFQ send helpers return null or false and count a refusal. | Unit (`TradingAgentRfqTest`) |
| AC-19 | A requester asks at its arrivals for its size, one request per instrument at a time, on either side and the reducing one at its limit; after its wait chooses the best tradeable live quote for its side, ignoring one without a price on its side, accepting one within its cost of its estimate and passing on it otherwise; drops quotes reported removed or expired; with no quote by its wait, chooses a gathering time after the first, among all that came; with none, sends nothing; chooses again after a refused acceptance; ends a request on a fill, on the market's end of it (a status not about one of its quotes saying 4, 6 or 7), a refusal or a business reject; forgets one past its timeout; at a reconnect of order entry acts as AC-24 has it; passes at stop; counts each outcome; owes an answer for an acceptance until it comes. | Unit (`RfqRequesterAgentTest`) |
| AC-20 | A dealer quotes the requester's side after its delay at the estimate plus or less its half spread, wider for a larger size, skewed against its inventory, rounded in its favour, at least one tick; passes at its probability and when the size would take it past its limit, ending its part; declines a two-way, indicative or unknown-instrument request; ignores a repeated invitation; revises a live quote when the value moves its price by the threshold, keeping the earlier quote when a revision is refused; withdraws one a trade has made too large, ending its part at the confirmation, a not-found or a crossing fill; widens its spread after a win and narrows it after a done away for a quote it had live, within its bounds, and not after an expiry, a pass, or a done away for a request it had not quoted; at a reconnect of order entry acts as AC-24 has it; forgets past its timeout; withdraws its live quotes at stop and owes an answer for each; counts each outcome. | Unit (`RfqDealerAgentTest`) |
| AC-21 | A scenario's `RfqRequesterAgent` and `RfqDealerAgent` populations, with their parameters in ticks or in bps of the price, literal, per instrument or from a table's columns, and a `private_signal`, are validated, built with each instrument's settings and the fundamental's process, subscribed to their observations, and written back by `--expand`; a missing `private_signal`, a `phases` or `market_data` block, a probability or rate outside 0 to 1, bounds out of order, a `request_timeout` not longer than `quote_wait`, and a `status_wait` not shorter than `request_timeout`, are refused; `status_wait` is written back by `--expand`, its default `5s` included. | Unit (`RfqScenarioTest`, `ScenarioAgentsTest`, `ScenarioFundamentalsTest`) |
| AC-22 | On the embedded market with RFQ on, the market's RFQ Phase 1 scenario (soliscode/soliscode-market#305), one requester and four dealers on one security, built from a scenario: requests are sent, quoted by several dealers, traded with the best and passed; each agent's position equals the fills the market reported to it, and the five net to zero; no RFQ fill is counted untracked or twice; no inbound message fails to decode; no message of any agent's is refused. Against release 0.1.27, the first to take FIX 4.4's acceptance and pass (soliscode/soliscode-market#351): a run of 30 s had 13 requests, all quoted, 73 quotes shown, 8 traded and 5 passed, 52 invitations, 8 wins and 22 losses. | Integration (`RfqAgentsSmokeTest`) |
| AC-23 | A run waits, before it logs a stopped agent out, for the answer to each RFQ message the agent is owed one for, beside its orders' final reports; an execution report, a status that ends a quote (not an acknowledgement), a dealer's outcome or a business reject naming it is its answer. | Unit (`ScenarioRunnerDueTest`, `FinalReportsTest`) |
| AC-24 | After a reconnect of order entry, and not after one of market data alone, the requester and the dealer each ask once for each instrument with an item open, and nothing when none is. Each item is settled by the first answer that decides it and is then handled as usual; nothing about an item is sent before it is settled; answers to an abandoned recovery and reports without a `QuoteStatusReqID` are not taken as answers. The requester takes a request up at an answer 0 about it or about any of its quotes (a venue that reports only quotes included), with only the quotes answered 0 live, adds a priced quote it was not shown without counting it shown, chooses at once if its time has passed, and takes a later 4, 6 or 7 about it as an unasked one; it ends as lost and ended by the market one not taken up by the end of the wait, an earlier 4, 6 or 7 about it notwithstanding, and no longer owes its acceptance. An item ended otherwise before it is settled is counted neither way. The dealer, in its order: keeps a quote of its answered 0 (quote and invitation recovered); ends one answered 11; ends as lost one answered 4, 6 or 7, with its quote; at the end of the wait takes up an invitation answered 0 with no live quote reported, counting its old quote lost and answering again after its delay as a revision; and ends as lost, withdrawing its live quote, anything else. A refused ask (5, a business reject, the connector's refusal) gives the T-0087 behaviour in that instrument and a 9 settles its items as not reported; during the wait, a drop of order entry replaces the recovery at its reconnect, which asks again and ignores the old one's answers, and a drop of market data alone leaves it running; a stop during it passes and withdraws everything; each count is kept. | Unit (`RfqRequesterAgentTest`, `RfqDealerAgentTest`) |
| AC-25 | On the embedded market (release 0.1.28), with a quote window longer than the reconnect's back-off plus `status_wait`, and two dealers invited: one dealer's sessions dropped while it holds a live quote, and while the other is still in the request. At its reconnect it asks, is told its quote was withdrawn and the invitation is still open, and quotes again; the requester is shown the new quote and can trade it. A requester's sessions dropped with a request open: it is told the request ended ("Requester disconnected") and counts it lost. A drop of a market-data session alone (`TopologyAFixture.dropMarketDataSessionFromMarket`) sends no status request. The report's recovered and lost counts equal the agents'. No inbound message fails to decode. | Integration (`RfqReconnectSmokeTest`) |

## Configuration

Each kind takes its parameters as a record, one per instrument (R-02a). [F-007](../007-scenario-configuration/requirements.md) builds these records from a scenario file; the names below are the Java ones. `MarketMakerAgent.Parameters.withReferencePriceTicks` copies one instrument's settings to another at a different price.

| Kind | Parameter | Meaning |
|------|-----------|---------|
| `MarketMakerAgent` | `referencePriceTicks` | Fair value to assume for this instrument before the market offers a price. |
| | `halfSpreadTicks` | Distance from fair value to each quote. |
| | `quoteSize` | Size shown on each side. |
| | `skewLotSize`, `skewTicksPerLot`, `maxSkewTicks` | Inventory skew: ticks per lot of position, and its cap. |
| | `maxPosition` | Position beyond which the side that adds to it is withdrawn. |
| | `requoteIntervalNanos` | Simulated time between periodic requotes; the agent uses the shortest across its instruments. |
| | `marketDataDepth` | Book depth to subscribe to; the agent uses the greatest across its instruments. |
| `MomentumAgent` | `shortWindow`, `longWindow` | Samples in each moving average. |
| | `orderSize`, `maxPosition` | Size of each order and the largest position to build. |
| | `marketDataDepth` | Book depth to subscribe to. |
| | arrival rate | Mean wakeups per simulated second. |
| `RfqRequesterAgent` | `RfqRequesterAgent.Parameters` per instrument: `value` (the filter's process and noise), `orderSize`, `maxPosition`, `maxCostTicks` | R-16. Its size, limit and cost per instrument. |
| | `requestRateHz`, `quoteWaitNanos`, `quoteGatherNanos`, `requestTimeoutNanos`, `statusWaitNanos` | One arrival process, waits and timeout for the agent; how long it listens after asking where its requests stand (R-18). |
| `RfqDealerAgent` | `RfqDealerAgent.Parameters` per instrument: `value`, `halfSpreadTicks` (fractional), `referenceSize`, `inventoryLimit`, `skewLotSize`, `skewTicksPerLot`, `maxSkewTicks`, `requoteThresholdTicks` | R-17. |
| | `sizePremium`, `passProbability`, `responseTimeNanos`, `learningRate`, `spreadMultiplierMin`, `spreadMultiplierMax`, `requestTimeoutNanos`, `statusWaitNanos` | One for the agent. |
| Any kind | `PhaseBehaviour` (`aware`, `callOrderProbability`, `callOrderType`, `extendedHoursActivity`) | How it acts on the trading phases (R-14); `PhaseBehaviour.UNAWARE` unless set with `setPhaseBehaviour` before it starts. |

## Edge Cases

- **Connector not ready** — an order, cancel, or replace the connector refuses is not tracked; the attempt returns failure and is counted. The market maker and momentum agent do not attempt to trade while the connector is not `READY`.
- **Fill for an order the agent is not tracking** — applied to the position using the report's own fill quantity, and counted as an untracked fill. Not expected in normal running.
- **Late report for a finished order** — a replace confirmation that arrives after the replaced order has filled refers to an order no longer tracked. It is counted as an untracked report and changes nothing.
- **No price to act on** — a momentum agent with no quote and no trade to sample skips the sample; one with a signal but no opposite quote sends nothing. A market maker with nothing to go on quotes around its reference price.
- **One side of the book is only the maker's own quote** — fair value falls back to the last trade, read without the maker's own skew if the trade was at its quote (R-11), then the reference price.
- **Agent stopped** — `TradingAgent.onStop` cancels the agent's working orders. From the moment the kernel begins stopping an agent it refuses to send a new order or a replace, and counts each refusal, so that a fill delivered while it stops cannot make its strategy trade (F-002 R-05). The same handler runs when the kernel fails the agent (F-002 R-08).
- **A wakeup that throws** — every built-in kind schedules its next wakeup whether or not the current one throws. Otherwise one error would leave the agent with no timer: silent for the rest of the run, and never failed by the kernel, which needs a second error to act.

## Out of Scope (this slice)

- **Recovering fills lost during a disconnect** — would need an order-status or position query the connector does not have. After a reconnect the agent knows which orders exist, not what filled while it was away.
- **`ValueAgent`** — delivered with the fundamental-value process in [F-006](../006-fundamental-value/requirements.md).
- **`InformedAgent`** — needs advance delivery of market events (ADR-007).
- **`NewsTraderAgent`** — needs the market events of ADR-007.
- **`ExecutionAlgoAgent`, `TwapAgent`, `VwapAgent`, `PovAgent`, `IcebergAgent`** — the execution-algo family is its own slice.
- **`ZeroIntelligenceAgent`, `MeanReversionAgent`** — further liquidity takers; a later slice.
- **Scenario configuration** — delivered in [F-007](../007-scenario-configuration/requirements.md), which builds these kinds from a file. The kinds themselves still take an explicit instrument list; the `MATCH` selector is not implemented.
- **Per-kind metrics** — ADR-010.
- **Self-match-prevention accounts** — agents send no `Account`; each agent in the smoke is in its own firm. A liquidity provider keeps its own two quotes from trading with each other by never crossing them ([F-008 R-09](../008-running-a-scenario/requirements.md)).

## Dependencies

| Feature | Relationship |
|---------|--------------|
| [F-002 — Agent kernel](../002-agent-kernel/requirements.md) | Agents are `Agent` subclasses run by the kernel; wakeups come from its scheduler. |
| [F-003 — MarketConnector](../003-market-connector/requirements.md) | All order entry and market data go through `MarketConnector`; the events tracked here are the ones it delivers. |
| [F-004 — Topology A smoke](../004-topology-a-smoke/requirements.md) | The integration smoke runs on the Topology A fixture. |

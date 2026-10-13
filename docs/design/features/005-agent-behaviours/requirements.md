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
- A quote never crosses another participant's quote.
- The side that would take the position past a configured limit is withdrawn.
- It requotes on every market-data update, on every fill, and on a periodic wakeup, and sends a message only when a target has changed.

### R-12 — `MomentumAgent`

On each arrival, samples the market price of each instrument into a short and a long simple moving average. Once the long window is full it buys when the short average is above the long, sells when below, and does nothing when equal. Each trade is one order of a fixed size against the best opposite quote, within a position limit in each direction.

### R-13 — `NoiseAgent` joins the hierarchy unchanged in behaviour

`NoiseAgent` extends `LiquidityTakerAgent`. Its existing constructors, counters, and behaviour are unchanged. A second form sends market orders instead of limit orders at a fixed price.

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
| AC-08 | The market maker quotes around the reference price, follows the market, ignores its own quotes when finding fair value, skews against inventory, restores a partly filled quote, withdraws a side at its limit, and does not cross another quote. When it is alone in the market and holding a position, a trade at its shaded quote moves its fair value by the half spread in the direction of the trade, whether the trade print or the fill report reaches it first, and a trade between others is taken at its price. | Unit (`MarketMakerAgentTest`) |
| AC-09 | The momentum agent does not trade before its long window fills, buys on a rising price, sells on a falling one, does nothing on a flat one, and respects its position limit. | Unit (`MomentumAgentTest`) |
| AC-10 | A market maker, a momentum agent, and a noise agent trade on the embedded market: a two-sided book forms, trades occur, each agent's tracked position equals the fills the market reported to it, and the three positions net to zero. | Integration (`AgentBehavioursSmokeTest`) |
| AC-11 | The existing Topology A smokes pass unchanged with `NoiseAgent` on the new base. | Integration (`TopologyAEmbeddedMarketSmokeTest`) |
| AC-12 | An order whose final report never arrives becomes stranded after two simulated seconds, stays tracked, and is still closed by a late report; a market maker replaces a stranded quote and does not mistake it for another participant's. | Unit (`TradingAgentTest`, `MarketMakerAgentTest`) |
| AC-13 | A market maker trading two instruments at very different price levels quotes each around its own reference price in its own size, follows one market without moving its quotes in the other, and skews and limits each on its own position. A momentum agent keeps each instrument's own windows and order size. | Unit (`MultiInstrumentAgentsTest`) |
| AC-14 | Constructing a market maker, momentum agent, or value agent with an instrument's settings missing, or with settings for an instrument it does not trade, fails with a message naming the instrument. | Unit (`MultiInstrumentAgentsTest`) |
| AC-15 | On the embedded market, with two instruments opened at different prices, one market maker quotes both, each at its own level. | Integration (`TwoInstrumentSmokeTest`) |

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

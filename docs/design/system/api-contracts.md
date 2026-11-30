# Market Simulator — API Contracts

> The contracts at the simulator's boundaries: the FIX 4.4 messages it exchanges with the market, the Java API an agent is written against, the two configuration files, and the command line.

This document states what the code does today. Things an ADR designs that are not built are collected in [section 8](#8-designed-not-built). The concepts behind these contracts are in [domain-model.md](domain-model.md), and the modules and threads that implement them in [architecture.md](architecture.md).

| Boundary | Other side | Contract | Section |
|----------|------------|----------|---------|
| Wire | The market under test | FIX 4.4 over TCP; FIX 5.0 SP2 market data over FIXT.1.1 for a population whose deployment says so; FIXP 1.1 order entry with SBE application messages likewise (Built, T-0138) | [2](#2-fix-44-wire-contract), [2.13](#213-fix-50-sp2-market-data-over-fixt11), [2.14](#214-fixp-11-order-entry-with-sbe-application-messages) |
| Code | An agent kind | Java, package `com.soliscode.simulator.agent.api` | [3](#3-agent-facing-java-api) |
| Files | A scenario author, an operator | `scenario.yaml`, `deployment.yaml` | [4](#4-scenarioyaml), [5](#5-deploymentyaml) |
| Shell | An operator | `validate` and `run` commands | [6](#6-command-line) |

---

## 1. Conventions

| Convention | Rule |
|------------|------|
| Prices | Whole numbers of ticks in the Java API; decimals in the instrument's price unit on the wire, as venues take them (T-0086, F-003 R-21). The connector converts at its edge from each instrument's `tick_size`: an order with `limitPriceTicks = 10050` at a tick of 0.01 is sent with `Price=100.50`, and 25476 ticks at 0.00390625 with `Price=99.515625`, exactly. A price read back is divided by the tick; one off it is taken at the nearest tick, counted, and logged. The configuration files use price units, converted on loading by each instrument's `tick_size`. |
| Quantities | Whole numbers of shares. |
| Time | Simulated time in nanoseconds in the Java API. Durations in files are text (see [4.5](#45-durations)). |
| Identifiers | The connector generates every `ClOrdID` and `MDReqID`. Agents never supply them. |
| Direction | In the field tables, **Out** is simulator to market and **In** is market to simulator. |

## 2. FIX 4.4 wire contract

The simulator is a FIX **initiator**. The market is the acceptor. Messages are encoded and decoded by codecs generated from the FIX 4.4 dictionary at [`simulator-connector/src/main/resources/fix/FIX44.xml`](../../../simulator-connector/src/main/resources/fix/FIX44.xml). The tag numbers below are from that dictionary.

Sources: [ADR-003](decisions/003-market-connectivity.md), [F-003](../features/003-market-connector/requirements.md).

Every session speaks FIX 4.4 unless the deployment gives its population another protocol ([5.1](#51-keys), `protocols`); the one other today is FIX 5.0 SP2 market data over FIXT.1.1, in [2.13](#213-fix-50-sp2-market-data-over-fixt11) (Built, T-0136). FIXP 1.1 order entry with SBE application messages, in [2.14](#214-fixp-11-order-entry-with-sbe-application-messages), is built (T-0138).

### 2.1 Sessions

| Property | Value |
|----------|-------|
| Transport | Plain TCP. No TLS. |
| `BeginString` (8) | `FIX.4.4` |
| `TargetCompID` (56) | The market's CompID. From the deployment's `comp_id` or `--market-comp-id`, default `MARKET`. |
| `SenderCompID` (49), split mode | `<agent id>.OE` on the order-entry session, `<agent id>.MD` on the market-data session |
| `SenderCompID` (49), shared mode | `<agent id>` on the one session |
| Order-entry session carries | Out: 35=D, F, G, and e by default (`sessions.status_requests`, [5.1](#51-keys)). In: 35=8, 9, f. A population whose order entry is `fixp-1.1` has no FIX order-entry session: [2.14](#214-fixp-11-order-entry-with-sbe-application-messages) (Designed). |
| Market-data session carries | Out: 35=V, and e when the deployment says `market_data`. In: 35=W, X, Y, f, j. |
| Logon timeout | 10 s per session |

The agent id is the session name the deployment assigns (see [5.2](#52-session-names)). The market must be configured to accept those CompIDs.

Session-level messages (Logon, Logout, Heartbeat, TestRequest, ResendRequest, SequenceReset, Reject) and the standard header and trailer are written and read by the Artio FIX library. The simulator's code sets the address, the `SenderCompID`, and the `TargetCompID` of a session, and the heartbeat interval it proposes: `HeartBtInt` (108) in the Logon is 30 unless the deployment file's `sessions.heartbeat_interval` says otherwise ([5.1](#51-keys)). It also sets the sequence numbers ([F-003](../features/003-market-connector/requirements.md) R-20, T-0082): a session's first Logon in a run has `MsgSeqNum` 1 and `ResetSeqNumFlag` (141) `Y`; a reconnect of the session that carries order entry continues the numbers, without the flag, and the market's resend of what it sent meanwhile (`PossDupFlag` (43) `Y`) reaches the agent once; a market-data session starts afresh at each logon. Every other session setting is the library's default. The simulator does not persist FIX messages.

A session ends with a Logout (35=5). When a connector is disconnected, at the end of a run or on a stop, each of its sessions sends a Logout and closes when the market's Logout arrives in answer. If none arrives within 5 seconds the connection is closed without it. Before T-0045 the connection was simply closed and no Logout was sent.

In split mode the two sessions are logged on one after the other, order entry first.

### 2.2 NewOrderSingle (35=D), Out

Sent on the order-entry session by `MarketConnector.submit`.

| Tag | Field | Sent | Value | Notes |
|-----|-------|------|-------|-------|
| 11 | `ClOrdID` | Always | 18 digits | Never repeated for the session name, and each greater than the last, across reconnects, connectors, and runs (F-003 R-19). Orders, cancels, replaces, and the checks of order entry share the counter. |
| 55 | `Symbol` | Always | The order's instrument id | |
| 54 | `Side` | Always | `1` buy, `2` sell | The enumeration also carries `3` to `9`, written unchanged if an agent uses them. Built-in agents send only `1` and `2`. |
| 40 | `OrdType` | Always | `1` market, `2` limit | `3` stop and `4` stop limit are written unchanged if used, but no stop price is sent. |
| 59 | `TimeInForce` | Always | `0` day, `3` immediate or cancel; `2` at the opening and `7` at the close from agents aware of the trading phases, in a call (T-0088) | `1`, `4`, `5`, `6` are written unchanged if used. No expiry date is sent. |
| 38 | `OrderQty` | Always | Whole number, greater than 0 | |
| 44 | `Price` | Unless `OrdType=1` | The limit price: its ticks times the instrument's tick, as an exact decimal | Omitted for a market order. |
| 60 | `TransactTime` | Always | UTC, `yyyyMMdd-HH:mm:ss.SSS` | The JVM's wall clock at encode time, not simulated time, plus the market's clock offset: zero, unless the simulator started the market with its clock moved (5.4, T-0080). |
| 1 | `Account` | Only if the order has one | Text | Built-in agents send none. |

No other body field is sent.

### 2.3 OrderCancelRequest (35=F), Out

Sent on the order-entry session by `MarketConnector.cancel`.

| Tag | Field | Sent | Value | Notes |
|-----|-------|------|-------|-------|
| 11 | `ClOrdID` | Always | 18 digits | A fresh id for the request itself. |
| 41 | `OrigClOrdID` | Always | The order's current `ClOrdID` | |
| 55 | `Symbol` | Always | Instrument id | |
| 54 | `Side` | Always | As on the order | |
| 38 | `OrderQty` | Always | Whole number, greater than 0 | `TradingAgent` sends the order's total quantity. |
| 60 | `TransactTime` | Always | UTC wall clock, plus the market's clock offset | As in NewOrderSingle |

### 2.4 OrderCancelReplaceRequest (35=G), Out

Sent on the order-entry session by `MarketConnector.replace`. The request restates the order.

| Tag | Field | Sent | Value | Notes |
|-----|-------|------|-------|-------|
| 11 | `ClOrdID` | Always | 18 digits | Identifies the order once the market accepts the replace. |
| 41 | `OrigClOrdID` | Always | The order's current `ClOrdID` | |
| 55 | `Symbol` | Always | Instrument id | Must match the original order. |
| 54 | `Side` | Always | As on the order | Must match the original order. |
| 40 | `OrdType` | Always | `1` or `2` | `TradingAgent` always sends `2`. |
| 38 | `OrderQty` | Always | The new **total** order quantity | Not the remaining quantity. |
| 44 | `Price` | Unless `OrdType=1` | The new limit price, as for a new order | |
| 60 | `TransactTime` | Always | UTC wall clock, plus the market's clock offset | As in NewOrderSingle |

`TimeInForce` (59) and `Account` (1) are not sent on a replace.

### 2.5 MarketDataRequest (35=V), Out

Sent on the market-data session by `MarketConnector.subscribe`, and again by the connector when it re-sends or restores a subscription.

| Tag | Field | Sent | Value | Notes |
|-----|-------|------|-------|-------|
| 262 | `MDReqID` | Always | `<agent id>-MD-<n>` | `n` counts from 1 for each connector. Every request, including a re-send, has a new id. |
| 263 | `SubscriptionRequestType` | Always | `1` (snapshot plus updates) | The only value the connector sends. |
| 264 | `MarketDepth` | Always | The subscription's depth | Written unchanged. From a scenario this is 1 to 10, default 5 (see the note below). |
| 265 | `MDUpdateType` | Always | `0` full refresh, `1` incremental | Built-in agents ask for `0`. |
| 267 | `NoMDEntryTypes` | Always | `2`, or `3` with trades | |
| 269 | `MDEntryType` | Per entry | `0` bid, `1` offer, then `2` trade if trades were asked for | Built-in agents ask for trades. |
| 146 | `NoRelatedSym` | Always | Number of symbols in this request | |
| 55 | `Symbol` | Per symbol | Instrument id | |

**One subscription, one or several requests.** An agent's subscription may name several instruments. The deployment's request mode decides how it goes on the wire:

| Mode | Requests | For a market that |
|------|----------|-------------------|
| `per-instrument` (default) | One 35=V per instrument, each with `NoRelatedSym=1` and its own `MDReqID` | serves one symbol per request |
| `combined` | One 35=V naming every instrument under one `MDReqID` | serves every symbol a request names |

**Confirmation and re-send.** The connector treats a subscription as in effect only when market data has arrived for each of its instruments. The connector waits 2 s (wall clock) after the first request, 4 s after the second and 8 s after the third. A wait in which some of the subscription's instruments were confirmed begins again, as long, with nothing sent; a wait with none confirmed sends a new request for the silent instruments only, up to 3 requests in all. After the third request's wait passes with none confirmed, 16 s after the first request whatever the progress, or at once on a 35=Y, it gives up on the silent instruments and tells the agent ([F-003](../features/003-market-connector/requirements.md) R-14).

**Depth 0.** `MarketDataSubscriptionRequest` documents depth 0 as best bid and offer only. FIX 4.4 defines `MarketDepth=0` as full book and `1` as top of book. The connector writes the number it is given. The scenario loader turns a configured depth of 0 into 1, so a run never sends 0.

### 2.6 ExecutionReport (35=8), In

Read on the order-entry session and delivered as an `ExecutionReportEvent`.

| Tag | Field | Read | Maps to | Notes |
|-----|-------|------|---------|-------|
| 11 | `ClOrdID` | Always | `clOrdId` | For a cancel or replace confirmation, the id of the request. |
| 41 | `OrigClOrdID` | If present | `origClOrdId` | Absent maps to null. |
| 55 | `Symbol` | Always | `instrument` | |
| 54 | `Side` | Always | `side` | `1` to `9`. Any other value fails the decode. |
| 150 | `ExecType` | Always | `execType` | See the values below. Any other value fails the decode. |
| 151 | `LeavesQty` | Always | `leavesQty` | |
| 14 | `CumQty` | Always | `cumQty` | |
| 32 | `LastQty` | If present | `lastQty` | Absent maps to 0. |
| 31 | `LastPx` | If present | `lastPriceTicks` | Absent maps to 0. A decimal price, divided by the instrument's tick. |
| 58 | `Text` | If present | `text` | Absent maps to null. |
| 40 | `OrdType` | If present | `previouslyQuoted` | `D` (Previously Quoted) marks an RFQ trade or a refused acceptance (T-0087, 2.10b); any other value, or none, leaves it false. |

Fields the dictionary marks as required that the simulator does not read: `OrderID` (37), `ExecID` (17), `OrdStatus` (39), `AvgPx` (6). Every other field is ignored.

`ExecType` values accepted, and what `TradingAgent` does with each:

| Value | Name | Effect on a tracked order |
|-------|------|---------------------------|
| `0` | `NEW` | Working quantity confirmed |
| `A` | `PENDING_NEW` | Working quantity confirmed |
| `F` | `TRADE` | Fill |
| `1`, `2` | `PARTIAL_FILL`, `FILL` | Fill |
| `5` | `REPLACED` | Continues under the new `ClOrdID` |
| `4` | `CANCELED` | Closed |
| `8` | `REJECTED` | Closed |
| `C` | `EXPIRED` | Closed |
| `3` | `DONE_FOR_DAY` | Closed |
| `6`, `7`, `9`, `B`, `D`, `E`, `G`, `H`, `I` | `PENDING_CANCEL`, `STOPPED`, `SUSPENDED`, `CALCULATED`, `RESTATED`, `PENDING_REPLACE`, `TRADE_CORRECT`, `TRADE_CANCEL`, `ORDER_STATUS` | Delivered to the agent, no effect on tracking |

A fill's size is taken from the increase in `CumQty`, not from `LastQty`, so `CumQty` and `LeavesQty` must be correct on every fill report. `LastPx` is the price the fill is booked at.

The quantities must be whole numbers, and may be written with a fractional part of zeros: `100`, `100.0`, and `100.00` are all read as 100. `LastPx` is a decimal price, divided by the instrument's tick: one off the tick is taken at the nearest tick, counted, and logged (F-003 R-21). A report in which `LeavesQty`, `CumQty`, or `LastQty` has a non-zero fractional part, in which one of them or `LastPx` is not a number, in which `LastPx` is not zero for an instrument the connector has no tick for, or (for the two required ones, `LeavesQty` and `CumQty`) is missing is not delivered: it is counted as an inbound decode failure and logged at ERROR with the raw message, as the market-data path does with a fractional size (F-003 R-16). The agent then never hears of that report, so its view of the order may be wrong until a later report corrects it.

### 2.7 OrderCancelReject (35=9), In

Read on the order-entry session and delivered as an `OrderCancelRejectEvent`.

| Tag | Field | Read | Maps to | Notes |
|-----|-------|------|---------|-------|
| 11 | `ClOrdID` | Always | `clOrdId` | The id of the rejected cancel or replace. |
| 41 | `OrigClOrdID` | If not empty | `origClOrdId` | The order the request targeted. |
| 434 | `CxlRejResponseTo` | Always | `responseTo` | `1` cancel, `2` replace. Any other value fails the decode. |
| 102 | `CxlRejReason` | If present | `rejectReason` | Absent maps to -1 (`NO_REASON`). |
| 58 | `Text` | If present | `text` | |

`OrderID` (37) and `OrdStatus` (39) are required by the dictionary and not read.

`TradingAgent` acts on two `CxlRejReason` values:

| Value | Meaning | Effect |
|-------|---------|--------|
| `0` | Too late to cancel | The order is kept, untouchable, until the report that finished it arrives. After a reconnect, the order is dropped instead. |
| `1` | Unknown order | The order is dropped. |
| other | | The request is cleared and the order continues unchanged. |

### 2.8 MarketDataSnapshotFullRefresh (35=W), In

Read on the market-data session. **Replaces** the connector's book for the instrument and yields one `MarketDataEvent`.

| Tag | Field | Read | Notes |
|-----|-------|------|-------|
| 55 | `Symbol` | Required | One instrument per message, named at message level. |
| 268 | `NoMDEntries` | Required | The connector reads exactly this many entries. `0` gives an empty book. |
| 269 | `MDEntryType` | Required per entry | `0` bid, `1` offer, `2` trade. Other types are skipped. |
| 270 | `MDEntryPx` | Required for bid, offer, trade | A decimal price, divided by the instrument's tick. |
| 271 | `MDEntrySize` | Required for bid, offer, trade | Whole number, not negative. A bid or offer of size 0 is not kept as a level, nor one priced below one tick on a grid of positive prices, the scenario's (T-0088, F-003 R-11). |

A trade entry sets the instrument's last trade price and quantity. Every other field is ignored.

### 2.9 MarketDataIncrementalRefresh (35=X), In

Read on the market-data session. **Applied as a delta** to the connector's book for the instrument and yields one `MarketDataEvent` carrying the whole book after the update.

| Tag | Field | Read | Notes |
|-----|-------|------|-------|
| 268 | `NoMDEntries` | Required | |
| 279 | `MDUpdateAction` | Required per bid or offer entry | `0` new, `1` change, `2` delete. Not checked on a trade entry. |
| 269 | `MDEntryType` | Required per entry | `0` bid, `1` offer, `2` trade. Other types are skipped. |
| 55 | `Symbol` | Required in at least one entry | Read inside each entry. Every entry that names a symbol must name the same one: one instrument per message. |
| 270 | `MDEntryPx` | Required | A decimal price, divided by the instrument's tick. The key of the level. |
| 271 | `MDEntrySize` | Required except on a delete | Whole number, not negative. |

| Action | Effect on the level at `MDEntryPx` |
|--------|------------------------------------|
| `0` new, `1` change | Set to `MDEntrySize`, inserting the level if it is not held. Size 0 removes it. The two actions are treated alike. A level below one tick on a grid of positive prices is not held. |
| `2` delete | Removed. Deleting a level that is not held does nothing. |

A delta received before any snapshot is applied to an empty book.

**Malformed market data.** A 35=W or 35=X is rejected whole, leaving the book as it was, if: the symbol or `NoMDEntries` is missing, it declares more entries than it carries, it names two instruments, an entry has no type, a needed price or size is missing, a size is negative, a price or size has a non-zero fractional part, or a bid or offer delta has a missing or unknown action. The message is logged and counted, and no event is delivered. The book may then lag the market until the next 35=W.

**Books and sessions.** The connector keeps its books per session. After the market-data session is re-established the books start empty and the restored subscriptions repopulate them.

### 2.10 MarketDataRequestReject (35=Y), In

Read on the market-data session.

| Tag | Field | Read | Notes |
|-----|-------|------|-------|
| 262 | `MDReqID` | Always | Matched against the requests of the latest send of each pending subscription. |
| 281 | `MDReqRejReason` | If present | Logged only. |
| 58 | `Text` | If present | Passed to the agent. |

A reject of any one request fails the whole subscription it belongs to: the agent receives a `MarketDataSubscriptionFailedEvent` with reason `REJECTED`, and the connector forgets the subscription. A reject naming a request the connector is not waiting on is ignored.

### 2.10a SecurityStatus (35=f), In

**Built** (T-0088, [F-003](../features/003-market-connector/requirements.md) R-22). Read on either session. The simulator asks for it: one `SecurityStatusRequest` (35=e) for each instrument it subscribes to, with `SecurityStatusReqID` (324) `<agent>-ST-<n>`, `Symbol` (55) and `SubscriptionRequestType` (263) `1`, where the instrument stands and every change after. It goes on the session the deployment's `sessions.status_requests` names ([5.1](#51-keys)): order entry by default, market data, or none, when nothing is asked. When that session logs on again after a drop, each instrument is subscribed to again, with `1`; when only the other session does, the subscription is still in place and each is asked for with `0`, a snapshot. Both are sent once the connector is `READY` again. With `sessions.status_request_type: snapshot`, every request is `0`, for a venue that refuses `1`; changes are then only what it sends unasked. No `2` (unsubscribe) is sent: a market's subscriptions end with the session they were made on.

| Tag | Field | Read | Notes |
|-----|-------|------|-------|
| 55 | `Symbol` | Always | Required: a status without one is malformed, dropped and counted. |
| 326 | `SecurityTradingStatus` | If present | 0 when absent. Read by FIX 4.4's meaning into a phase: trading 3, 17, 23; a call 1, 14, 21, 22; halted 2; closed 4, 18, 19; news 5 to 10, 12, 13, 15, 16; anything else unknown. |
| 625 | `TradingSessionSubID` | If present | Values as later FIX versions enumerate them: `1` pre-trading and `5` post-trading make continuous trading extended hours; `2` opening, `4` closing and `6` intraday auction say which call it is. |

A resent status (`PossDupFlag=Y`) the session missed is taken, as any resent application message is; one it took in is dropped. The latest status of every instrument that says a phase is kept, and told the agent when it subscribes to the instrument. The agent is told, as a `TradingStatusEvent`, only of instruments it subscribes to (a failed subscription's included), and only when 326 or 625 changes. An instrument's statuses are taken from one of its sessions, the first to send an unasked status that says a phase (not news, 326 5 to 10, 12, 13, 15, 16, nor one of no known meaning) since either session last logged on or off. An answer to the simulator's request is taken from either session: the first status naming a request in 324 not yet answered, or, without 324, one with 325 `N`; it is not told if an unasked status saying a phase has been taken for the instrument since the request. A later status naming an answered request is a change sent on the subscription, and is taken as an unasked one.

### 2.10b RFQ messages, Out and In

Built by T-0087 ([F-003](../features/003-market-connector/requirements.md) R-23). FIX 4.4's RFQ messages, sent exactly as the standard dictionary has them, on the order-entry session; read as the market project's contract ("RFQ over FIX 4.4", its ADR 047) has them where it keeps to the standard. Through release 0.1.26 it did not on two points (soliscode/soliscode-market#351), and refused the simulator's acceptances and passes; 0.1.27 takes them. Every id the simulator writes (`QuoteReqID`, `QuoteID`, `QuoteRespID`) comes from the source of its ClOrdIDs, so none repeats another the session has sent. Prices are decimals on the instrument's tick, as in 2.2.

**Out, a requester's.**

| Message | Tags written | Notes |
|---------|--------------|-------|
| `QuoteRequest` (35=R) | 131 `QuoteReqID`; 146 `NoRelatedSym`=1, holding 55 `Symbol`, 54 `Side` (1 or 2; absent for a two-way request, Built, T-0124, F-003 R-28), 38 `OrderQty` and 60 `TransactTime`; when it names dealers (Built, T-0122, F-003 R-27), 453 `NoPartyIDs`=n after 60, each entry 448 `PartyID` (the dealer's party id), 447 `PartyIDSource`=`D`, 452 `PartyRole`=35 | No 537 `QuoteType` (the market's default, tradeable), which FIX 4.4 puts in the entry. 126 `ExpireTime` in the entry, between 38 and 60 as FIX 4.4 orders it, only where the requester gives a window (Built, T-0129, F-003 R-31): its `TransactTime` plus the window, on the market's clock; without one, the market's window. Without `Parties` the market asks whom it asks. |
| `QuoteRequest` (35=R), a list | 131 `QuoteReqID`; 146 `NoRelatedSym`=n, 2 or more, an entry per line in the order given, each holding 55 `Symbol` (first), 54 `Side` (absent on a two-way line, T-0124), 38 `OrderQty` and 60 `TransactTime`, and its dealers' `Parties` as a single request's (T-0122) | T-0119 (F-003 R-26). Each line a different instrument; the requester names the same dealers on every line (F-005 R-20). No 644 `RFQReqID`; 126 `ExpireTime` on each line, between 38 and 60, where the requester gives a list window (T-0129), as a single request's. Each line is then answered, quoted, accepted and passed on as a single request is, told apart by its instrument. |
| `QuoteResponse` (35=AJ), accept | 693 `QuoteRespID`; 117 `QuoteID` (the market's); 694 `QuoteRespType`=1; 54 `Side`; 38 `OrderQty`; 55 `Symbol`; 60 `TransactTime` | On a two-way quote 54 is the side the requester takes, 1 lifting the offer, 2 hitting the bid (T-0124, F-003 R-28). The requester's fill carries the `QuoteRespID` as `ClOrdID`. No 131: FIX 4.4's `QuoteResponse` has none. |
| `QuoteResponse` (35=AJ), pass | 693 `QuoteRespID`; 117 `QuoteID` (a quote shown); 694 `QuoteRespType`=6; 55 `Symbol`; 60 `TransactTime` | Ends the request. Sent only for a request that has been shown a quote. |
| `QuoteResponse` (35=AJ), counter | 693 `QuoteRespID`; 117 `QuoteID` (a quote shown); 694 `QuoteRespType`=2; 55 `Symbol`; 54 `Side`; 38 `OrderQty`; 44 `Price` (the counter's, on the tick); 60 `TransactTime` | T-0121 (F-003 R-29). No 132 or 133, no 131. On a two-way request 54 is the side the requester would trade. A dealer that accepts it fills the requester under the `QuoteRespID`, as `ClOrdID`. |

**Out, a dealer's.**

| Message | Tags written | Notes |
|---------|--------------|-------|
| `Quote` (35=S) | 131 `QuoteReqID` (the market's); 117 `QuoteID` (new for each revision); 55 `Symbol`; 537 `QuoteType`=1; 133 `OfferPx` and 135 `OfferSize` when the requester buys, or 132 `BidPx` and 134 `BidSize` when it sells, or all four on a two-way quote (Built, T-0124, F-003 R-28), no 54; 60 `TransactTime` | 62 `ValidUntilTime` only where the dealer gives a life (Built, T-0129, F-003 R-31): its `TransactTime` plus the life, on the market's clock; without it the quote lives until the request ends. A re-quote answering a counter (T-0121, F-003 R-29) has 537 `QuoteType`=3 (Counter) and 693 `QuoteRespID`, the counter's as the dealer was told it. |
| `QuoteResponse` (35=AJ), accept a counter | 693 `QuoteRespID`; 117 `QuoteID` (its own quote's); 694 `QuoteRespType`=1; 55 `Symbol`; 44 `Price` (the counter's); 60 `TransactTime` | T-0121. No 54 or 38: the counter gave them. Its fill comes under its own `QuoteID`. |
| `QuoteResponse` (35=AJ), decline a counter | 693 `QuoteRespID`; 117 `QuoteID` (its own quote's); 694 `QuoteRespType`=6 (Pass); 55 `Symbol`; 60 `TransactTime` | T-0121. The counter ends and its quote stands. |
| `QuoteCancel` (35=Z) | 131 `QuoteReqID`; 117 `QuoteID`; 298 `QuoteCancelType`=1 (Cancel for Symbol); 295 `NoQuoteEntries`=1 holding 55 `Symbol` | Withdraws that quote. FIX 4.4 names the symbol in the entry; it has no QuoteCancelType for one quote by its id (5.0's 5), and the market project's contract takes the `QuoteID`. |
| `QuoteRequestReject` (35=AG) | 131 `QuoteReqID`; 658 `QuoteRequestRejectReason`=10 (Pass); 146 `NoRelatedSym`=1 holding 55 `Symbol` | Declines the invitation. |

**Out, either side's, after a reconnect** (Built, T-0131; F-003 R-24).

| Message | Tags written | Notes |
|---------|--------------|-------|
| `QuoteStatusRequest` (35=a) | 649 `QuoteStatusReqID`; 55 `Symbol`; 263 `SubscriptionRequestType`=0 (Snapshot) | One for each instrument the agent has something open in, after its order-entry session comes back (F-005 R-18). No 117 `QuoteID`, so it asks about everything of the session's in the instrument; never Symbol `[N/A]`, which FIX 4.4 does not define. |

**In.** Each is delivered as the event named (3.4); a message without a field marked required here is counted as an inbound decode failure, logged with the raw message, and not delivered.

| Message | Event | Tags read |
|---------|-------|-----------|
| `QuoteRequest` (35=R), an invitation | `QuoteRequestEvent`, one an entry, in order (T-0119) | 131 required; from each `NoRelatedSym` entry, 55 required, 54 (absent: two-way), 38 (absent: hidden, 0), 537 (absent or 1: tradeable), 126 (also given as `windowNanos`, the time left of it on the market's clock, T-0129); its `Parties` (a market may name the requester) are not read. `list` is 131 for a message of two entries or more, else none (F-003 R-26). 644, FIX 4.4's id of an `RFQRequest` subscription, is not read |
| `Quote` (35=S), a quote shown | `QuoteEvent` | 117 and 55 required; 131 (the agent's request; refused if absent, as nothing else names it); 132, 133, 134, 135, at least one of 132 and 133; 537 (absent, 1 or, from T-0121, 3: tradeable); 62; T-0122 (F-003 R-27): 453 `Parties`, the 448 of the first entry with 452=35 as `dealer` (none: null); other roles skipped; T-0121 (F-003 R-29): 693 as `counter`, the requester's counter a re-quote answers |
| `QuoteStatusReport` (35=AI) | `QuoteStatusEvent` | 297 required; 131, 117 (required by FIX 4.4, read leniently: a report not about a quote the agent was shown, by 117 absent or naming another, is about the request 131 names), 55, 58; Built (T-0131): 649 (an answer to the agent's `QuoteStatusRequest`; absent on a report sent unasked), 132, 133, 134, 135, in ticks on the instrument's grid, 537 (absent: tradeable) and 62; T-0121: 693 as `responseId`, the counter a report is about |
| `QuoteRequestReject` (35=AG) | `QuoteRequestRejectEvent` | 131 required; 658; every `NoRelatedSym` entry's 55, in order, as `instruments` (T-0119; `instrument()` the first); 58 |
| `QuoteResponse` (35=AJ), to a dealer | `QuoteResponseEvent` | 694 required; 117 (the dealer's quote), 55, 44, 58; T-0121 (F-003 R-29): 54 (1 or 2, else absent), 38 (a whole number, else absent: 0) and 693 as `responseId`, which a counter (694=2) carries. 131, which FIX 4.4 does not give this message, is not read. T-0123 (F-003 R-30): on 694=4 (Cover) and 5 (Done Away), 44 the traded price and 54 the side the requester traded, where the market sends them; 132 and 133 are not read |
| `BusinessMessageReject` (35=j) | `BusinessRejectEvent` | 372 and 380 required; 379, 58 |

`QuoteStatus` (297) values named: 0 `ACCEPTED`, 1 `CANCELED_FOR_SYMBOL`, 4 `CANCELED_ALL`, 5 `REJECTED`, 6 `REMOVED_FROM_MARKET`, 7 `EXPIRED`, 9 `QUOTE_NOT_FOUND`; any other is `OTHER`, its number kept. `QuoteRespType` (694) values named: 1 `HIT_LIFT`, 2 `COUNTER`, 3 `EXPIRED`, 4 `COVER`, 5 `DONE_AWAY`, 6 `PASS`; any other `OTHER`.

**Fills.** An `ExecutionReport` (35=8) with 40 `OrdType`=`D` is an RFQ trade or a refused acceptance (2.6, `previouslyQuoted`): `ClOrdID` is the requester's `QuoteRespID` or the dealer's `QuoteID`.

### 2.11 Interactions

| Operation | Request | Success | Refusal | Notes |
|-----------|---------|---------|---------|-------|
| Submit | 35=D | 35=8 with `ExecType` `0`, then fills | 35=8 with `ExecType=8` | Not idempotent: every call is a new order with a new `ClOrdID`. |
| Cancel | 35=F | 35=8 with `ExecType=4` | 35=9 with `CxlRejResponseTo=1` | |
| Replace | 35=G | 35=8 with `ExecType=5`, `ClOrdID` the new id, `OrigClOrdID` the old | 35=9 with `CxlRejResponseTo=2` | Later reports for the order carry the new id. |
| Subscribe | 35=V | 35=W, then 35=W or 35=X on each change | 35=Y, or silence | Silence is handled by re-sending. |
| Request quotes (requester) | 35=R | 35=AI `QuoteStatus`=0, then 35=S for each quote, then 35=8 (`OrdType` `D`) on acceptance | 35=AG; 35=j | The request ends with a fill, or a 35=AI saying 4, 6 or 7 that is not about a quote it was shown (no `QuoteID`, or another) (T-0087). |
| Accept a quote (requester) | 35=AJ type 1, naming the market's `QuoteID` | 35=8, `ExecType` F, `OrdType` `D` | 35=8 `ExecType` 8, `OrdType` `D`; 35=j | No `QuoteReqID`: FIX 4.4's `QuoteResponse` has none. The market project's venue refused this through release 0.1.26 (soliscode/soliscode-market#351). |
| Pass (requester) | 35=AJ type 6, naming a quote shown | 35=AI `QuoteStatus`=4 | 35=AI 5; 35=j | Ends the request. With no quote shown, nothing is sent and the request expires. |
| Quote (dealer) | 35=S | 35=AI `QuoteStatus`=0; on the requester's acceptance 35=8 `OrdType` `D` | 35=AI `QuoteStatus`=5; 35=j | A later 35=S is a revision. The request's end comes as 35=AJ (3, 5, 6) or 35=AI 6. |
| Withdraw (dealer) | 35=Z | 35=AI `QuoteStatus`=1 | 35=AI `QuoteStatus`=9 | |
| Decline (dealer) | 35=AG reason 10 | none | 35=j | |
| Ask for trading status | 35=e, one per subscribed instrument, 263=1 (263=0 with `sessions.status_request_type: snapshot`) | 35=f, then 35=f on each change (for 263=1) | Silence, or a reject, ignored | Sent with each subscription and after a reconnect, on the session `sessions.status_requests` names, or not at all (T-0088); 35=f is also taken unasked. |

**Ordering.** The market sends 35=8 and 35=9 from different components and their relative order is not guaranteed. A 35=9 saying an order is finished can arrive before the 35=8 that finished it, and a fill can be reported under the `ClOrdID` of a cancel or replace that is then rejected. `TradingAgent` is written for this ([domain-model.md, section 6.3](domain-model.md#63-an-order-as-an-agent-sees-it), [F-005](../features/005-agent-behaviours/requirements.md) R-06).

**Any other inbound application message** is accepted and ignored.

**Messages that fail to decode.** An execution report, cancel reject, or security status (one without a `Symbol`) that cannot be decoded is logged at ERROR with the raw message, counted, and dropped. The agent does not receive it.

**Disconnects.** When a session drops unexpectedly the connector logs it on again, starting 1 s later and doubling the wait up to 30 s, without limit. It then sends every remembered subscription again under new `MDReqID`s. It does not re-send orders.

### 2.12 Messages the simulator does not use

`MarketDataRequest` with `SubscriptionRequestType=2` (unsubscribe) or `0` (snapshot only), `SecurityStatusRequest` with `SubscriptionRequestType=2` (unsubscribe), `OrderStatusRequest`, `OrderMassCancelRequest`, `SecurityListRequest`, `RFQRequest` (35=AH), `QuoteResponse` counters (`QuoteRespType`=2), indicative requests, and every other application message. Two-way requests are sent since T-0124 (F-003 R-28).

### 2.13 FIX 5.0 SP2 market data over FIXT.1.1

**Built** (T-0136, [F-003](../features/003-market-connector/requirements.md) R-32). A market-data session of a population whose deployment gives it `market_data: { protocol: fix-5.0sp2 }`. Codecs are generated from Artio's FIXT.1.1 session dictionary and [`FIX50SP2.xml`](../../../simulator-connector/src/main/resources/fix/FIX50SP2.xml), the standard FIX 5.0 SP2 dictionary cut to the messages below.

| Property | Value |
|----------|-------|
| `BeginString` (8) | `FIXT.1.1`, on every message |
| Logon (35=A) | As 2.1, and `DefaultApplVerID` (1137) `9`, FIX 5.0 SP2 |
| `ApplVerID` (1128) | Not sent: the Logon's default applies. A message from the market whose `ApplVerID` is not `9`, and every message of a logon whose `DefaultApplVerID` is not `9`, is refused as a decode failure; a Logon without one is invalid and Artio drops the connection ([F-003](../features/003-market-connector/requirements.md) R-32). |
| Carries | Out: 35=V, and e when the deployment says `market_data` (`sessions.status_requests`). In: 35=W, X, Y, f, j. |

Each message is sent and read with the fields 2.5 to 2.10a give for FIX 4.4, which FIX 5.0 SP2 keeps with the same tags and meanings, and the agent is told the same events. A field FIX 5.0 SP2 adds is read past. Session messages, numbering, the heartbeat and the Logout are as 2.1. Order entry has no FIX 5.0 SP2 form in this build; its binary form is 2.14 (Designed).

### 2.14 FIXP 1.1 order entry with SBE application messages

**Built** (T-0138, [F-003](../features/003-market-connector/requirements.md) R-33). The order-entry session of a population whose deployment gives it `order_entry: { protocol: fixp-1.1, application: oe-sbe-v1 }` ([5.1](#51-keys)). Its market data stays on FIX (2.5 to 2.10a, or 2.13). Codecs are generated at build time by the SBE tool from two schemas in `simulator-connector/src/main/sbe/`: `fixp-session.xml`, the FIX Trading Community's FIXP 1.1 session schema (id 2748, version 0), unmodified, CC BY-ND 4.0, with its notice beside it; and `oe-sbe-v1.xml`, the market project's order-entry schema (id 300, version 1), each with its SHA-256 recorded and checked.

| Property | Value |
|----------|-------|
| Transport | Plain TCP to the market's binary order-entry port: `connect_to.port_fixp`, or a launched market's `fixp-port` ([5.1](#51-keys)) |
| Framing | Simple Open Framing Header: `uint32` message length (the header's 6 bytes included) and `uint16` encoding type `0xEB50`, both big-endian; a frame of another type, or of a length below 14 or above 65,535, ends the connection |
| Message header | SBE: `blockLength`, `templateId`, `schemaId`, `version`, each `uint16`, little-endian; bodies little-endian |
| Schemas | 2748 for a session message; 300 for an application message of `oe-sbe-v1` |
| Session identity | No CompIDs. `Credentials`, in the form the application schema gives (for `oe-sbe-v1`, the market project's `<client-comp-id>[:<password>]`, UTF-8): the session's name `<agent>.OE`, no password. A FIXP session id, a random UUID (version 4) written as 16 bytes in RFC 4122 order, chosen at the first connection of the run and kept across reconnects |
| Flows | The simulator's Idempotent, the market's Recoverable; both numbered implicitly, no number on an application message |
| Times | `uint64` nanoseconds since the epoch, on the market's clock (`VenueClock`, 5.3); a request's `Timestamp` is unique for the session id, raised by one when the clock has not moved past the last |
| Keepalive | One interval per direction: the `Establish`'s, the deployment's `keepalive_interval` (default 10 s), is how long the simulator may be silent; the `EstablishmentAck`'s how long the market may. A `Sequence` after the smaller of the two with nothing sent; the connection dropped after twice the acknowledged interval with no frame heard, an `UnsequencedHeartbeat` included |
| Logon timeout | 10 s for the negotiation and establishment of a connection; again for each `RetransmitRequest` to its `Retransmission`; and at most that long before a session still recovering is reported up |

**Session messages, Out.**

| Template | Message | When | Fields |
|----------|---------|------|--------|
| 1 | `Negotiate` | A connection with no FIXP session: the first of the run, and one whose session the market refused as unnegotiated or finished | `SessionId` a new UUID; `Timestamp`; `ClientFlow` 1 (Idempotent); `Credentials` |
| 5 | `Establish` | After `NegotiationResponse`, or at once on a connection with a session | `SessionId`; `Timestamp`; `KeepaliveInterval` (ms); `NextSeqNo` the next number out, 1 for a new session; `Credentials` |
| 8 | `Sequence` | After a keepalive interval with nothing sent; after each `EstablishmentAck`, and after any other session message the simulator sends (`RetransmitRequest`, `FinishedReceiving`), before its next application message (FIXP 1.1 §3.5.1, §4.8, §7.3.1.1) | `NextSeqNo` the next number out |
| 11 | `RetransmitRequest` | For a gap in the market's numbers, one at a time, the next once the previous batch's advertised `Count` has come; not for what the market holds at a run's first negotiation | `SessionId`; `Timestamp`; `FromSeqNo` the gap's first; `Count` at most the batch, 1,000 by default, halved after the same count is refused twice as over the limit. Never a second in flight on a connection: a request unanswered by its deadline ends the connection and is asked again after the next `EstablishmentAck`; a range is given up after two attempts |
| 14 | `Terminate` | `disconnect()`; in answer to the market's; a sequence error; a retransmitted batch stalled past the logon timeout; twice the acknowledged keepalive interval with nothing heard; a frame that cannot be read | `SessionId`; `Code` 0 (Finished) with `Reason` `Finished`, or 1 (UnspecifiedError) with `Keepalive lapsed`, `Sequence error: next <n> below <m>`, `Retransmission incomplete`, `Finish incomplete` or `Decoding error: <what>` |
| 16 | `FinishedReceiving` | In answer to the market's `FinishedSending`, once its `LastSeqNo` is taken in | `SessionId` |

Not sent: `UnsequencedHeartbeat` (10), `FinishedSending` (15), `Topic`, `Context`, `Applied`, `NotApplied`, `MessageTemplate`.

**Session messages, In.**

| Template | Message | Read | What the connector does |
|----------|---------|------|-------------------------|
| 2 | `NegotiationResponse` | `SessionId`, `RequestTimestamp`, `ServerFlow` | Establishes. A `ServerFlow` other than 0 (Recoverable) fails the connection |
| 3 | `NegotiationReject` | `RequestTimestamp`, `Code`, `Reason` | Fails the connection, naming both |
| 6 | `EstablishmentAck` | `RequestTimestamp`, `KeepaliveInterval`, `NextSeqNo` | Keeps the market's interval. `NextSeqNo` null fails the connection. At a run's first negotiation the numbering starts at `NextSeqNo` less one, nothing asked for, the numbers skipped logged at INFO; otherwise, against the highest number known (taken in, held, or in an open gap): past it plus one opens a gap for the new numbers only, and below it, within the same session id, a sequence error: logged at ERROR, counted, `Terminate` and the same session id re-established, nothing delivered twice |
| 7 | `EstablishmentReject` | `RequestTimestamp`, `Code`, `Reason` | 0 (Unnegotiated): negotiates a new session on a new connection, in the same attempt. Any other: fails the connection, naming both |
| 8 | `Sequence` | `NextSeqNo` | Sets the next number in; against the highest number known (taken in, held, or in an open gap): past it plus one, opens a gap for the new numbers only; below it, outside a retransmission, a sequence error, as for an `EstablishmentAck`; ends a retransmitted run |
| 12 | `Retransmission` | `RequestTimestamp`, `NextSeqNo`, `Count` | Taken as the answer only if `RequestTimestamp` is the outstanding request's and the range is inside the one asked for; the next `Count` numbered messages are numbered from `NextSeqNo`, apart from the live numbering, and the batch is complete when they have come; before then, a `Sequence` or `Retransmission` ends it early and numbering follows the new message, a matching `RetransmitReject` or a `FinishedSending` ends it and numbering waits for the next of those two, and a `Terminate` ends the connection (each WARN, what the batch did not bring staying unresolved); an `UnsequencedHeartbeat`, an ignored template or an unsolicited `FinishedReceiving` does not end it, and `Applied` and `NotApplied` count toward its `Count` (FIXP 1.1 §7.3.1.1, §4.5). A stale one is consumed without advancing the request, each message delivered only if still missing |
| 13 | `RestransmitReject` (the published spelling) | `RequestTimestamp`, `Code`, `Reason` | A stale one (not the outstanding request's `RequestTimestamp`) is logged at WARN and ignored: it ends no batch, changes no numbering, completes nothing and sends no request. 2 (RequestLimitExceeded): asks again with the same count, and for half as many after a second refusal; at a count of one refused twice, that number is given up. 0 (OutOfRange), 1 (InvalidSession): the range is lost, logged at ERROR and counted |
| 14 | `Terminate` | `Code`, `Reason` | Answered with `Terminate` (Finished) and logged at WARN, unless it answers the simulator's; the connection closed; reconnected unless stopping |
| 17 | `Applied` | `FromSeqNo`, `Count` | Takes a number in the market's flow (the published schema: "an application message; consumes a sequence number"). Logged at DEBUG and counted |
| 18 | `NotApplied` | `FromSeqNo`, `Count` | Takes a number in the market's flow, likewise. Logged at WARN and counted; nothing is sent again |
| 15 | `FinishedSending` | `LastSeqNo` | Opens any range missing through `LastSeqNo`; once every number through it has been delivered, answered with `FinishedReceiving`. If a range through it cannot be recovered, or was given up earlier in the session, no `FinishedReceiving`: logged at ERROR, counted, `Terminate` (`Finish incomplete`), the session reported down and its UUID abandoned: the next connection negotiates a new one, which asks for its gap; a repeated one, the finishing market's heartbeat, counts as heard and is answered again once `FinishedReceiving` has gone, without starting over; then the market's `Terminate` ends the FIXP session, and the next connection negotiates a new one |
| 10 | `UnsequencedHeartbeat` | | Counts as heard; otherwise ignored |
| 16 | `FinishedReceiving` | | Logged and ignored |

A `SessionId` other than the session's is logged and the message ignored. An answer that carries no messages (`NegotiationResponse`, `NegotiationReject`, `EstablishmentAck`, `EstablishmentReject`, `RetransmitReject`) whose `RequestTimestamp` is not the `Timestamp` of the request it answers (FIXP 1.1) is logged and ignored; a stale `Retransmission` is consumed as row 12 says, its messages numbered by a replay cursor of their own and each delivered only if still missing. A template the schema defines that a client never receives (1, 5, 9, 11, 4, 19) is logged and ignored; only a template the schema does not define ends the connection as a frame that cannot be read. A message whose `blockLength` is below its template's, or whose block or data overruns its frame, is refused as the market refuses one: for a session message, a frame that cannot be read; for an application message, a decode failure that takes its number.

**Application messages, Out** (schema 300). Every field the table does not give is null or empty: `CharNULL` 0, a price `INT64_MIN`, `QtyNULL` `INT64_MIN`, `Int32NULL` `INT32_MIN`, `UInt64NULL` all ones, a string all zeros. No message carries a time of the simulator's: the schema has none.

| Template | FIX | Sent by | Fields set |
|----------|-----|---------|------------|
| 1 | `NewOrderSingle` (35=D) | `submit`, the check of order entry | `clOrdId` (11, `char[20]`) the 18-digit ClOrdID; `account` (1, `char[16]`) only if the order has one; `symbol` (55, `char[16]`); `side` (54) `1` or `2`; `ordType` (40) `1` or `2`; `timeInForce` (59) as 2.2; `price` (44) unless `ordType` `1`, the ticks times the tick times 10^9 (the check's symbol at a tick of 1); `orderQty` (38) |
| 2 | `OrderCancelRequest` (35=F) | `cancel` | `clOrdId`; `origClOrdId` (41, `char[20]`); `symbol`; `side`. The schema has no `OrderQty`, which FIX's 35=F carries |
| 3 | `OrderCancelReplaceRequest` (35=G) | `replace` | `clOrdId`; `origClOrdId`; `symbol`; `side`; `ordType`; `price` unless `ordType` `1`; `orderQty` the new total. No `timeInForce` and no `account`, as on FIX (2.4) |

A text value longer than its field, one with a character other than printable US-ASCII (the fields' `characterEncoding`), and a price whose mantissa does not fit an `int64`, are refused before anything is written, and the caller is told by `ConnectorNotReadyException`. No other application message is sent: not `OrderMassCancelRequest` (4), and nothing for market data, trading status or RFQ.

**Application messages, In.** Each begins with the market's `seqNum` (1001), `sendingTimeEpochNs` (1002) and `possRetrans` (1003); `seqNum` is checked against the implicit number, which rules, and a difference logged and counted; the other two are not read.

| Template | FIX | Delivered as | Read |
|----------|-----|--------------|------|
| 10 | `ExecutionReport` (35=8) | `ExecutionReportEvent`, as 2.6 | `clOrdId` (required: empty is a decode failure); `origClOrdId` (empty: null); `symbol`; `side`; `execType`; `leavesQty`, `cumQty`; `lastQty` (null: 0); `lastPx` (null: 0; its mantissa divided by the tick's, the nearest tick when off it, counted and logged); `ordType` (`D`: `previouslyQuoted`); `text` (length 0: null). Not read: `orderId`, `execId`, `ordStatus`, `avgPx`, and the rest |
| 11 | `OrderCancelReject` (35=9) | `OrderCancelRejectEvent`, as 2.7 | `clOrdId`; `origClOrdId` (empty: none); `cxlRejResponseTo` (`1` or `2`, else a decode failure); `cxlRejReason` (null: −1); `text` |
| 13 | `BusinessMessageReject` (35=j) | `BusinessRejectEvent` | `refMsgType`, a template id, given as the FIX `MsgType` of the template (`D`, `F`, `G`, `q` for 1 to 4; another as its number); `businessRejectReason`; `businessRejectRefId` (empty: none); `text`. `refSeqNum`, the refused message's FIXP number, is logged |
| 12 | `OrderMassCancelReport` (35=r) | nothing | Taken by its number |

Any other template of the schema, and a message of another schema id, takes its number and is counted as a decode failure. A message whose number was taken in already is dropped and counted; one past a gap is held and delivered after the gap, so the agent is told each message once, in the market's order.

## 3. Agent-facing Java API

Module `simulator-agent-api`, package `com.soliscode.simulator.agent.api`. The module has no framework dependency. An agent kind depends on it and nothing else from the simulator, unless it extends `TradingAgent` from `simulator-agents-core`.

Sources: [ADR-004](decisions/004-agent-architecture.md), [F-002](../features/002-agent-kernel/requirements.md), [F-003](../features/003-market-connector/requirements.md).

### 3.1 `Agent`

```java
public abstract class Agent {
    protected Agent(AgentId id);

    public final AgentId id();
    public final LifecycleState state();
    protected final KernelHandle kernel();   // throws before onInit

    public void onInit(InitContext ctx);
    public void onStart(StartContext ctx);
    public void onWakeup(WakeupContext ctx);
    public void onMarketData(MarketDataEvent e);
    public void onExecutionReport(ExecutionReportEvent e);
    public void onOrderCancelReject(OrderCancelRejectEvent e);
    public void onMarketDataSubscriptionFailed(MarketDataSubscriptionFailedEvent e);
    public void onSessionState(SessionStateEvent e);
    public void onTradingStatus(TradingStatusEvent e);
    public void onRfq(RfqEvent e);                       // T-0087
    public void onBusinessReject(BusinessRejectEvent e); // T-0087
    public void onPrivateSignal(PrivateSignal s);
    public void onMarketEvent(MarketEvent e);   // never called today
    public void onControl(ControlEvent e);      // never called today
    public void onStop(StopContext ctx);
}
```

Every handler has an empty default. An agent overrides the ones it needs.

| Handler | Called | Argument |
|---------|--------|----------|
| `onInit` | Once, when the agent is registered. State is `INITIALIZING`. | `InitContext(KernelHandle kernel)` |
| `onStart` | Once, straight after `onInit`. State is `READY`. The place to subscribe and schedule the first wakeup. | `StartContext(KernelHandle kernel)` |
| `onWakeup` | When a wakeup the agent scheduled comes due. | `WakeupContext(KernelHandle kernel, long simulatedTime, String reasonTag)` |
| `onStop` | Once when the agent is stopped, or once when the kernel fails it. | `StopContext(KernelHandle kernel, String reason)`, reason nullable |
| The event handlers | Per event, see [3.4](#34-event-records). | The event |

Contract:

- **Threading.** One thread at a time runs an agent's handlers. Agent state may be plain fields.
- **Errors.** A handler that throws is caught and logged. A second error within 10 simulated seconds of the one before fails the agent: `onStop` is called with reason `failed` and nothing more is delivered. An error from `onInit` or `onStart` fails the agent at once, without `onStop`, unless the kernel had already failed it for its backlog while it was starting: it is then given the `onStop` it was owed (F-002 R-04).
- **No connector on the base class.** `Agent` has no accessor for a `MarketConnector`. An agent is given its connector through its own constructor, as `TradingAgent` is.
- **A wakeup chain must not break.** An agent that reschedules itself from `onWakeup` should do so in a `finally` block. Otherwise one error leaves it with no timer, and with no second error it is never failed.

`AgentDriver` is the kernel's way into `Agent`'s package-private hooks. Agent code must not call it.

### 3.2 `KernelHandle`

```java
public interface KernelHandle {
    long currentTime();
    void scheduleWakeup(long delayNanos, String reasonTag);
}
```

Each agent has a handle of its own: `kernel()` and every context give an agent the same one, and it is not another agent's. A wakeup is self-only. The method takes no agent, no method of the interface takes an agent id, and the agent never holds the kernel itself, so agent code has no way to schedule a wakeup for another agent ([F-002 R-09](../features/002-agent-kernel/requirements.md)). Code that runs the kernel gets an agent's handle from `AgentKernel.handleFor(agentId)`, which is what a connector is given for its timestamps.

| Method | Contract |
|--------|----------|
| `currentTime` | Current simulated time in nanoseconds. |
| `scheduleWakeup` | A `WakeupEvent` for the agent the handle belongs to, at `currentTime() + delayNanos`, carrying `reasonTag` unchanged. May be called from inside `onWakeup`. There is no cancel. |

### 3.3 `MarketConnector`

```java
public interface MarketConnector {
    void connect();
    void disconnect();
    ClOrdId submit(Order order);
    ClOrdId cancel(CancelRequest request);
    ClOrdId replace(ReplaceRequest request);
    void subscribe(MarketDataSubscriptionRequest request);
    QuoteReqId requestQuote(RfqRequest request);          // T-0087
    QuoteReqId requestQuoteList(List<RfqRequest> lines);  // T-0119
    ClOrdId acceptQuote(QuoteAcceptance acceptance);
    void passQuote(QuoteId quote, String instrument);
    QuoteId sendQuote(DealerQuote quote);
    void withdrawQuote(QuoteReqId request, QuoteId quote, String instrument);
    void declineRequest(QuoteReqId request, String instrument);
    QuoteStatusReqId requestQuoteStatus(String instrument);  // T-0131
    ClOrdId counterQuote(QuoteCounter counter);              // T-0121
    ClOrdId acceptCounter(QuoteId ownQuote, String instrument, long priceTicks);
    void declineCounter(QuoteId ownQuote, String instrument);
    MarketConnectorState state();
    AgentId agentId();
}
```

| Method | Contract |
|--------|----------|
| `submit` | Sends a 35=D. Returns the order's new `ClOrdId`. |
| `cancel` | Sends a 35=F. Returns the `ClOrdId` of the cancel request. |
| `replace` | Sends a 35=G. Returns the `ClOrdId` of the replacement, which identifies the order once accepted. |
| `subscribe` | Sends the 35=V requests for the subscription. Returning means the requests were sent, not that the subscription is in effect. The connector then keeps the subscription alive: it re-sends on silence and restores after a reconnect. |
| `requestQuote` | Sends a 35=R (2.10b). Returns the request's `QuoteReqId`, which every message about it carries back. |
| `requestQuoteList` | T-0119. Sends one 35=R with an entry per line (2.10b, a list). Two lines at least, each a different instrument, else `IllegalArgumentException` before anything is sent. Returns the list's `QuoteReqId`, which every message about each line carries back with the line's instrument. |
| `acceptQuote` | Sends a 35=AJ accepting a quote shown, named by the market's `QuoteId`. Returns its `QuoteRespID` as a `ClOrdId`, the id of the fill. |
| `passQuote` | Sends a 35=AJ passing on a quote shown, named by the market's `QuoteId`, which ends its request. |
| `sendQuote` | Sends a 35=S answering an invitation, named by the market's `QuoteReqId`; again for the same request, a revision. Returns the quote's `QuoteId`, the id of the fill. |
| `withdrawQuote` | Sends a 35=Z withdrawing that quote. |
| `declineRequest` | Sends a 35=AG passing on an invitation. |
| `requestQuoteStatus` | Built (T-0131). Sends a 35=a asking where everything of the session's in the instrument stands (2.10b). Returns its `QuoteStatusReqID`, which each report of the answer carries back. |
| `counterQuote` | T-0121 (F-003 R-29). Sends a 35=AJ countering a quote shown, named by the market's `QuoteId`, at the counter's price. Returns its `QuoteRespID` as a `ClOrdId`, the id of the fill if the dealer accepts. |
| `acceptCounter` | T-0121. Sends a 35=AJ accepting a counter on the dealer's own quote, named by its `QuoteId`, at the counter's price. Returns its `QuoteRespID`. The fill comes under the quote's id. |
| `declineCounter` | T-0121. Sends a 35=AJ passing on a counter on the dealer's own quote; the quote stands. |
| | A re-quote answering a counter is a `sendQuote` of a `DealerQuote` that names the counter (`answering`). The three counter methods are defaults that throw `UnsupportedOperationException`, for a connector that takes no counters. |
| `state` | The aggregate state: `NEW`, `CONNECTING`, `READY`, `DEGRADED`, `STOPPING`, `STOPPED`, `FAILED`. |
| `connect`, `disconnect` | Called by whoever runs the agents, not by agent code. Both are idempotent. |

The sending methods (the four order and market-data ones and the RFQ ones) return without waiting for the market. Each one either hands its message to the session or throws `ConnectorNotReadyException`. Nothing is queued for later and nothing is dropped silently. The connector's own `SecurityStatusRequest`s, sent with a subscription, are best-effort: one the session does not take is logged, not thrown (F-003 R-13, R-22).

`ConnectorNotReadyException` (unchecked) is thrown when:

| Cause | `observedState()` | Message detail |
|-------|-------------------|----------------|
| The connector is not `READY` | The state it was in | none |
| The session's outbound buffer would not take the message, or the session is not logged on | The state at the time | `outbound backpressure on OE session` or `... MD session` |
| The transport threw | The state at the time | `transport failure on ...`, with the transport's exception as the cause |

In per-instrument mode a `subscribe` that fails part-way has already sent the requests for the earlier instruments. The connector forgets the subscription all the same.

Request records:

| Record | Fields | Validation |
|--------|--------|------------|
| `Order` | `instrument`, `side`, `type`, `tif`, `quantity`, `limitPriceTicks`, `account` (nullable) | `quantity > 0`. `limitPriceTicks` is ignored for `MARKET`. |
| `CancelRequest` | `origClOrdId`, `instrument`, `side`, `quantity` | `quantity > 0` |
| `ReplaceRequest` | `origClOrdId`, `instrument`, `side`, `type`, `quantity`, `limitPriceTicks` | `quantity > 0`. `quantity` is the new total. |
| `MarketDataSubscriptionRequest` | `instruments`, `depth`, `includeTrades`, `incremental` | At least one instrument, `depth >= 0` |
| `RfqRequest` | `instrument`, `side` (`BUY` or `SELL`; null for a two-way request, Built, T-0124, F-003 R-28: `RfqRequest.twoWay`, `twoWay()`), `quantity`, `dealers` (Built, T-0122: the party ids to name, F-003 R-27; empty for none; a constructor without it names none) | `quantity > 0`; `dealers` none repeated or blank |
| `QuoteAcceptance` | `quote` (the market's `QuoteId`), `instrument`, `side`, `quantity` | `quantity > 0`; `side` `BUY` or `SELL` |
| `DealerQuote` | `request` (the market's `QuoteReqId`), `instrument`, `requesterSide` (`BUY` or `SELL`; null for a two-way quote, T-0124), `bidPriceTicks`, `offerPriceTicks` (`NO_PRICE` on the side a one-way quote leaves out), `quantity`, `counter` (nullable; T-0121: the `QuoteRespID` of the counter a re-quote answers, `answering(id)`); a constructor with one price puts it on the requester's side, `DealerQuote.twoWay` makes a two-way one, `priceFor(side)` | one-way: a price of at least 1 on the requester's side only, the other `NO_PRICE` (the offer to a buyer, the bid to a seller); two-way: both at least 1, the bid below the offer; `quantity > 0`; `counter` not blank |
| `QuoteCounter` | T-0121. `quote` (the market's `QuoteId` of a quote shown), `instrument`, `side` (the requester's), `quantity`, `priceTicks` (the counter's price) | `side` `BUY` or `SELL`; `quantity > 0`; `priceTicks >= 1` |

`QuoteReqId` and `QuoteId` hold an id as text, not empty, as `ClOrdId` does.

Enumerations, each with `wireValue()` and `fromWire(char)`:

| Enumeration | Values (FIX value) |
|-------------|--------------------|
| `Side` | `BUY` (1), `SELL` (2), `BUY_MINUS` (3), `SELL_PLUS` (4), `SELL_SHORT` (5), `SELL_SHORT_EXEMPT` (6), `UNDISCLOSED` (7), `CROSS` (8), `CROSS_SHORT` (9) |
| `OrderType` | `MARKET` (1), `LIMIT` (2), `STOP` (3), `STOP_LIMIT` (4) |
| `TimeInForce` | `DAY` (0), `GOOD_TILL_CANCEL` (1), `AT_THE_OPENING` (2), `IMMEDIATE_OR_CANCEL` (3), `FILL_OR_KILL` (4), `GOOD_TILL_CROSSING` (5), `GOOD_TILL_DATE` (6), `AT_THE_CLOSE` (7) |
| `ExecType` | The nineteen FIX 4.4 values listed in [2.6](#26-executionreport-358-in) |

What is exercised, as opposed to merely encodable, is listed in [domain-model.md, section 7](domain-model.md#7-order-types-and-time-in-force).

### 3.4 Event records

All implement the sealed interface `Event`, which has `long deliveredAt()` and `boolean isMustDeliver()`.

| Record | Fields after `deliveredAt` | Must-deliver |
|--------|----------------------------|--------------|
| `ExecutionReportEvent` | `ClOrdId clOrdId`, `ClOrdId origClOrdId` (nullable), `String instrument`, `Side side`, `ExecType execType`, `long leavesQty`, `long cumQty`, `long lastQty`, `long lastPriceTicks`, `String text` (nullable), `boolean previouslyQuoted` (an RFQ report, T-0087; a constructor without it sets it false) | Yes |
| `QuoteRequestEvent` (an `RfqEvent`) | `QuoteReqId request` (the market's), `String instrument`, `Side side` (nullable: two-way), `long quantity` (0: hidden), `boolean tradeable`, `Instant expireTime` (nullable, the market's clock), `String list` (nullable; T-0119: the list the line is on, F-003 R-26) | Yes |
| `QuoteEvent` (an `RfqEvent`) | `QuoteReqId request` (the agent's), `QuoteId quote` (the market's), `String instrument`, `long bidPriceTicks`, `long bidSize`, `long offerPriceTicks`, `long offerSize` (`NO_PRICE` and 0 where absent), `boolean tradeable`, `Instant validUntil` (nullable), `String dealer` (nullable; Built, T-0122: the `PartyID` with `PartyRole` 35, F-003 R-27; a constructor without it gives null), `String counter` (nullable; T-0121: the `QuoteRespID` 693 a re-quote carries, the requester's counter it answers, F-003 R-29) | Yes |
| `QuoteStatusEvent` (an `RfqEvent`) | `QuoteReqId request` (nullable), `QuoteId quote` (nullable; FIX 4.4 requires it, read leniently, F-003 R-23), `String instrument` (nullable), `Status status`, `int statusCode`, `String text` (nullable); Built (T-0131): `QuoteStatusReqId statusRequest` (nullable: absent on a report sent unasked), `long bidPriceTicks`, `long bidSize`, `long offerPriceTicks`, `long offerSize` (`RfqEvent.NO_PRICE` and 0 when absent), `boolean tradeable`, `Instant validUntil` (nullable). `Status` names 11 `PASS`; T-0121: `String responseId` (nullable: the `QuoteRespID` 693 of the counter the report is about) | Yes |
| `QuoteRequestRejectEvent` (an `RfqEvent`) | `QuoteReqId request`, `List<String> instruments` (T-0119: every instrument named, in order, perhaps none; `instrument()` the first, nullable), `int reason` (0 if absent), `String text` (nullable) | Yes |
| `QuoteResponseEvent` (an `RfqEvent`) | `QuoteId quote` (the dealer's, nullable), `String instrument` (nullable), `ResponseType responseType`, `int responseCode`, `long priceTicks` (`NO_PRICE` if absent), `String text` (nullable); T-0121 (F-003 R-29): `Side side` (nullable: on a counter, the side the requester would trade), `long quantity` (0 if absent), `String responseId` (nullable: the `QuoteRespID`, a counter's id to name in a re-quote); T-0123 (F-003 R-30): on `COVER` and `DONE_AWAY`, `priceTicks` the traded price and `side` the side the requester traded, where the market sends them | Yes |
| `BusinessRejectEvent` | `String refMsgType`, `String refId` (nullable), `int reason`, `String text` (nullable) | Yes |
| `OrderCancelRejectEvent` | `ClOrdId clOrdId`, `ClOrdId origClOrdId` (nullable), `ResponseTo responseTo` (`CANCEL` or `REPLACE`), `int rejectReason` (`NO_REASON = -1` if none), `String text` (nullable) | Yes |
| `MarketDataEvent` | `String instrument`, `List<DepthLevel> bids`, `List<DepthLevel> asks`, `long lastTradePriceTicks`, `long lastTradeQty`. `DepthLevel(long priceTicks, long quantity)` | No |
| `MarketDataSubscriptionFailedEvent` | `MarketDataSubscriptionRequest request`, `Reason reason` (`REJECTED` or `NO_MARKET_DATA`), `String text` (nullable) | Yes |
| `SessionStateEvent` | `String newState`, the name of a `MarketConnectorState`; Built (T-0131): `boolean orderEntryReconnected`, on a `READY`, whether the order-entry session logged on again since the previous `READY` (F-003 R-25) | Yes |
| `TradingStatusEvent` | `String instrument`, `int securityTradingStatus` (326, 0 if absent), `String tradingSessionSubId` (625, nullable). `phase()` gives `TRADING`, `EXTENDED`, `CALL`, `HALTED`, `CLOSED`, `INFORMATION` or `UNKNOWN`; `saysOpening()`, `saysClosing()` and `saysIntradayAuction()` read 625 | Yes |
| `PrivateSignal` | `String category`, `String instrument`, `double value` | Yes |
| `WakeupEvent` | `String reasonTag` | No |
| `StopEvent` | `String reason` (nullable) | Yes |
| `MarketEvent` | `String category`, `String payload` (nullable) | Yes. Never produced. |
| `ControlEvent` | `String category`, `String payload` (nullable) | Yes. Never produced. |

Notes on content:

- `MarketDataEvent.bids` is ordered highest price first and `asks` lowest price first. An empty list means no levels on that side. The lists are immutable. `lastTradePriceTicks` and `lastTradeQty` are 0 until a trade has been seen on the session. The event carries every level the connector holds for the instrument.
- `PrivateSignal.category` is `PrivateSignal.FUNDAMENTAL_OBSERVATION`, the only category produced. `value` is then a price in ticks, not rounded.
- The five RFQ events implement the sealed `RfqEvent` and reach the agent through `Agent.onRfq`; `BusinessRejectEvent` through `Agent.onBusinessReject` (T-0087).
- `SessionStateEvent.newState` is text. `TradingAgent` parses it back to a `MarketConnectorState`.

`MailboxSink.enqueue(AgentId target, Event event)` is how a producer (the connector, the fundamental engine) hands an event to the kernel. Agent code does not use it.

### 3.5 `TradingAgent`

Module `simulator-agents-core`. Every built-in kind extends it, and a new kind that trades should too. It implements `onExecutionReport`, `onOrderCancelReject`, `onMarketData`, `onSessionState` and `onTradingStatus` as `final`, keeps the agent's orders, positions, and market view up to date, and calls hooks afterwards.

| Group | Members |
|-------|---------|
| Construction | `TradingAgent(AgentId id, MarketConnector connector, List<String> instruments)`. Instruments are fixed, at least one, no duplicates. `indexOf(String)` gives an instrument's index. |
| Sending | `submit(instrument, side, type, timeInForce, quantity, priceTicks)` returns an `OpenOrder` or null. `cancel(OpenOrder)`, `replace(OpenOrder, newQuantity, newPriceTicks)`, `subscribe(request)`, `subscribeToInstruments(depth, includeTrades, incremental)` return whether the request was sent. `cancelAllOpenOrders()` returns the number sent. None of them throws `ConnectorNotReadyException`: a refused send returns null or false and is counted in `sendFailures()`. |
| Sending RFQ (T-0087) | `requestQuote(instrument, side, quantity)` returns a `QuoteReqId` or null, as does `requestQuoteList(lines)` (T-0119); `acceptQuote(quote, instrument, side, quantity)` a `ClOrdId` or null; `sendQuote(request, instrument, requesterSide, priceTicks, quantity)` a `QuoteId` or null, as does `sendTwoWayQuote(request, instrument, bidPriceTicks, offerPriceTicks, quantity)` (Built, T-0124, F-005 R-21); `requestQuote` takes a null side for a two-way request (T-0124); `passQuote`, `withdrawQuote`, `declineRequest` whether sent; Built (T-0131): `requestQuoteStatus(instrument)` its `QuoteStatusReqId` or null. Refusals are counted in `sendFailures()`. Each remembers the ids a fill may come under, the latest 4,096. |
| Hooks | `onFill`, `onRfqFill` (T-0087), `onOrderClosed`, `onReconnected`, `afterExecutionReport`, `afterOrderCancelReject`, `afterMarketData`, `afterSessionState`, `afterTradingPhase` (only for an agent aware of phases) |
| Trading phases (T-0088) | `setPhaseBehaviour(PhaseBehaviour)` before it starts, `phaseBehaviour()`; `phase(i)`, continuous trading until the market says otherwise and always for an agent unaware of phases; `inClosingCall(i)`, `inReopeningCall(i)`; `phaseKnown(i)`, false for an aware agent until the market has said the phase or `PHASE_WAIT_NANOS` (two simulated seconds) has passed, before which it sends nothing for the instrument. `LiquidityTakerAgent.actsInContinuousTrading(i)`. [F-005](../features/005-agent-behaviours/requirements.md) R-14 |
| Orders | `openOrderCount()`, `openOrder(int)`, `workingQuantity`, `workingQuantityAt`, `bestWorkingPrice`, `isStranded`, `strandedOrderCount()` |
| Position and P&L | `position`, `realisedPnl`, `unrealisedPnl`, `boughtQuantity`, `soldQuantity` |
| Market view | `bestBid`, `bestAsk`, `bidPrice`/`bidSize`/`askPrice`/`askSize` by level (at most 10 per side), `lastTradePrice`, `markTimesTwo`. `NO_PRICE` (`Long.MIN_VALUE`) means there is no such price. |
| Diagnostics | `sendFailures()`, `duplicateFillReports()`, `untrackedReports()`, `untrackedFills()`, `ordersGoneAtMarket()`, `rfqFills()`, `businessRejects()` |
| RFQ (T-0087) | An RFQ fill (`previouslyQuoted`, or under one of the agent's RFQ ids) is applied to the position by the rise in `CumQty` under its id and passed to `onRfqFill`; `onRfq` and `onBusinessReject` are the kind's; `rfqAnswersDue()` lists what a stopped agent is owed, which a run waits for. [F-005](../features/005-agent-behaviours/requirements.md) R-15 |

`OpenOrder` is a live, read-only view: `clOrdId()`, `instrument()`, `side()`, `priceTicks()`, `quantity()`, `cumQty()`, `leavesQty()`, `hasPendingRequest()`, and `isFinalReportDue()`, which says a cancel is awaiting its answer or the market has said the order is finished and its final report is on its way (T-0077). It must not be kept after `onOrderClosed` has been called for it, because the object behind it is reused.

`onStop` cancels the agent's working orders. A subclass that overrides it should call `super`.

Source: [F-005](../features/005-agent-behaviours/requirements.md).

## 4. `scenario.yaml`

Says **what runs**. The authority is the JSON Schema (Draft 2020-12) at [`simulator-config/src/main/resources/schemas/scenario.schema.json`](../../../simulator-config/src/main/resources/schemas/scenario.schema.json), the four per-kind schemas beside it under `agents/`, and the further checks in `ScenarioLoader`.

Sources: [ADR-009](decisions/009-scenario-configuration-model.md), [F-007](../features/007-scenario-configuration/requirements.md), [F-010](../features/010-scenario-bundles/requirements.md) R-03 and R-04.

Unknown keys are refused throughout, including inside `parameters`. A repeated mapping key is invalid YAML. Keys marked * are required.

### 4.1 Top level

| Key | Type | Meaning |
|-----|------|---------|
| `schema_version` * | `1` | Any other value is refused. |
| `scenario` * | mapping | The header, [4.2](#42-scenario). |
| `instruments` * | list, at least one, or a table | [4.3](#43-instruments), or from a table, [4.9](#49-instrument-tables). |
| `populations` * | mapping, at least one entry | Population name to population, [4.4](#44-populations). |
| `events`, `event_generators`, `controls` | list | Accepted only when empty. |

### 4.2 `scenario`

| Key | Type | Default | Meaning |
|-----|------|---------|---------|
| `id` * | text | | Identifies the scenario in messages and the run summary. |
| `description` | text | none | |
| `duration` | duration, `ongoing`, or null | until stopped | Simulated time the run lasts. |
| `time_mode` | `WALL_CLOCK` or `ACCELERATED` | `WALL_CLOCK` | `ACCELERATED` (T-0081) runs simulated time at `time_rate` times the wall clock. It needs a bounded duration and a market whose clock runs as fast: one that `up` launches, whose `market.yaml` says where its clock starts (5.4). `run`, and `up` against a market already running, refuse it. |
| `time_rate` | number > 0 | 1 | Simulated seconds a wall-clock second. Required with `ACCELERATED`, refused without it. |
| `seed` | integer or null | null | With a seed the run's random numbers repeat. |

### 4.3 `instruments[]`

| Key | Type | Default | Meaning |
|-----|------|---------|---------|
| `id` * | text | | Symbol. Unique in the scenario. |
| `asset_class` | text | none | Recorded only. |
| `tick_size` | number > 0 | 1 | Price of one tick. Every price for this instrument is divided by it. |
| `lot_size` | integer >= 1 | 1 | The step a size given as a notional amount is rounded to ([4.8](#48-parameter-forms)). |
| `price_basis` | `PER_UNIT` or `PERCENT_OF_PAR` | `PER_UNIT` | What a price is of (T-0081), as FIX's `PriceType` (423) says: a unit, as for a share, or a percentage of face value, as for a bond, whose quantity is then face value. A notional amount comes to `notional / (P × tick_size)` units with `PER_UNIT`, and `notional / (P × tick_size / 100)` with `PERCENT_OF_PAR` ([4.8](#48-parameter-forms)). A launched market is given it as each instrument's `price-basis`. |
| `starting_price` | number > 0 | `fundamental.r_bar` | A whole, positive number of ticks. Required unless `fundamental.r_bar` is given. |
| `fundamental` | mapping | no process | The fundamental value process, below. |

`fundamental`:

| Key | Type | Default | Meaning |
|-----|------|---------|---------|
| `kappa` * | number >= 0 | | Mean reversion per second of simulated time. |
| `sigma_s` | number >= 0 | | Volatility per square root of a second, in price units. |
| `sigma_s_bps` | number >= 0 | | The same, in basis points of the starting price. |
| `daily_volatility_pct` | number >= 0 | | Volatility over a session, in percent of the starting price, converted to `sigma_s` as `P × (v / 100) / sqrt(T)`, with `P` the starting price in ticks and `T` the session in seconds. |
| `session_length` | duration | `6h30m` | `T` above, and the day the report scales volatility to. With any volatility form; every fundamental block must agree on it (one with `daily_volatility_pct` and none works to 6h30m). |
| `r_bar` | number | the starting price | Long-term mean, in price units. |
| `initial_value` | number | the starting price | Value at the start, in price units. |
| `reflection` | `NON_NEGATIVE` or `NONE` | `NON_NEGATIVE` | Whether the value is reflected at zero. With `NON_NEGATIVE`, a negative `r_bar` or `initial_value` is refused. |
| `jumps` | mapping | none | Jumps at random times, below (T-0073). |
| `stochastic_volatility` | mapping | a constant volatility | A volatility that varies over time, below (T-0073). |
| `factors` | mapping of names to loadings | none | Common factors the value loads on, below (T-0081). |

Exactly one of `sigma_s`, `sigma_s_bps`, and `daily_volatility_pct` is required. Every key but `reflection` and `session_length` also takes the `per_instrument` and `column` forms of [4.8](#48-parameter-forms).

The volatility is always the whole of it: jumps take part of its variance, and a varying volatility averages to it, so an instrument's volatility over a long run is the same with either block or without ([F-006](../features/006-fundamental-value/requirements.md) R-09 to R-11).

`fundamental.factors` (T-0081): named common factors, each one random walk shared by every instrument that loads on it, so that instruments move together, as the securities of a yield curve do ([F-006](../features/006-fundamental-value/requirements.md) R-12). A name is lower case, letters, digits and underscores. Each factor's value is the instrument's loading on it, signed:

| Key | Type | Meaning |
|-----|------|---------|
| `sigma_s` | number | The loading as a price a square root of a second. |
| `daily_volatility_pct` | number | The loading as a percentage of the starting price over the session, converted as the volatility's is. |

Exactly one is required; both take the `per_instrument` and `column` forms of [4.8](#48-parameter-forms), and a loading of zero is none. The factors are part of the volatility, as jumps are: the instrument's own process carries the volatility's variance less the sum of its loadings squared, and loadings that, with any jumps, carry more than the volatility are refused. Two instruments' moves over a second have the covariance of the sum, over the factors, of the products of their loadings.

```yaml
fundamental:
  daily_volatility_pct: { column: daily_volatility_pct }
  kappa: 0.0001
  factors:
    level: { daily_volatility_pct: { column: level_pct } }
    slope: { daily_volatility_pct: { column: slope_pct } }
```

`fundamental.jumps`, a Poisson process of jumps whose sizes are independent and centred on zero:

| Key | Type | Default | Meaning |
|-----|------|---------|---------|
| `rate_per_hour` * | number >= 0 | | How many arrive an hour of simulated time, on average. |
| `size` | number >= 0 | | The standard deviation of a jump, in price units. |
| `size_bps` | number >= 0 | | The same, in basis points of the starting price. |
| `variance_share` | number from 0 to 1 | | The share of the volatility's variance the jumps carry; a jump's standard deviation is then `sqrt(share × sigma_s² × 3600 / rate_per_hour)`. |
| `distribution` | `NORMAL` or `LAPLACE` | `NORMAL` | The distribution of the sizes. Laplace (double exponential) has an excess kurtosis of 3, so large jumps are commoner. |

Exactly one of `size`, `size_bps`, and `variance_share` is required. Jumps that would carry more variance than the volatility are refused, and so is a `variance_share` above zero with a rate of zero.

`fundamental.stochastic_volatility`, a volatility whose logarithm reverts to a level, as an Ornstein-Uhlenbeck process does:

| Key | Type | Default | Meaning |
|-----|------|---------|---------|
| `half_life` * | duration | | How long a departure of the volatility from its level takes to halve: its speed. |
| `volatility_of_volatility` * | number >= 0 | | The long-run standard deviation of the logarithm of the volatility around its level: 0.4 keeps it typically within a factor of 1.5 either way. |

The level is set so that the variance averages the volatility's square. The volatility is held for a fiftieth of `half_life`, at most 10 s, at a time. `rate_per_hour`, the sizes, and `volatility_of_volatility` take the `per_instrument` and `column` forms; `half_life` and `distribution` are one for every instrument. `validate --expand` writes jumps with `size` in price units.

### 4.4 `populations`

Each entry's key is the population's name.

| Key | Type | Default | Meaning |
|-----|------|---------|---------|
| `kind` * | `MarketMakerAgent`, `MomentumAgent`, `NoiseAgent`, `ValueAgent`, `RfqRequesterAgent`, `RfqDealerAgent` | | The agent kind. |
| `count` * | integer >= 1 | | Number of agents. |
| `instruments` * | `ALL`, `EXPLICIT([A, B])`, `WHERE(column=value)`, or a list of ids | | What the population trades. Every id must be declared, and none twice. `ALL` is the catalogue in file order. `WHERE(tier=Q)`, or `WHERE(tier=G\|S)` for several values, takes the rows of the instrument table whose column holds one of the values, in table order (T-0088); it needs a table with that column, and is refused if it selects nothing. |
| `instruments_per_agent` | integer >= 1 | all of them | Each agent trades this many of the population's instruments: agent `i` of `count` takes that many consecutive instruments from position `floor(i × n / count)` of the `n`, wrapping round. `count × instruments_per_agent` must cover the `n`, and it may not exceed `n`. Refused for `NoiseAgent`, whose agents are dealt one instrument each. |
| `parameters` * | mapping | | The kind's settings, below. |
| `private_signal` | mapping | | `ValueAgent`, `RfqRequesterAgent` and `RfqDealerAgent` only, and required for each. |
| `market_data` | mapping | | `depth`: integer 0 to 10, default 5. 0 is treated as 1. |
| `session_drops_per_hour` | number >= 0 | 0 | Built (T-0131). Mean drops of each agent's connection per hour of simulated time, at the arrivals of a Poisson process seeded from the scenario's seed (T-0131, [F-008](../features/008-running-a-scenario/requirements.md) R-15). Any kind. Above 0 needs the connector's reconnect on. |
| `phases` | mapping | unaware | How the agents act on the market's trading phases (T-0088, [F-005](../features/005-agent-behaviours/requirements.md) R-14). Without it they take every instrument to trade continuously. With it: `aware` (default `true`); `call_order_probability`, 0 to 1, default 0, a taker's chance, at an arrival in a call on which it would have traded, of an order for the auction; `call_order_type`, `LIMIT` (default) or `MARKET`; `extended_hours_activity`, 0 to 1, default 1, a taker's chance at an arrival in extended hours of acting at all. Refused, the whole block, for `RfqRequesterAgent` and `RfqDealerAgent`, which act on no phase. The last three are refused with `aware: false`, all three for a `MarketMakerAgent`, and the two call-order keys for a `NoiseAgent`, none of which acts on them. Written out by `--expand`. |

A parameter with a second key in its row may be given by either key, not both; see [4.8](#48-parameter-forms) for what the relative keys mean and for the `per_instrument` and `column` forms every such key takes. A parameter with a single key in its row takes one number for the whole population.

`MarketMakerAgent` parameters:

| Key | Relative key | Type | Default | Meaning |
|-----|--------------|------|---------|---------|
| `half_spread_ticks` * | `half_spread_bps` | integer >= 1 | | Distance from fair value to each quote. |
| `quote_size` * | `quote_notional` | integer >= 1 | | Size shown on each side. |
| `inventory_limit` * | `inventory_limit_notional` | integer >= 1 | | Position beyond which the side that adds to it is withdrawn. |
| `skew_lot_size` | `skew_lot_notional` | integer >= 1 | `quote_size` | Position that earns one step of skew. |
| `skew_ticks_per_lot` | `skew_bps_per_lot` | integer >= 0 | 1 | Ticks of skew per lot. |
| `max_skew_ticks` | `max_skew_bps` | integer >= 0 | `half_spread_ticks` | Cap on the skew. |
| `requote_interval` | | duration | `100ms` | Simulated time between periodic requotes. |
| `reference_prices` | | mapping of instrument id to number > 0 | each instrument's starting price | Price to quote around before the market offers one. Whole ticks. Only for instruments the population trades. |

`MomentumAgent` parameters:

| Key | Relative key | Type | Meaning |
|-----|--------------|------|---------|
| `short_window` * | | integer >= 1 | Samples in the short moving average. |
| `long_window` * | | integer >= 2 | Samples in the long one. Must be greater than `short_window`. |
| `order_size` * | `order_notional` | integer >= 1 | Size of each order. |
| `max_position` * | `max_position_notional` | integer >= 1 | Largest position to build. At least `order_size` in every instrument. |
| `wakeup_rate_hz` * | | number > 0 | Mean arrivals per simulated second. |

`NoiseAgent` parameters:

| Key | Relative key | Type | Default | Meaning |
|-----|--------------|------|---------|---------|
| `wakeup_rate_hz` * | | number > 0 | | Mean arrivals per simulated second. |
| `order_size` * | `order_notional` | integer >= 1 | | Size of each order. |
| `order_type` | | `MARKET` or `LIMIT` | `MARKET` | |
| `limit_price` | | number > 0 | the instrument's starting price | Only with `order_type: LIMIT`. Whole ticks. Takes the `per_instrument` and `column` forms. |
| `stop_after_wakeups` | | integer >= 0 | 0 | Arrivals after which the agent stops trading. 0 is never. |

`ValueAgent` parameters and `private_signal`:

| Block | Key | Relative key | Type | Meaning |
|-------|-----|--------------|------|---------|
| `parameters` | `threshold_ticks` * | `threshold_bps` | number >= 0 | How far the market must be from the estimate before the agent trades. Need not be whole. |
| | `order_size` * | `order_notional` | integer >= 1 | Size of each order. |
| | `max_position` * | `max_position_notional` | integer >= 1 | Largest position to build. At least `order_size` in every instrument. |
| | `wakeup_rate_hz` * | | number > 0 | Mean arrivals per simulated second. |
| `private_signal` | `sigma_n` * | `sigma_n_bps` | number >= 0 | Standard deviation of the observation noise, in price units. |
| | `observation_rate_hz` * | | number > 0 | Observations per simulated second. |

Every instrument a `ValueAgent` population trades must have a `fundamental` block.

`RfqRequesterAgent` parameters (T-0087, [F-005](../features/005-agent-behaviours/requirements.md) R-16), with `private_signal` as for `ValueAgent`:

| Key | Relative key | Type | Default | Meaning |
|-----|--------------|------|---------|---------|
| `request_rate_hz` * | | number > 0 | | Mean requests per simulated second, for the agent. |
| `order_size` * | `order_notional` | integer >= 1 | | Size of each request. |
| `max_position` * | `max_position_notional` | integer >= 1 | | Largest position to build. At least `order_size` in every instrument. |
| `max_cost_ticks` * | `max_cost_bps` | number >= 0 | | How far past its estimate of the value it accepts a price: above it buying, below it selling. |
| `quote_wait` | | duration | `3s` | Time after a request at which it chooses. |
| `quote_gather` | | duration | `200ms` | With no quote by `quote_wait`, the time after the first quote at which it chooses. |
| `request_timeout` | | duration | `10m` | Time after which a request the market has not ended is forgotten. Longer than `quote_wait`, and than the market's longest window, or than every window it sets (T-0129). |
| `status_wait` | | duration | `5s` | Built (T-0131). After its order-entry session comes back, how long it listens to the answers to its status requests before ending what was not reported open (T-0131, F-005 R-18). Shorter than `request_timeout`. |
| `list_share` | | 0 to 1 | 0 | T-0119 (F-005 R-19). Chance that an arrival sends a list rather than a single request. 0 sends none. |
| `list_lines_min`, `list_lines_max` | | integer 2 to 100 | 5, 15 | T-0119. The bounds of a list's length, drawn uniformly; the minimum at most the maximum. Only with `list_share`. |
| `list_quote_wait` | | duration | `quote_wait` | T-0119. Time after a list at which it chooses on each line. Shorter than `request_timeout`. Only with `list_share`. |
| `list_order_size` | `list_order_notional` | integer >= 1 | `order_size` | T-0119. Size of each line of a list, per instrument. At most `max_position` in every instrument. Only with `list_share`. |
| `panel_size` | | integer >= 1 | none | Built, T-0122 (F-005 R-20, F-007 R-14). Every dealer agent must trade every instrument the population asks about; with lists, `list_lines_max` × (86 + 34 × the most `dealers_per_request_max`) at most 14,336 bytes. The dealers in each client's panel, drawn from the scenario's `RfqDealerAgent` agents; with it each request names the dealers it asks, without it none. At most the dealer agents, at least every `dealers_per_request_max`. Every dealer agent needs a party id (5.2). |
| `panel_concentration` | | number 0 to 10 | 0 | T-0122. The panel dealer of rank *r* weighs 1 / *r*^this. Only with `panel_size`. |
| `record_weight` | | number 0 to 10 | 1 | T-0122. A dealer's weight is also its record with the client, (credit + 1) / (invitations + 2), to this power. Only with `panel_size`. |
| `dealers_per_request_min`, `dealers_per_request_max` | | integer >= 1, per instrument (forms of 4.8, rounded) | 3, 5 | T-0122. How many dealers a request asks, drawn uniformly, at most `panel_size`; a list from the lowest of each over its lines. Only with `panel_size`. |
| `two_way_share` | | 0 to 1 | 0 | Built, T-0124 (F-005 R-21, F-007 R-15). Chance a single request is two-way at the reference size and bid-offer. 0 asks none. |
| `two_way_reference_size` | | integer >= 1 | | T-0124. The size, in the instruments' units, `two_way_share` is for, the same for every instrument: so a population's instruments should share a unit, as one asset class's do. Required where `two_way_share` is above 0. |
| `two_way_reference_bid_offer_bps` | | number > 0 | | T-0124. The bid-offer, bp of price, `two_way_share` is for. Required where `two_way_share` is above 0. |
| `two_way_size_power`, `two_way_bid_offer_power` | | number 0 to 4 | 1, 1 | T-0124. The chance rises as (size / reference) and (bid-offer / reference) to these powers, capped at 1. Only where `two_way_share` is above 0. |
| `bid_offer_bps` | | number > 0, per instrument (forms of 4.8) | | T-0124. The instrument's typical bid-offer to a client, bp of price, from the table. Required where `two_way_share` or `counter_share` (T-0121) is above 0, refused otherwise. |
| `counter_share` | | 0 to 1 | 0 | T-0121 (F-005 R-22, F-007 R-16). Chance it counters a best quote past its limit within its margin, at the reference size and bid-offer. 0 sends none. |
| `counter_reference_size` | | integer >= 1 | | T-0121. The size `counter_share` is for, the same for every instrument, as `two_way_reference_size`. Required where `counter_share` is above 0. |
| `counter_reference_bid_offer_bps` | | number > 0 | | T-0121. The bid-offer, bp of price, `counter_share` is for. Required where `counter_share` is above 0. |
| `counter_size_power`, `counter_bid_offer_power` | | number 0 to 4 | 1, 1 | T-0121. The chance rises as (size / reference) and (bid-offer / reference) to these powers, capped at 1; the size is the request's, or the line's. Only where `counter_share` is above 0. |
| `counter_margin_ticks` | `counter_margin_bps` | number > 0, per instrument (forms of 4.8) | | T-0121. How far past its limit a best quote may be for it to counter. Required where `counter_share` is above 0, refused otherwise. |
| `counter_fraction` | | number from 0, below 1 | 0.5 | T-0121. Where its counter's price lies, from its limit (0) towards the quote. Only where `counter_share` is above 0. |
| `response_window` | | duration > 0 | none | T-0129 (F-005 R-24, F-007 R-18). The window it gives dealers on a single request at the reference size and bid-offer, sent as `ExpireTime`; it chooses at its end, in place of `quote_wait`, which is refused beside it. Absent, it sends none. |
| `response_window_reference_size` | | integer >= 1 | | T-0129. The size `response_window` is for, the same for every instrument. Required where `response_window_size_power` is above 0. |
| `response_window_reference_bid_offer_bps` | | number > 0 | | T-0129. The bid-offer, bp of price, `response_window` is for. Required where `response_window_bid_offer_power` is above 0, as `bid_offer_bps` then is. |
| `response_window_size_power`, `response_window_bid_offer_power` | | number 0 to 4 | 0, 0 | T-0129. The window is `response_window` × (size / reference) and × (bid-offer / reference) to these powers, to the millisecond. Only with `response_window`. |
| `list_response_window` | | duration > 0 | none | T-0129. The window it gives dealers on every line of a list, sent as `ExpireTime`; it chooses at its end, in place of `list_quote_wait`, which is refused beside it. Only with `list_share`. |

`RfqDealerAgent` parameters (R-17), with `private_signal` as for `ValueAgent`:

| Key | Relative key | Type | Default | Meaning |
|-----|--------------|------|---------|---------|
| `half_spread_ticks` * | `half_spread_bps` | number > 0 | | Distance from its estimate to its quote, for a request of `reference_size`. Need not be whole. |
| `reference_size` * | `reference_notional` | integer >= 1 | | The size the half spread is for, and the size taken for a request whose size is hidden. |
| `inventory_limit` * | `inventory_limit_notional` | integer >= 1 | | Position past which it does not trade. At least `reference_size`. |
| `size_premium` | | number >= 0 | 0 | Share of the half spread added per `reference_size` beyond the first. |
| `skew_lot_size` | `skew_lot_notional` | integer >= 1 | `reference_size` | Position that earns `skew_ticks_per_lot` of skew. |
| `skew_ticks_per_lot` | `skew_bps_per_lot` | number >= 0 | 0 | Skew per lot, lowering its prices when long, raising them when short. |
| `max_skew_ticks` | `max_skew_bps` | number >= 0 | `half_spread_ticks` | Cap on the skew. |
| `requote_threshold_ticks` | `requote_threshold_bps` | number > 0 | `half_spread_ticks` | How far its price must move before it revises a live quote. |
| `pass_probability` | | 0 to 1 | 0 | Chance it passes on an invitation it could answer. |
| `response_time` | | duration | `500ms` | Mean of the exponential delay before it quotes. |
| `learning_rate` | | 0 to 1 | 0 | Share by which a win widens, and a loss narrows, its spread multiplier. 0 is no learning. |
| `spread_multiplier_min`, `spread_multiplier_max` | | number > 0 | 0.5, 2 | Bounds on the multiplier, which starts at 1. Min at most 1, max at least 1. |
| `request_timeout` | | duration | `10m` | Time after which an invitation the market has not ended is forgotten. |
| `status_wait` | | duration | `5s` | Built (T-0131). As the requester's (F-005 R-18). Shorter than `request_timeout`. |
| `list_pass_probability` | | 0 to 1 | `pass_probability` | T-0119 (F-005 R-19). Chance it passes on a list's line it could answer. |
| `list_response_time` | | duration | `response_time` | T-0119. Mean of the exponential delay before it quotes a list's line. |
| `two_way_premium` | | number >= 0 | none | Built, T-0124 (F-005 R-21, F-007 R-15). With it, it quotes a two-way invitation on both sides, each side's half spread wider than its one-way quote's by this share; without it, it declines one. |
| `counter_min_edge_ticks` | `counter_min_edge_bps` | number >= 0, per instrument (forms of 4.8) | none | T-0121 (F-005 R-22, F-007 R-16). Its limit for a counter: the least distance from its estimate, shifted by its skew, at which it accepts one. Without it, it declines every counter. |
| `counter_requote_probability` | | 0 to 1 | 0.5 | T-0121. Chance it re-quotes at its limit a counter it does not accept, rather than declining it. Only with `counter_min_edge`. |
| `cover_weight` | | 0 to 1 | 1 | T-0123 (F-005 R-23, F-007 R-17). Share of `learning_rate` by which being told it was the cover (`QuoteRespType` 4) narrows its spread multiplier; traded away (5) narrows it by the whole rate. Only with `learning_rate` above 0. |
| `price_weight` | | 0 to 1 | 0 | T-0123. Where a cover or traded away carries the traded price (`Price`, 44), the share of the way it moves its multiplier towards the one that would have quoted a tick inside that price; 0 ignores the price. Only with `learning_rate` above 0. |
| `quote_life` | | duration > 0 | none | T-0129 (F-005 R-24, F-007 R-18). How long each quote it sends is good after the invitation's window ends (after the quote, where the invitation gives no window, or the window has passed), sent as `ValidUntilTime`. Absent, it sends none. |
| `list_quote_life` | | duration > 0 | `quote_life` | T-0129. The same for a list's line. |

Every instrument an RFQ population trades must have a `fundamental` block. An RFQ agent subscribes to no market data, so `market_data` is refused for it.

### 4.5 Durations

One or more parts written without spaces, each a number and a unit: `100ms`, `30s`, `6h30m`, `7d`, `1.5s`. Units are `ns`, `us`, `ms`, `s`, `m`, `h`, `d`. The total must be greater than zero.

### 4.6 Prices and ticks

| Written in price units, divided by `tick_size` | Must come to a whole positive number of ticks |
|------------------------------------------------|-----------------------------------------------|
| `starting_price` | Yes |
| `fundamental.r_bar` | Only when it supplies the starting price |
| `fundamental.initial_value`, `fundamental.sigma_s` | No |
| `reference_prices` values | Yes |
| `limit_price` | Yes |
| `private_signal.sigma_n` | No |
| A table's `price` column | Yes |

Keys whose names end in `_ticks` are already in ticks. A price is divided by the tick size in decimal, as written, so that `230.00` at a tick of `0.01` is exactly 23000 ticks.

### 4.7 Example

This scenario is a test resource (`simulator-config/src/test/resources/scenarios/two-instruments.yaml`).

```yaml
schema_version: 1
scenario:
  id: two-instruments
  description: "Every kind, two instruments at different prices"
  duration: "6h30m"
  seed: 42
instruments:
  - id: AAPL
    starting_price: 100
    fundamental: { r_bar: 130, kappa: 0.5, sigma_s: 1.0 }
  - id: MSFT
    tick_size: 0.05
    starting_price: 20.00
    fundamental:
      r_bar: 18.50
      kappa: 0.25
      sigma_s: 0.10
      initial_value: 19.00
      reflection: NONE
populations:
  makers:
    kind: MarketMakerAgent
    count: 2
    instruments: ALL
    parameters:
      half_spread_ticks: 2
      quote_size: 100
      inventory_limit: 5000
  value_traders:
    kind: ValueAgent
    count: 3
    instruments: [MSFT, AAPL]
    parameters: { threshold_ticks: 2, order_size: 40, max_position: 2000, wakeup_rate_hz: 10 }
    private_signal: { sigma_n: 2.0, observation_rate_hz: 5 }
    market_data: { depth: 0 }
  momentum:
    kind: MomentumAgent
    count: 1
    instruments: EXPLICIT([AAPL])
    parameters: { short_window: 3, long_window: 8, order_size: 30, max_position: 300, wakeup_rate_hz: 10 }
  noise:
    kind: NoiseAgent
    count: 4
    instruments: EXPLICIT([AAPL, MSFT])
    parameters: { wakeup_rate_hz: 0.5, order_size: 10, order_type: LIMIT, stop_after_wakeups: 20 }
```

It declares ten agents, in this order: `makers[0..1]`, `value_traders[0..2]`, `momentum[0]`, `noise[0..3]`. MSFT's starting price of 20.00 at a tick of 0.05 is 400 ticks.

### 4.8 Parameter forms

A parameter in a "Relative key" column, and the keys of `fundamental`, may differ from one instrument to the next. Each is expanded when the scenario is loaded to one value per instrument, in ticks or shares, so that what runs is the same as a scenario written out with those values ([F-010](../features/010-scenario-bundles/requirements.md) R-04).

| Key ends in | Unit of the value | For each instrument, with price `P` in ticks |
|-------------|-------------------|----------------------------------------------|
| `_ticks`, or a size with no suffix | ticks, or shares | the value |
| `_bps` | basis points of price | `P × value / 10 000` ticks |
| `_notional` | an amount of money | `value / (P × tick_size)` shares, or `value / (P × tick_size / 100)` units of face value for `price_basis: PERCENT_OF_PAR` |
| `_pct` | percent | as the key says (`daily_volatility_pct`, [4.3](#43-instruments)) |
| none, a price (`sigma_n`, `limit_price`, `r_bar`, `initial_value`, `sigma_s`) | price units | `value / tick_size` ticks |

Each key's value may be written in three ways:

| Form | Example | Meaning |
|------|---------|---------|
| A number | `half_spread_bps: 1.5` | The same value for every instrument. |
| `per_instrument` | `half_spread_ticks: { per_instrument: { AAPL: 3, MSFT: 5 } }` | A value for each instrument the population trades: every one, and no other. |
| `column` | `half_spread_bps: { column: spread_bps, times: 0.5 }` | The instrument's figure in that column of the table ([4.9](#49-instrument-tables)), times `times` (default 1). Only when the instruments come from a table. |

Rounding applies to a value that is computed: from `_bps`, `_notional`, or a `column`. A whole number of ticks is rounded to the nearest tick and is at least the parameter's minimum (one tick, or zero for the skew settings). A size is rounded to the nearest multiple of the instrument's `lot_size`, and is at least one lot. A number written in the file is not rounded, and must already be whole where the parameter is. `threshold_ticks`, `sigma_n`, and the fundamental's figures need not be whole and are not rounded.

Two keys of one parameter, a `column` without a table, a column the table lacks, a row whose figure in the column is not a number, and a `per_instrument` that misses or adds an instrument are each refused, naming the parameter, and the row where there is one. A form on a parameter that takes one number for the population, such as `wakeup_rate_hz: { column: x }`, is refused.

### 4.9 Instrument tables

`instruments` may name a CSV file in place of a list. Every row of the table is an instrument of the scenario, in the table's order.

```yaml
instruments:
  table: instruments.csv          # read from beside the scenario file
  tick_size: 0.01
  lot_size: 1
  asset_class: EQUITY
  fundamental: { kappa: 0.0001, daily_volatility_pct: { column: daily_volatility_pct } }
```

| Key | Type | Default | Meaning |
|-----|------|---------|---------|
| `table` * | file name | | The CSV file, relative to the scenario file's directory. A scenario given as text, not read from a file, cannot have one. |
| `tick_size`, `lot_size`, `asset_class`, `price_basis` | as in [4.3](#43-instruments) | as in 4.3 | The same for every instrument of the table. |
| `fundamental` | mapping, as in [4.3](#43-instruments) | no process | One block for every instrument, its values relative to each instrument's price or read from its row. |

The file has a header row. `symbol` and `price` are required columns: `symbol` is the instrument's id, and `price` its starting price, a whole number of ticks. Every other column is a figure a parameter may read with `column`, and need not be a number unless one does. Blank lines and lines starting with `#` are ignored, so the file can say where its figures came from. A field may be in double quotes, and a quote inside one is written twice.

A missing header or required column, a row with the wrong number of fields, a repeated symbol, a row with no symbol, and a price that is not a number or not a whole number of ticks are each refused, naming the line.

## 5. `deployment.yaml`

Says **where it runs**. The authority is [`simulator-config/src/main/resources/schemas/deployment.schema.json`](../../../simulator-config/src/main/resources/schemas/deployment.schema.json) and the further checks in `DeploymentLoader` and `Deployment.sessionNames`.

Sources: [ADR-009](decisions/009-scenario-configuration-model.md), [F-009](../features/009-deployment-configuration/requirements.md).

### 5.1 Keys

Unknown keys are refused. Keys marked * are required.

| Block | Key | Type | Default | Meaning |
|-------|-----|------|---------|---------|
| top level | `schema_version` * | `1` | | |
| | `deployment` * | mapping | | |
| `deployment` | `topology` | `A` | `A` | One process. `B` and `C` are refused. |
| | `sessions` | mapping | all defaults | |
| | `market` * | mapping | | |
| `deployment.sessions` | `mode` | `split` or `shared` | `split` | Two sessions per agent, or one. |
| | `heartbeat_interval` | duration, whole seconds, `1s` to `3600s` | `30s` | The `HeartBtInt` (108) every session proposes in its Logon. |
| | `status_requests` | `order_entry`, `market_data` or `none` | `order_entry` | The session that carries each agent's `SecurityStatusRequest`s ([2.10a](#210a-securitystatus-35f-in)), or none: the agent then hears only what the market sends unasked. In shared mode the one session carries them unless `none`. |
| | `status_request_type` | `subscribe` or `snapshot` | `subscribe` | What those requests ask for: `subscribe` sends `SubscriptionRequestType` (263) `1`, where each instrument stands and every change after; `snapshot` sends `0` every time, for a venue that refuses a subscription ([2.10a](#210a-securitystatus-35f-in)). |
| | `name_pattern` | text | `SIM_AGENT{n}` | Rule for an agent with no name of its own. |
| | `first_number` | integer >= 0 | 1 | The first agent's `{n}`. |
| | `names` | list of `{ population, index, name, party_id }` | empty | Names for individual agents. `index` is an integer >= 0. `party_id` (Built, T-0122, F-009 R-10), optional, at most 16 letters, digits, `_`, `-` and `.`: the id the market knows the agent's firm by, for a market not launched; refused with `launch`. |
| `deployment.market` | `connect_to` | mapping | | The address of a market already running. Exactly one of `connect_to` and `launch`. |
| | `launch` | mapping | | How the simulator starts the market itself ([F-010](../features/010-scenario-bundles/requirements.md) R-05). Exactly one of `connect_to` and `launch`. |
| | `market_data_requests` | `per-instrument` or `combined` | `per-instrument` | See [2.5](#25-marketdatarequest-35v-out). |
| | `unreachable_limit` | duration | `60s` | How long a run goes on, of wall-clock time, with no agent holding its sessions with the market, before it fails ([6.3](#63-what-run-does) step 6, F-008 R-14). |
| `deployment.protocols` | `order_entry` | `{ protocol, <settings> }` | `{ protocol: fix-4.4 }` | Every population's order-entry protocol, unless it says otherwise (Built, T-0136, F-009 R-11). Order entry: `fix-4.4`, which takes no settings; or `fixp-1.1` ([2.14](#214-fixp-11-order-entry-with-sbe-application-messages), Built, T-0138), which takes `application` (required: `oe-sbe-v1`) and `keepalive_interval` (whole milliseconds, `100ms` to `1h`, default `10s`). |
| | `market_data` | `{ protocol, requests }` | `{ protocol: fix-4.4 }` | Every population's market-data protocol: `fix-4.4` (2.1 to 2.10a) or `fix-5.0sp2` ([2.13](#213-fix-50-sp2-market-data-over-fixt11)). `requests`, `per-instrument` or `combined`, is as `market.market_data_requests`, for these agents; without it, that key's value. |
| | `populations` | list of `{ population, order_entry, market_data }` | empty | A population's own protocols, for either role or both; a role given replaces the default for it whole. A population the scenario lacks, or listed twice, is refused; in shared mode a population's two protocols must be the same. |
| `deployment.market.connect_to` | `host` * | text | | |
| | `port_a` * | integer 1 to 65535 | | FIX order entry. In shared mode, the one port. |
| | `port_b` | integer 1 to 65535 | | FIX market data. Required in split mode, refused in shared mode. |
| | `port_fixp` | integer 1 to 65535 | | Binary order entry, FIXP 1.1 (Built, T-0138). Required when a population's order entry is `fixp-1.1`, refused otherwise; differs from `port_a` and `port_b`. |
| | `comp_id` | text | `MARKET` | The market's CompID. |
| `deployment.market.launch` | `jar` | path | | The market's executable jar. Exactly one of `jar` and `release`. |
| | `release` | three numbers, `0.1.27` | | A release of the market, whose jar `com.soliscode:market-app:<release>:jar:boot` is taken from the local Maven repository (`maven.repo.local`, or `~/.m2/repository`). |
| | `settings` | path | `market.yaml` | The market's own settings, passed through ([F-010](../features/010-scenario-bundles/requirements.md) R-06). In a bundle, only the bundle's `market.yaml`. |
| | `ready_timeout` | duration | `60s` | How long the market has to write its readiness file. |
| | `stop_timeout` | duration | `30s` | How long the market has to exit after `SIGTERM`, before it is killed. |
| | `heap` | `<n>m` or `<n>g` | `1g` | The market's `-Xmx`. |
| | `comp_id` | text | `MARKET` | The CompID the market answers to. |
| | `ports` | `{ order_entry, market_data, fixp }`, integers 1 to 65535, different; `fixp` (Built, T-0138) only when a population's order entry is `fixp-1.1` | chosen by the market | The market's FIX ports. Without them, and always for its drop-copy and HTTP ports, the market is given 0 and chooses a free port, which its readiness file reports (market release 0.1.18). |

A protocol the build lacks for its role, and a setting the protocol does not take, are refused at their place, naming the protocols the build has. Beside a population on `fixp-1.1` (Built, T-0138, F-009 R-11) these are refused too, naming the population: an RFQ kind; `sessions.status_requests` `order_entry`, given or by default; a symbol of its instruments over 16 characters (any instrument's, for a launched market); a tick of more than 9 decimals; shared mode. A launched market is on this machine (`127.0.0.1`) and needs `sessions.mode: split`. Relative paths are relative to the deployment file's directory. `deployment.controller` and `deployment.processes` are refused, each with a message saying it is not supported in this version.

### 5.2 Session names

Every agent the scenario asks for gets one name. It is the agent's id and the stem of its FIX `SenderCompID`s.

1. Agents are taken in the scenario's order: populations in file order, each by index from 0.
2. An agent listed under `names` takes that name.
3. Any other agent takes `name_pattern` with its placeholders filled in:

| Placeholder | Stands for |
|-------------|------------|
| `{n}` | `first_number` plus the agent's position in the whole scenario. It counts every agent, named or not. |
| `{population}` | The agent's population name. |
| `{index}` | The agent's index in its population. |

A name, and a pattern once its placeholders are filled, may contain only letters, digits, `_`, `-`, and `.`.

A deployment is checked against the scenario it is paired with, and refused if `names` mentions a population the scenario lacks or an index beyond its count, if one agent is named twice, or if two agents would end up with the same name.

**Party ids** (Built, T-0122, F-009 R-10). An agent's party id is its `party_id`, if given; else, for a launched market, its position in the scenario's order from 1, the firm id the simulator writes for it (5.5); else none. Two agents with one party id are refused, and so is a scenario whose requesters have a `panel_size` with a dealer agent that has none.

### 5.3 In a bundle

A deployment in a scenario bundle ([F-010](../features/010-scenario-bundles/requirements.md) R-02) has the same keys. It is checked against the bundle's scenario when the bundle is loaded, as `validate` checks a scenario and a deployment given together, and the problems are reported with the bundle's others. A `launch` in a bundle takes its jar relative to the bundle, and its settings can only be the bundle's `market.yaml`, which may hold only a `market:` mapping, a `left-out:` mapping, an `each-instrument:` mapping and a `by-instrument:` mapping, and may not set what the simulator derives: `instruments`, `firms`, `sessions.list`, `sessions.acceptor-comp-id`, `md-fix.dialects` (T-0136), the order-entry, market-data, and drop-copy ports, `readiness-file`, `work-dir`, `clock.rate`, and (Built, T-0138) `order-entry.fixp.enabled` and `order-entry.fixp.port`. With binary order entry on, `left-out:` may not cover a `market.order-entry.fixp.*` setting.

**Spellings** (Built, T-0153). A derived setting is refused in every spelling the market binds to it, not only in the market's own. The market binds keys with Spring Boot's relaxed binding, and the simulator decides with the same class, Spring Boot's `ConfigurationPropertyName`, from the Spring Boot the build pins to the market's. Each key of `market.yaml` is flattened as Spring's YAML loader flattens it (nested keys joined with dots, a key beginning `[` added without one), read with `ConfigurationPropertyName.adapt`, and refused if it is a derived setting or lies under one. In Spring Boot 4.1.1:
- an element's case, and every character but ASCII letters and digits, are ignored: `mdFix`, `md_fix`, `MD-FIX` and `md~fix` are `md-fix`. One exception: a `]` inside an element of lower-case letters, digits and dashes stops it binding (`c]lock`, `[md]fix`);
- a bracketed element binds only when its text is exactly the element's letters and digits, in lower case: `[mdfix]` and `md-fix[dialects]` bind, `[md-fix]` and `[INSTRUMENTS]` do not;
- a dot does not stand for a dash: `md.fix.dialects` is three elements, and binds to nothing derived.

Each spelling other than the market's own is refused once, at the derived setting's depth, as the file writes it, however many keys lie under it:

```
market.mdFix.dialects: the market reads it as market.md-fix.dialects, which the simulator writes, from the deployment's market-data protocol for each population (T-0136); remove it
```

The market's own spelling keeps its refusal (`market.md-fix.dialects: the simulator writes it, from …; remove it`). The same holds for the fields `each-instrument:` and `by-instrument:` may not set (`each-instrument.Tick: the market reads it as tick, which the simulator writes, from the scenario's tick_size; remove it`), and for `market.clock.anchor` beside a moved clock. `market.clock.start` and `offset` are read by the simulator, which anchors the clock from them (below). Written other than nested under `clock:` in the market's spelling (`Clock: { Start: … }`, or `clock.start:` as one key), each is refused with how to write it:

```
market.Clock.Start: the market reads it as market.clock.start, which the simulator reads to anchor the market's clock; write it as clock: start: under market:
market.clock.start: written as one key, which the market reads but the simulator does not; the simulator reads it to anchor the market's clock; write it as clock: start: under market:
```

The second line is for the market's spelling written as one dotted key. A bracketed key is printed as the file's keys flatten it, without a dot before the bracket (`market[mdfix].dialects`).

A top-level part other than the four is refused as before, `MARKET:` among them, which the market would read as `market:`.

`each-instrument:` (T-0080) holds settings, in the market's own keys for an instrument, that go into every instrument the simulator writes (5.5): a trading schedule or a price band, for example. It may not set the fields the simulator writes from the scenario (`id`, `symbol`, `tick`, `lowest-price`, `highest-price`, `min-qty`, `max-qty`, `lot-size`, `price-basis`, `shard`), and it is not checked against the release's list of settings, which lists `market.instruments` as one setting: the market checks it as it starts.

`by-instrument:` (T-0081) holds settings for one instrument, by its symbol, in the market's own keys, which go into that instrument after `each-instrument:`'s: reference data such as a bond's coupon and maturity, for example. It may not set the fields the simulator writes, as `each-instrument:` may not, and a symbol the scenario does not list is refused by `validate` and `up`.

**The market's clock** (T-0080). A `market.yaml` that moves the market's clock, with `market.clock.start` (an ISO-8601 instant) or `market.clock.offset` (a duration, ISO-8601 or the short form `-6h`), may not set `market.clock.anchor`: the simulator writes it, as the moment it writes the market's configuration, and from it knows how far the market's clock is from the machine's. It stamps every order's `TransactTime` (60) in the market's time, for a market that checks it against its own clock, as FIX allows. Releases 0.1.23 and 0.1.24 do not: they replace an order's `TransactTime` with their own time, so their check of it never refuses one (M-20). `market.clock.rate` is the simulator's to write (T-0081): the scenario's `time_rate`, 1 unless it is `ACCELERATED`, so that the market's time runs as fast as the simulator's; the market's clock then reads `start` (or the anchor plus `offset`) at the anchor and runs at the rate, and orders are stamped in it. An `ACCELERATED` scenario's `market.yaml` must move the clock, so that it says where the market's time starts. Refused: a `start` that is not an instant, an `offset` that is not a duration, an `anchor` beside either, a `rate`, and an accelerated scenario whose clock is not moved. A clock not moved leaves the anchor to `market.yaml` like any other setting.

### 5.4 A launched market's settings

A bundle whose deployment launches the market sets every setting the launched release lists ([F-010](../features/010-scenario-bundles/requirements.md) R-06a). The list is `META-INF/market-settings.json` in the market's jar (market release 0.1.22 on); the simulator reads it from the jar the launch names. Each listed key is either given a value under `market:`, written by the simulator (5.5, item 2), or named under `left-out:` with the reason:

```yaml
market:
  trading-schedule:
    mode: "CONTINUOUS"
  market-data:
    depth: 10
left-out:
  market.cluster.*: Only a ROLE_DRIVEN market reads these; this one is SINGLE_PROCESS.
  market.clock.start: Unset, the venue time is the machine's.
```

| Under `left-out:` | Means |
|-------------------|-------|
| a key, as the list writes it (`{n}` included) | that setting |
| a prefix ending `.*` | every setting under it; one given a value under `market:` is still set |

The value is the reason, as text, and may not be empty. Refused: a listed setting neither set nor left out (the refusal gives the release's default); a key under `market:` the release does not list, and one set to null; a name under `left-out:` that covers no listed setting; a key both set and named. A list's or a mapping's whole value is one setting. A jar without the list is refused, since nothing can be checked. `left-out:` is not passed to the market. A bundle that connects to a market already running is not checked.

### 5.5 The market's configuration

What a launched market is started with, written by `MarketConfiguration` in `simulator-app`, the one class that knows the market's format, to `market.yml` in the run directory, and passed with `--spring.config.additional-location`. Two parts, and nothing else (until T-0079 a layer of the simulator's own defaults came first: the market's feature catalog, continuous trading, and the risk limits, which NASDAQ Mini's `market.yaml` now sets):

1. The bundle's `market.yaml`'s `market:` mapping (5.4).
2. What the simulator derives: one instrument per scenario instrument, ids from 1 in the scenario's order, `tick` and `lowest-price` the instrument's `tick_size` as written, and `highest-price` 10^8 ticks, each a decimal string (release 0.1.24's keys; a tick with more than the 9 decimals the market holds prices to is refused by `validate` and `up`), `min-qty` and `lot-size` the instrument's lot, `max-qty` 10^12, `price-basis` the scenario's, `shard` 0, and whatever `market.yaml`'s `each-instrument:` and `by-instrument:` give (5.4); `clock.rate`, the scenario's time rate, and `clock.anchor`, the moment it writes the file, when `market.yaml` moves the clock (5.4); one firm per agent, named and numbered in the scenario's order, with the order-entry session `<agent>.OE`, which, when the scenario has an `RfqRequesterAgent` or `RfqDealerAgent` population, has (#116) `rfq-role` `DEALER` for an `RfqDealerAgent` and `REQUESTER` for every other agent (#116; without one, no role, the market's `BOTH`); a market-data session `<agent>.MD` per agent, and in `md-fix.dialects` each bound to the market's dialect for its population's market-data protocol, `fix.4.4.standard` for `fix-4.4` and `fix.5.0sp2.standard` for `fix-5.0sp2` (T-0136); (Built, T-0138) `order-entry.fixp.enabled`, true when a population's order entry is `fixp-1.1` and false otherwise, with `order-entry.fixp.port`, the deployment's or 0, when true, and each such agent's order-entry session written with `protocol` `FIXP` and without `heartbeat-interval` or `rfq-role`, the market's binary port then read from the readiness file's `fixp-port`; the acceptor's CompID; the four ports, each the deployment's or 0 for the market to choose; the readiness file and work directory under the run directory's `venue/`; and `server.port`.

Every string is written quoted, since the market reads YAML 1.1, in which some ticker symbols are booleans. `validate --market-config` prints it as the market is given it, with 0 for the ports the market chooses.

### 5.6 Example

For a market on the local machine whose sessions are `DESK1.OE`, `DESK1.MD`, and so on, with one market maker on a session of its own name. It fits the scenario in [4.7](#47-example), whose market-maker population is called `makers` (adapted from [F-009](../features/009-deployment-configuration/requirements.md)):

```yaml
schema_version: 1
deployment:
  topology: A
  sessions:
    mode: split
    name_pattern: "DESK{n}"
    names:
      - { population: makers, index: 0, name: MM-PRIMARY }
  market:
    connect_to: { host: 127.0.0.1, port_a: 9876, port_b: 9877 }
    market_data_requests: combined
```

With the `value_traders` population's market data on FIX 5.0 SP2, one request per instrument, and every other population's on FIX 4.4 (T-0136), the deployment adds:

```yaml
  protocols:
    populations:
      - population: value_traders
        market_data: { protocol: fix-5.0sp2, requests: per-instrument }
```

## 6. Command line

Class `com.soliscode.simulator.cli.SimulatorMain`, module `simulator-cli`. There is no installed `simulator` script: the command is run as a class. From the repository root, after `mvn install`:

```
mvn -q -pl simulator-cli exec:java -Dexec.mainClass=com.soliscode.simulator.cli.SimulatorMain \
    -Dexec.args="validate path/to/scenario.yaml"
```

Sources: [F-008](../features/008-running-a-scenario/requirements.md), [F-009](../features/009-deployment-configuration/requirements.md) R-08.

### 6.1 Commands

```
simulator validate <scenario.yaml> [<deployment.yaml>] [--expand]
simulator validate <bundle directory> [--expand] [--market-config]
simulator up <bundle directory> [--step-ms <n>] [--runs <dir>]
simulator serve [--port <n>] [--bundles <dir>] [--runs <dir>] [--step-ms <n>]
simulator run <scenario.yaml> <deployment.yaml> [--step-ms <n>] [--runs <dir>] [--report-every <d>]
simulator run <scenario.yaml> --host <host> --oe-port <port> --md-port <port>
              [--market-comp-id <id>] [--session-prefix <text>] [--first-session <n>]
              [--md-requests per-instrument|combined] [--step-ms <n>]
```

| Command | Does |
|---------|------|
| `validate <scenario>` | Loads the scenario and reports every problem. Connects to nothing. |
| `validate <scenario> <deployment>` | Loads both, reports problems in both together, and checks that the deployment fits the scenario. Connects to nothing. |
| `validate <bundle directory>` | Loads a scenario bundle ([F-010](../features/010-scenario-bundles/requirements.md) R-02): every file of it, checked against each other, with every problem in every file reported together. Connects to nothing. |
| `up <bundle directory>` | Runs a bundle from nothing to nothing ([F-010](../features/010-scenario-bundles/requirements.md) R-07): starts the market if the deployment launches it, runs the scenario, and stops everything it started. See [6.6](#66-what-up-does). |
| `serve` | Runs the orchestrator service the admin interface talks to ([6.7](#67-the-orchestrator-services-http-api)), until interrupted; then stops every run it holds. `--port` (default 8095, 0 for any free port) on 127.0.0.1, `--bundles` the directory whose bundles it may run (default `scenarios`), `--runs` and `--step-ms` as for `up`. Prints one line with its address when listening. |
| `run <scenario> <deployment>` | Runs the scenario against the market the deployment names. |
| `run <scenario> --host ... --oe-port ... --md-port ...` | Runs the scenario with split sessions to the given address, agents named by prefix and running number. |

`validate` takes `--expand`, which also prints the scenario written out in full, and, for a bundle that launches the market, `--market-config`, which also prints the market's configuration ([5.5](#55-the-markets-configuration), [6.4](#64-output)). A bundle directory is given alone. `run` takes one or two files, not a bundle, and the options that describe a market cannot be combined with a deployment file. `up` takes one bundle directory, `--step-ms`, and `--runs <dir>` (default `runs`), where its run directory is made.

`run` and `up` need the JVM flags of [F-008](../features/008-running-a-scenario/requirements.md)'s Configuration; under `exec:java` they go in `MAVEN_OPTS`.

### 6.2 Options of `run`

| Option | Default | Range | Meaning | With a deployment file |
|--------|---------|-------|---------|------------------------|
| `--host` | required | | The market's host. | Refused |
| `--oe-port` | required | 1 to 65535 | FIX order-entry port. | Refused |
| `--md-port` | required | 1 to 65535 | FIX market-data port. | Refused |
| `--market-comp-id` | `MARKET` | | The market's CompID. | Refused |
| `--session-prefix` | `SIM_AGENT` | not blank | Agents are named this plus a number: `SIM_AGENT1`, `SIM_AGENT2`. | Refused |
| `--first-session` | 1 | 0 or more | The first agent's number. | Refused |
| `--md-requests` | `per-instrument` | `per-instrument`, `combined` | How a multi-instrument subscription is requested. | Refused |
| `--step-ms` | 50 | 1 to 60000 | Simulated time per pacing step, in milliseconds. | Allowed |
| `--runs` | `runs` | | Where the run's directory, holding its report, is made. | Allowed |
| `--report-every` | `5m` | a positive duration | Simulated time between reports ([6.8](#68-the-per-instrument-report)). Also taken by `up` and `serve`. | Allowed |

Each option takes one value and may be given once.

### 6.3 What `run` does

1. Loads and validates the files. Nothing is connected if they are not valid.
2. Checks that the market's ports accept a TCP connection (2 s timeout).
3. Refuses a scenario with `time_mode: ACCELERATED`, before any session is opened: it needs a market whose clock runs at its rate, which only `up` sets (T-0081).
4. Opens every agent's sessions, one agent after another, and waits for each connector to be `READY`: logged on, and its order entry answered by the market (F-003 R-18). If any session fails to log on, or the market answers no check of order entry within the logon timeout, the sessions already open are logged out and the run fails. No agent has started.
5. Starts the agents and the private signals.
6. Advances simulated time in step with the wall clock, `--step-ms` at a time, until the scenario's duration is reached or the process is interrupted (`SIGINT`, `SIGTERM`). Once a second of simulated time it looks at the agents' connectors: if none has been `READY` for longer than `market.unreachable_limit`, the market is taken to have stopped answering, and the run stops in order (step 7) and fails: `no agent has held its sessions with the market for more than <limit> (deployment.market.unreachable_limit): the market is not answering`. One agent holding its sessions is enough to go on, whatever the others are doing.
7. Shuts down in order: private signals, then agents (each cancels its working orders, with up to 10 s allowed for all to stop), then sessions, then the FIX runtime.
8. Prints the summary.

### 6.4 Output

`validate`, on success, prints to standard output:

```
<scenario file>: valid (scenario <id>, <n> instrument(s), <n> agent(s) in <n> population(s))
<deployment file>: valid, and fits the scenario (<mode> sessions to <comp id> at <host>:<port a> and :<port b>; sessions <name>, <name>, ...)
```

The second line appears only with a deployment file, and names `port b` only in split mode.

For a bundle:

```
<directory>: a valid bundle
  scenario.yaml: scenario <id>, <n> instrument(s), <n> agent(s) in <n> population(s)[, instruments from <table>]
  deployment.yaml: fits the scenario (<mode> sessions to ...; sessions <name>, <name>, ...)
  the deployment launches the market from <jar>[, which does not exist yet]
  market.yaml: settings passed through to the market[ when the simulator starts it (this deployment connects to a market already running)]
```

The `launches` line appears only for a deployment with `launch`, and the last only if the bundle has a `market.yaml`. For a launched market the deployment's line says `<mode> sessions to <comp id>, a market the simulator starts on this machine, on ports the market chooses`, or `on ports <order entry> and <market data>` where the deployment fixes them. A deployment that gives the market's binary order-entry port (T-0138) adds `, binary order entry at :<port_fixp>` to a running market's line, and `, binary order entry on <fixp>` to a launched market's where `launch.ports.fixp` fixes it; a population on it shows `oe=fixp-1.1` in the protocols.

With `--market-config` the lines are printed as YAML comments, followed by one more comment line and the market's configuration ([5.5](#55-the-markets-configuration)); with `--expand` as well, the scenario comes first, then a `---` line.

With `--expand`, the same lines are printed as YAML comments, each starting `# `, followed by the scenario written out in full: every instrument listed with its prices, and every parameter in ticks and shares, as one number where every instrument has the same value and as `per_instrument` where they differ, with no relative or table form left. Loading what is printed gives a scenario equal to the one validated. A population with `instruments_per_agent` is followed by comment lines listing each agent's instruments.

`run`, on completion, prints one line for the run and one per agent:

```
Scenario <id> ran <seconds> s of simulated time in <seconds> s and <reached its duration | was stopped>.
  It fell behind the wall clock by as much as <seconds> s: it could not keep up, and its agents acted later than the scenario says.
  Agents took <n> instrument(s) to trade continuously because the market had not said their phase within 2.000 s of simulated time; they may have been closed or in a call (phases-assumed= below).
  Sessions dropped on purpose: <population> <made> (skipped <n>), ...
  <agent id>  <population>[<index>] <kind>  oe=<protocol> md=<protocol>  fills=<n> traded=<n> positions={<instrument>=<n>, ...}  [phases-assumed=<n>]  [windows-missed=<n>]  [FAILED]
```

The second figure is the wall-clock time the run took. The `fell behind` line appears only when the run fell more than a second behind the wall clock at some point (T-0062). `oe` and `md` are the protocols the agent's order-entry and market-data sessions spoke (T-0136, F-009 R-11), the same in shared mode, where one session carries both. `fills` is the number of fill reports delivered to the agent and `traded` their total quantity. The `Agents took` line, and `phases-assumed` on an agent's line, appear only when an agent aware of the trading phases (F-005 R-14) took an instrument to trade because the market had not said its phase within the phase wait; the count is of instruments, each counted once per agent (T-0088). `windows-missed` on a dealer's line (Built, T-0129; F-005 R-24) appears only when it declined an invitation because its answer would have come after the invitation's window. `FAILED` marks an agent the kernel took out of service. The `Sessions dropped` line (Built, T-0131; F-008 R-15) appears only when a population has `session_drops_per_hour`, with each such population's drops made and those skipped because its agent was not `READY`.

`validate`'s line for a deployment, alone or in a bundle, ends with each population's protocols when the deployment gives any protocol other than `fix-4.4`, or any setting, for any role or population (T-0136): `...; protocols <population> oe=<protocol> md=<protocol>, ...)`, in the scenario's order. A deployment without a `protocols` block, or one that only spells out the defaults, prints as before.

Problems go to standard error. A refused file is reported as:

```
<file>: <n> problem(s)
  <place>: <what is wrong>
```

where the place is a path of keys and list indices such as `populations.makers.parameters.quote_size`. Invalid YAML is reported with its line and column.

`up` prints what `run` prints, and also writes the summary to `summary.txt` in its run directory. A failure is one line on standard error, `cannot run <bundle>: <why>`, followed, when the market is the cause, by `the end of the market's log, <path>:` and its last 20 lines indented, or `the market's log, <path>, has nothing in it`.

### 6.5 Exit status

| Status | Meaning |
|--------|---------|
| 0 | `validate` found the files valid, or `run` or `up` completed. A run that was interrupted and shut down in order exits 0, and so does a run in which an agent failed. |
| 1 | A file is invalid, the deployment does not fit the scenario, or the run could not start (market unreachable, a session did not log on, `ACCELERATED`). For `up`, also: the market could not be started, was not ready in time, or exited during the run. |
| 2 | The command line is wrong: no command, an unknown command or option, a missing or repeated option, a value out of range, or the wrong number of files. The usage text is printed. |

### 6.6 What `up` does

1. Loads the bundle, checks its files against each other and its `market.yaml` against what the simulator derives, and refuses it with every problem before anything starts.
2. Makes the run directory, `<runs>/<scenario id>-<yyyyMMdd-HHmmss>` (with `-2`, `-3` for a second run in the same second).
3. If the deployment launches the market: writes `market.yml`, with the ports the deployment fixes and 0 for the rest, deletes any `venue/` left by a market killed from outside, and starts `<java.home>/bin/java` with the market's JVM flags, `-Xmx<heap>`, and `-jar <jar> --spring.config.additional-location=file:<market.yml>`, in the run directory, its output to `market.log` and its process id to `market.pid`. It waits, polling every 100 ms, until the market writes `venue/market.ready` with `ready=true`, and takes the ports the market bound from that file's `order-entry-port` and `market-data-port` lines, read by key; a file without either, or giving 0 or something not a port, fails the run, naming the file and the key. A market that exits first, or is not ready within `ready_timeout`, fails the run; so does a stop requested meanwhile.
4. Runs the scenario as [6.3](#63-what-run-does) steps 2 to 7 against the market's address. If a market it started exits during the run, the run is stopped and fails. If the market stops answering without exiting (no agent has held its sessions for longer than `market.unreachable_limit`, step 6 of 6.3), the run is stopped and fails in the same way, with the end of the market's log.
5. Stops a market it started: `SIGTERM`, and `SIGKILL` if it has not exited within `stop_timeout`. A market it did not start is left running.
6. Prints the summary, or the failure.

The market is ready when it says so, not when its ports open: it binds its acceptors before its recovery is done (the market's `docs/tech-design/reference/standalone-venue.md`). A market left running because the simulator itself was killed (`SIGKILL`) is not stopped by anything: see [market-requests.md](../features/010-scenario-bundles/market-requests.md), M-13.

### 6.8 The per-instrument report

**Built** (T-0058, [F-010](../features/010-scenario-bundles/requirements.md) R-08). `run`, `up`, and the runs of `serve` write it to the run's directory every `--report-every` of simulated time and at the end, after the sessions are logged out. A failure to write is logged and the run goes on.

`report.csv`, rewritten each time, one row per instrument in the scenario's order, over the whole run; `report-intervals.csv`, appended, the same columns for each interval:

| Column | Meaning |
|--------|---------|
| `from_s`, `to_s` | The period, in seconds of simulated time from the run's start |
| `symbol`, `observed` | The instrument, and whether any agent received anything about it; `false` means nobody subscribed |
| `trades`, `volume` | Trades, each counted once (from the buyer's fill), and the quantity traded |
| `last_price`, `price_target`, `price_vs_target_pct` | The last trade's price in currency, the instrument table's `price`, and the difference in percent |
| `vwap` | The volume-weighted average price, in currency |
| `spread_ticks`, `spread_bps`, `spread_bps_target`, `spread_vs_target` | The best bid and offer's spread, weighted by how long each book stood while it had both sides, in ticks and in basis points of the mid; the table's `spread_bps`; their ratio |
| `top_size` | The mean of the sizes at the best bid and offer, weighted the same way |
| `quoted_pct` | The share of the period the book had both sides |
| `volatility_daily_pct`, `volatility_target_pct`, `volatility_vs_target` | The standard deviation of the mid's log returns every 30 s, scaled to the scenario's trading day (`session_length`, 6 h 30 m when it sets none, T-0088), in percent; the table's `daily_volatility_pct`; their ratio |
| `returns` | How many returns that is from |

A figure the period gave nothing to measure, and a target the table does not give, is empty. `report.txt` is a short summary: the period, trades and volume in all, the unobserved and untraded instruments, and, against the table, the spread of the price, spread, and volatility ratios across the instruments.

**Agents' protocols: built** (T-0136, [F-009](../features/009-deployment-configuration/requirements.md) R-11). `report-agents.csv`, rewritten with each report, one row per agent in the scenario's order, a text field holding a comma, a quote or a line break quoted as CSV quotes it: `agent` (its id), `population`, `index`, `kind`, `order_entry` and `market_data`, the protocols its sessions spoke, and `book_updates`, the market-data events given to its mailbox over the run, as the tape in front of the mailbox counts them; one the mailbox then discards when its best-effort lane is full (F-002) is counted. `report.txt` gives, under `Protocols:`, how many agents spoke each pair, most first.

**RFQ: built** (#116, [F-010](../features/010-scenario-bundles/requirements.md) R-08; how it is counted is in the F-010 design, "Treasury Off-the-Run Mini"). A scenario with an `RfqRequesterAgent` or `RfqDealerAgent` population also gets `report-rfq.csv`, rewritten each time, one row per instrument over the whole run, and `report-rfq-intervals.csv`, appended, the same columns for each interval; `report.txt` adds their totals, and the client events the tape could not match ("unmatched: N request record(s), M report(s) or reject(s)"). Outcomes are counted in the period the request is settled in, and `open` as of `to_s`:

| Column | Meaning |
|--------|---------|
| `from_s`, `to_s`, `symbol` | As above |
| `sent` | Requests the clients sent |
| `refused`, `traded`, `passed`, `expired`, `forgotten` | Requests that ended so, each counted when it is settled (2 s of simulated time after its first end, or at the final report): refused by the market (`QuoteRequestReject`, or `BusinessMessageReject` naming it); traded on the client's acceptance; passed by the client; ended by the market without a trade; still open when the same client asked again in the instrument |
| `open` | Requests sent and not yet settled |
| `quoted` | Settled requests, other than refused, shown at least one quote |
| `quotes_shown` | Quotes shown to the clients, revisions included: tradeable, with a price on the client's side; for a two-way request (T-0124), with both prices |
| `quotes_per_request` | The mean of the quotes each settled request, other than refused, drew: quotes shown, less those the market said, while it was open, were removed from it |
| `drew_0` … `drew_4`, `drew_5_plus` | Those requests by how many quotes they drew |
| `hit_ratio` | `traded` / `quoted` |
| `accepted`, `acceptances_refused` | Acceptances the clients sent, and those the market refused (`ExecutionReport` `ExecType` 8 under the acceptance's id, or `BusinessMessageReject` naming it) |
| `invitations`, `dealer_quoted`, `dealer_declined`, `revisions`, `withdrawals` | Invitations to dealers; those a dealer quoted, and declined; quotes sent for an invitation already quoted; quotes withdrawn |
| `quoted_to_value_bps`, `traded_to_value_bps` | The mean distance of a quote shown, and of an RFQ fill to a client, from the fundamental value at that moment, on the dealer's side ((price − value) / value for a client buying, the reverse selling), in bp of the value; of one-way requests only from T-0124 (two-way fills: `two_way_traded_to_value_bps`) |
| `to_value_target_bps`, `quoted_vs_target`, `traded_vs_target` | Half the table's `rfq_spread_bps`, a bid-offer; the two means over it |
| `rfq_volume` | Quantity traded by RFQ, from the clients' fills |
| `requests_recovered`, `requests_lost`, `quotes_recovered`, `quotes_lost` | Built (T-0131, F-010 AC-18). At a reconnect of an agent's order-entry session: the clients' requests not yet ended, and the dealers' quotes live, as the tape had them then; recovered and lost as the F-010 design, "Reconnects", defines. `report.txt` gives their totals |
| `two_way_sent`, `two_way_refused`, `two_way_quoted`, `two_way_traded`, `two_way_hit_ratio`, `two_way_quotes_shown`, `two_way_dealer_quoted`, `two_way_width_bps`, `two_way_traded_to_value_bps`, `one_way_spread_bps` | Built (T-0124, F-010 AC-21), appended after the columns before them. Single requests asked two-way (also in `sent`), those refused, quoted (settled and shown a quote) and traded (each also in the single requests' column), and `two_way_traded` over `two_way_quoted`; the quotes shown for them (also in `quotes_shown`); the dealers' two-way invitations quoted (also in `dealer_quoted`); the mean of a two-way quote's offer less its bid, and of a two-way fill's distance from value on the dealer's side, each in bp of the value; and twice `quoted_to_value_bps`. `quoted_to_value_bps` and `traded_to_value_bps` are of one-way requests only from T-0124. `report.txt` gives the share of single requests asked two-way, the two-way and one-way hit ratios, and the medians of the width and of its ratio to the one-way spread |
| `counters_sent`, `counters_accepted`, `counters_requoted`, `counters_declined`, `counters_unanswered`, `countered_share`, `counter_improvement_bps`, `requote_improvement_bps` | T-0121 (F-010 design, "The report: counters"). The clients' counters on the security, single requests' and lines'; the dealers' answers to them, accepted, re-quoted and declined; those with none of the three (expired, refused, their quote gone), `counters_sent` less them, over the run (empty in the intervals file); `counters_sent` over the requests and lines sent; and the mean improvement, in bp of the value and in the client's favour, of a fill at an accepted counter, and of a fill on a re-quote, each against the countered quote's price. |
| `covered_trades`, `cover_distance_bps` | T-0123 (F-010 design, "The report: covers and the dealers' spreads"). The security's trades, single requests' and lines', whose client had another quote shown and still live on the side traded at the fill; and the mean distance from the fill to the best of those, the cover, in bp of the value, 0 or more when the client took the best quote |

**RFQ by dealer** (Built, T-0122, F-010 R-08; how it is counted is in the F-010 design, "Dealers"). A scenario with an RFQ population also gets two files, rewritten at each report over the whole run, and from T-0123 a third, appended at each interval:

| File | Columns |
|------|---------|
| `report-rfq-dealers.csv` | `dealer` (the agent's id), `population`, `party_id`, `invitations`, `list_lines` (invitations that are a list's lines), `quoted`, `declined`, `won` (invitations it traded on), `quote_ratio` (`quoted` / `invitations`), `hit_ratio` (`won` / `quoted`); from T-0123 `covered` and `traded_away` (the market's `QuoteResponse` 4 and 5 on its live quote) and `spread_to_value_bps` (its quotes' mean distance from value on its side, in bp of the value); a row per dealer agent |
| `report-rfq-dealer-intervals.csv` | T-0123. Appended at each interval: `from_s`, `to_s`, `dealer`, `population`, `quotes` (quotes it sent, revisions and re-quotes included, each counted once whatever its sides), `won`, `covered`, `traded_away`, `spread_to_value_bps`, over the interval; a row per dealer that quoted or was told an outcome in it |
| `report-rfq-panels.csv` | `client`, `client_population`, `dealer`, `named` (the client's requests and list lines naming the dealer), `client_requests` (its requests and lines sent), `share` (`named` / `client_requests`); a row per client and dealer it named |

`report.txt` adds the mean dealers named a single request and a list, and the dealers' invitations from fewest to most.

### 6.7 The orchestrator service's HTTP API

**Built** (T-0065, [F-010 design](../features/010-scenario-bundles/design.md), "The admin interface"). Served by `simulator serve` on 127.0.0.1, JSON in and out, for the admin interface's webui plugins. At most one run is active at a time; runs are kept while the service lives. Bundles are named by their directory under `--bundles`; a name is letters, digits, `_`, `.`, `-`, starting with a letter or digit.

| Method and path | Body | Answer |
|-----------------|------|--------|
| `GET /api/bundles` | | `[{name, valid, problems[], scenarioId, instruments, agents, launches}]`, every bundle checked as `validate` checks it |
| `POST /api/bundles/{name}/validate` | | one such object |
| `GET /api/runs` | | `[RunStatus]`, oldest first: `{runId, bundle, scenarioId, state, since, runDirectory, marketLaunched, marketPid, orderEntryPort, marketDataPort, fixpPort, agents, failure}` (`fixpPort` Built, T-0138: the market's binary order-entry port, 0 for none), `state` one of `CREATED`, `STARTING_MARKET`, `CONNECTING`, `RUNNING`, `STOPPING`, `FINISHED`, `FAILED` |
| `POST /api/runs` | `{"bundle": "<name>"}` | 201 and the new run's `RunStatus`; the run goes on on its own |
| `GET /api/runs/{id}` | | its `RunStatus` |
| `POST /api/runs/{id}/stop` | | its `RunStatus`; the run then stops in order. Stopping an ended run does nothing |
| `GET /api/runs/{id}/agents` | | `[{agentId, population, index, kind, state, fills, traded, failed}]`, empty until the agents start |
| `GET /api/runs/{id}/market-log?lines=<n>` | | the last `n` lines (default 100, at most 500) of its market's log, oldest first |
| `GET /actuator/health` | | Spring's health |

A refusal is `{"code": ..., "message": ...}`: 400 `MISSING_BUNDLE`; 404 `NO_SUCH_BUNDLE`, `NO_SUCH_RUN`; 409 `RUN_ACTIVE`, `BUNDLE_INVALID`.

## 7. Errors and versioning

### 7.1 Errors by boundary

| Boundary | Failure | How it is reported | What to do |
|----------|---------|--------------------|------------|
| Java API | Connector not ready, back-pressure, transport failure | `ConnectorNotReadyException` from the sending call | Try again at the next decision. Nothing was sent. |
| Java API | Market refuses an order | `ExecutionReportEvent` with `REJECTED` | The order is closed. |
| Java API | Market refuses a cancel or replace | `OrderCancelRejectEvent` | The order continues. See [2.7](#27-ordercancelreject-359-in). |
| Java API | Subscription rejected or never confirmed | `MarketDataSubscriptionFailedEvent` | Subscribe again, or run without market data. |
| Java API | Session dropped | `SessionStateEvent` with `DEGRADED`, then `READY` when restored | Sends are refused in between. `READY` comes once the sessions are back, the market has answered the connector's check of order entry, and restored subscriptions have market data (F-003 R-10, R-18). `TradingAgent` cancels its orders on return to `READY`. |
| Java API | A handler throws | Logged. Twice within 10 simulated seconds fails the agent. | Fix the agent. |
| Wire | Inbound message cannot be decoded | Logged, counted, dropped | Check the market's output against section 2. |
| Files | Invalid scenario, deployment, instrument table, or bundle | Every problem listed with its file and place, exit 1 | Fix the file. |
| Shell | Wrong command line | Message and usage, exit 2 | |

### 7.2 Versioning

| Contract | Version marker | Rule today |
|----------|----------------|------------|
| FIX | `BeginString=FIX.4.4` and the bundled dictionary | One version. The simulator reads only the fields in section 2 and ignores the rest, so a market may add fields. |
| FIXP and SBE (Built, T-0138) | The SBE header's schema id and version | The session schema 2748 version 0, and one version of each application schema, `oe-sbe-v1` version 1. A message of a later version is read by its block length, its new fields read past; the build's copies of the schemas are checked against the release it tests against. |
| `scenario.yaml`, `deployment.yaml` | `schema_version: 1` | Any other version is refused with a message naming the version this build reads. Unknown keys are refused, so a file written for a later version does not half-run. |
| Java API | None | No compatibility promise yet. |

No migration or deprecation policy exists yet.

## 8. Designed, not built

| Item | Designed in | State in the code |
|------|-------------|-------------------|
| `onMarketEvent`, `MarketEvent` | [ADR-007](decisions/007-event-model.md) | Handler and record exist. Nothing produces the event. |
| `onControl`, `ControlEvent`, a control command | [ADR-009](decisions/009-scenario-configuration-model.md) | Handler and record exist. Nothing produces the event. The command line has only `validate` and `run`. |
| FIXP 1.1 order entry with SBE application messages | [F-003](../features/003-market-connector/requirements.md) R-33, T-0138 | Built, 2.14: `fixp-1.1` is in the registry, a deployment may give it to a population's order entry ([5.1](#51-keys)), a launched market is told of it ([5.5](#55-the-markets-configuration)), and the integration tests against release 0.1.35 and the latency comparison with FIX 4.4 ([F-003 design](../features/003-market-connector/design.md), "Latency") are built. |
| Unsubscribe | [ADR-003](decisions/003-market-connectivity.md) | `ArtioSessionSender` can encode `SubscriptionRequestType=2`. `MarketConnector` has no method that sends it. |
| Stop orders | — | `OrderType.STOP` and `STOP_LIMIT` exist. `Order` has no stop price and tag 99 is not sent. |
| Latency on delivery, per-population `latency`, parity groups | [ADR-008](decisions/008-information-model.md) | Not built. The `latency` key is refused. |
| Scenario `events`, `event_generators`, `controls` | [ADR-007](decisions/007-event-model.md), [ADR-009](decisions/009-scenario-configuration-model.md) | Accepted only when empty. |
| Scenario `overrides`, `observability`, `extends`, `market_event_subscription`, the `MATCH(...)` selector, `market_data.trades` and `market_data.incremental` | [ADR-009](decisions/009-scenario-configuration-model.md) | Refused. |
| Agent kinds beyond the six | [ADR-005](decisions/005-agent-taxonomy.md) | `kind` accepts only `MarketMakerAgent`, `MomentumAgent`, `NoiseAgent`, `ValueAgent`, `RfqRequesterAgent`, `RfqDealerAgent`. |
| User-supplied kinds through an `AgentFactory` service, with their own parameter schemas | [ADR-004](decisions/004-agent-architecture.md), [ADR-009](decisions/009-scenario-configuration-model.md) | No such interface. The four parameter schemas are files in `simulator-config`. |
| `time_mode: ACCELERATED` as ADR-001 describes it, simulated time driven by a controller's broadcast as fast as events allow | [ADR-001](decisions/001-time-model.md) | Built as a fixed rate (T-0081): the wall clock paced at `time_rate`, with a launched market's clock at the same rate. No broadcast. |
| Deployment `topology: B` / `C`, `controller`, `processes`, `market.launch`, TLS | [ADR-003](decisions/003-market-connectivity.md), [ADR-009](decisions/009-scenario-configuration-model.md) | Refused. |
| The `up` command, starting the market from a bundle, and a bundle's `market.yaml` being given to it | [F-010](../features/010-scenario-bundles/requirements.md) R-05 to R-07 | Not built. A bundle's `market.yaml` is checked to be a YAML mapping and not otherwise read. |
| The per-instrument report | [F-010](../features/010-scenario-bundles/requirements.md) R-08 | Not built. |
| Connector settings in a file (logon timeout, reconnect policy, subscription confirmation) | [F-003](../features/003-market-connector/requirements.md) Configuration | The values are fixed defaults in code: 10 s logon, 1 s to 30 s unlimited reconnect, 2 s doubling and 3 requests within 16 s. No file or option sets them. |
| Report files and metrics | [ADR-010](decisions/010-observability.md) | The run summary is printed only. |

# Feature 003 — MarketConnector: Design

## Summary

The `MarketConnector` is a per-agent facade over an Artio `Session` (or pair of sessions in `split` mode) that translates between the agent's order/cancel/subscribe API and FIX 4.4 wire messages. One `FixLibrary` instance per JVM hosts all sessions for all agents in that process. The connector exposes a narrow synchronous outbound surface (`submit`, `cancel`, `subscribe`) and an asynchronous inbound surface that adapts Artio's session-handler callbacks into per-agent mailbox enqueues via the kernel.

## Scope

**In scope:**
- The `MarketConnector` interface and the `ArtioMarketConnector` implementation
- The connector's aggregate state machine and `MarketConnectorState` enum
- Outbound `NewOrderSingle`, `OrderCancelRequest`, `OrderCancelReplaceRequest`, `MarketDataRequest`, `SecurityStatusRequest` (T-0088) encoders, and RFQ's `QuoteRequest`, `Quote`, `QuoteCancel`, `QuoteRequestReject` and `QuoteResponse` (T-0087)
- Inbound `ExecutionReport`, `OrderCancelReject`, `MarketDataIncrementalRefresh`, `MarketDataSnapshotFullRefresh`, `SecurityStatus` (T-0088) decoders, and RFQ's `QuoteRequest`, `Quote`, `QuoteStatusReport`, `QuoteRequestReject`, `QuoteResponse` and `BusinessMessageReject` (T-0087) → kernel enqueue
- Session lifecycle (logon, logout, disconnect, reconnect-with-backoff)
- Split-session mode (default) and shared-session mode

**Out of scope (deferred):**
- Topology A embedded-market smoke (separate session)
- `shared` session mode
- TLS, drop-copy, multi-leg orders, dynamic subscriptions

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| One connector per agent or one shared connector per process? | One per agent | Each agent's session credentials, instrument set, and per-session state are different. Sharing a connector across agents would require demultiplexing logic at the connector layer that duplicates Artio's existing per-Session abstraction. |
| Sync or async submit? | Sync API, internally non-blocking | Agents submit from the kernel's drain thread and expect to keep processing. Artio's `Session.trySend(...)` is non-blocking, so the sync API is genuinely sync — encode the message into a pre-allocated buffer, call `trySend` under the session's library lock (see "Thread model"), return the `ClOrdId`. No queue, no callback. |
| Where do `ClOrdId`s come from? | A `ClOrdIdSource` per connector: 18 digits, a base taken when the connector is made and a counter (R-19, T-0078) | Agent code does not need to manage IDs. The connector hands one back from each `submit` call. Until T-0078 the form was `<agentId>-<sequence>`, readable in logs but repeated by each new connector. |
| How does the connector know which agent to enqueue inbound events to? | Each connector knows its own `AgentId`; inbound events from its sessions go to its agent | The Artio `SessionHandler` callbacks happen on Artio's I/O thread; we close over the connector's `AgentId` + `AgentKernel` reference and enqueue from there. |
| What about thread safety between agent's `submit` and Artio's inbound `onMessage`? | None is provided by Artio, so the connector serialises: one fair, reentrant lock per `FixLibrary`, held around every `poll` and every session call | An Artio `FixLibrary` and its `Session`s are single-threaded. Every session of a library publishes through that library's one outbound publication and its shared message encoder, and so do the heartbeats, test requests, and resends Artio sends from inside `poll`. The original design assumed `trySend` and inbound dispatch used disjoint state; they do not, and unserialised sends corrupted the encoder (T-0025). A lock is used and not a dedicated writer thread because Artio assigns FIX sequence numbers inside `trySend(Encoder)`, and because a lock keeps `submit` synchronous so the agent learns of back-pressure at once. The sibling market project reached the same design for the same reason. |
| How are sessions registered with the single per-JVM FixLibrary? | The kernel-managed `MarketConnectorRegistry` creates each session as the agent registers; the `FixLibrary` is lazily started on first registration | Single-flight `FixLibrary` boot. `FixLibrary` accepts new sessions at any time after start, so we don't need to know agent count up front. |
| What is the `MarketConnectorState` aggregate function? | All sessions `LOGGED_ON` → `READY`; any session not `LOGGED_ON` → `DEGRADED`; explicit `disconnect()` → `STOPPING` → `STOPPED`; reconnect attempts exhausted → `FAILED` | Mirrors the agent's lifecycle state observation pattern from ADR-004. |
| Are inbound events delivered with simulated-time arrival or wall-clock arrival? | Simulated time at the moment the connector enqueues into the mailbox | The kernel's `Scheduler.currentTime()` is the canonical time source; the connector reads it at enqueue time so the event's `deliveredAt` matches the simulator's notion of "when did this arrive at the process". |
| Prices on the wire: tick counts or decimals? | Decimals in the instrument's price unit, as venues take them; whole ticks inside the simulator (R-21, T-0086) | Decided with the user on 2026-10-27: the simulator follows existing venues' conventions. Until T-0086 the wire carried tick counts, which only a market configured by the simulator would take. The agents keep whole ticks, so no agent, report, or parameter changed; the connector converts at its edge from each instrument's tick (`PriceGrid`), exactly, as `ticks × tick` digits at the tick's scale. A price read back off the tick is taken at the nearest tick, counted and logged, rather than dropping the report: a dropped fill would leave the agent's position wrong. |

## Implementation Approach

### Module layout

- `simulator-agent-api`: `MarketConnector` interface, `MarketConnectorState` enum, `Order` / `Side` / `OrderType` / `TimeInForce` / `CancelRequest` / `ReplaceRequest` / `MarketDataSubscriptionRequest` records, `OrderCancelRejectEvent`, `ClOrdId`, `ConnectorNotReadyException`. No Artio dependency — agent code stays Artio-clean.
- `simulator-connector`: `ArtioMarketConnector` implementation, the per-JVM `FixLibrary` setup, session handlers that translate Artio callbacks into kernel enqueues. Depends on `artio-core` + `artio-codecs`.

### Outbound path

```java
public ClOrdId submit(Order order) {
    if (state.get() != MarketConnectorState.READY) {
        throw new ConnectorNotReadyException(state.get());
    }
    final long seq = clOrdSequence.incrementAndGet();
    final String clOrdId = agentId.value() + "-" + seq;
    // Encode into Artio NewOrderSingleEncoder, populated from the
    // Order record's fields. The encoder is pooled per connector to
    // avoid allocation on the hot path.
    encodeNewOrder(orderEntrySession, order, clOrdId);
    if (!orderEntrySession.trySend(orderEntryEncoder)) {
        // trySend returns false when the outbound buffer is full —
        // back-pressure, not a connector failure.
        throw new ConnectorNotReadyException(state.get(), "outbound backpressure");
    }
    return new ClOrdId(clOrdId);
}
```

The `Order` record is the agent-facing type:

```java
public record Order(
        String instrument,
        Side side,
        OrderType type,
        TimeInForce tif,
        long quantity,
        long limitPriceTicks,       // ignored for OrderType.MARKET
        @Nullable String account
) { }
```

`Side` and `OrderType` and `TimeInForce` are enums with the corresponding FIX tag-54, tag-40, tag-59 values.

### Inbound path

The connector implements Artio's `SessionHandler` interface. On each callback:

1. Decode the message: `ExecutionReport` via the generated Artio `ExecutionReportDecoder`, market data via `InboundMarketDataDecoder` (below).
2. Construct the corresponding `Event` (`ExecutionReportEvent`, `MarketDataEvent`) — these are records, allocation-tracked but unavoidable for the inbound payload.
3. Enqueue via `kernel.enqueue(agentId, event)` — the kernel's mailbox is the only path into the agent.

#### Cancel, replace, and cancel-reject mapping

`cancel` and `replace` share the order-entry send path with `submit`: build the `FixOutboundMessage`, hand it to the `SessionSender`, throw `ConnectorNotReadyException` if it is refused. The connector keeps no record of the requests it has sent. The market's replies identify the request (`ClOrdID`), the order it targeted (`OrigClOrdID`), and for a reject the kind of request (`CxlRejResponseTo`), and the connector maps those fields straight into `ExecutionReportEvent` and `OrderCancelRejectEvent`.

`OrderCancelReject` is decoded with the generated `OrderCancelRejectDecoder`. The handler resets `ExecutionReportDecoder` and `OrderCancelRejectDecoder` before every decode: Artio decoders keep optional-field flags across calls, so without the reset an `OrigClOrdID`, `LastQty`, or `Text` from one report would appear on the next report that omits it.

#### Execution-report numbers

Since T-0086 `LastPx` is a price and is read on the instrument's tick by `PriceGrid.Tick.ticks` (R-21); what follows holds for the three quantities, and held for `LastPx` until then.

`LeavesQty`, `CumQty`, `LastQty`, and `LastPx` come out of the generated decoder as Artio `DecimalFloat`s: digits (`value()`) and a scale. `FixDecimals.wholeNumber` turns one into a `long`, dividing the digits by ten for each place of scale and throwing if a digit it would discard is not zero, or if the field is absent or not a number (R-16). The throw lands in the handler's existing `catch`, which counts the decode failure and logs the raw message at ERROR. `InboundMarketDataDecoder` uses the same method for `MDEntryPx` and `MDEntrySize`, where the check was first written.

What the decoder yields was measured by `ArtioInboundSessionHandlerExecutionReportTest.artioYieldsTheDigitsAndTheScaleAsWritten`, the same for each of the four fields, on Artio 0.177:

| On the wire | `value()` | `scale()` | Read before T-0044 | Read now |
|-------------|-----------|-----------|--------------------|----------|
| `100` | 100 | 0 | 100 | 100 |
| `100.0` | 100 | 0 | 100 | 100 |
| `100.00` | 100 | 0 | 100 | 100 |
| `100.5` | 1005 | 1 | 1005 | report refused |

Artio drops trailing zeros as it decodes, so a whole number written with a fractional part of zeros was already read correctly: the handler used `value()` alone, and for scale 0 that is the number. The defect was the fractional case, where a quantity of 100.5 was delivered as 1,005 and a price of 101.50 as 10,150. The handler no longer relies on Artio's normalising: it applies the scale itself, so the result is right whatever a later Artio version does with trailing zeros.

Before T-0044 a report with no `LeavesQty` or `CumQty` was delivered with whatever `value()` gives for an absent field. It is now refused.

#### Market-data decoding

`ArtioInboundSessionHandler` routes 35=W and 35=X to an `InboundMarketDataDecoder`. There is one handler, and so one decoder, per acquired Artio session; all of its state is confined to the library poll thread.

The decoder wraps the generated `MarketDataSnapshotFullRefreshDecoder` and `MarketDataIncrementalRefreshDecoder` and adds the per-instrument books. Decoding runs in three passes so that a bad message cannot corrupt the book:

1. **Read** the Artio decoder (reset first, for the same reason as above) into reusable primitive scratch arrays, one slot per MD entry, walking exactly the number of entries `NoMDEntries` (268) declares. Prices and sizes are converted from `DecimalFloat` to whole numbers here, by `FixDecimals.wholeNumber` (see above).
2. **Validate** the whole message: an instrument is named and is the same wherever it appears, and every bid / offer / trade entry has the type, price, size, and action it needs.
3. **Apply** to the instrument's book — replace on 35=W, delta on 35=X — and build the event from the result.

Each book side is a pair of parallel `long[]` arrays kept best-first, so steady-state decoding allocates only the returned `MarketDataEvent` and its level lists. Instruments are matched on their characters, so a `String` is created only the first time a symbol is seen on a session.

The generated decoder is lenient where a hand-written parser could be strict: an entry beyond the count `NoMDEntries` declares is not seen at all. A message that declares more entries than it carries is rejected.

#### Trading status

Built by T-0088 (R-22). The handler routes 35=f, once the session's numbering has taken it (a resent one only if it was missed, R-20), to `onSecurityStatus`, which decodes it with the generated `SecurityStatusDecoder` (reset first) into a `TradingStatusEvent` and hands it, with the Artio session's id, its `SecurityStatusReqID` if any, and whether its `UnsolicitedIndicator` is `N`, to `ArtioMarketConnector.onSecurityStatus`, which decides whether it answers a request and passes it to `onTradingStatus`. Under one lock (`tradingStatusLock`), since the agent subscribes on its own thread, a failed subscription is handled on the timer's, and statuses arrive on the poll thread (an agent's two sessions are on one library, so one poll thread reads both), the connector keeps: the instruments of its subscriptions, active, being sent, or failed (`subscribedInstruments`, added before the request goes out and rebuilt when one fails or cannot be sent; a failed subscription's instruments are kept, as the agent still trades them); the session each instrument's statuses come from (`tradingStatusSource`, the first to send an unasked one saying a phase, cleared at each session's logon or logoff); the requests not yet answered (`unansweredStatusRequests`, by ID, at most 16,384, the oldest let go); the latest status of every instrument, subscribed or not (`latestTradingStatus`); and the last `326/625` told (`lastTradingStatus`). A status answers a request if it is the first to name one in `unansweredStatusRequests` (it is removed), or names none and has `UnsolicitedIndicator=N`; one naming an answered request is a change on the subscription, taken as unasked. An unasked status from the instrument's source session (news, or one of no known meaning, is taken from any session while there is no source, and claims none), or an answer from either session, unless an unasked one saying a phase has been taken since the request (`toldSinceAsked`, which news does not mark), becomes its latest if it says a phase, and is told if the instrument is subscribed and differs from the last told; a subscription tells each of its instruments' latest the same way. Must-deliver enqueueing never blocks, so the lock cannot hold up the poll thread. Nothing is sent while the lock is held: the poll thread holds the library's lock when it takes `tradingStatusLock`, so the order is always the library's lock first (architecture.md, section 7.1). The lock is taken once per status, which a market sends at a change of phase, not per order.

After a subscription is sent, `requestTradingStatus` sends one `SecurityStatusRequest` per instrument, `263=1`, under IDs `<agent>-ST-<n>`, on the session `setTradingStatusRequests` chose (`TradingStatusRequests`, from `BootstrapConfig.tradingStatusRequests`, which the runner takes from the deployment's `sessions.status_requests` through `ArtioMarketLink.Address`), or none. When the connector is `READY` again after the session carrying them has logged on again (`statusSubscriptionsOwed`), it subscribes to every instrument told its status again, `263=1`; after only the other session has (`statusSnapshotsOwed`), it asks for each in a snapshot, `263=0`, the subscription being in place on the session that stayed up. Both flags are `AtomicBoolean`s, each taken and cleared in one `getAndSet(false)` in `recomputeAggregateState`, so that a logon between the read and the clear is not lost, and so that nothing goes out in the window after a logon (R-18). With `setTradingStatusRequestType(SNAPSHOT)` (`TradingStatusRequestType`, from `sessions.status_request_type`) every request is sent as `263=0`, whichever was owed. A first status on a session reaches no connector until the bootstrap routes the session, after both of the agent's sessions have logged on at the start (routing before would need the connector, which needs both senders); the handler drops such a status at DEBUG, and the request at subscribe asks again. A reconnect routes before it initiates, as Artio reuses the session's id. The trials of T-0088 showed why: the market project's venue tells a new subscriber nothing of an instrument in continuous trading, or closed since it started, so agents that started in NASDAQ's afternoon took the closing call for the opening one and sent At the Opening orders into it, and makers quoted closed stocks before the 04:00 open.

Why one source session: against the market project's venue, which sends each status on both sessions, the integration test saw `CALL, TRADING, CALL, TRADING` about one run in two: the market-data session's copies came after the order-entry session's newer status. Dropping a status equal to the last told cannot catch that; taking one session's sequence can.

The phase an agent acts on is the event's (`TradingStatusEvent.phase()`), read by FIX 4.4's meaning of 326 in the agent API, so that it is the same for any market.

#### RFQ

Built by T-0087 (R-23). The connector carries RFQ in both directions and holds no RFQ state of its own: like orders, what has been asked and quoted is the agent's.

**Outbound.** Six `MarketConnector` methods (a seventh, for lists, below), each `ensureReady`, take an id from `ClOrdIdSource` where the message has one of its own, build a `FixOutboundMessage` and send it on the order-entry session through `sendOrderEntry`, so the lock rule (L-8), back-pressure and transport failure are handled exactly as for an order:

| Method | Message | Returns |
|--------|---------|---------|
| `requestQuote(RfqRequest)` | 35=R: `QuoteReqID` new, `NoRelatedSym`=1 with `Symbol`, `Side`, `OrderQty` and `TransactTime` (FIX 4.4 puts the time in the entry) | the `QuoteReqId` |
| `acceptQuote(QuoteAcceptance)` | 35=AJ: `QuoteRespID` new, the market's `QuoteID`, `QuoteRespType` 1, `Side`, `OrderQty`, `Symbol`; `TransactTime` | the `QuoteRespID` as a `ClOrdId`, the id the fill will carry as `ClOrdID` |
| `passQuote(QuoteId, instrument)` | 35=AJ: `QuoteRespID` new, the market's `QuoteID` of a quote shown, `QuoteRespType` 6, `Symbol`; `TransactTime` | nothing |
| `sendQuote(DealerQuote)` | 35=S: the market's `QuoteReqID`, `QuoteID` new, `Symbol`, `QuoteType` 1, and `OfferPx`/`OfferSize` when the requester buys or `BidPx`/`BidSize` when it sells; `TransactTime` | the `QuoteId`, which the fill will carry as `ClOrdID` |
| `withdrawQuote(QuoteReqId, QuoteId, instrument)` | 35=Z: `QuoteReqID`, `QuoteID`, `QuoteCancelType` 1 (Cancel for Symbol), and one `NoQuoteEntries` entry with the `Symbol`, as FIX 4.4 has a cancel for a symbol; the market project's contract names the quote by `QuoteID` | nothing |
| `declineRequest(QuoteReqId, instrument)` | 35=AG: `QuoteReqID`, `QuoteRequestRejectReason` 10, `NoRelatedSym`=1 with `Symbol` | nothing |

No `QuoteResponse` carries a `QuoteReqID`: FIX 4.4's has none (R-23; the market project's venue required one through release 0.1.26, soliscode/soliscode-market#351).

`FixOutboundMessage` gains `QuoteRequest`, `QuoteResponse`, `Quote`, `QuoteCancel` and `QuoteRequestReject`, and `ArtioSessionSender.encode` an encoder and a `populate` method for each, pre-allocated as the others are. Prices go through `PriceGrid`, so a quote for an instrument without a tick throws `UnpricedException` before anything is sent. `QuoteReqId` and `QuoteId` are records in `simulator-agent-api` holding the id as text, non-empty, as `ClOrdId` is. A dealer's revision is another `sendQuote` for the same `QuoteReqID`: it gets a new `QuoteID`, as the contract requires.

Why one id source: the contract has one id space per session across ClOrdIDs, the dealer's QuoteIDs and the requester's QuoteRespIDs, and refuses an id that repeats any of them. `ClOrdIdSource` already guarantees ids that never repeat for the process and sort in order (R-19), so taking every RFQ id from it meets the rule without a second source to keep apart. `QuoteReqID`s are outside that space at the market but are taken from it too; it costs nothing and keeps the session's ids distinct in the logs.

**Inbound.** `ArtioInboundSessionHandler.isApplicationMessage` adds 35=R, S, AI, AG, AJ and j, so each goes through the header check, `messageInfo.isValid()` and `InboundSequence.take` before it is decoded (R-20), as a fill does. Each is decoded with its generated decoder, reset first, into its event, and handed to the connector's matching `on…` method, which enqueues it for the agent; the connector filters nothing. A field the agent needs missing (those api-contracts 2.10b marks required, R-23), a 35=S with neither price, or a value the event cannot hold, throws inside the existing `catch`, which counts the failure and logs the raw message.

**Lists** (T-0119, R-26).
- **Out.** `MarketConnector.requestQuoteList(List<RfqRequest> lines)` checks, before `ensureReady`'s send, that there are two lines or more and no instrument twice (`IllegalArgumentException`), takes one id from `ClOrdIdSource`, and sends a `FixOutboundMessage.QuoteRequest` that now holds a list of lines; a single request is a list of one, so `requestQuote` is unchanged on the wire. `ArtioSessionSender`'s `populate` sets `relatedSymGroup(n)` and fills the entries in order through the encoder's `next()`: `Symbol`, `Side`, `OrderQty`, `TransactTime`. Artio's encoder writes each entry's fields in the dictionary's order, `Instrument` (so `Symbol`) first, as FIX requires of a repeating group's delimiter. A line takes about 80 bytes, so a list of 100 lines, the most a scenario may ask for (F-007), is about 8 KB, inside Artio's default 16 KB session buffer, which the connector does not change. From T-0122 each line also carries its named dealers (R-27), about 6 bytes for the group's count and up to 34 a dealer (`448=` and a party id of up to 16 characters, `447=D`, `452=35`), so a list of 100 lines naming 5 dealers on each could be about 26 KB and does not fit; F-007 R-14 refuses a requester whose longest list, with its most dealers, would pass 14 KB. A longer list passed to the method directly is sent if it fits; one that does not fit fails as any message too large for the session does. Inbound, Artio's default receiver buffer, 16 KB, bounds the whole-list invitation a dealer can read (R-26, "How long a list").
- **In.** `toQuoteRequest` becomes `toQuoteRequests`, which walks `relatedSymGroup()` through `next()` and makes one `QuoteRequestEvent` an entry, `list` the `QuoteReqID` when the group counts two or more (`NoRelatedSym` above 1), else none; 644 is not read (R-26); `onRfqMessage` hands each to `connector.onRfq` in order, so a list's lines reach the agent in one batch on the poll thread, before anything later on the session. An entry without `Symbol` throws before any is handed on, so a malformed list delivers none of its lines. `toQuoteRequestReject` collects every entry's `Symbol` into the event's `instruments`, skipping an entry without one; `QuoteRequestRejectEvent.instrument()` stays, the first of them or none, so code reading one instrument reads as before.
- **The agent API.** `MarketConnector.requestQuoteList` is a default method that throws `UnsupportedOperationException`, so the test connectors that send no list need not change; `ArtioMarketConnector`, `RecordingConnector` and `FakeConnector` override it. `QuoteRequestEvent` gains `@Nullable String list`; `QuoteRequestRejectEvent`'s `instrument` component becomes `List<String> instruments` (an unmodifiable copy) with the accessor `instrument()` kept. `RecordingConnector` (the report's) passes `requestQuoteList` through and tells the RFQ tape (F-010, "The RFQ report"); `FakeConnector` records it for the agents' tests.
- **Why one event a line.** Every other RFQ message is about one instrument, and the agents keep their state a line at a time (F-005 R-16, R-17), so an invitation of several lines is several invitations to them, told apart by instrument and tied together by `list`. A market that invites each line on its own sends what a dealer of single requests already takes.

| In | Event | Fields |
|----|-------|--------|
| 35=R | `QuoteRequestEvent` | one event for each `NoRelatedSym` entry, in order (T-0119): the market's `QuoteReqId`; from the entry, `instrument`, `side` (nullable: two-way), `quantity` (0 when hidden), `tradeable` (`QuoteType` absent or 1), `expireTime` (nullable, the market's `Instant`); `list` (the `QuoteReqId` for two entries or more, else null) |
| 35=S | `QuoteEvent` | the agent's `QuoteReqId`, the market's `QuoteId`, `instrument`, `bidPriceTicks`, `bidSize`, `offerPriceTicks`, `offerSize` (`NO_PRICE` and 0 where absent), `tradeable`, `validUntil` (nullable), `dealer` (nullable: the `PartyID` with `PartyRole` 35, T-0122) |
| 35=AI | `QuoteStatusEvent` | `QuoteReqId` (nullable), `QuoteId` (nullable: FIX 4.4 requires it, the market project's venue leaves it off to speak of the whole request, read leniently, R-23), `instrument` (nullable), `status` (`QuoteStatus` 297, by name or `OTHER` with `statusCode()`), `text` (nullable) |
| 35=AG | `QuoteRequestRejectEvent` | `QuoteReqId`, `instruments` (every entry's `Symbol`, in order, perhaps none; T-0119), `reason` (658, 0 when absent), `text` |
| 35=AJ | `QuoteResponseEvent` | the dealer's `QuoteId` (nullable: a dealer invited and not yet quoting is told too), `instrument` (nullable), `responseType` (694 by name, or `OTHER`), `priceTicks` (`NO_PRICE` where absent), `text`. 131, not FIX 4.4's here, is not read |
| 35=j | `BusinessRejectEvent` | `refMsgType` (372), `refId` (379, nullable), `reason` (380), `text` |

The five RFQ events implement a sealed `RfqEvent`, itself permitted by `Event`, and the agent receives them through one handler, `Agent.onRfq(RfqEvent)`, so an agent that does no RFQ has nothing to add; `BusinessRejectEvent` has its own handler, `onBusinessReject`, since a market may send it for any message. All are must-deliver (constitution Q-5).

**Named dealers** (Built, T-0122, R-27).
- **Out.** `RfqRequest` gains `List<String> dealers` (copied, checked distinct and not blank in its constructor); its three-argument constructor, kept, gives none. `populateQuoteRequest` writes, for an entry whose line has dealers, `entry.parties().partyIDsGroup(n)` (which sets `NoPartyIDs`) and walks the generated `PartyIDsGroupEncoder` with `next()` as it walks the lines, setting `partyID`, `partyIDSource('D')` and `partyRole(35)` on each. The encoder is reset with the message, so a line with none writes no group. Nothing else changes: the id, the session and the lock rule are a single request's.
- **In.** `toQuote` walks `d.parties()`'s `partyIDsGroup()` by `noPartyIDsGroupCounter()` (only where `hasNoPartyIDsGroupCounter()`), taking the first entry with `hasPartyRole() && partyRole() == 35 && partyIDLength() > 0`; entries without a role or id are skipped. `QuoteEvent` gains `@Nullable String dealer`, last; its constructor without it, kept for the tests and fakes, gives null.
- **Why `D` and role 35.** FIX 4.4's `PartyRole` 35 is Liquidity Provider, the dealer a client asks; `D` says the id is the market's own code. The market project's venue reads exactly these (its T-0311: other roles are ignored, another source is refused), and they are the standard's, so another venue that takes named dealers reads them too.

**Two-way** (Built, T-0124, R-28).
- **Out, the request.** `RfqRequest.side` becomes `@Nullable`, null for two-way; the constructor checks a side that is given is BUY or SELL, and `RfqRequest.twoWay(instrument, quantity, dealers)` makes one, `twoWay()` says which it is. `populateQuoteRequest` writes `entry.side(...)` only for a sided line; Artio's encoder leaves an unset optional field out. Nothing else of the request changes.
- **Out, the quote.** `DealerQuote` becomes `(request, instrument, @Nullable requesterSide, bidPriceTicks, offerPriceTicks, quantity)`: one-way, the requester's side and the price on it, the other `RfqEvent.NO_PRICE`; two-way, no side and both prices, the bid at least a tick and below the offer. Its five-argument constructor, kept for one-way and for the tests and fakes, puts the price on the side; `DealerQuote.twoWay(request, instrument, bid, offer, quantity)` makes a two-way one; `priceFor(side)`, as on `QuoteEvent`, gives the price a requester on that side trades at. `FixOutboundMessage.Quote` carries the same, and `populateQuote` writes each side that has a price, with its size.
- **Agents.** `TradingAgent.requestQuote` takes a null side, and gains `sendTwoWayQuote(request, instrument, bid, offer, quantity)`, beside `sendQuote`, which it calls for the same bookkeeping (the quote's id is expected as a fill's `ClOrdID`, R-15).
- **In.** Nothing changes: `toQuoteRequest` leaves `side` null without `Side` (since T-0087), `toQuote` reads both prices and sizes, and a fill's side is the report's.
- **The recorder.** Unchanged: the tape takes a two-way request's traded side from the client's fill, as the market reports it (F-010, "The report: two-way").

**Counters** (Built, T-0121, R-29).
- **The agent API.** `QuoteCounter(quote, instrument, side, quantity, priceTicks)`, a record in `simulator-agent-api`: the side `BUY` or `SELL`, the quantity above 0, the price at least a tick. `MarketConnector` gains three methods, each a default that throws `UnsupportedOperationException` as `requestQuoteList` does, so the test connectors that send none need not change:
  - `ClOrdId counterQuote(QuoteCounter)`;
  - `ClOrdId acceptCounter(QuoteId ownQuote, String instrument, long priceTicks)`;
  - `void declineCounter(QuoteId ownQuote, String instrument)`.
  `ArtioMarketConnector`, the report's `RecordingConnector` (which tells the tape, F-010) and `FakeConnector` override them, and so does every connector that forwards to another: `ScaleHarness.CountingConnector` (through which `ScaleMeasurementTest` runs a bundle), `ClOrdIdsNeverRepeatTest.RecordingConnector` and `RfqTwoWaySmokeTest.Accepting`, each passing the three on, so that an agent behind them counters as it would behind the connector alone. `DealerQuote` gains `@Nullable String counter`, last, with a constructor without it kept, and `answering(String counterId)`, a copy naming the counter.
- **Out.** `FixOutboundMessage.QuoteResponse` gains `priceTicks` (`RfqEvent.NO_PRICE` for none). `populateQuoteResponse` takes the `PriceGrid` and writes `Price` (44) when there is one; it asks the grid for the instrument's tick only then, so a counter or a dealer's accept for an instrument without a tick throws `UnpricedException` before anything is sent, and `acceptQuote` and `passQuote`, which carry no price, are unchanged for one.
  - `counterQuote` sends `QuoteResponse(id, quote, 2, instrument, side, quantity, price)`.
  - `acceptCounter` sends `(id, ownQuote, 1, instrument, null, 0, price)`; with no side, no `Side` or `OrderQty` is written, as for a pass.
  - `declineCounter` sends `(id, ownQuote, 6, instrument, null, 0, NO_PRICE)`, the same message as `passQuote`'s: FIX 4.4 has one pass, and which quote it names (one shown, or one's own) says what it passes on.
  - `FixOutboundMessage.Quote` gains `@Nullable String counter`. `populateQuote` writes `QuoteType` 3 and `QuoteRespID` (693) with it, and 1 without it, as before.
  - Each id is from `ClOrdIdSource` (R-19), and each is sent by `sendOrderEntry` under the lock rule, as every RFQ message is.
- **In.**
  - `toQuoteResponse` reads `Side` (54, as `Side.fromWire`, kept only when `BUY` or `SELL`), `OrderQty` (38, through `FixDecimals.wholeNumber`, caught and taken as absent) and `QuoteRespID` (693). `QuoteResponseEvent` gains `@Nullable Side side`, `long quantity` and `@Nullable String responseId`, with the constructor without them kept.
  - `toQuote` reads 693 into `QuoteEvent.counter`. `toQuoteStatus` reads 693 into `QuoteStatusEvent.responseId`. Each event's constructor without the field is kept.
  - On the `Quote` and the `QuoteStatusReport`, the `QUOTE_TYPE_TRADEABLE` check becomes `isTradeable(type)`: absent, 1 or 3. An invitation's `QuoteType` (35=R) asks for a kind of quote, and 3 there has no FIX meaning; it stays absent or 1.
  - Each new read is guarded by the decoder's `has…()`, and each optional string by its length, so a field left over from an earlier message (Artio reuses decoders after `reset`) is never read.
- **Why the dealer's accept carries the price and no side.** The market project's contract reads the accept's `Price` as optional and checks it against the counter, and reads no `Side` or `OrderQty` (the counter gives them). FIX 4.4's `QuoteResponse` makes both optional. Writing the price makes the accept say what it accepts, which a venue that checks it can refuse cleanly. Leaving out the side avoids a dealer's `Side` that a venue could read as its own side rather than the requester's.

**Cover and traded away** (Built, T-0123, R-30). Nothing changes in the code: `toQuoteResponse` already reads `Price` (44) whatever the `QuoteRespType`, by the `Symbol`'s tick, and `Side` (54) since T-0121, and `ResponseType.fromWire` names 4 `COVER` and 5 `DONE_AWAY`. T-0123 adds the tests that pin it, a unit test of the three cases R-30's AC-70 lists and the integration test against the market's `COVER` and `BEST` levels (AC-71).

**Execution reports.** `toEvent` reads `OrdType` (40) when present, and sets `previouslyQuoted` when it is `D`; a market that leaves `OrdType` off is still followed, as the agents know their own RFQ ids (F-005 R-15). `ExecutionReportEvent` gains the field, last; its constructor without it, kept for the many places that make an order's report, sets it false. The fill tally, the market tape and the integration tests' ledger, which already see every execution report, therefore count RFQ trades with no change: a requester's fill is a buy or a sell like any other, and so is the dealer's.

**Status after a reconnect** (Built, T-0131; R-24, R-25).
- **The ask.** A seventh method, `requestQuoteStatus(instrument)`, returning a `QuoteStatusReqId`, builds `FixOutboundMessage.QuoteStatusRequest(statusReqId, instrument)`. It works as the other six: `ensureReady`, an id from `ClOrdIdSource`, and `sendOrderEntry`. `ArtioSessionSender` gets a pre-allocated `QuoteStatusRequestEncoder` and a `populateQuoteStatusRequest` writing 649, the symbol, and 263=0. The codec is already generated, since the dictionary's every message is.
- **The answer.** `toQuoteStatus` also reads 649, the four price and size fields (the prices through `PriceGrid`, as `toQuote` does), 537 and 62. `QuoteStatusEvent` gains `statusRequest` (a `QuoteStatusReqId`, a new record in `simulator-agent-api` like `QuoteReqId`), the four fields, `tradeable` and `validUntil`, and `Status` gains `PASS(11)`. A constructor without the new fields stays for the existing callers.
- **`MarketConnector` gains the method.** Every implementation does too: `ArtioMarketConnector`, the report's `RecordingConnector` (which tells the tape, F-010), and the test fakes.
- **Which session came back.** `onSessionStateChange` sets a flag, `orderEntryDownSinceReady`, when a session that carries order entry goes down. `transitionTo(READY)` puts the flag on the `SessionStateEvent` it enqueues and clears it. `SessionStateEvent` gains `orderEntryReconnected`, and its old two-argument constructor stays for the first `READY` and the other states (false).
- **A drop on purpose.** `dropConnection()` returns false unless `READY`. Otherwise it calls `requestDisconnect()` on each of its `SessionSender`s, under the library lock as `requestDisconnect` takes it, and returns true. The disconnects reach `onDisconnect` as any other does. The run gets it from `MarketLink` (F-008 design).

**Times.** The market's `ExpireTime` and `ValidUntilTime` are passed on as `Instant`s on the market's clock, for information, and the invitation's window also as the time left of it ("Timers", below, T-0129): the agents decide by simulated time (their own waits, F-005 R-16, R-17), and nothing converts the market's clock back into simulated time. A market that a bundle launches runs its clock at the scenario's rate (F-010), so its windows and the agents' waits are in the same seconds; a run against a market already running is not accelerated (`ScenarioRunner` refuses it), so there the two clocks run at the same rate.

**Timers** (Built, T-0129, R-31).
- **Out.** `RfqRequest` gains `long windowNanos`, last, 0 for none, with its constructors without it kept, and `withWindow(nanos)`; `DealerQuote` gains `long lifeNanos`, last, likewise, with `withLife(nanos)`. Each refuses a negative value. `FixOutboundMessage.QuoteRequest`'s lines and `FixOutboundMessage.Quote` carry them. `ArtioSessionSender` reads the market's clock once per message (`venueClock.at(Instant.now())`, as it does for `TransactTime`) and keeps the `Instant`: `populateQuoteRequest` writes each entry's `expireTime(...)` as that instant plus the line's window, truncated to the millisecond as `TransactTime`'s format is, only where the window is above 0; `populateQuote` writes `validUntilTime(...)` likewise. The instant is truncated to the millisecond first, as `TransactTime` is written, and the duration added truncated to the millisecond, so that `ExpireTime` less `TransactTime` is the duration to the millisecond. The encoder writes them in the dictionary's order, and leaves out an optional field it was not given.
- **In.** `toQuoteRequest` already reads `ExpireTime` into `expireTime` (T-0087); it now also gives `windowNanos`, `max(0, expireTime − venueClock.at(Instant.now()))` in nanoseconds, or `RfqEvent.NO_WINDOW`. The inbound handler is given the session's `VenueClock` (`ArtioConnectorBootstrap` has it in `BootstrapConfig`, as the sender does). `QuoteRequestEvent` gains `windowNanos`, last, with its constructors without it kept, giving `NO_WINDOW`.
- **The recorder.** `RecordingConnector` passes the window and life to the tape with the request and the quote (F-010, "The report: timers").
- **Why durations.** The agents know only simulated time, and nothing converts the market's clock into it ("Times", above). A duration on the way out, added to the market's own clock at the encoding, and the time left on the way in, taken from it, keep that so.

Session-state callbacks (`onSessionConnected`, `onSessionDisconnected`, `onSessionLogon`, etc.) update the connector's aggregate `state` (an `AtomicReference<MarketConnectorState>`) and enqueue a `SessionStateEvent`.

### State machine

The state is an `AtomicReference<MarketConnectorState>`, read without a lock. It is changed only under `stateLock`, a leaf lock (T-0131). The change, the `SessionStateEvent` that tells the agent, and, on a `READY`, the `orderEntryReconnected` it carries (R-25) happen in one step, and the reconnector is told in the same step (see "Reconnect"). Three threads change it for one connector. Its library's poll thread reports a session down, the market data that confirms a restored subscription, the market's reject of one, and the answer to the check of order entry. The timer thread (`simulator-artio-timer`) reports a session up during a reconnect, and a restored subscription that fails. The thread making the connector reports its sessions up at first, and the thread calling `disconnect()` decides once itself (below). Both of a connector's sessions are on one library (see "Thread model"). The state is changed in two ways (Built, T-0132):

- **Explicit changes.** `connect()` (`CONNECTING`) and `disconnect()` (`STOPPING`) set the state, enqueue the event, end any reconnect cycle, and then raise `decisionVersion`, an `AtomicLong`, all under the lock. `onFailure` and `abandon()` (`FAILED`) set the state and raise it too. `disconnect()` then logs the sessions out. If neither is still connected, no report of their closing will come, so it recomputes itself, and a connector whose sessions were already down is `STOPPED` at once.
- **Decisions.** `recomputeAggregateState()` takes the next number of `decisionVersion` first. Then, outside `stateLock`, it reads its inputs: whether each session is up, whether a restored subscription is pending, and whether the check of order entry is awaited. Reading a session takes its library's lock. It then takes `stateLock` and commits only if `decisionVersion` still holds its number. Otherwise a later decision or an explicit change has started since, and this decision is dropped: nothing changes, nothing is enqueued, and the reconnector is not told. A decision that commits maps its inputs to a target from the state as it is under the lock:
  - a terminal state (`STOPPED`, `FAILED`) stays as it is;
  - `STOPPING` becomes `STOPPED` once neither session is logged on, and otherwise stays;
  - every session logged on, no restored subscription pending and no check awaited gives `READY`;
  - anything else gives `CONNECTING` from `NEW` or `CONNECTING`, and `DEGRADED` otherwise.

  The status requests owed after a reconnect (R-22) are sent after the lock is released, by a decision that committed `READY`.
- **A session's report** raises `decisionVersion` as its first step, before it changes any input. The poll thread's report of a drop records `orderEntryDownSinceReady` and discards the check and the pending subscriptions before its own decision. A decision that took its number before the report and committed in between could otherwise take that flag on a `READY` decided from the session up.

Why this is enough: whatever changes what a decision reads is followed by a decision on the same thread, which takes a higher number.
- A session counts as up only if it has been reported up and Artio still has it logged on (`orderEntryReported` and `marketDataReported`, both volatile). A report of a drop clears its role's flag at once, after raising the number. A report of a logon sets it last, after it has started the check of order entry and restored the subscriptions. In shared mode the one session's report sets or clears both. Artio's own flag goes down before a drop is reported, and a decision reading it then decides as if the drop had come just after it. But Artio's flag goes up before a logon is reported: during a reconnect's wait for the market's resend, and before the report starts the check. Reading it alone, a decision there could report `READY` before the check, or before the subscriptions were restored. The code reviewer found this case in T-0132's review.
- The pending subscriptions and the check change on the threads that then recompute. The one exception was a subscription that cannot be sent again, which asks for the market-data session to be disconnected. Until T-0132 it also cleared the pending subscriptions at once, so a decision on another thread could see the session still up with nothing restored pending, and report `READY` before the drop. Now they are cleared at once only if the session is no longer connected, when no decision can read it up. Otherwise they are left for the drop's report, which clears them as any drop does. Until then the restored subscription still pending holds the connector `DEGRADED`. Its send threw before it armed its check, so the check is armed then: if the disconnect is never taken and the session stays up, the check sends it again or fails it, and the connector is not held `DEGRADED` for good ("Restoring subscriptions" says when a disconnect is not taken, T-0133).

A decision dropped for a later one leaves the state to a decision that read at least as late. The decision that started last is never dropped, unless an explicit change overtakes it, and the explicit change's own work covers that case. So the state settles on what the sessions last were. The target is mapped from the state under the lock, so a decision never acts on a state another commit has just replaced. An explicit change sets the state before it raises the number, so a decision that takes its number after the change reads the new state, and one that took it before is dropped.

Holding `stateLock` across the reading was not done. Reading a session takes its library's lock, and the poll thread holds that lock when it takes `stateLock`, so that would be a cycle. Moving every decision onto one thread was not done either. A poll thread reports `READY` on the event that makes it so (the confirming market data, the check's answer) before the caller enqueues that event (R-10, "Pending subscriptions"), and moving the decision would put a thread hop between them.

Until T-0132 the decision was not covered. The case found: a restored subscription failing on the timer thread read both sessions up just before order entry dropped on its poll thread. The drop's decision left the connector `DEGRADED` and started a reconnect, and the timer's then reported `READY` and ended it. The connector stayed `READY` with order entry down, and the agent was not told of the reconnect when it came.

Transition triggers:
- `connect()` called: `NEW` → `CONNECTING`
- All sessions logged on and the check of order entry answered (R-18): `CONNECTING` → `READY`
- Any session disconnects: `READY` → `DEGRADED`
- All sessions logged on after reconnect, the check answered if order entry logged on again, and every restored subscription confirmed: `DEGRADED` → `READY`
- `disconnect()` called: any → `STOPPING` (only valid from `READY` or `DEGRADED`)
- Logout acks received: `STOPPING` → `STOPPED`
- Reconnect attempts exhausted: any → `FAILED`

#### Protocols

Built by T-0136 (R-32). `WireProtocol` is an enum, the registry: `FIX_4_4` (`fix-4.4`, both roles) and `FIX_5_0_SP2` (`fix-5.0sp2`, market data), each with its name, roles, the settings it takes in each role (`settings(role)`: `requests` for market data, none for order entry), the Artio `FixDictionary` its sessions are initiated with (none for `FIX_4_4`, Artio's default, as before; for `FIX_5_0_SP2` the `FixDictionaryImpl` generated with its codecs), and its `DefaultApplVerID` (none; `9`). `byName(name)` finds one. `SessionEndpoint` gains `protocol`, with a constructor of three that gives `FIX_4_4`, so every caller before T-0136 is unchanged; `SessionLink` keeps the endpoint, so a reconnect initiates the session with the dictionary it first had.

**The codecs.** A second execution of the build's codec generation writes FIX 5.0 SP2's into `com.soliscode.simulator.connector.artiogen.fix50sp2`, from two dictionaries, as Artio takes a FIXT pair: the FIXT.1.1 session dictionary that ships in Artio's `artio-session-fixt-codecs` (`FIXT11.xml`, unpacked from its jar at build time, so it is the release the build uses), and `src/main/resources/fix/FIX50SP2.xml`, the standard FIX 5.0 SP2 application dictionary cut to the seven messages of R-32 and every component and field they refer to, unchanged, by `tools/fix-dictionaries/trim.py` from QuickFIX/J's copy of the standard (2.3.1). The cut keeps the generated code to what is used: the whole standard is several hundred messages.

**Logon.** Each library is configured with a `SessionCustomisationStrategy`, `FixtLogons`, stateless since every library's poll thread may call it, that sets `DefaultApplVerID` on a Logon written by the FIX 5.0 SP2 codecs' `LogonEncoder` that has none: Artio's initiator writes the Logon with the session's dictionary and leaves the field, which FIXT.1.1 requires, empty. A FIX 4.4 Logon is another class and is left alone, so one library carries sessions of both.

**Sending.** `ArtioSessionSender` takes the session's protocol. On a `FIX_5_0_SP2` session it encodes 35=V and 35=e with the FIX 5.0 SP2 encoders, populated by the same rules as the FIX 4.4 ones, whose header writes `FIXT.1.1`; Artio takes `BeginString` from the encoder's header, not from the session, so a FIX 4.4 encoder there would send `FIX.4.4` and be refused. Any other message on such a session is refused (`IllegalStateException`): no path sends one, since order entry has only `FIX_4_4`.

**Reading.** `ArtioInboundSessionHandler` takes the protocol too: `initiate` records each session name's protocol (`protocolByCompId`, beside `inboundSequences`, kept across reconnects) before it initiates, and the library's `sessionAcquireHandler` looks it up by the acquired session's local CompID, so a handler made for a reconnected session has it as the first had. On a `FIX_5_0_SP2` session it reads the header (sequence number and `PossDupFlag`, R-20) and 35=Y, 35=f and 35=j with the FIX 5.0 SP2 decoders, into the same events by the same code past the decode: each message's handler reads the fields it uses from its family's decoder, a branch for each, and hands them to one shared step that builds the event (`onSecurityStatus(connector, session, ...)` for 35=f). `InboundMarketDataDecoder` gains a read pass for each family: pass 1 reads the FIX 5.0 SP2 `MarketDataSnapshotFullRefreshDecoder` or `MarketDataIncrementalRefreshDecoder` into the same scratch arrays, and passes 2 and 3 are shared. An order-entry or RFQ type (35=8, 9, R, S, AI, AG, AJ), for which this family has no decoder, is counted as a decode failure and logged; any other type is ignored, as on FIX 4.4, before anything is decoded. `TradingSessionStatus` (35=h), which the market project's venue sends on market-data sessions at its session events, is one.

**The market's version.** The header decoder reads `ApplVerID` (1128): a message that has one other than `9` is refused as a decode failure. Artio does not expose the `DefaultApplVerID` of the market's Logon, so the handler reads it itself: Artio 0.177 makes the session's handler when the connection is made, before the Logon exchange (`LibraryPoller`, `onSessionAcquired`), and passes it every message it parses, the Logon (35=A) included, so the handler sees the market's Logon before any application message of the logon, ahead of its filter of application messages, and on a `FIX_5_0_SP2` session the handler decodes it with the FIX 5.0 SP2 `LogonDecoder` and keeps whether it said `9` for that logon (`acceptedVersion`, reset at each Logon); until a Logon saying `9` has been read, every application message is refused. A reconnect makes a new handler, which starts refusing until its own Logon is read.

**Why generated codecs, not FIX 4.4's with another `BeginString`.** Body fields FIX 4.4 lacks would mostly be read past: a generated decoder, a group entry's included, skips a tag it does not know unless the message knows it. The header would not. FIXT.1.1's header has fields FIX 4.4's lacks (`ApplVerID` (1128), `ApplExtID` (1156), `CstmApplVerID` (1129)), which FIXT allows anywhere after `MsgType`, and the generated FIX 4.4 `HeaderDecoder` stops at the first tag it does not know: a message with `1128` before `MsgSeqNum` (34) would be read with no sequence number, and R-20's numbering would drop it. Outbound, the FIX 4.4 encoders write `FIX.4.4`. Reading FIX 5.0 SP2 by its own dictionary is also what holds when a later message differs in a field the connector uses; the cost is one generated package and a read per codec family.

### Session lifecycle

Creating a connector (`ArtioConnectorBootstrap.createSplitConnector`, `createSharedConnector`):
1. Starts the Artio runtime on first call (lazy, idempotent). The library is configured with `defaultHeartbeatIntervalInS`, which is the `HeartBtInt` every session it initiates proposes (R-06).
2. Builds a `SessionConfiguration` for `<agentId>.OE` and initiates it with `FixLibrary.initiate(...)`, waiting on the `Reply` up to the logon timeout. Then the same for `<agentId>.MD`. In shared mode there is one session, named by the agent id.
3. If a reply does not complete with a session, throws `ArtioInitiationException`. No connector exists yet, so nothing becomes `FAILED` and no event is emitted (R-05).
4. Wraps each session in an `ArtioSessionSender` as it logs on, constructs the `ArtioMarketConnector`, attaches the reconnector, the subscription-confirmation timer, and the logout timeout, registers it under each session id, and reports both sessions up, which takes it to `READY`.
5. If step 2, 3, or 4 throws, every session that had logged on is logged out before the exception goes on (`logOutAbandoned`): each is taken out of the route map, so nothing it receives reaches a connector, and sent a `Logout` through its sender. The method waits, polling the senders, until each has disconnected. A session still connected at the logout timeout is closed, and the wait ends at most half a second after that. The exception thrown is the one that ended the creation, so it still names the failed logon.

`disconnect()` (R-09):
1. Transitions state to `STOPPING`.
2. For each constituent session: `SessionSender.logout()` if it is logged on, which calls Artio's `Session.startLogout()`, sending the `Logout` and leaving the session awaiting the market's; otherwise `requestDisconnect()`, which closes the connection. If `startLogout` reports the `Logout` was not written, the sender closes the connection itself.
3. Schedules, on the bootstrap's timer thread, a check after the logout timeout that closes any session still connected and logs a warning naming it.
4. Returns. The sessions close as the market answers: Artio's poll delivers the market's `Logout`, the connection ends, and `onDisconnect` reports the session down and removes it from the bootstrap's route map. Once neither session is logged on at such a report, the connector is `STOPPED`.

`ArtioConnectorBootstrap.close()` first calls `awaitLogouts`, which polls the route map until it holds no session of a connector that is `STOPPING` or `STOPPED`: a session is in the map until it disconnects, so such an entry is a session still waiting for its answer. It waits at most the logout timeout and half a second, the margin letting the timeout's own close land. Then it stops the poll thread and releases the runtime as before.

`Session.requestDisconnect()`, which the first version used for `disconnect()`, closes the connection without sending anything: the market saw a remote disconnect, never a logout. Against the embedded market the answer to a `Logout` arrives in about 20 ms.

Reconnect (when enabled and a session drops unexpectedly):
1. Schedule a reconnect attempt at `kernel.currentTime() + backoff`.
2. If `FixLibrary.initiate(...)` succeeds and `onSessionLogon` arrives, the affected session is back; the connector re-evaluates aggregate state.
3. Exponential backoff: `backoff = min(initial-backoff * 2^attempts, max-backoff)`. Reset to initial on successful logon.

### Files on disk

`ArtioConnectorBootstrap.startIfNeeded` creates one working directory with `Files.createTempDirectory("simulator-artio-")` and puts everything under it (R-15):

| Path | What | Set with |
|------|------|----------|
| `aeron/` | The embedded media driver's directory | `MediaDriver.Context.aeronDirectoryName` |
| `engine-logs/` | The engine's sequence-number and session-id files, about 40 MB. Not created when the caller supplies `engineLogDir` | `EngineConfiguration.logFileDir` |
| `engine-monitoring` | The engine's counters, 4 MB | `EngineConfiguration.monitoringFile` |
| `library-monitoring` | The library's counters, 4 MB | `LibraryConfiguration.monitoringFile` |

`close()` and a failed start both go through `releaseRuntime`, which stops the poll thread, closes the library, the engine, and the driver, and then removes the directory with Agrona's `IoUtil.delete`. A failure to remove it is logged and does not fail the close. If the poll thread could not be stopped in time it may still have the library's monitoring file mapped; the file is removed under it, which is harmless.

After a failed start the bootstrap can be started again: the fields are cleared and the shutdown flag lowered. The exception is a poll thread that would not stop, which leaves the bootstrap closed, because a second start would run beside it.

Until T-0048 the engine logs went to a temporary directory of their own that nothing removed, and the two monitoring files to Artio's default places. A day of test runs left 1,338 log directories, 52 GB, and filled the disk.

### Thread model

Three kinds of thread use the Artio library:
- **Agent drain thread** (a kernel FJP worker, or the scheduler thread for a synchronously dispatched wakeup, holding the per-agent guard): calls `submit`, `cancel`, `replace`, `subscribe`, reads `state()`.
- **Artio poll threads** (`simulator-artio-poll-0`, `-1`, ..., one per library): each runs its library's `FixLibrary.poll`, which invokes the inbound `SessionHandler` callbacks and sends Artio's own session traffic.
- **Connector-creating thread**: calls `FixLibrary.initiate` and waits for logon.

Artio supports only one thread at a time on a library and its sessions, and all of a library's sessions share one outbound publication. `ArtioConnectorBootstrap` therefore gives each library a lock of its own — a fair `ReentrantLock` — and every use of a library or one of its sessions holds that library's lock:

- the library's poll loop takes it around each `poll`;
- `ArtioSessionSender` takes its session's library lock around `trySend`, `isActive`, `isConnected`, `startLogout`, and `requestDisconnect`, and encodes inside it, so its pre-allocated encoders are covered too;
- `initiate`, the wait on its reply, `isConnected`, and `FixLibrary.close` take the lock of the library concerned.

**Several libraries (built, T-0062).** The bootstrap runs `BootstrapConfig.libraries` libraries (four by default) in the one engine, each in a private `Library` holding the `FixLibrary`, its lock, its poll thread, and its close state. A connector is given the next library in turn when it is made, both its sessions are initiated on that library, and a reconnect re-initiates them there (`SessionLink` carries the library). Every library subscribes to the engine's one inbound stream and skips messages addressed to another library after reading only their header (`LibraryPoller.onMessage` compares the library id before any session work), so a library's poll thread decodes only its own sessions' messages. Artio's engine is held back by its slowest library's subscriber, so one library that falls behind slows the others' inbound traffic too. The libraries are numbered 1 to N for Artio, and their monitoring files are `library-monitoring-0` to `-N-1` in the working directory. The engine, the media driver, the timer thread, and the lost-runtime handling are shared.

Why: with one library, one poll thread decoded every inbound message of every session, about 28 µs each, and held the one lock 73 to 78% of the time; every send waited about 300 µs for it, and at 84 agents on 100 instruments the market's first answer to an order reached the agent 0.2 s (traders at 2 Hz) to 0.65 s (5 Hz) after it was sent. Decoding off the poll thread under the one lock was considered and not chosen: it keeps a single ceiling on inbound messages and adds a copy and a thread hop per message.

The lock is fair so that a sender waits for at most the poll in progress; with an unfair lock a poll loop that releases and immediately re-takes it can starve senders. It is reentrant because `poll` runs inbound handlers, and a handler may send. Inbound handlers only enqueue into the agent's mailbox, which never blocks, so there is no second lock to order against.

Shutdown follows the same rule: `close()` signals every poll loop, waits for each thread to terminate, and only then closes that thread's library under its lock (F-004 R-07). A poll thread that does not stop in time closes its own library as it leaves its loop. `ArtioConnectorBootstrapLifecycleTest` starts and closes the real Artio runtime repeatedly and asserts the poll thread never fails.

`ArtioSessionSenderLockingTest` checks that each session call is made with the lock it was given held, and fails the build if any class other than `ArtioSessionSender` and `ArtioConnectorBootstrap` calls `trySend` or `FixLibrary.poll`. `ConcurrentSendStressTest` (integration) drives two submitting threads against the poll thread through real sessions, on a runtime of one library so that all three share it.

Connector state:
- `state`: `AtomicReference<MarketConnectorState>`. It is read without a lock by the drain thread, the poll threads and the timer thread. It is changed only under `stateLock`, by an explicit change or by a decision that is still current (see "State machine").
- `stateLock`: a leaf lock (T-0131). It may be taken while a library's lock is held, never the other way round. While it is held, nothing is sent and no library is reached. The only other locks taken under it are the mailbox's own and, through the `Reconnector`, the timer's queue: `ReconnectScheduler.scheduleIn` only queues the task, and never runs it on the calling thread.
- `decisionVersion`: an `AtomicLong`. A decision takes its next number before it reads anything, and commits only while that number is still the latest. A session's report raises it first, and an explicit change raises it after setting the state (T-0132).
- `clOrdSequence`: `AtomicLong` — incremented by the drain thread only.
- `orderEntrySession` / `marketDataSession`: `SessionSender` references set at construction, never reassigned.

### Pending subscriptions

A `PendingSubscription` is a request that has been sent and not yet confirmed: the original `MarketDataSubscriptionRequest`, the set of its instruments still silent, how many times it has been sent, the `MDReqID`s of the latest send (one per instrument asked for), and whether it is a restore. `subscribe` creates one before sending, so market data arriving at once is not missed; `restoreSubscriptions` creates one per remembered subscription.

- **Confirm.** `onMarketData` removes the event's instrument from every pending subscription. One with nothing left silent is dropped from the pending list. The check is skipped when nothing is pending, which is the steady state.
- **Retry.** Each send schedules a check on the scheduler supplied through `setSubscriptionConfirmation`, after `SubscriptionConfirmPolicy.waitAfterSend(n)`, the timeout times 2^(n-1) for the n-th request, cut to what is left of `deadlineNanos()`, and notes how many instruments are still silent (`unconfirmedAtArm`). The check does nothing if the subscription has been confirmed, a later wait has been armed since (`arms`), or the session is down. Otherwise it adds its wait to `waitedNanos`, saturating, and: fails the instruments still silent if that reaches `deadlineNanos()`, the timeout times 2^maxSends; if fewer are silent than when the wait began, arms the same wait again, cut to the deadline, without sending or counting a request; if not, sends a request for each instrument still silent, or fails the subscription if the allowed requests are used up. The failure's text is as before, `no market data for [..] after n request(s)`. Doubling the waits, and not counting progress against a subscription, keep the connector from sending a slow market more of what it is slow to serve (T-0088: a fixed 2 s wait sent 9,659 of 15,300 pairs three times at the start of NASDAQ Regular).
- **Reject.** `ArtioInboundSessionHandler` passes a 35=Y to `onMarketDataRequestReject`, which fails the pending subscription whose latest send includes the `MDReqID` it names.
- **Request mode.** `sendPending` collects the instruments still silent and, by `SubscriptionRequestMode`, writes a 35=V for each or one 35=V for all. The mode is a field of the connector set from `BootstrapConfig`, read at each send, so re-sends and restores follow it. With a request per instrument, if the session refuses one part-way through, the earlier instruments have been sent; `subscribe` still reports failure and forgets the subscription, so the agent may receive market data it did not, in the end, subscribe to. A combined request is sent whole or not at all.
- **Fail.** The subscription is removed from the pending list and from `activeSubscriptions`, a `MarketDataSubscriptionFailedEvent` is enqueued, and the aggregate state is recomputed, since a failed restore no longer holds the connector back.

If a re-send is refused or throws, the session itself is suspect: the connector asks for it to be disconnected, and the reconnect cycle re-establishes it and, if the disconnect is taken, restores every subscription. A restore refused part-way leaves the subscriptions after the refused one unsent, each with its check armed ("Restoring subscriptions"); a check that finds its subscription never sent sends it as its first request, and the wait before it counts toward neither the deadline nor a re-send.

### Reconnect

`Reconnector` holds the backoff logic and knows nothing about Artio: it is told when a session drops and when it recovers, and between the two it asks a `ReconnectScheduler` to run its attempt callback after each backoff. `ArtioConnectorBootstrap` supplies the three Artio-specific pieces when it builds a connector:

- **The scheduler** is a single daemon thread, `simulator-artio-timer`, on wall-clock time. Subscription-confirmation checks run on it too.
- **The attempt** walks the connector's session links (role, sender, CompID, endpoint). For each link whose session is not logged on it calls `FixLibrary.initiate` again, waits for the logon, points the link's `ArtioSessionSender` at the new `Session` (`rebind`), restores the session-id route for inbound dispatch, and reports the session up. A logon that fails or times out throws, which `Reconnector` counts as a failed attempt.
- **The failure callback** moves the connector to `FAILED`.

The trigger is the state machine. Artio's `onDisconnect` callback reports the session down, and the decision that follows, `DEGRADED` with a session down, starts the reconnector. Reporting the session up leads to a decision with every session up, which stops it. Reconnect work re-initiates a session on the library it belonged to, and obeys that library's lock like every other use of Artio, and is abandoned once shutdown has been requested.

**Restoring subscriptions.** `ArtioMarketConnector` keeps every subscription that is in effect or being established in `activeSubscriptions`. `onSessionStateChange` owes a restore (`restoreOwed`, below) when a session that carries market data goes down — the market-data session in split mode, the one session in shared mode — and discards whatever was pending on it. When a session is next reported up and the market-data session is logged on, the connector sends every remembered subscription again as a pending subscription marked `restored` (see "Pending subscriptions"). The aggregate state is `READY` only when both sessions are logged on and no restored subscription is pending, so the `READY` event reaches the agent only once its market data is back.

**A refused restore, and a disconnect not taken** (Built, T-0133). `restoreSubscriptions` adds every remembered subscription to the pending list before it sends the first, so a drop's report clears them all together. If one is refused or its send throws, the connector asks for the market-data session to be disconnected, as for any refused re-send, and sends none of the rest then: the session is suspect, and a disconnect is coming. Each of the rest has its check armed instead, after the first request's wait. Until T-0133 the restore returned at the refusal, and the rest had no pending entry, no request and no check. That was harmless while the disconnect was taken, since the next logon restored everything; when it was not, they were lost without a word, with no market data and no `MarketDataSubscriptionFailedEvent`. With Artio a refused disconnect is only late (below), so that case needs a `SessionSender` over a transport that drops a refused disconnect; the connector does not rely on which it has.
- **The disconnect taken.** The drop's report clears the pending list, so the armed checks find their subscriptions gone and do nothing. The next logon restores every subscription, each once, as before.
- **The disconnect not taken.** The connector reads the session after asking: still logged on means the request was not taken, no drop will be reported, and no logon will restore. The checks then carry the subscriptions: each sends its own, or fails it once its requests are used up, and the agent is told. The restore the request owed is withdrawn, or a later logon of the other session (order entry in split mode) would send every subscription again on top of those pending. The restore owed is a token (`restoreOwed`, an `AtomicLong`, 0 for none), set afresh by every drop of market data and by every refused re-send. The refusal swaps its own token in, keeping the one it replaced, and on a disconnect not taken puts that one back by compare-and-set of its own: a restore a drop owed before the refusal is kept, and a drop reported on another thread since, which has set a token of its own, still has its restore.
- **What `requestDisconnect` reports** (decided in T-0133). `SessionSender.requestDisconnect` stays `void`, and `ArtioSessionSender` does not report a disconnect Artio did not write. Artio's `Session.requestDisconnect()` returns a negative position when the request is not written, and then leaves the session `DISCONNECTING`, no longer active, and writes the request again on each poll until it is (Artio 0.177, `Session.poll` and `onDisconnecting`). With Artio a refused disconnect is late, not lost: the session reads as not logged on at once and its drop is reported when the request is written. A result from the sender would add nothing the session's state after the call does not say, and it would say it for Artio only: the connector reads the state, so a `SessionSender` over a transport that does drop a refused request is covered as well. `ArtioMarketConnectorResubscribeTest` drives both cases, the not-taken one with `StubSessionSender.setIgnoresDisconnect`, which stands for such a transport, not for Artio.

The reconnector is told under `stateLock`, in the step that changes the state (T-0132). Both calls are idempotent, and both only change the reconnector's atomics and queue its next attempt, so they are safe under the lock.
- **A committed decision.** `sessionDropped` if its target is `DEGRADED` and it read a session down; `sessionRecovered` at any other target, including `STOPPING` and `STOPPED`. A dropped decision tells it nothing, and neither does one that found the state terminal.
- **An explicit change.** `connect()` and `disconnect()` call `sessionRecovered`, so a cycle running when the agent disconnects starts no further attempt (R-10). An attempt already under way on the timer thread is not stopped: it may still log a session on, and the logout timeout closes that session, as it does any session still connected after `disconnect()`. `onFailure` comes from the reconnector giving up, and `abandon()` from a connector never handed out; neither calls it.

So a cycle runs while the connector is `DEGRADED` with a session down. A connector waiting for a restored subscription, or for the answer to its check, is `DEGRADED` with nothing left to reconnect, and does not use up reconnect attempts. A connector still `CONNECTING` starts no cycle, as before. A drop whose session is back before the decision reads it (`READY` to `DEGRADED` with both sessions up, waiting for the check) starts none either.

Until T-0132 the calls were made after the lock, each from what its own thread had read: `sessionRecovered` when every session was logged on, and `sessionDropped` on the `READY → DEGRADED` transition or on a drop while already `DEGRADED`. A stale `sessionRecovered` could follow a drop's `sessionDropped` and end a cycle that was still needed. A cycle running at `disconnect()` went on.

Each scheduled attempt carries the number of the drop-and-recover cycle it belongs to, so a task left over from a cycle that has already recovered does nothing if it fires during a later one.

**Sequence numbers** (T-0082, R-20). Artio is run without a message archive (`logInboundMessages(false)`, `logOutboundMessages(false)`), so its sequence numbers are transient: by default each logon starts at 1. `initiate` sets them itself. A first logon sets `resetSeqNum(true)`, so the Logon carries `ResetSeqNumFlag=Y`, and gives the session name a new `InboundSequence`. A reconnect of the link that carries order entry sets `initialSentSequenceNumber` to one after the dropped `Session`'s `lastSentMsgSeqNum()` and `initialReceivedSequenceNumber` to one after the name's `InboundSequence.lastTaken()`; a market-data link logs on as at first. When the market's Logon comes with a higher number, Artio sends a `ResendRequest` for the gap; with no archive, Artio's engine answers the market's `ResendRequest`s with gap fills (its `GapFiller`).

- **Taking each message once.** `InboundSequence`, one per session name, kept by the bootstrap across reconnects, holds the highest `MsgSeqNum` of an application message taken in. `ArtioInboundSessionHandler` reads the header first (the generated `HeaderDecoder`, which stops at the body), passes over session messages and anything Artio marked invalid (`OnMessageInfo.isValid()`), and drops a `PossDupFlag=Y` message at or below the mark. Session messages are not counted because they interleave with a resend: the market's own `ResendRequest` arrives numbered ahead of the messages it is resending, and counting it would have the resent fill taken for a duplicate, as the first version of `SequenceNumbersSmokeTest` found. A message without the flag below the mark is the market starting again, and resets it.
- **Routing a resend.** The bootstrap removes a session's route when it disconnects. What the market resends arrives as the logon completes, before `initiate` returns, so the reconnect puts the route back first, under the old `Session`'s id: Artio gives a session name the same id each time it logs on to the same engine.
- **Waiting for the resend.** After the logon the reconnect waits, at most the logon timeout, until `Session.awaitingResend()` is false, and only then reports the session up, which sends the check of order entry. Sending at once let the market's answer to the check overtake its replay; Artio counted it, marked it invalid as out of turn, and stayed waiting for a resend that never ended, so every later message was invalid and the check was never answered (found by `SequenceNumbersSmokeTest`, traced with `-Dfix.core.debug=FIX_MESSAGE`).
- **The end of day.** A Logon with `ResetSeqNumFlag=Y` from the market mid-session is Artio's (`Session.onResetSeqNumLogon`): it answers with a reset Logon and starts both sides again at 1. Nothing in the connector sees it.

### Checking order entry

Added by T-0076 (R-18). `ArtioConnectorBootstrap` gives every connector it makes an `OrderEntryConfirmPolicy` and its timer (`setOrderEntryConfirmation`); a connector without one, as in most unit tests, is `READY` at logon as before.

- **Starting a check.** `onSessionStateChange(ORDER_ENTRY, true)` creates an `OrderEntryCheck` and sends the first check through the ordinary `send` path, as a `NewOrder` for `CHECK_SYMBOL` under the next ClOrdID of the connector's `ClOrdIdSource` (R-19), which it adds to `checkIds`, the latest 256 checks' IDs. The check is held in an `AtomicReference`; `recomputeAggregateState` reports `READY` only while it is empty. A shared-mode connector reports its one session up under both roles; the check starts on the `ORDER_ENTRY` report only. A connector that is stopping, stopped or failed sends none.
- **The answer.** `onExecutionReport` looks at the ClOrdID before anything else. One in `checkIds` is a check's: it clears the check, if one is waiting, and recomputes the state, and is never enqueued. The answer arrives on the library's poll thread, so `READY` is reported from there.
- **The timeout.** Each send schedules a look on the bootstrap's timer after the policy's timeout. It does nothing if the check has been answered or replaced, a later send has been made, or the session is down. Otherwise it sends another check, or, when the checks are used up, calls `requestDisconnect` on the session, whose drop starts the reconnect cycle.
- **A drop.** `onSessionStateChange(ORDER_ENTRY, false)` discards the waiting check, so its timeouts do nothing; the next logon starts a new one.
- **At creation.** `createSplitConnector` and `createSharedConnector` report the sessions up and then park, as the logon wait does, until the connector is `READY` or the logon timeout passes. On timeout they call `abandon()`, which sets `FAILED` without an event and discards the check, so that closing the sessions starts no reconnect, and throw; the caller's existing clean-up logs the sessions out (R-05). `ArtioMarketLink.open`'s own wait for `READY` is then already satisfied.

**The logout timeout and a reused `Session`.** Found while testing T-0076: Artio gives a library the same `Session` object for the next logon of the same session name. A connector that had stopped, whose logout timeout fired 5 s later, found its sender's `Session` connected again, now another connector's, and dropped it. `disconnect()` now clears two flags, one per session, that `onSessionStateChange(role, false)` sets when the session's connection closes, and the timeout drops only a session whose close it has not heard of. Within one run an agent's connector is made once, so this showed only in tests that make the same agent's connector again and again.

## Data Flow

```mermaid
sequenceDiagram
    participant A as Agent (drain thread)
    participant C as ArtioMarketConnector
    participant S as Artio Session
    participant N as Artio NIO thread
    participant K as AgentKernel

    A->>C: submit(Order)
    C->>C: state check (READY?)
    C->>C: encode NewOrderSingleEncoder
    C->>S: trySend(encoder)
    Note over S: framed and queued for NIO write

    Note over N: later, on inbound dispatch
    N->>C: onMessage(ExecutionReport)
    C->>C: decode, build ExecutionReportEvent
    C->>K: enqueue(agentId, event)
    K->>A: drain → onExecutionReport(event)
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| `submit` called when state != READY | Throws `ConnectorNotReadyException` | Agent code observes the failure synchronously; no implicit buffering. |
| `Session.trySend` returns false | Throws `ConnectorNotReadyException(state, "outbound backpressure")` | Distinct sub-cause; agent may retry on next wakeup. |
| `Session.trySend` throws | Logged at ERROR; rethrown as `ConnectorNotReadyException(state, "transport failure ...")` with the original as its cause | The message was not sent. The agent gets the one failure the `MarketConnector` contract documents, so its normal handling applies and a lost order cannot pass as an unrelated handler crash. |
| Inbound market-data decode fails | Log at WARN, drop the message without applying any of it; the book may lag until the next 35=W | Validation completes before the book is touched, so a bad message cannot leave a half-applied delta. |
| `MarketDataRequestReject` (35=Y) received | Fail the pending subscription whose latest send includes that `MDReqID`: log at ERROR and deliver a `MarketDataSubscriptionFailedEvent` with reason `REJECTED` to the agent. A reject naming no request the connector is waiting on is ignored. | R-14: a subscription the market refused is not in effect, and the agent is told. |
| Inbound execution report or cancel reject fails to decode | Log one ERROR line carrying the exception and the raw FIX message (SOH shown as `\|`), drop the message, and count it in `ArtioConnectorBootstrap.inboundDecodeFailures()` | The agent loses that report, so the log line must be enough to diagnose it without a packet capture. The counter covers market-data drops too and lets a test assert that nothing was dropped. |
| First logon does not complete: timeout, refused connection, or a logon the market rejects | `createSplitConnector` / `createSharedConnector` throws `ArtioInitiationException`. No connector is created, no state changes, no event is emitted. Every session of the connector that had logged on, such as the order-entry session when the market-data logon fails, is logged out first, and the method throws once it has closed | There is no connector yet to carry a state, and no agent registered to receive an event. The caller, `ArtioMarketLink`, reports it and the run starts no agent (R-05). |
| Making the connector fails after its logons completed | Each of its sessions is logged out as above, then the exception goes on | Nothing would own the sessions, and each would hold its session name at the market until the bootstrap closed (T-0050). |
| A logon during a reconnect attempt does not complete | The attempt counts as failed and the next is scheduled after the backoff | R-10. |
| Reconnect attempts exhausted | Transition to `FAILED`; emits `SessionStateEvent(FAILED)`; further `submit` calls throw. The only way a connector becomes `FAILED` | Bounded retry policy. Attempts are unlimited by default, so by default this does not happen. |
| The market does not answer a `Logout` within the logout timeout | Log at WARN naming the session and close its connection | R-09: stopping must not wait on a silent market. |
| A subscription gets no market data, or the market rejects it | Re-send up to the configured number of requests; then, or at once on a reject, log at ERROR, forget the subscription, and deliver `MarketDataSubscriptionFailedEvent` on the must-deliver lane | A request sent just after logon can be lost by the market with no reject, so silence is the only signal. The agent must learn that it is not subscribed. |
| Market rejects a cancel or replace | Deliver `OrderCancelRejectEvent` on the must-deliver lane | The order is still working; the agent must know its request did not take effect. |
| Inbound message for unknown `ClOrdId` | Forwarded to the agent as `ExecutionReportEvent` regardless | The agent owns its `ClOrdId` accounting; the connector doesn't second-guess. |

## Open Questions

- **How does the connector signal back-pressure on outbound to the agent in a useful way?** A message Artio does not take is reported to the caller as a `ConnectorNotReadyException` (R-13); the agent kinds count it and try again at their next decision. A richer API might offer a `submitAsync(Order, retryPolicy)` variant. Deferred.
- **Should `subscribe` be implicit at `connect()` time from the agent's `MarketDataSubscription`, or always explicit?** It is explicit: the agent calls `subscribe` from `onStart`. The built-in kinds do so through `TradingAgent.subscribeToInstruments`, at the depth the scenario gives (F-007), so no scenario author writes it; a custom agent still must.

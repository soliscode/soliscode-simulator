# Feature 010 — What the simulator needs from the market

**For the market project.** Written 2026-10-13 from the simulator's side, for [Feature 010](requirements.md): starting the market from a scenario bundle and running a 100-instrument scenario ("NASDAQ Mini") against it. The simulator project does not change the market's code, so each item is a question to answer or a request to consider. Each says what the simulator saw, what it needs, and what it will do if the answer is no.

What was checked is the market's source as it stood on 2026-10-13, the behaviour of its jars inside the simulator's integration tests, and, from 2026-10-14, the simulator's scale measurement (T-0054): up to 200 agents on 100 instruments against the market embedded in one JVM, with the jar installed on 2026-10-13 at 17:21. The measurement's full results are in the [F-010 design, Scale](design.md#scale). Where a statement is a reading of the source and not an observation, it says so.

## Summary

| Item | Kind | Blocks |
|------|------|--------|
| M-1 A market that trades continuously with no daily schedule | Question, perhaps a request | An open-ended run |
| M-2 Starting a standalone market from its jar with an external configuration | Question | The launcher |
| M-3 Knowing when the market is ready, and stopping it | Question | The launcher |
| M-4 One instance listing 100 instruments, and the units of `max-price` | Question | NASDAQ Mini |
| M-5 Market data stops at about 200 sessions and 2,300 subscriptions | Report and question | A larger population |
| M-6 The resting-order limit acts across sessions and is reported as exposure; the inbound queue fills | Report and question | NASDAQ Mini, until configured round |
| M-7 Log lines for heartbeats and logouts | Request | Nothing. Noise |
| M-8 Temporary directories left behind | Report | Nothing. Disk |
| M-9 A stable build to run against | Request. **Answered** by the market's releases; the simulator uses 1.0.2 | Nothing |
| M-10 A market does not survive the machine sleeping | Information | Nothing |
| M-11 Market data stops under load while trading carries on | Report. **The most urgent** | NASDAQ Mini (T-0056) |

## Configuration requested

The simulator reaches the market only through the configuration file it starts the market with ([F-010 R-06](requirements.md#r-06--the-markets-instrument-and-session-lists-are-derived-not-written)), so what the market makes configurable a scenario bundle's `market.yaml` can set, and what it does not, no scenario can change. Seven of the items above are best answered by a setting. The names below are suggestions; some of these may already exist under other names, which was not checked.

| Item | Setting asked for | What a scenario could then say |
|------|-------------------|--------------------------------|
| M-1 | A trading-schedule mode with no daily cycle, such as `market.trading-schedule.mode: continuous`, in which every instrument trades continuously from start to stop with no auctions, no close, and no end of day | "This market trades continuously until it is stopped." NASDAQ Mini cannot run open-ended without it |
| M-6 | An explicit scope for the resting-order limit, such as `market.pre-trade.max-resting-orders-scope: session \| firm \| venue` | A market maker's 200 quotes are not counted against other participants. Reporting a count refusal as a count refusal, not as exposure, is a fix and is asked for separately |
| M-5 | A configured maximum of market-data sessions and of instrument subscriptions, answered with a `MarketDataRequestReject` (35=Y) when reached; and a conflation policy, such as `market.market-data.conflation: none \| per-instrument` with an interval | The market refuses a subscription it will not serve, so the simulator can tell the agent at once, and a scenario chooses between every update and fewer, fresher ones |
| M-4 | Instrument price bounds (`min-price`, `max-price`) in the same units as wire prices, or a stated price scale per instrument | A bundle writes price bounds from its instrument table without knowing the market's internal scale |
| M-3 | A readiness signal that works with the web server off: a file written, or a log line, once the acceptors are bound and the market-data engine is serving, at a configured path | The orchestrator waits for the market to be ready, not for its ports to open, which happens before market data is served |
| M-8 | A base directory for the market's Artio and Aeron working files, all removed on shutdown | One market run leaves nothing behind, and the orchestrator can put the files in its run directory |
| M-10 | A configurable Aeron driver timeout, for development | A development machine can sleep without the market aborting, while a production configuration keeps the strict default |

M-7 (session messages logged as unsupported) could be hidden by a logger level, but the request is that they not be logged as unsupported at all. M-2 and M-9 are not configuration.

## M-1 — A market that stays open

**Seen.** Since the market's T-0238 and T-0242, a market started outside its trading hours puts every instrument in the state its schedule gives for that moment and runs the end of day: instruments are `CLOSED` or in `PRE_OPEN`, and every order is refused ("Instrument not available for trading", "Order type not permitted in current market phase: PRE_OPEN"). The simulator's tests met this on 2026-10-12 and now start the market on a fixed clock inside a trading day (`market.clock.start`, `market.clock.anchor`), as the market's own system tests do. `market.trading-schedule` describes one daily sequence: pre-open, opening auction, continuous trading, closing auction, post-close. Reading `TradingScheduleProperties`, no setting was found that removes the sequence.

**Needed.** NASDAQ Mini is continuous trading only and runs until stopped, possibly for days. It needs every instrument in continuous trading from start to stop, with no auction, no close, and no end of day, whatever the time.

**Questions.**
1. Is there a supported way to run a market with no trading schedule, always in continuous trading?
2. If not: is a schedule whose continuous phase covers the whole day, every day, valid, and what happens at midnight and at the end-of-day cut?
3. `market.trading-scheduler.reconcile-on-start: false` stopped the start-up reconciliation in a test, but the end-of-day catch-up still ran and moved instruments to `PRE_OPEN`. Is `market.eod.trigger: MANUAL` the intended way to stop that?
4. The fixed clock works for a test of a few seconds. Is running for days on a clock that started at a fixed moment supported, and what happens when that clock reaches the close?

**If no.** A run ends when the market's trading day does, and the simulator's report says trading stopped. A standing market would then need the day's phases supported by the simulator's agents, which is a much larger piece of work on this side.

## M-2 — Starting a standalone market with an external configuration

**Seen.** The simulator's tests start the market inside the test JVM with `SpringApplicationBuilder(MarketApplication.class).profiles("topology-a")` and a profile file of their own on the classpath. An executable jar, `market-app-1.0-SNAPSHOT-boot.jar`, is installed alongside the plain one. The simulator has never started it.

**Needed.** The simulator's orchestrator will start the market as a child process: `java -jar <boot jar>` with a configuration file it writes (instruments, firms, sessions, and settings passed through from the scenario bundle) and ports it chooses.

**Questions.**
1. Is `java -jar market-app-…-boot.jar` with `--spring.profiles.active=topology-a` and `--spring.config.additional-location=<file>` the supported way to run a single-process market from outside the project? If not, what is?
2. Which JVM flags does it need? The simulator's tests pass `--enable-preview`, `--sun-misc-unsafe-memory-access=allow`, `-XX:+EnableDynamicAgentLoading`, and several `--add-exports` and `--add-opens` for Agrona, Aeron, and Artio.
3. Which settings must a single-process, in-memory market have that the tests' profile file may be getting by accident? That file was copied from the market's own `application-topology-a.yml` and trimmed; it turns persistence, metrics, RFQ, and rate limiting off.
4. Is the configuration format the simulator would write (`market.instruments[]`, `market.firms[].sessions[]`, `market.sessions.list[]`) stable enough to generate, or is there a preferred way to supply instruments and sessions, such as the runtime configuration of the market's feature 039?
5. The market has its own production orchestrator (feature 036). The simulator's need is much smaller: one process on one machine. Is there anything in feature 036 the simulator should use, or avoid colliding with?

**If the answer is unclear.** The simulator will do what its tests do, as a child process, and will need telling when that stops working.

## M-3 — Ready, and stopped

**Needed.** To know when a started market can take logons, and to stop it cleanly.

**Questions.**
1. The simulator would treat the market as ready when its order-entry and market-data ports accept a TCP connection. In the tests the market answers a Logon before its market-data component has acquired the session, and drops what arrives in between without a reject; the simulator works around that by re-sending subscriptions. Is there a better readiness signal, such as a health endpoint, that is available with the web server off?
2. Is `SIGTERM` the supported way to stop a single-process market, and how long may it take?
3. Does the market write anything on exit that a caller should wait for?

## M-4 — 100 instruments on one instance

**Seen.** The tests' profile lists two instruments, both on shard 0, with `matching.thread-count: 1`, `max-price-levels-per-instrument: 500`, `order-state-pool-size: 1024`. The tests use a tick size of 1 so that a price in ticks is the price on the wire.

**Needed.** 100 instruments, each with a tick of one cent expressed as a tick size of 1, at prices from about 1,000 to about 150,000 ticks ($10 to $1,500), with perhaps a few hundred resting orders in total per instrument.

**Measured.** 100 instruments on one shard with `thread-count: 1` worked, at up to about 1,500 orders a second. Orders at a wire price of 10,000 were refused with "Price above maximum" against `max-price: 10000000`; the simulator's tests never met this because their prices are 100 to 400. So `max-price` appears to be in an internal unit, the wire price times 10,000 or similar. The measurement set it to 10^12.

**Questions.**
1. What unit are an instrument's `min-price` and `max-price` in, and what should they be for prices of $10 to $1,500 quoted in cents with a tick size of 1?
2. What should `thread-count`, the shard of each instrument, and the pool sizes be for 100 instruments, and what is the cost of each instrument in memory?
3. Is `max-price-levels-per-instrument` a count of occupied levels or a range of prices? A $900 stock moving two percent crosses 1,800 one-cent levels.
4. Are there limits on the number of instruments in one process?

## M-5 — Market data at about 200 sessions

**Needed.** About 85 agents, each with an order-entry session and a market-data session, each in a firm of its own (the tests put each agent in its own firm so that self-match prevention does not stop them trading with each other). A few sessions subscribe to all 100 instruments at depth 5 with trades; the rest to about 10 each. In total about 1,200 instrument subscriptions.

**Measured.** Up to 150 agents (150 market-data sessions, about 1,700 instrument subscriptions) every subscription was answered with market data. At 200 agents on 100 instruments (200 sessions, about 2,300 subscriptions) the market logged every `MD subscribe`, including the second and third request the simulator sends when no data arrives, and sent market data for almost none: 195 subscriptions went unanswered after three requests, and no reject was sent. 200 agents on 2 instruments were served normally. Below the ceiling, the amount of market data delivered for the same run varied up to sixfold between repeats, with similar trading. The machine was heavily loaded by other work throughout.

**Questions.**
1. Is there a limit, configured or not, on market-data sessions or on subscriptions, and what happens when it is reached? A reject (35=Y) would let the simulator tell the agent at once.
2. Is the market-data engine expected to conflate or skip updates under load, which would explain the varying volume?
3. Is one market-data session subscribed to 100 instruments within what the market-data engine expects, and what does it send on subscription: a full refresh per instrument?
4. A market-data request naming several instruments now subscribes all of them (fixed after the simulator's T-0033). Is there a limit on how many one request may name?
5. Are 85 firms and 170 sessions on one acceptor within expectations, and is one firm per agent the right way to let agents trade with each other?
6. Full refreshes or incremental updates: which should a client that subscribes to 100 instruments prefer?

## M-6 — Limits

**Needed.** A market maker with a bid and an offer on each of 100 instruments has 200 resting orders and may replace many of them each second. Orders are sized by notional value, so a quote may be 2,000 shares of a $12 stock or 20 of a $1,200 one.

**Measured.**

- From 50 instruments on, with four market makers each resting at most 200 orders, most orders were refused with "Open exposure limit exceeded". The exposure limits were set far beyond anything reached. The refusals stopped when `pre-trade.max-resting-orders` was raised from 512 to 20,000. Reading the source, `OpenOrderTracker.tryAddOrder` refuses for either the count or the exposure, and `PreTradeValidator` reports both as an exposure refusal; the tracker's comment says it is per session, but the observed limit was reached by sessions that each held far fewer than 512 orders, so it appears to be shared. Two requests: report a count refusal as one, and say whether the count is per session, per firm, or per venue.
- At 100 instruments with `transport.inbound-queue-capacity: 128` the market logged "Matching dispatch FAILED (shard queue full)" and refused orders with "Venue busy - request not processed (queue full)". At 8,192 this did not recur.
- `matching.order-state-pool-size` must be at least `pre-trade.max-resting-orders`, which the market's validator enforces.

**Questions.**
1. Which limits apply per session and per firm by default, and which must the scenario's `market.yaml` raise: resting orders (`pre-trade.max-resting-orders`, 512 in the tests), rate limits (off in the tests), position, notional, and exposure limits (set very high in the tests)?
2. Are there price bands or fat-finger checks relative to a reference price that orders at these prices would trip, and what is the reference price of an instrument that has not yet traded?
3. What does a client see when it hits each limit: a reject on the order, a business reject, a disconnect?

## M-7 — "Unsupported MsgType" for session messages

**Seen.** The order-entry acceptor logs `Unsupported MsgType=30 on session …` when a client's Heartbeat arrives and `Unsupported MsgType=35` for a Logout, and then handles both correctly: the session is recorded as ended by `LOGOUT`. The numbers are the message type's character code in hexadecimal.

**Requested.** That session-level messages not be logged as unsupported. With 170 sessions and a 30-second heartbeat it is a line every fraction of a second, at WARN.

## M-8 — Temporary directories

**Seen.** On 2026-10-13 the developer machine's temporary folder held about 40 GB that the market's builds and tests appear to have left: `artio-engine*` (848 directories, 13 GB), `artio-session*` (320, 13 GB), `fix-library-*` (1,608, 6.3 GB), `aeron-*` (159, 7.3 GB). `fix-library-<id>` is Artio's default location for a library's monitoring file, used by any `LibraryConfiguration` that sets none; reading the source, the market's `SessionArtioLibraryConfiguration`, `MdArtioLibraryConfiguration`, and its Artio test clients set none. The simulator had the same leak and fixed it in its T-0048 by giving the engine and the library monitoring files inside a directory it removes. The market embedded in the simulator's tests left nothing behind in a measured run, so the leftovers come from the market's own runs.

**Reported** for the market project to decide. A market the simulator's orchestrator starts and stops many times a day would add to it.

## M-9 — A build to run against


**Seen.** The simulator's integration tests use whatever market snapshot was last installed in the local Maven repository. During 2026-10-11 to 2026-10-13 the jars were reinstalled several times a day, some from commits marked work in progress, and two of those changes failed every simulator integration test until the simulator's fixture was adapted (the start-up reconciliation, and the end-of-day catch-up).

**Requested.** A way to run against a known market build: a released or tagged version, or a second artifact coordinate for "last known good", so that a change in the market shows up in the simulator's tests when the simulator chooses to take it.

**Answered (2026-10-14).** The market now installs numbered releases (`1.0.N`, listed in its `RELEASES.md`). From T-0056 the simulator's integration tests use `com.soliscode:market-app:1.0.2`, set by `market.version` in the simulator's root POM, and take a later release when they choose to.

## M-10 — A market does not survive the machine sleeping

**Seen.** When the developer machine slept with the embedded market running, the market's `AeronClientTerminationGuard` aborted the process (exit code 134) on waking, after Aeron reported its driver's keepalive an hour stale. For a venue that is reasonable.

**For information.** A market the simulator starts must not be left running across a sleep, and the simulator will treat this like any other exit of the market's process (F-010 R-07). Nothing is asked.

## M-11 — Market data stops under load while trading carries on

**Seen** (2026-10-14, T-0056, against release 1.0.2 embedded in the simulator's test JVM). With 84 agents on 100 instruments, market data stops reaching every market-data session 20 to 60 seconds into a run, and does not resume. Orders, cancels, replaces, and fills carry on normally for the rest of the run, on the order-entry sessions of the same Artio library. No session drops, so heartbeats keep flowing on the market-data sessions; no reject or message of any kind arrives on them. In five runs the stop came after 24,744, 33,696, 91,262, 137,975, and about 250,000 market-data messages. The market logs nothing at or near the moment it stops. With 3 agents on 2 instruments market data flows for the whole run.

How the simulator's side was ruled out: a temporary counter in the simulator's Artio message handler, ahead of any decoding, showed the FIX market-data messages (35=W and 35=X) themselves stop arriving, while execution reports keep arriving through the same library and engine. The simulator decoded every message it received (no decode failures), and no event was dropped between the handler and the agents.

Not the cause, as far as the simulator can tell, though worth knowing: later in some runs the market logged `MatchingEventListener DepthCacheUpdater threw from onBookChanged: Index 5 out of bounds for length 5` (on the `md-event-pump` thread) and, at shutdown, `DepthCacheSnapshotProvider: seq-lock retry cap (1024) exceeded` and `md-artio-fix-writer-0: failed processing slot`. They came after the stop, or in runs where the stop came without them. Subscribing at depth 1 instead of 5 did not prevent the stop.

**This changes M-5 and T-0054's results.** T-0054 counted market-data events over a whole run and called runs with no failures "healthy". T-0054's own 84-agent scenario reproduces the stop today, so its runs very likely stopped too, and M-5's "volume varied up to sixfold between repeats" is probably this: how much was sent before the stop.

**To reproduce**, from the simulator's repository with the market's 1.0.2 jars installed:

```
mvn -pl simulator-integration-test -Djacoco.check.skip=true -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest=ScaleMeasurementTest -Dscale.run=true -Dscale.bundle=$PWD/scenarios/nasdaq-mini \
    -Dscale.seconds=120 -Dscale.settleSeconds=30 test
```

Every 20 seconds the log has a line `Scale run: N s in, ... fills, M market data events`: M stops growing while the fills keep growing. The market's settings for the run are the bundle's `scenarios/nasdaq-mini/market.yaml` with 100 instruments, 84 firms, and 168 sessions added.

**Questions.**
1. What in the market-data path can stop publishing without a log line: a full queue or ring, a writer that gave up after back pressure, a subscription index that stopped matching?
2. Is there a counter or log level that would show where market-data events stop: matching events in, depth-cache updates, FIX messages written per session?
3. Is it fixed in a later release? The simulator will confirm with the command above (simulator task T-0064).

**If the answer is no.** NASDAQ Mini cannot be measured: makers quote off a book that no longer changes and traders see no prices, so neither price nor spread nor volatility means anything. T-0056 is blocked until this is resolved.


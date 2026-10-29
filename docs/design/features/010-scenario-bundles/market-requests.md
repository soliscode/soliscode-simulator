# Feature 010 — What the simulator needs from the market

**For the market project.** Written 2026-10-13 from the simulator's side, for [Feature 010](requirements.md): starting the market from a scenario bundle and running a 100-instrument scenario ("NASDAQ Mini") against it. The simulator project does not change the market's code, so each item is a question to answer or a request to consider. Each says what the simulator saw, what it needs, and what it will do if the answer is no.

What was checked is the market's source as it stood on 2026-10-13, the behaviour of its jars inside the simulator's integration tests, and, from 2026-10-14, the simulator's scale measurement (T-0054): up to 200 agents on 100 instruments against the market embedded in one JVM, with the jar installed on 2026-10-13 at 17:21. The measurement's full results are in the [F-010 design, Scale](design.md#scale). Where a statement is a reading of the source and not an observation, it says so.

**From 2026-10-29 the simulator files what it finds in the market as issues in the market's GitLab project, [soliscode/soliscode-market](https://gitlab.com/soliscode/soliscode-market/-/issues)**, as the user asked, and no longer adds items here. M-1 to M-20 stay as the record. Filed since: the market's [T-0323](https://gitlab.com/soliscode/soliscode-market/-/work_items/323), a market order before the first trade refused for want of a reference price (T-0086).

## Summary

| Item | Kind | Blocks |
|------|------|--------|
| M-1 A market that trades continuously with no daily schedule | Question, perhaps a request. **Answered** in 1.0.5 | Nothing |
| M-2 Starting a standalone market from its jar with an external configuration | Question. **Answered** in 1.0.4 | Nothing |
| M-3 Knowing when the market is ready, and stopping it | Question. **Answered** in 1.0.4 | Nothing |
| M-4 One instance listing 100 instruments, and the units of `max-price` | Question. **Answered** in 1.0.3 | Nothing |
| M-5 Market data stops at about 200 sessions and 2,300 subscriptions | Report and question. **Answered** in 1.0.6 | Nothing |
| M-6 The resting-order limit acts across sessions and is reported as exposure; the inbound queue fills | Report and question. **Answered** in 1.0.2 and 1.0.10 | Nothing |
| M-7 Log lines for heartbeats and logouts | Request. **Answered** in 1.0.1 | Nothing |
| M-8 Temporary directories left behind | Report. **Answered** in 1.0.7 | Nothing |
| M-9 A stable build to run against | Request. **Answered** by the market's releases; the simulator uses 0.1.23 | Nothing |
| M-10 A market does not survive the machine sleeping | Information | Nothing |
| M-11 Market data stops under load while trading carries on | Report. **Answered** in 1.0.6 | Nothing |
| M-12 Port 0: the readiness file says 0, and order entry binds 9876 | Report and request. **Answered** in 0.1.18 (the market's [T-0270](https://gitlab.com/soliscode/soliscode-market/-/work_items/270)) | Nothing. Since T-0074 a launched market is given port 0 and the simulator reads the ports it bound |
| M-13 A market whose parent is killed keeps running | Moved to the market's [T-0324](https://gitlab.com/soliscode/soliscode-market/-/work_items/324) (2026-10-29) | Nothing. A killed simulator leaves its market running |
| M-14 The session layer keeps every order's context: a continuous market runs out of memory | Report and request. **Answered** in 0.1.17 (the market's [T-0271](https://gitlab.com/soliscode/soliscode-market/-/work_items/271)) | Nothing since T-0072, which moved the simulator to 0.1.19 |
| M-15 Unknown order (`CxlRejReason=1`) for an order placed seconds earlier | Report. **Answered** in 0.1.21 (the market's [T-0274](https://gitlab.com/soliscode/soliscode-market/-/work_items/274)) | Nothing. An agent drops an order answered unknown; within the retention windows that no longer arises for an order it holds |
| M-16 An order sent just after an order-entry logon can be lost without a reject | Moved to the market's [T-0325](https://gitlab.com/soliscode/soliscode-market/-/work_items/325) (2026-10-29) | Nothing. The connector checks order entry after each logon and is `READY` only once the market has answered (T-0076, F-003 R-18) |
| M-17 Publish every venue setting, with its type, default, and description, in each release | Request. **Answered** in 0.1.22 (the market's [T-0277](https://gitlab.com/soliscode/soliscode-market/-/work_items/277)) | A bundle that launches the market gives every setting its release lists, or says why not, checked by `validate` and `up` (T-0079, F-010 R-06a) |
| M-18 A session whose connection closed before the market registered it stays registered | Moved to the market's [T-0326](https://gitlab.com/soliscode/soliscode-market/-/work_items/326) (2026-10-29) | Nothing in the simulator. Its tests ask whether the market holds a connected session, not only a registered one (T-0077) |
| M-19 A replaced order's cancel is refused as "Order already terminal" while the order still works, and no final report follows | Report. **Answered** in 0.1.24 (the market's T-0286); checked in T-0086 | Nothing |
| M-20 What an NYSE trading day needs of the market: continuous trading up to the closing auction, limit-up/limit-down, odd lots, a designated market maker, imbalance messages, and opening a daily market as it starts; and an order's `TransactTime` is not read | Moved to the market's issues, one an item (2026-10-29): 1: [T-0327](https://gitlab.com/soliscode/soliscode-market/-/work_items/327), 2: [T-0328](https://gitlab.com/soliscode/soliscode-market/-/work_items/328), 3: [T-0329](https://gitlab.com/soliscode/soliscode-market/-/work_items/329), 4: [T-0330](https://gitlab.com/soliscode/soliscode-market/-/work_items/330), 5: [T-0331](https://gitlab.com/soliscode/soliscode-market/-/work_items/331), 6: [T-0332](https://gitlab.com/soliscode/soliscode-market/-/work_items/332), 7: [T-0333](https://gitlab.com/soliscode/soliscode-market/-/work_items/333), 8: [T-0334](https://gitlab.com/soliscode/soliscode-market/-/work_items/334) | Nothing |

The market's answers, and what the simulator checked and changed for each release, are in [The market's releases, 1.0.3 to 1.0.13](#the-markets-releases-103-to-1013) and [0.1.14 to 0.1.24](#the-markets-releases-0114-to-0124). The first of those are now numbered `0.1.N`: see the note there.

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
| M-14 | A retention for closed orders and used ClOrdIDs, as a time or a count, beyond which the session layer keeps nothing of them | A continuous market runs for as long as it is left, on a fixed heap |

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

**Answered (release 1.0.5).** `market.trading-schedule.mode: CONTINUOUS`, or per instrument. A market the simulator launches (T-0057) is given it by default. Started from the 1.0.10 jar with it, every instrument was in continuous trading at once ("reconcile to schedule: CONTINUOUS") with no `publish-market-open-on-start`. Started instead with `mode: DAILY` in a time zone whose day had ended, every instrument came up `CLOSED`, every order was refused, and a 20-second run went on to its end with nothing traded and exited 0, which is what F-010 asks of a run whose market stops trading.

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

**Answered (release 1.0.4)** by the market's `docs/tech-design/reference/standalone-venue.md`: `java` with the JVM flags it lists, `-jar market-app-1.0.N-boot.jar`, and `--spring.config.additional-location=file:<file>`; no profile, since the topology defaults to a single process; the feature catalog imported from the jar (`application-features-full.yml`), and the three risk limits positive. The simulator's orchestrator (T-0057) does exactly this, and the integration tests' `UpCommandTest` runs the release the build tests against. Found on the way: the market also starts an HTTP server on 8080 unless `server.port` is given, so two markets on one machine clash; the orchestrator gives it a free port.

## M-3 — Ready, and stopped

**Needed.** To know when a started market can take logons, and to stop it cleanly.

**Questions.**
1. The simulator would treat the market as ready when its order-entry and market-data ports accept a TCP connection. In the tests the market answers a Logon before its market-data component has acquired the session, and drops what arrives in between without a reject; the simulator works around that by re-sending subscriptions. Is there a better readiness signal, such as a health endpoint, that is available with the web server off?
2. Is `SIGTERM` the supported way to stop a single-process market, and how long may it take?
3. Does the market write anything on exit that a caller should wait for?

**Answered (release 1.0.4).** The readiness file (`market.readiness-file`), written once the market takes logons, removed when it stops; `SIGTERM` to stop, within 30 s; nothing to wait for from an in-memory market. Measured with the 1.0.10 jar: ready about 9 s after start for one instrument and three agents; `SIGTERM` answered with exit status 143 in under a second, with the readiness file and the work directory removed. A market killed with `SIGKILL` leaves both, and `standalone-venue.md` says to delete the work directory before starting again, which the orchestrator does. The simulator's subscription re-send after logon is no longer needed (M-11 section, and F-003 R-14).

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

**For information.** A market the simulator starts must not be left running across a sleep, and the simulator will treat this like any other exit of the market's process (F-010 R-07). Nothing is asked. The simulator's own FIX runtime meets the same Aeron timeout: since T-0066 it notices, ends the run with the reason, and closes within a bound ([F-003](../003-market-connector/requirements.md) R-17). Long runs on a laptop should be started under `caffeinate -i`.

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

**Answered (release 1.0.6, 2026-10-14).** Two faults in the market: its market-data writer sent on its Artio library's publication without the lock that library's poller sends under, which wedged the publication for every session; and a book deeper than `market.market-data.depth` broke that instrument's snapshot cache. Both are fixed. Confirmed by the simulator below.

## The market's releases, 1.0.3 to 1.0.13

**Renumbered (2026-10-20).** The market renumbered every release so far from `1.0.N` to `0.1.N`, N unchanged, each rebuilt from the same commit and tagged `v0.1.N` (its T-0268), so that versions starting `1.` are kept for public releases. The old numbers were deleted. This page keeps the numbers each release had when the simulator took it; 1.0.13 is 0.1.13, which the simulator has used since T-0069.

On 2026-10-15 the market reported every request above done (its tasks T-0256 to T-0264) and released 1.0.10. The simulator moved from 1.0.2 to 1.0.10 in T-0064. What each release changed for a caller, from the market's `RELEASES.md`, and what the simulator found and did:

| Release | Change for a caller | In the simulator |
|---------|---------------------|------------------|
| 1.0.3 | Every price-valued setting (`tick-size`, `min-price`, `max-price`, the notional and exposure limits) is in the market's internal unit, the wire price × 10,000. Answers M-4 | The simulator sends whole numbers of its ticks as wire prices. Its market settings said `tick-size: 1` (0.0001 on the wire), which accepted those prices but not for the reason intended. The integration tests' `application-topology-a.yml` and the configuration the scale harness writes now say `tick-size: 10000` and `min-price: 10000`, one tick, and the market logs "tick 1, price 1 to 1000 on the wire" for AAPL. The notional limits are far above anything reached and were left as they were |
| 1.0.4 | A market-data request sent right after the Logon reply is served. A readiness file (`market.readiness-file`) and the `VENUE_READY` log line. A HOWTO for a standalone venue. The risk keys `max-net-long-position`, `max-daily-qty`, and `max-order-notional` must be positive. Answers M-2 and M-3 | `TopologyAFixture` waits for the readiness file instead of polling the ports. `FirstSubscribeSmokeTest`, which showed the first request being lost and a re-send recovering it, now checks that the first request is served with nothing sent again, under the same slowed market. The connector keeps confirming each subscription by its market data and re-sending a silent one (F-003 R-14), as a guard against a request lost for any other reason; that it is no longer needed after logon is stated in F-003. Every market configuration the simulator writes sets all three risk keys positive and imports the market's feature catalog. `sole-library: false` is not needed: the simulator's sessions are FIX clients over TCP, with an Artio library of their own |
| 1.0.5 | `market.trading-schedule.mode: CONTINUOUS`, or per instrument. Answers M-1 | Not used yet. The integration tests keep starting the market on a fixed clock inside a trading day. The orchestrator (T-0057) will start NASDAQ Mini's market continuous |
| 1.0.6 | The market-data stall is fixed (M-5, M-11). Per-session conflation, `market.market-data.max-sessions`, and `max-subscriptions` (35=Y, `MDReqRejReason=2`) | M-11's reproduction and T-0054's measurement were run again: see [M-11 on 1.0.10](#m-11-on-1010). A 35=Y already fails the subscription and tells the agent (F-003 R-14). Conflation and the limits are not used |
| 1.0.7 | `market.work-dir`: every Artio and Aeron working file under one directory, removed when the market stops. Answers M-8 | `TopologyAFixture` gives each market a `simulator-venue-*` directory in the temporary folder holding its work directory, readiness file, end-of-day output, and drop-copy store, and removes it on close. The simulator never cleaned up the market's files, so nothing was removed |
| 1.0.8 | `market.eod.continuous-settlement-enabled` and `-interval-ms` stop the market at start-up. Settlement mode per instrument. One file per date, `settlement_<date>_<shard>.csv` | Neither key was set anywhere, and the simulator reads no settlement file. Nothing to change |
| 1.0.9 | The end of day catches up every missed trading day at start-up, one file each | The embedded market logs "no end of day on record; starting from 2026-01-02" and starts in under two seconds as before. Its files now go in the venue directory, not `/tmp/simulator-smoke-eod` |
| 1.0.10 | Limit refusals are sent with `OrdRejReason=3`, not 0. The resting-order and exposure refusals have been 3 since 1.0.2 (M-6) | The simulator does not read `OrdRejReason` (tag 103): an execution report reaches an agent without it, and the scale harness counts refusals by their text. No test checked it. Nothing to change |
| 1.0.11 | The schedule leaves a halted or suspended instrument alone; a halted instrument's day still ends; a resume follows the schedule | The simulator halts nothing, and its markets run continuous or on a fixed clock inside a trading day. Nothing to change |
| 1.0.12 | The market's build depends on the webui release 0.1.1, not `0.1.0-SNAPSHOT`. No change to the venue | The reason for the move: until 1.0.12 the market's parent POM imported `webui-bom:0.1.0-SNAPSHOT`, so the simulator's build still needed a webui snapshot after it had pinned its own webui release (T-0068) |
| 1.0.13 | Topologies C, D, and E match on an Aeron Cluster; A and B are unchanged. A session process accepts FIX connections only once its Artio library is connected | The simulator moved from 1.0.10 to 1.0.13 in T-0068. It runs Topology A, embedded or as one standalone process, and waits for the readiness file before connecting; the full `verify` passed unchanged |

Earlier releases, from 1.0.1 to 1.0.2, were checked in T-0056: session messages are no longer logged as unsupported (M-7), an unhandled application message gets a BusinessMessageReject (the simulator sends only messages the market handles, and ignores a 35=j it receives, [api-contracts §2.11](../../system/api-contracts.md)), an illegal trading-state transition is refused (the fixture opens only the market-wide gate), and the resting-order limit is per session with its own refusal text (M-6, `market.yaml` in NASDAQ Mini sets it per session).

### M-11 on 1.0.10

The reproduction above, run for 660 s with 30 s of settling (T-0064, 2026-10-15), on the same machine with a load average of about 19 from other work. Market data arrived in every one of the 33 twenty-second intervals, between 145,251 and 162,450 events in each, 4,880,935 in all. All 100 instruments were quoted on both sides and traded after settling, and every one's best bid or offer changed after settling. 84 agents sent 1,463 messages a second, 409,814 fills were reported, no session dropped, no agent fell behind or failed, and nothing failed to decode. The market logged none of the errors it logged on 1.0.2 (the depth cache's "Index 5 out of bounds", the snapshot's seq-lock retry cap, the writer's failed slot). The only refusals were 67,142 cancels or replaces of orders already filled, which is the race between an agent's request and a fill that the agents are written for.

The harness now checks this itself: a run counts as healthy only if market data arrived in every twenty-second progress interval and every instrument's book changed, and the progress line gives the interval's count and the instruments not yet changed.

No change in these releases behaved differently from its notes, so no new request is filed.

## The market's releases, 0.1.14 to 0.1.24

The simulator moved from 0.1.13 to 0.1.19 in T-0072 (2026-10-22), to 0.1.22 in T-0079 (2026-10-23), and to 0.1.23 in T-0083 (2026-10-25). Its `spring.boot.version`, 4.1.1, is 0.1.23's, as it was 0.1.19's and 0.1.22's. What each release changed for a caller, from the market's `RELEASES.md`, and what the simulator found and did:

| Release | Change for a caller | In the simulator |
|---------|---------------------|------------------|
| 0.1.14 | Releases numbered `0.1.N`, not `1.0.N` (the market's T-0268). An ordinary build installs `0.1-SNAPSHOT`. No change to the venue | Taken in T-0069. Nothing to change |
| 0.1.15 | Market data from the matching cluster through a scaled-out market-data layer (Topologies C, D, E), with a manifest section, slot ports, and new keys. "No change for Topologies A and B" | The simulator runs Topology A and sets none of the keys. Nothing to change |
| 0.1.16 | Order-entry sessions survive the loss of their host (Topology D): a cold spare, sequence numbers kept across logons, ExecIDs from `2^62` and from `epoch × 2^20`, orders kept across a failover | Topology D only. The simulator treats an ExecID as an opaque string. Nothing to change. (This row said the simulator logged on with `ResetSeqNumFlag=Y`; it logged on at `MsgSeqNum=1` without the flag until T-0082, which the market takes as a reset too.) |
| 0.1.17 | Memory bounded for continuous running (ADR 044). A closed order's context is kept 60 s and its ClOrdID 10 minutes (`market.session.closed-orders.*`); after both, a cancel or replace is answered unknown order (`CxlRejReason=1`) and the ClOrdID may be reused. Busts apply to each shard's last `order-state-pool-size` fills. Settlement fields travel with the fill. Answers M-14 | NASDAQ Mini's heap levels off: see [M-14](#m-14--the-session-layer-keeps-every-orders-context-a-continuous-market-runs-out-of-memory) and the [F-010 design](design.md). An agent drops an order answered unknown order: the market has no such working order, and no report is coming. That is right after the windows, where the order closed at least 10 minutes earlier and its final report has long since closed it at the agent, so it does not arise in practice. Outside them it arose 14 times in one run: [M-15](#m-15--unknown-order-for-an-order-placed-seconds-earlier). A "too late" (`CxlRejReason=0`) is unchanged: the agent waits for the report that finished the order. The simulator reuses no ClOrdID and busts nothing. Nothing to change |
| 0.1.18 | Port 0 for `market.order-entry.port`, `market-data.port`, `drop-copy.port` and `server.port`: the venue binds a free port, and the readiness file and `VENUE_READY` give the ports bound (new lines `drop-copy-port`, `http-port`). An explicit 0 no longer means the default. Answers M-12 | The simulator never set a port to 0, and read only `ready=true` from the readiness file, so nothing had to change. Since T-0074 it gives a launched market port 0 and reads the ports from the file |
| 0.1.19 | An administrative end of day for a market that never closes (`market.eod.trigger: ADMIN_CUT`, `admin-cut-time`, `admin-cut-check-interval-ms`). An `EOD_CUT` event (type 7) in the event log and event streams. `market.eod.trigger-mode` and `market.eod.reset-time` retired: setting either stops the venue at start-up. Soak tests | No configuration the simulator writes or keeps sets an end-of-day trigger or either retired key; the integration tests' `admin-cut-time` acts only with `ADMIN_CUT`. The simulator reads FIX only, not the event log or streams. A launched NASDAQ Mini has no end of day, as before. Nothing to change |
| 0.1.20 | Order-entry sequence numbers kept across logons within a trading day (the market's T-0237): a client that logs on continuing its numbers is resent, marked `PossDupFlag=Y`, the reports made while it was logged off; a Logon with `ResetSeqNumFlag=Y` or at `MsgSeqNum=1` starts afresh and receives nothing missed, as before. At each end of day every session starts again at 1, and a logged-on client is sent a Logon with `ResetSeqNumFlag=Y`, which it must answer as FIX requires. New key `market.persistence.session-path` | Taken in T-0079 with 0.1.22, when the connector logged on afresh each time, so it was resent nothing. NASDAQ Mini has no end of day. Since T-0082 (2026-10-25) a session's first logon sends `ResetSeqNumFlag=Y`, a reconnect of order entry continues its numbers and is resent what it missed, once, and the reset Logon at an end of day is answered (F-003 R-20), tested against the market with `ADMIN_CUT`. `persistence.session-path` is left out of NASDAQ Mini's `market.yaml`: without it, a run starts every session afresh |
| 0.1.21 | A cancel of a refused request's ClOrdID is answered from the order, not as unknown order; reusing that ClOrdID is refused as a duplicate (the market's T-0274). Answers M-15 | Taken in T-0079 with 0.1.22. The simulator reuses no ClOrdID. See [M-15](#m-15--unknown-order-for-an-order-placed-seconds-earlier) |
| 0.1.22 | Every venue setting published in `market-settings.json` (the market's T-0277), and a "Settings" section in each release's notes. No setting or behaviour changed. Answers M-17 | Taken in T-0079 (2026-10-23): `market.version` and NASDAQ Mini's `launch.release` are 0.1.22, and a launched bundle gives every setting the list names (F-010 R-06a) |
| 0.1.23 | Matching's events reach the session layer through a journal (the market's T-0278, ADR 045): a burst no longer leaves orders unanswered or answered twice, given as the cause of its T-0273. Sends to clients retried for up to 10 s instead of dropped; a client that leaves 4 MiB unread or stays 30 s behind is disconnected alone and resent everything at its next logon. A restarted venue reports what the previous run did not, and `ExecID`s come from the journal (Topologies B and C). GTC and GTD orders survive the end of day after a restart. New keys `market.transport.event-journal-capacity`, `market.session.journal.lag-alert`, `market.artio.engine.slow-consumer.max-buffer-bytes` and `.timeout`; no default changed | Taken in T-0083 (2026-10-25): `market.version` and NASDAQ Mini's `launch.release` are 0.1.23, and its `market.yaml` sets the four new keys to their defaults. The bounded smoke repeated 40 times under load, as in T-0077: no fill reported twice, no slow client disconnected. But cancels refused as "Order already terminal" with no final report after are seen as often as on 0.1.22: [M-19](#m-19--a-replaced-orders-cancel-is-refused-as-order-already-terminal-while-the-order-still-works). The rest is Topologies B and C, which the simulator does not run |
| 0.1.24 | Prices held to 9 decimals (the market's T-0290, ADR 046): 32nds to 256ths exact; an instrument's `tick`, `lowest-price` and `highest-price` are decimal strings, and the raw `tick-size`, `min-price`, `max-price` and `matching.peg.default-tick-size` stop it starting. A price with more decimals, or a fractional quantity, is refused with a reason (T-0288). Notional by `price-basis` (`PERCENT_OF_PAR`) and `contract-multiplier`, and market orders counted against the limits (T-0289; see the market's [T-0323](https://gitlab.com/soliscode/soliscode-market/-/work_items/323)). Reference data, `SecurityList` and `SecurityDefinition` (T-0294). The Treasury week: `opens-previous-day`, `auctions: NONE`, `break-state` (T-0291). `SecurityTradingStatus` 18 for closed and 21 for pre-open. M-19 fixed (T-0286). Defaults changed: the time zone (New York), risk limits off, RFQ quote type, a Logon lockout | Taken in T-0086 (2026-10-29), with the simulator's move to decimal prices on the wire: `market.version` and both bundles' `launch.release` are 0.1.24; each instrument's prices are written as decimal strings from the scenario's tick, and a tick with more than 9 decimals is refused; the four new keys are set at their defaults and the peg tick named as left out; the risk limits are off. The simulator reads no `SecurityStatus`, and its prices and quantities are exact on the market's tick by construction. M-19 checked in a run: see there |

**Known in the market, said fixed in 0.1.23** (from the market project, 2026-10-23 and 24): a burst of aggressive orders from one session could leave orders unanswered (the market's T-0273), which its 0.1.23 fixes by a journal between matching and the session layer (its T-0278). The simulator's agents met what looked like it (T-0077, release 0.1.22 embedded, the bounded run-command smoke repeated under load): as a maker stops it cancels its quotes in a burst, and the market refuses some cancels as too late ("Order already terminal") and then sends no report that finished the order, in 27 of 40 runs. On 0.1.23 (T-0083, the same 40 runs, load 14 to 47) it is seen in 23 of 40, so it is not T-0273's cause: the refusal comes from matching, every such order had been replaced, and some trade after the refusal. It is reported as [M-19](#m-19--a-replaced-orders-cancel-is-refused-as-order-already-terminal-while-the-order-still-works). The agent counts such an order as stranded after 2 s (F-005). The run waits up to 2 s for the final reports of the orders its agents cancelled as they stopped, then logs out regardless and warns (F-008 R-07). Both waits stay, whatever the market: they cost nothing when every answer comes.

## M-12 — Port 0: the readiness file says 0, and order entry binds 9876

**Seen** (2026-10-15, T-0057, release 1.0.10, started from its jar as `standalone-venue.md` describes). The scenario: one instrument, one firm with one order-entry session, one market-data session, `market.readiness-file` and `market.work-dir` set, and the ports given on the command line as `--market.order-entry.port=0 --market.market-data.port=0`.

- **Expected:** either the market binds free ports and its readiness file gives the ports it bound, so that a caller can let the operating system choose them; or it refuses 0 at start-up, naming the key.
- **Received:** the readiness file said `order-entry-port=0` and `market-data-port=0`. The log said `Session-layer Artio FixEngine[oe] launched: 0.0.0.0:9876`, and the process was listening on 9876, the default, not on a free port.

**Requested.** One of the two above. The simulator does not depend on it: it chooses free ports itself and passes them, which leaves a short race between choosing a port and the market binding it, and a market started with 0 by mistake would clash with another on 9876.

**Seen again** (2026-10-20, T-0070, release 0.1.13): the race happens. In T-0052's twenty runs of the integration tests, at load averages up to 57, one market launched by `up` failed to start because another process had taken the HTTP port chosen for it ("Web server failed to start. Port 50054 was already in use"), and another reported itself ready and then refused a connection to its order-entry port on `127.0.0.1`. Starting the 0.1.13 jar 40 times and connecting the moment it was ready gave each once again. The second is the market binding `0.0.0.0` with `SO_REUSEADDR` beside a socket another process held on `127.0.0.1:<port>` without listening: shown by holding such a socket and starting the market on that port, which bound it, logged `VENUE_READY`, and did not answer on `127.0.0.1` (it did on `localhost`, over IPv6). The simulator now chooses ports below the operating systems' ephemeral ranges (T-0070), which leaves only a process that names the port. Filed with the market as its [T-0270](https://gitlab.com/soliscode/soliscode-market/-/work_items/270).

**Answered** (release 0.1.18, 2026-10-22). Each of the venue's port keys may be 0: the venue binds a free port and its readiness file and `VENUE_READY` line give the ports it bound. Where it could not report the port (a cold spare's order entry, a scaled-out market-data process), 0 is refused at start-up. The simulator moved to 0.1.19 in T-0072. Since T-0074 it gives a launched market 0 for every port the deployment does not fix (drop copy and the HTTP server always) and takes the ports from the readiness file, by key; the ports it chose itself, and T-0070's checks, are gone.

## M-13 — A market whose parent is killed keeps running

**Moved** to the market's GitLab project as [T-0324](https://gitlab.com/soliscode/soliscode-market/-/work_items/324), 2026-10-29. What follows is the record.

**Seen** (2026-10-15, T-0057). The simulator's orchestrator starts the market as a child process and stops it with `SIGTERM` however the run ends, including on `SIGINT` or `SIGTERM` to the simulator. If the simulator itself is killed with `SIGKILL`, or crashes, nothing stops the market: it goes on running, holding its ports and its sessions, until someone finds its process id (the orchestrator records it in the run directory) and stops it.

**Requested.** A setting by which a market stops itself, as it would on `SIGTERM`, when a given process exits: for example `market.parent-pid: <pid>`, checked every second or so. The orchestrator would pass its own process id. A pipe on standard input that the market watches for end of file would do the same.

**If no.** The orchestrator records the market's process id in `market.pid`, and a market left behind is stopped by hand. A later `up` does not find or stop it.

## M-14 — The session layer keeps every order's context: a continuous market runs out of memory

**Seen** (2026-10-21, T-0059, release 0.1.13). NASDAQ Mini launched by `up`: Topology A, `-Xmx2g` (the bundle's `heap: 2g`), `market.trading-schedule.mode: CONTINUOUS`, 100 instruments, 84 sessions, about 960 orders and 216 trades a second (mostly the makers' re-quotes every 250 ms).

- **What happened.** The market's old generation grew by about 30 MB a minute and its heap ran out after 55 minutes (`java.lang.OutOfMemoryError: Java heap space`).
  - The process stayed alive but answered nothing: the sessions timed out on heartbeats, and logons were refused.
  - From the fourth minute the market had also logged `FillEntryPool exhausted; fill N will not be bustable` for every fill, 1.48 million lines and 345 MB of `market.log` by then.
- **The cause.** Class histograms of the market 18 minutes apart showed about 1.04 million each of `OrderContext` and `MutableOrderContext` added and none freed, with their strings and map entries: about 500 bytes an order. `OrderContextStore` removes a context only when dispatch to matching fails. Nothing removes the context of a closed order, and nothing clears the store, so every session-layer process grows for as long as it runs.
- **Why a day boundary isn't the answer.** The market is meant to run 24/7, so the fix can't rely on an end of day or a restart. A bigger heap only postpones the failure: at this rate a 6.5-hour session needs about 12 GB.

**Requested** (the market's [T-0271](https://gitlab.com/soliscode/soliscode-market/-/work_items/271)).
- Session-layer memory bounded by the open orders plus a configured retention for closed orders and used ClOrdIDs, with what a client sees outside that retention documented.
- The in-memory settlement capture bounded too.
- The `FillEntryPool` warning no longer flooding the log.

**Until then.** A run of NASDAQ Mini longer than about 55 minutes needs a larger heap, or fewer orders. `up` does not notice a market that is alive but no longer answering: the run goes on, its agents retrying their logons.

**Answered** (release 0.1.17, 2026-10-22, the market's ADR 044).
- A closed order's context is kept for 60 s and its ClOrdID for 10 minutes (`market.session.closed-orders.*`). After both windows the ClOrdID may be reused, and a cancel or replace of the order is answered unknown order (`CxlRejReason=1`).
- Busts apply to each shard's last `order-state-pool-size` fills, and the pool's warning is logged once and then counted.
- Fills carry their order's instrument, account and side, so settlement no longer needs the context. Without persistence, settlement still keeps 64 bytes a fill in a venue that never runs end of day: about 330 MB over a NASDAQ Mini session.
- The market's own 25-minute soak levelled off at about 370 MB of live heap. T-0059 ran NASDAQ Mini on 0.1.17 from a copy of the bundle. The simulator moved to 0.1.19 in T-0072, whose run of NASDAQ Mini from the bundle itself is recorded in the [F-010 design](design.md). `up` not noticing a market that has stopped answering is T-0071.

## M-15 — Unknown order for an order placed seconds earlier

**Seen** (2026-10-22, T-0059's `pop2` run, release 0.1.17). NASDAQ Mini from a copy of the bundle with the value and momentum agents doubled (164 agents), about 690 trades a second, on a machine at a load average of 22 to 30. Fourteen times in the hour, a maker's `OrderCancelRequest` was answered `CxlRejReason=1`, "Unknown OrigClOrdID", for an order the maker held as working. The first came 2 minutes into the run, nine came within half a second (13:26:34) from three makers, and the last at 28 minutes. The ClOrdIDs were the makers' latest, issued seconds before (each maker was issuing about 770 a second, for new orders and replaces). The two 3-hour runs of the unchanged bundle, at about 570 trades a second, had none, against about a million "too late" refusals each.

**Seen again** (2026-10-22, T-0072, release 0.1.19, NASDAQ Mini unchanged, launched by `up` from the bundle itself, 95 minutes at about 620 trades a second and a load average of 16 to 84). Four times: two makers within 0.15 s at 20:24:57 (42 minutes in), one at 20:27:38, one at 21:03:44, each for the maker's latest ClOrdID. So it is not particular to the larger population, nor fixed by 0.1.18 or 0.1.19.

- **Expected.** Within the retention windows, a cancel of an order the venue has had is answered too late (`CxlRejReason=0`) if the order has closed, or accepted if not. 0.1.17's notes give unknown order only after both windows.
- **Received.** Unknown order, for ClOrdIDs from seconds earlier.
- **What the simulator can say of the cause.** In 0.1.19's source, read and not run: unknown order is answered when the ClOrdID is missing from `OrderContextStore`'s index. Taking it out of the index happens on retention, on a failed dispatch to matching (logged at ERROR, and not logged in this run), on the replication paths of Topology D, and in `updateClOrdId` and `restoreAfterRefusal`, when a cancel or replace moves the order to a new ClOrdID or back. Which of these happened is not known: the makers replace most of their quotes, so a race between a replace and the cancel that follows it is a candidate. The simulator's logs give the agent's side only.
- **What an agent does.** It drops the order as gone and counts it (`TradingAgent.ordersGoneAtMarket`). If the order was in fact still working, the agent no longer manages it: its later fills are still counted in the agent's position, as fills of an untracked order, and it rests until filled or the run ends.

**Requested.** That the cause is found, and either fixed or documented as what a client can see. Filed with the market as its [T-0274](https://gitlab.com/soliscode/soliscode-market/-/work_items/274). The runs' `market.log` and the simulator's logs are at `runs/t0059/pop2*` and `runs/t0072/h1*` in the simulator's working copy (git-ignored).

**If no.** Fourteen in an hour (and four in 95 minutes of the unchanged bundle) in which the market answered 337,070 cancels and replaces too late. Nothing in the simulator depends on it.

**Answered (release 0.1.21, the market's T-0274).** The cause: a maker replaced an order just as matching filled it, so matching refused the replace, and undoing the refused replace dropped its ClOrdID; the maker's next cancel, sent by that ClOrdID before it saw the fill, was answered unknown order. Since 0.1.21 the ClOrdID of an order's latest refused request still names the order for as long as the order's own is kept: a cancel by it is answered too late (`CxlRejReason=0`) if the order has closed, and accepted if it is working, and a new order or replace that reuses it is refused as a duplicate. Within the windows, unknown order is now answered only for a ClOrdID the order no longer answers to: one it was renamed from by an accepted replace or cancel, an earlier refused one after a later refusal, or, after a restart, any but an open order's current one (the market's `api-contracts.md`). The simulator never reuses a ClOrdID (F-003 R-19), and an agent cancels by the latest ClOrdID it was given, so nothing changes in the simulator. Whether the four or fourteen a run went away has not been measured by a run of hours; T-0079 moved the build to 0.1.22.

## M-16 — An order sent just after an order-entry logon can be lost without a reject

**Moved** to the market's GitLab project as [T-0325](https://gitlab.com/soliscode/soliscode-market/-/work_items/325), 2026-10-29. What follows is the record.

**Seen** (2026-10-22, T-0071, release 0.1.19, the market embedded in the integration tests). `ReconnectSmokeTest`: the market drops an agent's order-entry session, the connector logs on again, and the agent sends an order the moment its side of the logon completes. The client's logon completed at 22:28:57.448; the market's log has `Session-layer Artio[oe] session exists at engine` at 57.470 and `Session logged on … intSessionId=3` at 57.506. The order was never answered, with nothing in either log, and the test failed after 15 s. It passed 3 times in 3 alone.

This is the window the market documents in `docs/tech-design/reference/standalone-venue.md` ("After a logon"): its order-entry engine hands the session to its library just after the Logon reply, and a message in between is lost without a reject. Market data closed the same window in 1.0.4 and the market's T-0257 (`market.artio.market-data.sole-library`).

**Requested.** That order entry closes the window as market data did: a message sent after the Logon reply is processed, or refused, never dropped. Failing that, a signal a client can wait for, such as the Logon reply sent only once the library holds the session.

**Measured** (2026-10-23, T-0076, `PostLogonWindowTest`, a FIX client sending the moment it has read the Logon): an order went unanswered in up to 4 of 40 logons, and an order for an unknown symbol in up to 7 of 40. A `TestRequest` sent with an order was answered every time, while the order behind it was lost in up to 6 of 40, so a client cannot wait on a `Heartbeat`. An order sent after a reject had been answered was answered every time.

**Until then.** The simulator's connector checks order entry after each logon (T-0076, [F-003 R-18](../003-market-connector/requirements.md#r-18--order-entry-is-confirmed-after-each-logon)): it sends an order for a symbol no market lists, sends it again every 500 ms until the market rejects it, and is `READY` only then. The market logs one rejected order per agent logon. If the window closes, the check can go: it would then only cost a round trip per logon.

## M-17 — Publish every venue setting, with its type, default, and description, in each release

**Why** (2026-10-23, T-0079). The user asked that each bundle's `market.yaml` set every setting the market reads, explicitly, so that a release that changes a default cannot change a bundle's market unnoticed. That needs the list of settings, and a release gives none.

**Seen in 0.1.19.**
- There is no `spring-configuration-metadata.json` in any of its jars.
- `application.yml` and `application-features-full.yml` hold some defaults.
- The rest are in code: about 35 `@ConfigurationProperties` records, about 56 keys read with `@Value` (for example `market.session.closed-orders.clordid-retention`, `market.market-data.profile.*`), about 27 with `Environment.getProperty`, and about 25 `@ConditionalOnProperty` switches.
- Launched with the actuator on, `/actuator/configprops` lists about 130 bound settings, each with where its value came from: the settings file, the release's `application.yml`, or nothing, which means a default in code. It leaves out settings whose value is null (`market.eod`, `market.clock`, `market.codec`, `market.session` come back empty) and every key read directly.
- `ConfigKeyCatalog` lists only the keys that can be changed at runtime.

**Requested.** With each release, a list a program can read, with the same list in the docs. For each setting:
- its key;
- its type and allowed values;
- its default, or that it must be given;
- a description;
- which topology, profile, or process reads it;
- whether it can change at runtime.

Each release's notes should also list the settings added, removed, renamed, or whose default changed. Filed as the market's [T-0277](https://gitlab.com/soliscode/soliscode-market/-/work_items/277).

**Answered (release 0.1.22, the market's T-0277).** Every setting the venue reads is listed in `market-settings.json`, in the venue's jar at `META-INF/market-settings.json` and as the Maven artifact `com.soliscode:market-app:<version>:json:settings`, and as a page in the market's `docs/tech-design/reference/settings.md`. 0.1.22 lists 389. Each entry gives the key, the type (with the allowed values of an enum and the form of a duration), the default (or none), a description, `appliesTo` (the topology, profile, or role that reads it, and the switch it needs), `runtimeChangeable`, and `deprecated` where it is. The list is generated from the code, and the market's build fails if the code reads a key it lacks. Each release's notes have a "Settings" section from 0.1.22 on, listing the settings added, removed, renamed, or whose default changed. No setting or behaviour of the venue changed in 0.1.22.

The market also said what to watch for when every setting is given:
- Some settings are bound but no component reads them, so setting them changes nothing: for example `market.trading-schedule`'s phase times, most of `market.sessions.*`, and `market.sequencer.*`. Their `appliesTo` says so, and the market's T-0279 is to retire or implement them.
- A nested block given in part sets its other settings to 0 or null instead of their defaults: for example `market.rate-limit.otr.max-ratio` without `window-seconds`, one `market.rate-limit.weights.*` alone, or part of `market.rfq.anonymization`. Giving every setting of a block avoids this. The market's T-0280 is to fix it, and other wrong defaults it found (RFQ quote type codes, risk limits).
- `market.risk.*`: 0 means no limit.
- `market.features.*`: the default is empty, so nothing is enabled and every order is rejected unless the bundle lists the features.

**In the simulator (T-0079).** `MarketSettings` reads the list from the jar a bundle launches, and `validate`, `up`, and the service refuse a bundle that leaves a setting neither set nor named as left out, or sets one the release lacks. NASDAQ Mini's `market.yaml` sets 194 of 0.1.22's 389 and leaves out 186 with the reasons; the simulator writes the other 9. The [F-010 design](design.md), "Every setting given", has how it was done and how the move was checked to change nothing.

## M-18 — A session whose connection closed before the market registered it stays registered

**Moved** to the market's GitLab project as [T-0326](https://gitlab.com/soliscode/soliscode-market/-/work_items/326), 2026-10-29. What follows is the record.

**Seen** (2026-10-23, T-0077, release 0.1.22 embedded in the integration tests, once in 10 `verify` runs, load about 9; once before, in T-0052). `FailedLogonCleanupTest.aSharedConnectorThatFailsAfterItsLogonShouldLeaveNoSession`: a connector logs a session on and, failing straight after, logs it out. The client's side: the logon completed at 23:41:05.540, its `Logout` was sent at 05.541, and the market answered and closed the connection at 05.552. The market's log: `Session-layer Artio[oe] session exists at engine` at 05.541, and `Session logged on: FIX.4.4:MARKET->SIM_AGENT1.OE` at 05.589, after the connection had closed; no `Session disconnected` follows. `ArtioMarketAcceptor.isSessionRegistered` then said the session was there for as long as the test looked, 3 s. The next logon of the same name was accepted as usual.

In the market's code (`ArtioMarketAcceptor.onSessionAcquired`), a session handed to its library already disconnected is registered like any other, and no `onDisconnect` is to come for it.

**Reported.** That a session acquired already disconnected is not registered, or is unregistered at once. Nothing the simulator does depends on it: a client sees the logout answered and the connection closed. It shows only to a caller that asks the market which sessions it holds: an operator's view, cancel-on-disconnect bookkeeping, or a test.

**In the simulator.** `TopologyAFixture.marketHasOrderEntrySession` asks for a registered session that is still connected (T-0077).

## M-19 — A replaced order's cancel is refused as "Order already terminal" while the order still works

**Answered** in 0.1.24 (the market's T-0286: a confirmed replace gives the session layer the replacement's terms). Checked in T-0086 (2026-10-29): `up` on NASDAQ Mini for 614 s on 0.1.24, at a load average of 24 to 89, ended with every final report the run waited for in hand, and no warning; the agents met 156 cancels refused as too late, each an order already finished. On 0.1.23 the bounded smoke missed final reports in 23 of 40 runs.

**Seen** (2026-10-25, T-0083, release 0.1.23 embedded in the integration tests, Topology A). `ScenarioRunSmokeTest.runsABoundedScenarioToItsDurationAndLeavesCleanly` repeated 40 times, load 14 to 47: one market maker quoting 100 shares a side in AAPL, a momentum trader and a noise trader, for 5 s. Each report each agent was given was recorded. In 21 of the 40 runs (22 of T-0077's 40 on 0.1.22) a cancel was refused with `CxlRejReason=0`, "Order already terminal", for an order whose last report had left it working (`LeavesQty` > 0), and no report ending the order followed: in 9 runs the order went on trading after the refusal, and in 12 nothing more was heard of it. The runner's own count, orders whose final report had not come 2 s after the agents stopped, is 23 runs (27 on 0.1.22). Too-late refusals of an order whose report ending it was already on its way, after which that report came, were many more (453) and are as FIX expects.

Every one of those orders had been replaced, and in 44 of 47 refusals the order's cumulative quantity had reached the quantity it was entered with, 100, though a replace had raised the total since. The maker replaces with `OrderQty` = what has filled + 100, the total as FIX says, and the market's `ExecType=Replaced` reports show it so. One order, in full (SIM_AGENT1, AAPL, sell):

```
NEW        100   cum=0    leaves=100
TRADE      40    cum=40   leaves=60
REPLACED         cum=40   leaves=60     (total 100)
TRADE      40    cum=80   leaves=20
REPLACED         cum=80   leaves=100    (total 180)
REPLACED         cum=80   leaves=100    (total 180, new price)
TRADE      30    cum=110  leaves=70
CANCEL REJECT  CxlRejReason=0 "Order already terminal"
TRADE      30    cum=140  leaves=40
TRADE      30    cum=170  leaves=10
(nothing more; the run ends with 10 shares working)
```

The text is the session layer's for matching's `RefusalReason.ORDER_NOT_OPEN`, which `OrderManager.processCancel` sends when it holds no `OrderState` for the order. So matching had let go of the order's state while the order was still in the book and trading. Where, we have not found; that the state is released once the cumulative quantity reaches the order's first quantity, not its restated one, fits what was seen. No fill was reported twice, and the takers' fills and the maker's agree in every run.

**Reported.** That a cancel of a working order is answered by cancelling it, and an order is said to be finished only once it is. Until then a client cannot cancel such an order at all: it stays working after the client has given it up, and a client that waits for its final report waits in vain.

**In the simulator.** Nothing. An agent counts an order stranded 2 s after a too-late refusal with no final report (F-005), and the run waits at most 2 s for the final reports of the orders its agents cancelled as they stopped (F-008 R-07). The record of each run, and the scripts that counted them, are in `runs/t0083/` and T-0083's scratch files, not kept.

## M-20 — What an NYSE trading day needs of the market

**Moved** to the market's GitLab project, 2026-10-29, one issue an item: 1: [T-0327](https://gitlab.com/soliscode/soliscode-market/-/work_items/327), 2: [T-0328](https://gitlab.com/soliscode/soliscode-market/-/work_items/328), 3: [T-0329](https://gitlab.com/soliscode/soliscode-market/-/work_items/329), 4: [T-0330](https://gitlab.com/soliscode/soliscode-market/-/work_items/330), 5: [T-0331](https://gitlab.com/soliscode/soliscode-market/-/work_items/331), 6: [T-0332](https://gitlab.com/soliscode/soliscode-market/-/work_items/332), 7: [T-0333](https://gitlab.com/soliscode/soliscode-market/-/work_items/333), 8: [T-0334](https://gitlab.com/soliscode/soliscode-market/-/work_items/334). What follows is the record.

**Asked** (2026-10-26, T-0080, release 0.1.23). The simulator's second bundle, NYSE Mini, runs 100 NYSE-listed stocks through one NYSE trading day: orders gathering from 09:25 New York time, an opening auction at 09:30, continuous trading, and a closing auction at 16:00. The market's daily schedule (its feature 016), its auction order types (035), and its venue clock carry most of that, and the bundle uses them. What follows is what NYSE does that 0.1.23 does not, found by reading the release's source and settings list, and by running the bundle. Each is a request to consider, and none blocks: the bundle approximates each as said.

1. **Continuous trading up to the closing auction.** NYSE trades continuously until 16:00 while closing orders gather (market-on-close orders until 15:50). In 0.1.23, `pre-close-time` ends continuous matching: from it to `closing-uncross-time` only limit and auction orders are taken, and nothing trades. *Asked:* a closing call that gathers closing orders while continuous trading goes on, as `entry-policy: STAGED` queues them now, with continuous matching ending at the uncross. *Meanwhile:* the bundle starts the closing call at 15:59, so continuous trading stops a minute early.
2. **Limit-up/limit-down.** NYSE's bands for large stocks are 5% either side of the average price of the last five minutes, and a stock whose price stays at a band for 15 seconds pauses for five minutes, then reopens by auction. 0.1.23 has a fixed band around the last trade (`market.instruments[].price-band`), refuses an order outside it, and never pauses; `LULD_STATUS` is listed but sends nothing. *Asked:* bands around a moving average, a limit state, and a pause that reopens by auction, announced in `SecurityStatus`. *Meanwhile:* a 5% band around the last trade.
3. **Odd lots.** NYSE's round lot is 100 shares for most stocks, and it takes odd lots too, which do not count toward the quote. 0.1.23's `lot-size` refuses any quantity that is not a multiple. *Asked:* a round lot that orders need not be multiples of, with the quote published from round lots. *Meanwhile:* a lot of one share.
4. **A designated market maker.** NYSE gives each stock one, with quoting obligations, a share of executions at parity, and a part in the auctions. 0.1.23 has no roles: price-time priority for everyone. *Asked:* whether a firm can be given such a role on an instrument. *Meanwhile:* one of the simulator's makers per symbol, quoting more depth than the others.
5. **Imbalance and indicative price.** NYSE publishes the opening and closing auctions' imbalance and indicative price as they gather. 0.1.23 publishes neither (its Rule PH-12), so a client sees only the book. *Asked:* an indicative price and imbalance in market data during each call.
6. **Opening a daily market.** The market refuses every new order as "Market not open for trading" until its market-wide state is open (`PreTradeValidator`, step 7). By our reading of the source, not tried, only three things open it: `trading-scheduler.publish-market-open-on-start`, an instrument trading continuously when the scheduler starts, or an administrator's command (`TradingScheduler.start`, the one caller of `publishMarketStateOpen`). The scheduled open moves instruments but not that state. So a daily market started before its open would refuse every order all day unless the setting is true, and the release describes the setting as meant for tests. NYSE Mini sets it. *Asked:* that the scheduled open, or the pre-open, open the market's state, or that the setting be meant for this.
7. **A tick that depends on the price.** NYSE quotes a stock under $1 in $0.0001. 0.1.23 has one tick an instrument. Not needed by NYSE Mini, whose stocks are all above $1; asked for a market that wants them.
8. **An order's `TransactTime` is not read.** Reported, not asked. `ArtioFixTranslator` gives the pre-trade check the venue clock's time in place of the order's `TransactTime` (60), so the check that refuses one more than 30 s old or 5 s ahead compares the venue's time with itself and never refuses. The simulator stamps orders in the market's time when it moves the market's clock (T-0080), so either way its orders pass. Worth knowing for clients whose clocks are wrong.

**Seen running it.** Started at 09:25 New York time by `market.clock.start`, the market ran its end of day for the day before on starting, which moved each instrument from `CLOSED` to `PRE_OPEN`, so orders gathered from 09:25. At 09:30:00 each instrument went through `OPENING_AUCTION` (uncrossing) to `CONTINUOUS`. The open at 09:30:01, a second later, found them trading and moved each from `CONTINUOUS` to `CONTINUOUS`. The orders, stamped in the market's time by the simulator, were taken; they would have been either way (item 8).

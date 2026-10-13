# Feature 010 — What the simulator needs from the market

**For the market project.** Written 2026-10-13 from the simulator's side, for [Feature 010](requirements.md): starting the market from a scenario bundle and running a 100-instrument scenario ("NASDAQ Mini") against it. The simulator project does not change the market's code, so each item is a question to answer or a request to consider. Each says what the simulator saw, what it needs, and what it will do if the answer is no.

What was checked is the market's source as it stood on 2026-10-13 and the behaviour of its jars inside the simulator's integration tests, which run three agents on two instruments. Nothing here has been tried at 100 instruments. Where a statement is a reading of the source and not an observation, it says so.

## Summary

| Item | Kind | Blocks |
|------|------|--------|
| M-1 A market that trades continuously with no daily schedule | Question, perhaps a request | An open-ended run |
| M-2 Starting a standalone market from its jar with an external configuration | Question | The launcher |
| M-3 Knowing when the market is ready, and stopping it | Question | The launcher |
| M-4 One instance listing 100 instruments | Question | NASDAQ Mini |
| M-5 About 170 sessions, each subscribed to many instruments | Question | NASDAQ Mini |
| M-6 Limits wide enough for the scenario | Question | NASDAQ Mini |
| M-7 Log lines for heartbeats and logouts | Request | Nothing. Noise |
| M-8 Temporary directories left behind | Report | Nothing. Disk |
| M-9 A stable build to run against | Request | Reliable testing |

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

**Questions.**
1. What should `thread-count`, the shard of each instrument, and the pool sizes be for 100 instruments, and what is the cost of each instrument in memory?
2. Is `max-price-levels-per-instrument` a count of occupied levels or a range of prices? A $900 stock moving two percent crosses 1,800 one-cent levels.
3. Are there limits on the number of instruments in one process?

## M-5 — About 170 sessions with many subscriptions

**Needed.** About 85 agents, each with an order-entry session and a market-data session, each in a firm of its own (the tests put each agent in its own firm so that self-match prevention does not stop them trading with each other). A few sessions subscribe to all 100 instruments at depth 5 with trades; the rest to about 10 each. In total about 1,200 instrument subscriptions.

**Questions.**
1. Is one market-data session subscribed to 100 instruments within what the market-data engine expects, and what does it send on subscription: a full refresh per instrument?
2. A market-data request naming several instruments now subscribes all of them (fixed after the simulator's T-0033). Is there a limit on how many one request may name?
3. Are 85 firms and 170 sessions on one acceptor within expectations, and is one firm per agent the right way to let agents trade with each other?
4. Full refreshes or incremental updates: which should a client that subscribes to 100 instruments prefer?

## M-6 — Limits

**Needed.** A market maker with a bid and an offer on each of 100 instruments has 200 resting orders and may replace many of them each second. Orders are sized by notional value, so a quote may be 2,000 shares of a $12 stock or 20 of a $1,200 one.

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

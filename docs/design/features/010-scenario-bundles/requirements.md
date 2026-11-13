# Feature 010 — Scenario bundles and orchestration: Requirements

> See [design.md](design.md) for design decisions and approach, and [market-requests.md](market-requests.md) for what this feature needs from the market project.

**Status: Partly built.** R-01 to R-04 are built (T-0055, 2026-10-14): bundles and their validation, the instrument table, the parameter forms, and dividing a population's instruments between its agents, with `validate` reading a bundle and printing the expanded scenario. R-05 to R-07 are built (T-0057, 2026-10-15): `market.launch`, the market's configuration derived from the bundle, and `up`, which starts the market as a separate process, runs the scenario, and stops it. R-08, the report, is built (T-0058): a market tape in front of the agents' mailboxes and a per-instrument report in the run directory. R-09's bundle is built (T-0056, 2026-10-15): `scenarios/nasdaq-mini/`, with its population and the acceptance bands of AC-10 below, measured over 30 minutes through the scale harness, and run by `up`; checking the bands through `up` waits for the report. R-10's bundle, NYSE Mini, is built (T-0080, 2026-10-26): `scenarios/nyse-mini/`, on the market's daily schedule, run through its opening, its close, and a morning; a run of the full day is T-0085's. R-11's bundle, Treasury OTR, is built (T-0081, 2026-10-29): `scenarios/treasury-otr/`, the on-the-run Treasuries through the market's Treasury week, run accelerated. R-12's bundles, NASDAQ Regular and NASDAQ Full, are built (T-0088, 2026-10-30): every NASDAQ-listed stock, with agents that act on the market's trading phases, proved by short runs; their full-day runs are T-0089's, and NASDAQ Full's real day, once the market has extended hours, T-0092's. R-13's bundles, NYSE Regular and NYSE Full, are built (T-0090, 2026-11-01): every NYSE-listed stock, on the same agents, proved by short runs; their full-day runs are T-0091's, and NYSE Full's real day T-0092's. R-14's bundle, Treasury Off-the-Run Mini, is built (#116, 2026-11-02), with the RFQ part of R-08's report and the sessions' RFQ roles (R-06): `scenarios/treasury-off-the-run-mini/`, run by `up` accelerated through the close and the next open. An admin interface over the orchestrator is built on the webui framework (T-0065, [design.md](design.md), "The admin interface"): `serve`, an HTTP orchestrator service, and webui plugins in `simulator-admin-ui`. The document records decisions made with the user on 2026-10-13 and 2026-10-14. Where the code and this document disagree, the code and the feature documents of what was built say what exists: the scenario format in full is in [api-contracts.md](../../system/api-contracts.md) sections 4.8 and 4.9 and [F-007](../007-scenario-configuration/requirements.md) R-11 and R-12.

---

## Purpose

Running the simulator today takes a scenario file, a deployment file, a market that someone has already started, and a market configuration written separately that happens to list the same instruments and the same sessions. Nothing ties these together, and a larger scenario makes the gap plain: a market of 100 instruments needs 100 instrument entries on each side that must agree, agent parameters that differ per instrument, and a session entry in the market's configuration for every agent.

This feature makes a scenario one thing that can be started with one command. A **scenario bundle** is a directory of data. An **orchestrator** in the simulator's command line loads a bundle, starts the market it describes, runs the agents against it, reports on the result, and stops both.

The first bundle is **NASDAQ Mini**: the 100 most traded NASDAQ symbols, each trading near its real price with a spread and a volatility typical for it, on a population of fewer than 100 agents. It is the reason for the feature and its first test. The feature is not about it: no code may know its name.

## Rules

### R-01 — A scenario is data, and no code is written for one (Built)

A bundle is a directory of files. Everything that distinguishes one scenario from another is in those files. The simulator has no class, branch, constant, or test fixture that exists for a particular scenario, and adding a scenario means adding a directory.

A tool that turns a small source into the files of a bundle would keep to the letter of this rule and is still not the design: a bundle's files are what a person edits, and they are expanded when they are loaded (R-03), so there is no generated copy to fall out of date. One exception (T-0088): an instrument table may be generated, reproducibly, from a dated external dataset by a checked-in tool (`tools/instrument-tables/`) and then checked in, its header saying so and naming the dataset; the bundle's other files are still written by hand, except that the same tool may make `market.yaml`'s `by-instrument:` block from the table, the table's own data written out per instrument, which is pasted in and checked by making it again (decided with the user on 2026-11-03, #116).

### R-02 — A bundle has a fixed set of files (Built, except that `market.yaml` is not yet used)

| File | Holds | Required |
|------|-------|----------|
| `scenario.yaml` | What runs: instruments, populations, parameters ([F-007](../007-scenario-configuration/requirements.md), extended by R-03 and R-04) | Yes |
| `deployment.yaml` | Where and how: sessions, and how the market is reached or started ([F-009](../009-deployment-configuration/requirements.md), extended by R-05) | Yes |
| `instruments.csv` | The instrument table: one row per instrument, with the figures the scenario's parameters are derived from | When the scenario refers to it |
| `market.yaml` | Settings for the market that the simulator does not derive: every one the launched release reads, or the reason it is left out (R-06a) | When the deployment launches the market |

The names are fixed, so a bundle needs no manifest. A file in the directory that is none of these, and is not named by one of them, is refused: a misspelt file name must not be silently ignored. A name starting with a dot, such as the `.DS_Store` a file manager leaves, is not looked at. A subdirectory is refused like a stray file.

As built, the table is whatever file `instruments.table` names, `instruments.csv` by convention; an `instruments.csv` the scenario does not read is refused with a message saying so. `market.yaml` is checked to be a YAML mapping and is otherwise not read until the simulator can start a market (R-05); a bundle may have one while its deployment connects to a market already running.

A scenario file and a deployment file that are not in a bundle keep working exactly as they do today.

### R-03 — An instrument table supplies per-instrument figures (Built)

`scenario.yaml` may give its instruments as a reference to the table, in place of a list:

```yaml
instruments:
  table: instruments.csv
  tick_size: 0.01
```

The table is CSV with a header row. `symbol` and `price` are required columns. Any other column is a named figure that parameters may refer to (R-04); NASDAQ Mini's are `daily_volatility_pct`, `spread_bps`, and `adv_shares`. Every instrument in the table is an instrument of the scenario, in the table's order. A row with a missing or non-numeric required figure, a repeated symbol, or a price that is not a whole number of ticks is refused, naming the row.

As built, the table block also takes `lot_size`, `asset_class`, and a `fundamental` block applied to every row; a column need hold numbers only where a parameter reads it, so a `name` column of text is allowed; and blank lines and `#` comment lines are ignored, so that the file can carry its date and source.

### R-04 — A parameter may be absolute, relative to price, or taken from the table (Built)

Today a population's parameters are one set of numbers in ticks, the same for every instrument it trades. That cannot describe a market in which one symbol trades at $20 and another at $900.

A price-like or size-like parameter may be given in any one of these forms, and giving two forms of the same parameter is refused:

| Form | Example | Meaning for each instrument |
|------|---------|------------------------------|
| Absolute, as today | `half_spread_ticks: 2` | The same number of ticks for every instrument |
| Relative to price | `half_spread_bps: 1.5` | That many basis points of the instrument's price, rounded to whole ticks, and at least one tick |
| A notional amount | `quote_notional: 25000` | That much value at the instrument's price, rounded to the instrument's lot size, and at least one lot |
| From the table | `half_spread_bps: { column: spread_bps, times: 0.5 }` | The named column's figure for that instrument, times the factor, then as the form of the key says |

The same forms apply to an instrument's fundamental value. In particular its volatility may be given as a daily percentage, from the table or as a number, and the loader converts it to the per-second volatility in ticks the fundamental process takes ([F-006](../006-fundamental-value/requirements.md)); the design gives the conversion.

Expansion happens when the scenario is loaded, and yields exactly what a scenario written out in full would: per-instrument parameters in ticks and shares. `validate` can print the expanded scenario, so that what will run can be read and compared without running it.

Which parameters of which agent kinds take which forms is fixed by each kind's schema. A form a parameter does not take is refused, as an unknown key is.

A fourth form, `{ per_instrument: { AAPL: 3, MSFT: 5 } }`, gives each instrument its own value. It is how a scenario is written out in full, and what `validate --expand` prints where instruments differ (chosen by the user on 2026-10-14).

### R-04a — A population's instruments may be divided between its agents (Built)

`instruments_per_agent: k` beside a population's `instruments` gives each agent `k` of them: agent `i` of `count` takes `k` consecutive instruments of the population's list, from position `floor(i × n / count)` of the `n`, wrapping round. The windows are spread evenly, so every instrument is traded by `floor(count × k / n)` or one more agents: 40 value traders of 10 over 100 symbols put exactly four on each. A population whose windows would leave an instrument untraded, or whose `k` exceeds its list, is refused, and so is a `NoiseAgent` population, whose agents are dealt one instrument each already. Proposed to and chosen by the user on 2026-10-14, over a seeded random sample (uneven, and able to leave a symbol untraded) and groups by a table column.

### R-05 — A deployment may start the market

`deployment.market` holds either `connect_to`, as today, or `launch`:

```yaml
market:
  launch:
    release: 0.1.27          # or jar: <path to the market's executable jar>
    settings: market.yaml
    ready_timeout: 60s
```

With `launch`, the orchestrator starts the market as a **separate process** from that jar and reaches it over FIX like any other market. The simulator's isolation rule stands: no market class is on the simulator's classpath ([constitution.md](../../system/constitution.md), L-1). Ports are allocated by the orchestrator unless the deployment fixes them. `connect_to` and `launch` together are refused.

As built (T-0057), the jar is given by path (`jar`) or as a release of the market taken from the local Maven repository (`release`), so that a bundle kept in this repository names no path on one machine; `stop_timeout`, `heap`, `comp_id`, and `ports` are also taken. The keys in full are in [api-contracts.md](../../system/api-contracts.md) 5.1.

### R-06 — The market's instrument and session lists are derived, not written

The market must be told the instruments it lists and the FIX sessions it accepts. Both are already determined by the bundle: the instruments by the scenario, and the sessions by the scenario's populations and the deployment's naming rule. The orchestrator derives them and writes them into the configuration it starts the market with, together with the pass-through settings of `market.yaml`.

So the two sides cannot disagree about an instrument, a tick size, or a session name. `market.yaml` may not itself list instruments or sessions: a bundle that does is refused, because there would then be two sources for one fact.

What the derived configuration looks like is the market's format, not this project's. It is confined to one class, and a change of the market's format is a change to that class. Each instrument's tick is given to the market as the scenario writes it, a decimal, and the same tick is the one the connector prices orders on (T-0086, F-003 R-21); a tick the launched release cannot hold, one with more than the 9 decimals 0.1.24 holds prices to, is refused by `validate` and `up`, naming the instrument.

Two more things are derived (T-0080). Settings a bundle wants on every instrument, such as a trading schedule or a price band, go in `market.yaml`'s `each-instrument:` part, in the market's own keys, and the simulator writes them into each instrument it lists; they may not set what the simulator derives from the scenario. A bundle that moves the market's clock, with `market.clock.start` or `offset`, gets the clock's anchor from the simulator, the moment it starts the market, so that the simulator knows how the market's time reads against the machine's and stamps its orders in the market's time. The clock's rate is the simulator's to write: the scenario's time rate, 1 unless it is `ACCELERATED`, so that the market's time runs as fast as the simulator's (T-0081); an accelerated bundle's `market.yaml` must move the clock, to say where its time starts. Settings for one instrument, such as a bond's reference data, go in `market.yaml`'s `by-instrument:` part, by symbol, after `each-instrument:`'s (T-0081); and each instrument's `price-basis` is the scenario's. [api-contracts.md](../../system/api-contracts.md) 5.4 and 5.5 have the rules.

### R-06a — Every setting of a launched market is given (Built, T-0079)

A bundle that launches the market sets, in `market.yaml`, every setting the launched release reads, or names it under `left-out:` with the reason, so that the market it describes is what the bundle says and does not change when a release changes a default. The user asked for this on 2026-10-23. The simulator adds no settings of its own choosing: what it writes is what it derives (R-06), and those settings count as given.

Which settings a release reads is what the release publishes: the market project lists every setting, with its key, type, default, and where it applies, in `META-INF/market-settings.json` in its jar, from release 0.1.22 (M-17, the market's T-0277). The check reads the list from the jar the deployment launches, so it holds for a release or a jar given by path alike; a jar with no list is refused, since nothing could be checked.

- A setting the release lists that `market.yaml` neither sets nor names as left out is refused, with the release's default.
- A setting `market.yaml` sets that the release does not list, and a name under `left-out:` that names nothing the release has, are refused.
- A name under `left-out:` is a key as the release writes it, or a prefix ending `.*` for every setting under it. A setting given a value is set even when a prefix left out covers it.
- `left-out:` is not passed to the market.

`validate` and `up` check it before anything starts, and so does the service behind `serve` when it lists and runs bundles; a test checks every bundle in `scenarios/` that launches the market. So moving to a new release lists the settings that are new and those that are gone, and each bundle is brought up to date on purpose (build-and-test.md, "Moving to a new release of the market").

### R-07 — `up` runs a bundle from nothing to nothing

`up <bundle>` does, in order:

1. Loads and validates every file of the bundle and checks they fit each other. A bundle that fails is refused with every problem found, and nothing is started.
2. Expands the scenario (R-03, R-04) and derives the market's configuration (R-06).
3. If the deployment launches the market: starts it, and waits until it writes its readiness file (the market's release 1.0.4), for at most `ready_timeout`. An open port is not the market's signal of readiness: it binds its acceptors before its recovery is done. (Written as "until its ports accept connections" before the market answered M-3.)
4. Runs the scenario as `run` does today ([F-008](../008-running-a-scenario/requirements.md)): to its duration, or until stopped if it gives none.
5. Writes the report (R-08) while it runs and when it ends.
6. Stops the agents and logs their sessions out ([F-003 R-09](../003-market-connector/requirements.md)).
7. Stops the market it started, and waits for it to exit.

Nothing the orchestrator started is left running, however the run ends: its duration, a stop signal, a failed logon, or an error. A market that will not start in time, or that exits while the scenario is running, ends the run with a failure that says so and shows the end of the market's log. A market the orchestrator did not start is never stopped by it.

The market's own output goes to a log file in the run directory, not into the command's output.

### R-08 — A run reports on each instrument

The run today prints fills and positions per agent. To judge whether a market behaved as intended it must report on the market: per instrument, over the run and over each reporting interval,

- trades and traded volume, last price, and volume-weighted average price;
- the quoted spread, averaged over time, in ticks and in basis points;
- the size shown at the best bid and offer, averaged over time;
- realised volatility, from returns at a fixed interval, expressed as a daily figure.

Where the bundle's table gives a target for a figure (`price`, `spread_bps`, `daily_volatility_pct`), the report sets the target beside what was measured.

A scenario with an RFQ population (#116) also gets, per instrument, over the run and over each interval:

- requests sent, and of those that ended, how: refused by the market, traded, passed by the requester, expired (ended by the market without a trade), or forgotten (asked again while the market had not ended it); how many drew at least one quote; and how many are still open;
- the quotes each request drew, as a mean and by count (0 to 5 or more), and the dealers' side: invitations, the invitations quoted and declined, and quotes revised;
- the hit ratio, requests traded over requests shown at least one quote;
- the quoted and traded spreads to value: how far a quote shown, and a trade, is from the instrument's fundamental value at that moment, on the dealer's side, in basis points of the value. Where the table gives `rfq_spread_bps`, a typical bid-offer, the report sets half of it beside them.

From T-0124, by security: the two-way requests sent, refused, quoted and traded and their hit ratio, the two-way quotes shown, the dealers' two-way quotes, a two-way fill's distance from value (the quoted and traded spreads above become the one-way requests'), and the two-way width, how far a two-way quote's offer is above its bid in basis points of the value, beside the one-way spread, twice the one-way quotes' mean distance from value; and, for the run, the share of single requests asked two-way and the two-way width against the one-way spread.

From T-0121, by security: the counters the clients sent, and how many their dealers accepted, re-quoted and declined, and how many went unanswered (expired, refused, or their quote gone); the share of requests and lines countered; and the price improvement a counter won against the quote it countered, in basis points of the value, for the counters accepted and for the re-quotes that traded; and, for the run, the same in total.

From T-0123, by security: the trades that had a cover (another quote shown and still live on the side traded) and the mean distance from the trade to the cover, in basis points of the value; by dealer: the covers and traded-aways it was told, and its quotes' mean spread to value, over the run and interval by interval.

From T-0122, over the run, by dealer and not by instrument: each dealer's invitations, the invitations it quoted and declined, the requests it won, and its hit ratio (won over quoted); and, by client and dealer, the share of the client's requests (single requests and list lines) that named the dealer.

The report is written to the run directory as CSV, one row per instrument, and a short text summary. A run with no set duration writes it at an interval (default every five minutes) as well as when it ends, so that a standing market can be judged while it stands.

### R-09 — NASDAQ Mini

The first bundle, kept in this repository as an example and a test of the feature:

| Aspect | Decision |
|--------|----------|
| Instruments | The 100 most traded NASDAQ symbols. The list and each symbol's figures are a static snapshot, assembled by hand, dated, and marked approximate. It is not fetched and not generated |
| Prices | In cents: a tick is one cent, and a $230.00 stock trades at 23000 ticks. The connector carries whole ticks only ([F-003 R-07](../003-market-connector/requirements.md)) |
| Trading | Continuous only. No auctions, no phases, no trading-day schedule |
| Duration | Open-ended: it runs until stopped |
| Population | Fewer than 100 agents. Decided with the user on 2026-10-14 after the scale measurement (T-0054): 4 market makers each quoting every symbol, 50 value traders and 30 momentum traders on ten symbols each (`instruments_per_agent: 10`), so five value and three momentum traders on every symbol; 84 agents. No noise traders: a `NoiseAgent` trades one symbol, so a few of them would favour a few symbols |
| Must be right | Each symbol's price level and typical spread, and each symbol's volatility |
| Need only be plausible | Relative activity between symbols, co-movement between symbols, and the finer statistics of returns (fat tails, volatility clustering) |

The last row was a deliberate limit of the first version. The fundamental value of each instrument was independent of the others with Gaussian increments, so symbols did not move together and returns were tamer than real ones. T-0059 measured the difference with the report, and the user chose on 2026-10-22 to give the fundamental jumps and a volatility that varies over time (T-0073, [F-006](../006-fundamental-value/requirements.md) R-09 to R-11). NASDAQ Mini has both since; what they changed is in [design.md](design.md), "Fat tails and clustering". Symbols still do not move together.

### R-10 — NYSE Mini (Built, T-0080)

The second bundle, `scenarios/nyse-mini/`: NYSE-listed stocks through one NYSE trading day, on the market's own daily schedule. Asked for by the user on 2026-10-23, with these decisions made on 2026-10-26:

| Aspect | Decision |
|--------|----------|
| Instruments | 100 large NYSE-listed stocks: a static snapshot, assembled by hand, dated, and marked approximate, as NASDAQ Mini's is. Tickers that are words in the simulator's own code are replaced with the next largest stock, since no production source may name a symbol (AC-11) |
| Trading | NYSE's day as the market runs it: orders gather from 09:25 New York time, an opening auction at 09:30, continuous trading, a closing call from 15:59, a closing auction at 16:00. The market's schedule, set in `market.yaml` and its `each-instrument:` part (R-06), drives the phases |
| Time | A real day at normal speed: the market's clock is set to 09:25 New York time on a fixed date when it starts (`market.clock.start`), whatever the time on the machine; the simulator anchors it and stamps its orders in the market's time (R-06, T-0080) |
| Agents | NASDAQ Mini's, unaware of the phases: they keep sending their usual orders, and the market refuses those a phase does not take. Agents that see phases and send auction orders are not part of this bundle |
| Designated market maker | One per symbol: a maker on ten symbols, the windows not overlapping, quoting more depth than the three other makers on every symbol; 93 agents. The market has no such role |
| Duration | 6h40m: from about 09:25:30 to just past the closing auction, ending before the market's end of day at 16:30 |
| Approximated or left out | Limit-up/limit-down (a fixed 5% band around the last trade, refusing orders outside it, and no pause); odd lots (a lot of one share); continuous trading to 16:00 (it stops at the closing call, 15:59); imbalance and indicative-price messages (none); the DMM's role in the auctions and at parity (none). Each is asked of the market in [M-20](market-requests.md) |

What it models, what it approximates, and what a run showed are in [design.md](design.md), "NYSE Mini".

### R-11 — Treasury OTR (Built, T-0081)

The third bundle, `scenarios/treasury-otr/`, the generic U.S. Treasury on-the-run (OTR) simulation: every on-the-run Treasury note and bond on an interdealer order book, as BrokerTec, Dealerweb and Fenics UST run one, but no particular venue. Asked for by the user on 2026-10-23, with these decisions made on 2026-10-27 and 29:

| Aspect | Decision |
|--------|----------|
| Conventions | The venues': prices on FIX in percent of par as decimals (99.515625, not 99-16+ or a tick count; T-0086), quantities in face value in dollars (`OrderQty=1000000` for $1 million), as FIX's fixed-income practice has them. The scenario says `price_basis: PERCENT_OF_PAR`, so a notional is face times price over 100, and the launched market counts notional the same way |
| Instruments | The 2-, 3-, 5-, 7-, 10-, 20- and 30-year on-the-run securities as of about mid-2025: coupon, maturity, issue date, price, duration, a typical inside spread, and a daily volatility, marked approximate, without CUSIPs. Their reference data goes to the market through `by-instrument:` |
| Tick | One for all, 1/256 of a point, the finest the venues use. The longer securities trade in coarser ticks on the venues; here their dealers quote the table's spread, which comes to that many ticks |
| Moves along the curve | Common factors in the fundamental value ([F-006](../006-fundamental-value/requirements.md) R-12): a level factor of 6 bp a day and a slope factor of 2 bp a day, each security loading on them by its duration, plus 0.5 bp of its own |
| Trading | An interdealer order book: five dealers quoting every security, value traders and momentum traders. No RFQ: the market's dealer-to-client RFQ is being redesigned (the market's T-0300), and needs agents of its own |
| The week | The market's Treasury week (release 0.1.26): sessions from 18:30 New York time the evening before to 17:30, without auctions, the end of day at the close, orders refused through the break (`break-state: CLOSED`, see the design); T+1 |
| Time | The market's clock starts at 16:30 New York time on a Wednesday, and the run passes through the close, the end of day, the break and the next session's open. Accelerated (T-0081): simulated time, and the market's clock, run at the rate the bundle sustains, measured in [design.md](design.md) |
| Left out | Workup (the market's T-0293), roll and switch trades, RFQ, the weekend (the run is midweek), the venues' coarser ticks for the long end, and when-issued and off-the-run securities |

What it models, what it approximates, and what a run showed are in [design.md](design.md), "Treasury OTR".

### R-12 — NASDAQ Regular and NASDAQ Full (Built, T-0088)

Two bundles of every stock NASDAQ lists, from one instrument table: `scenarios/nasdaq-regular/`, one regular session, and `scenarios/nasdaq-full/`, the full trading day. Asked for by the user on 2026-10-30, with these decisions made the same day:

| Aspect | Decision |
|--------|----------|
| Instruments | Every NASDAQ-listed stock-like listing, 3,440 (common stocks, ADRs, five partnerships' units, and some 32 closed-end funds, business development companies and trusts that list as shares; the user's "stock-like" decision), from Nasdaq Trader's symbol directory of 2026-10-30 08:31 New York time: ADRs and issuers flagged for their financial status in; ETFs, test issues, warrants (depositary warrants among them), rights, SPAC-style units (a share with a warrant or right), preferreds (preferred depositary shares among them), notes and debentures out. The decision of 2026-10-30 counted 3,439, which left out one common stock (a bank whose name has "Preferred" in it) and kept five of the excluded kinds; building the table left out those five, a debenture, a depositary warrant and three preferred depositary shares, and kept the bank. A partnership's units ("Common Units representing Limited Partnership Interests"), which trade as its equity, were left out with the SPACs' units until the user decided on 2026-11-01 to keep them: PAA, ARLP, DMLP, MMLP and IEP. The words are matched against the kind of security, after the issuer's name, so that a bank called Preferred Bank keeps its common stock. The symbols are real; each stock's price, daily volatility and spread are synthetic, drawn from a log-normal model by NASDAQ market tier (Global Select, Global Market, Capital Market), seeded by the symbol, and marked so. `tools/instrument-tables/generate.py` makes the table from the directory, the same every time |
| Agents | Tiered by market category, as the user chose: on Global Select about 2.3 makers, 3.8 value traders and 2.3 momentum traders on each stock (30, 50 and 30 agents); on Global Market and Capital Market one maker and one value trader on each. 145 agents. The user chose the Global Select numbers on 2026-10-30 after trials at two makers, three value traders and 1.5 momentum traders a stock ran away (design, "NASDAQ Regular and Full"). The counts are a starting point: T-0089 sizes them on the new machine, and the one-maker tiers are thin |
| Phases | The agents act on the market's trading phases (F-005 R-14, F-003 R-22): takers only in continuous trading, orders for the crosses in the calls, nothing halted or closed; makers withdraw when halted and send nothing when closed |
| Regular | NASDAQ's regular session as the market runs it: orders gather from 09:25 New York time, the opening cross at 09:30, continuous trading, a closing call from 15:59, the closing cross at 16:00. 6h40m |
| Full | NASDAQ's day from pre-market at 04:00 to the end of after-hours at 20:00, approximated for now as continuous trading with no crosses: release 0.1.25 has no continuous trading before its opening cross or after its closing cross (asked of the market as its T-0336). Takers are given a tenth of their activity in extended hours, which takes effect once the market sends `TradingSessionSubID` (625) `1` (pre-trading) or `5` (post-trading) with the extended sessions' status (asked of the market on its T-0336; T-0092). 16h10m |
| Close orders | Sent with TimeInForce At the Close (59=7), as FIX 4.4 defines it; release 0.1.25 takes 59=5 for them, and refuses these until it is fixed (its T-0337) |
| Left out or approximated | Limit-up/limit-down (a fixed 5% band around the last trade, refusing orders outside it, no pause; its T-0328); continuous trading in the last minute before the closing cross (its T-0327); imbalance and indicative-price messages, which the market does not send and the agents would take as news; odd lots (a lot of one share); halts (none scheduled); NASDAQ's message volume (the market matches on one thread); and, until release 0.1.25, market data for more than 1,000 stocks (release 0.1.24 served the first 999 only, its T-0341, fixed in 0.1.25). The design, "NASDAQ Regular and Full", says what the short runs showed |

### R-13 — NYSE Regular and NYSE Full (Built, T-0090)

Two bundles of every stock NYSE lists, from one instrument table: `scenarios/nyse-regular/`, NYSE's core session, and `scenarios/nyse-full/`, the full trading day of an NYSE-listed stock. Asked for by the user on 2026-10-30 with R-12's, with R-12's decisions, and these made on 2026-11-01:

| Aspect | Decision |
|--------|----------|
| Instruments | Every NYSE-listed stock-like listing, by R-12's rule: 2,214 from Nasdaq Trader's `otherlisted.txt` of 2026-10-30 08:31 New York time (`Exchange` N). In: common stocks, share classes (`BRK.B`), ADRs (those of a foreign issuer's preferred shares among them), partnerships' and trusts' units, and funds and trusts that list as shares. Out: ETFs, test issues, preferreds, warrants, rights, SPAC-style units, notes, debentures, mortgage bonds, mandatory convertible units and structured products. The task's "common stocks only" is read as R-12's rule, the user's choice. `tools/instrument-tables/generate.py nyse` makes the table, the same every time |
| Tiers and figures | The directory has no tier, so each stock is given a size tier from a hash of its symbol: large a quarter, mid 35%, small 40%. Its price, daily volatility and spread are drawn from a log-normal model by that tier, as R-12's are. Both the tiers and the figures are synthetic, and marked so |
| Agents | As R-12's tiers: large as Global Select, mid as Global Market, small as Capital Market; 72 agents. Phase-aware, as R-12's. The large tier's momentum traders send $10,000 orders, half Global Select's, as the trials showed theirs ran the large stocks away (the user's choice, 2026-11-01) |
| Designated market maker | One per stock: in each tier a maker population whose windows do not overlap, quoting at twice the size and inventory limit a maker of the tier would have, as R-10's. The market has no such role (its T-0330) |
| Regular | NYSE's core session as the market runs it: orders gather from 09:25 New York time (NYSE takes them from 06:30), the opening auction at 09:30, continuous trading, a closing call from 15:59, the closing auction at 16:00, closed to the end of day at 16:30. 6h40m |
| Full | 04:00 to 20:00, NYSE Arca's early and late sessions around NYSE's core session, approximated as R-12's Full is: continuous trading with no auctions, as release 0.1.26 has no extended hours (its T-0336); T-0092 gives it the real day. 16h10m |
| Tickers that are words of the code | Eleven tickers are quoted in production code, in five files, for the code's own meaning (`A` to `H`, `ALL`, `FIX`, `MD`). They stay in the table, and AC-11's scan names each with the file that quotes it |
| Left out or approximated | R-12's list, and NYSE's closing rules: the 15:50 cutoff for on-close orders, Closing D orders and closing offset orders (asked of the market as its [T-0350](https://gitlab.com/soliscode/soliscode-market/-/work_items/350)); the designated maker's part in the auctions and at parity (its T-0330); a stock opening later than 09:30 |

What they model, what they approximate, and what the short runs showed are in [design.md](design.md), "NYSE Regular and Full".

### R-14 — Treasury Off-the-Run Mini (Built, #116)

The first bundle on RFQ, `scenarios/treasury-off-the-run-mini/`: about 60 off-the-run U.S. Treasury notes and bonds traded dealer-to-client by request for quote, as Tradeweb's and Bloomberg's client platforms run it, but no particular venue. The mini version of an off-the-run bundle; a fuller universe can follow as its own task. Split from T-0087 by the user on 2026-11-01, with the decisions marked *the user's* made then; the others are the design's (#116):

| Aspect | Decision |
|--------|----------|
| Instruments | *The user's:* about 60 off-the-run notes and bonds, 2- to 30-year originals maturing about 2027 to 2055, from TreasuryDirect's auction record, dated. *The design's:* 60 fixed-coupon notes and bonds, a ladder across the curve: 2-, 3-, 5-, 7-, 10-, 20- and 30-year originals (6, 6, 9, 9, 10, 8 and 12), off the run on 2026-10-28 and maturing 2027 to 2055, evenly spaced by maturity within each original term. From TreasuryDirect's public auction record, a dated copy kept outside the repository (`~/.soliscode/instrument-tables/treasurydirect-{notes,bonds}-2026-11-02.json` on the development machine, named with its size and SHA-256 in the table's header): coupon, maturity, issue date and CUSIP are the record's. No TIPS, no floating-rate notes. Symbols are `T<coupon>-<maturity>` (`T4.25-2035-05-15`); the CUSIP goes to the market as reference data |
| Figures | *The user's:* approximate, by tenor and age. *The design's:* a curve from each term's latest auction yield on or before 2026-10-28, a spread to it growing with the security's age, the clean price at that yield to 1/256, the modified duration, a typical RFQ size and bid-offer spread, a daily volatility and loadings on the curve's level and slope factors (Treasury OTR's rule). `tools/instrument-tables/generate.py treasury` makes the table from the record, the same every time, and the `by-instrument:` reference block for `market.yaml` with it, as R-01's exception allows (the user's decision of 2026-11-03) |
| Populations | *The user's:* 20 requesting clients and 5 dealers, every one on every security. Until T-0122 every logged-on dealer was invited to every request: the clients named no dealers, and the market invites everyone where an instrument has no dealer list (`no-dealer-list: EVERYONE`). From T-0122, 10 dealers, and each client asks those it chooses (Dealer selection, below). Each dealer passes on some requests by its own appetite. *The design's:* the simulator gives each order-entry session its RFQ role, a dealer's `DEALER` and every other agent's `REQUESTER`, so that the clients are not invited to quote |
| RFQ | *The user's:* quotes shown `LIVE`; `ANONYMOUS` disclosure, the only model the market built until release 0.1.31 (soliscode/soliscode-market#313); the requester accepts explicitly; losing dealers are told the request was done away (`done-away-notification: true` until release 0.1.31, `dealer-feedback: TRADED_AWAY` from it), not the cover or the best price (built in 0.1.31, soliscode/soliscode-market#314, and not taken up until T-0123: a choice, which T-0122 does not change); from T-0123 the dealer of the second-best quote is told it was the cover and the others traded away, with no price (`dealer-feedback: COVER`, the user's, 2026-11-12, as the platforms tell). *The design's, from T-0122:* `FULL_DISCLOSURE`, because the clients' record needs the dealer named on each quote (F-005 R-20), which the market gives under no other model (`POST_TRADE` names it only on the fills), and the platforms disclose both sides; *The design's:* quotes firm (`TRADEABLE`) and of the size asked for (`EXACT`); a selection timeout, so that a request with quotes ends when the requester does not choose |
| Hedging | *The user's:* none. Dealers skew their quotes by inventory; hedging in the on-the-run book is left out |
| The week and the run | *The user's:* Treasury OTR's: sessions from 18:30 New York time the evening before to 17:30, the end of day at the close, T+1. The run starts at 16:30 on Wednesday 2026-10-28 and lasts 2h15m: an hour of trading, the 17:30 close, the break, in which the market refuses requests, and a quarter of an hour of the next session. Accelerated |
| Order book | *The design's:* none: each security is traded by RFQ alone (the market's `trading-mode: RFQ`, through `each-instrument:`), so the market refuses orders on it, and no agent sends one |
| Report | *The user's:* R-08's, extended for RFQ: by security, requests sent, quoted, traded, passed, expired and refused; quotes per request; the hit ratio; and the quoted and traded spreads to value against the table's. From T-0131: requests and dealers' quotes recovered and lost at reconnects. From T-0119: lists, beside the single requests: lists sent; lines quoted, traded, passed and expired; quotes per line; the hit ratio per line; the number of dealers each list's trades went to; and the spreads to value per line. From T-0122: invitations, quotes, wins and the hit ratio per dealer, and each dealer's share of each client's requests (R-08) |
| Lists (T-0119) | *The user's (2026-11-03):* lists join the Mini's mix of requests, beside its single requests, independent lines only (no portfolio, no two-way); #117 takes them up when it is built. *The design's:* one arrival in ten a list of 5 to 15 securities at half the table's `rfq_size` a line, chosen on at 20 s; dealers shown each list whole (`WHOLE_LIST`), given 30 s to quote, passing on more lines than single requests and skewing each line by the list's others (F-005 R-19; design, "Treasury Off-the-Run Mini") |
| Dealer selection (T-0122) | *The user's (2026-11-03):* each client chooses the dealers it asks for each request, a handful at a time from its panel of relationship dealers and by how they have answered and priced before, only as often and in the circumstances real participants do (F-005 R-20). *The design's:* 10 dealers by the same three appetites (4 keen, 4 steady, 2 selective), each client a panel of 6 of them, asking 3 to 5 a request (Riggs et al.'s figures, F-005 R-20), the first of its panel favoured (`panel_concentration: 1`) and its record counting in full (`record_weight: 1`); dealers named on the quotes they show a client (`anonymization.strategy: FULL_DISCLOSURE`, release 0.1.31, soliscode/soliscode-market#313; the RFQ row says why); the every-dealer approximation dropped |
| Two-way (T-0124) | *The user's (2026-11-03):* clients sometimes ask for both sides, mostly for larger sizes and less liquid securities, and dealers quote a two-way wider than a one-way, only as often and in the circumstances real participants do (F-005 R-21). *The design's:* each client asks two-way 15% of the time at $5 million and the table's median bid-offer (2.72 bp), rising as the square root of the size and of the bid-offer (`two_way_share: 0.15`, `two_way_size_power` and `two_way_bid_offer_power` 0.5), which over the table's 60 securities is 11 to 34%, about 17% of single requests on average; lists stay one-way; every dealer quotes two-way with each side's half spread a quarter wider than its one-way (`two_way_premium: 0.25`). All estimates: no figure for Treasuries was found (F-005 R-21). The market shows the size to dealers (`show-size-to-dealers: true`, release 0.1.32) |
| Counters (T-0121) | *The user's (2026-11-03):* a client sometimes counters a dealer's quote, only as real clients do: within a margin of its limit, more for less liquid securities and larger sizes, between the quote and its limit; the dealer accepts within its limit, or re-quotes at its limit or declines by its appetite (F-005 R-22). *The design's:* each client considers a counter only when the best quote is past its limit by at most 0.3 of the table's bid-offer, and then counters with chance 0.4 at $5 million and the median bid-offer (2.72 bp), rising as the square root of the size and in proportion to the bid-offer, 30% of the way from its limit to the quote; each dealer accepts a counter that leaves it 0.35 of the table's bid-offer from its estimate, and otherwise re-quotes at that limit half the time and declines the rest; the market takes counters (`allow-negotiation: true`) with 10 s for the dealer's answer. No public figure exists for any of it (F-005 R-22): the figures are estimates. |
| Covers (T-0123) | *The user's (2026-11-03, 2026-11-12):* losing dealers learn what the platforms tell them, the cover dealer that it was the cover and the others that the request was traded away, with no price (`dealer-feedback: COVER`), and use it to price the next request, only as real dealers do; the winner learns from its win alone, as FIX 4.4 has no field for the cover price (F-005 R-23). *The design's:* a cover narrows a dealer's spread by half as much as being traded away (`cover_weight: 0.5`, an estimate: no figure was found), at the same learning rate |
| Reconnects (T-0131) | *The user's:* the agents recover after a reconnect as F-005 R-18 has it, and sessions drop only as often as real participants' do (F-008 R-15). *The design's:* every population drops at 0.002 an hour per agent, F-008 R-15's estimate, so the 25 agents expect about 0.11 drops in the run's 2h15m, and most likely there is none; `status_wait` is 5 s, the default. The dealers' sessions keep the market's `rfq-cancel-on-disconnect` default, on, as venues commonly cancel a disconnected participant's quotes |

What it models, what it approximates, and what the run showed are in [design.md](design.md), "Treasury Off-the-Run Mini".

## Acceptance Criteria

These are for the tasks that build the feature. AC-01 to AC-04, and the scenario half of AC-05, are met by T-0055; the tests are named in [F-007](../007-scenario-configuration/requirements.md) AC-12 to AC-14, [F-008](../008-running-a-scenario/requirements.md) AC-16, and [F-009](../009-deployment-configuration/requirements.md) AC-11. AC-05 to AC-08 are met by T-0057, AC-11 by T-0056. AC-09 is met by T-0058. AC-10 is met through the scale harness; through `up`, the report now gives the figures it needs.

| ID | Criterion | Verification |
|----|-----------|--------------|
| AC-01 | A bundle directory is loaded and validated as a whole; a missing required file, a stray file, and a file that does not fit another are each refused with the reason. | Unit (`BundleLoaderTest`). Met |
| AC-02 | A scenario that takes its instruments from a table has every row as an instrument; a bad row is refused naming the row. | Unit (`ScenarioFormsTest`). Met |
| AC-03 | Each parameter form of R-04 expands to the per-instrument value in ticks or shares that the rule gives, including the rounding and the minimums; two forms of one parameter, and a form a parameter does not take, are refused. | Unit (`ScenarioFormsTest`). Met |
| AC-04 | A scenario written with relative parameters and the same scenario written out in full run identically from the same seed. | Unit (`ScenarioFormsTest`, `ScenarioAgentsTest`, `LocalScenarioTest`). Met |
| AC-05 | `validate` prints the expanded scenario and the derived market configuration without starting anything. | Unit (`SimulatorCliTest`). Met |
| AC-06 | The derived market configuration lists exactly the scenario's instruments and exactly the sessions the deployment names; a `market.yaml` that lists either is refused. | Unit (`MarketConfigurationTest`, `SimulatorCliTest`). Met |
| AC-07 | `up` on a bundle that launches the market starts it, runs the scenario, and leaves no process and no session behind, when the run reaches its duration, when it is stopped, and when a logon fails. | Integration (`UpCommandTest`). Met; also checked by hand with `SIGTERM` to the simulator's process during an 84-agent NASDAQ Mini run |
| AC-08 | A market that does not become ready in time, and one that exits mid-run, each end the run with a failure that names the cause. | Integration (`UpCommandTest`). Met, with the end of the market's log |
| AC-09 | The per-instrument report's figures agree with an independent count of the same run's trades and quotes. | Unit (`MarketTapeTest`: the spread and size against a computation over a recorded sequence of books), Integration (`MarketReportSmokeTest`: the trades and volume against the fill ledger; `ScenarioRunSmokeTest`: against the run's printed fill counts). Met |
| AC-10 | NASDAQ Mini starts with `up`, lists 100 instruments, and over 30 minutes after 30 s of settling every symbol keeps within these bands, agreed with the user on 2026-10-15 from T-0056's first measurements: its mid within one day's volatility of its table price; its mean spread from 0.5 to 2 times the table's, or at most 5 ticks where the table's spread is under 2 ticks (a maker quotes at least a tick either side, so 2 ticks); its daily volatility, from 30-second returns, from 0.5 to 2.5 times the table's. Across the symbols, the median spread ratio and the median volatility ratio are each from 0.75 to 1.5. | Integration, run on demand. The bands are met through the scale harness (T-0056); through `up` is T-0057's |
| AC-11 | No production class, test fixture, or schema names a bundle in `scenarios/` or, in quotes as code names one, any symbol of one (since T-0088: with every listed stock, some tickers, such as OPEN or BID, are words of the code). The FIX dictionary, a copy of the standard's, is not scanned for symbols, and the words the code quotes for its own meaning that are NYSE tickers (`A` to `H`, `ALL`, `FIX`, `MD`) pass in the files the test names for them (T-0090). | Unit (a source scan, `BundlesNotNamedInCodeTest`) |
| AC-12 | A bundle that launches the market and leaves a setting of the release neither set nor named as left out, or sets one the release does not have, is refused by `validate` and by `up` before the market starts, naming each; every bundle in `scenarios/` that launches the market covers every setting of its release (R-06a). | Unit (`MarketSettingsTest`, `SimulatorCliTest`), integration (`UpCommandTest`, `BundleReleasesTest`). Met (T-0079) |
| AC-14 | Treasury OTR is valid; `up` runs it accelerated from 16:30 New York time through the market's 17:30 close, its end of day and the break, to the next session's open at 18:30; every security trades, its report gives each security's spread and volatility against the table's, and the securities' moves are correlated as their loadings say. A scenario's `price_basis` sizes a notional in face value and reaches the market as `price-basis`; `by-instrument:` reaches the instrument it names, and is refused for a symbol the scenario does not list or for a field the simulator writes. | Run by hand ([design.md](design.md), "Treasury OTR"); unit (`ScenarioFormsTest`, `MarketConfigurationTest`) |
| AC-13 | NYSE Mini is valid, and `up` runs it from 09:25 New York time in the market's clock through the opening auction, continuous trading, and the closing auction, ending before the market's end of day; every symbol trades, and its report gives each symbol's spread and volatility against the table's. A bundle that moves the market's clock gets its anchor from the simulator, and its orders are stamped in the market's time. | Run by hand ([design.md](design.md), "NYSE Mini": the opening, the close, and a morning by T-0080; the full day by T-0085); unit (`MarketConfigurationTest`, `MarketSettingsTest`, `ArtioSessionSenderLockingTest`); integration (`UpCommandTest`) |
| AC-15 | NASDAQ Regular and NASDAQ Full are valid, from one table that `tools/instrument-tables/generate.py` makes again byte for byte from the directory copy its header names (kept outside the repository, at `~/.soliscode/instrument-tables/nasdaqlisted-2026-10-30.txt` on the development machine, by the user's decision of 2026-11-01); every bundle written out in full loads back equal. Short accelerated runs of `up` on every tenth stock of each tier, with as many agents a stock as the bundle as near as whole agents allow, show: for Regular, nothing trading in the opening call, the opening cross trading, and the closing call and cross; for Full, nothing sent before the 04:00 open, trading from it, and the close at 20:00 with the end of day. The market refuses no order for its phase or price, except close orders on 59=7 (its T-0337) and orders in flight at a change. A run of NASDAQ Regular as checked in keeps pace on this machine through its opening cross: the simulator's scheduler keeps the wall clock, while the market's order entry, on release 0.1.25, falls behind (its [T-0346](https://gitlab.com/soliscode/soliscode-market/-/work_items/346)), which the design records as what falls short. The design records each run's trades, spreads and volatilities against the table by tier, the rate it kept, and what falls short and why. | `validate`; Unit (`ScenarioFormsTest`); regenerating the table from that copy and comparing it with both bundles' `instruments.csv` (`cmp`; byte-identical on 2026-11-01); runs of `up` (design, "NASDAQ Regular and Full") |
| AC-16 | NYSE Regular and NYSE Full are valid, from one table that `tools/instrument-tables/generate.py nyse` makes again byte for byte from the directory copy its header names (`~/.soliscode/instrument-tables/otherlisted-2026-10-30.txt` on the development machine), with every stock given exactly one designated maker; the generator's `nasdaq` mode still makes NASDAQ's table byte for byte. Short accelerated runs of `up` on every tenth stock of each tier, with as many agents a stock as the bundle as near as whole agents allow, show: for Regular, nothing trading in the opening call, the opening auction trading, and the closing call and auction; for Full, nothing sent before the 04:00 open, trading from it, and the close at 20:00. The market refuses no order for its phase or price, except close orders on 59=7 (its T-0337) and orders in flight at a change. A run of NYSE Regular as checked in, every stock, keeps pace on this machine through its opening auction: the simulator's scheduler keeps the wall clock, and the market's order entry, on release 0.1.26, keeps up with matching (its [T-0346](https://gitlab.com/soliscode/soliscode-market/-/work_items/346), a regression in 0.1.25), or the design records how far it fell behind as what falls short. The design records each run's load and timings, its trades, spreads and volatilities against the table by tier, and what falls short and why. | `validate`; unit (`ScenarioFormsTest`, `BundlesNotNamedInCodeTest`); one designated maker a stock by R-04a's arithmetic, `count` × `instruments_per_agent` equal to the tier's size (design); regenerating the table and comparing it with both bundles' (`cmp`); runs of `up` (design, "NYSE Regular and Full") |
| AC-17 | Treasury Off-the-Run Mini is valid, from a table that `tools/instrument-tables/generate.py treasury` makes again byte for byte from the record copies its header names, with the `by-instrument:` block it makes beside it; no class, schema or production resource names the bundle or its securities. A scenario with an RFQ population gives the market each order-entry session's RFQ role, and one without gives none. `up` runs the bundle accelerated from 16:30 to 18:45 New York time, across the close, the end of day and the break; the design records its load and timings. Its report gives, by security, requests sent, quoted, traded, passed, expired and refused, quotes per request, the hit ratio, and the quoted and traded spreads to value against the table's; the counts agree with the agents' own, column by column as the design lists, where the run has none of the cases the design says they differ in, and the order rules, quotes per request and spreads with hand computations; the `by-instrument:` block in `market.yaml` is the one the tool makes; what falls short is explained. | `validate`; unit (`BundlesNotNamedInCodeTest`, `MarketConfigurationTest`, `RfqTapeTest`); integration (`RfqAgentsSmokeTest`: the RFQ report against the agents' own counts); `cmp`; a run of `up` (design, "Treasury Off-the-Run Mini"). Met (#116, 2026-11-02) |
| AC-18 | The RFQ report gives, by security and in `report.txt`, the requests and the dealers' quotes recovered and lost at reconnects, as the design's "Reconnects" defines them, and the run's summary gives the drops by population. Treasury Off-the-Run Mini drops sessions at 0.002 an hour per agent and recovers after them; `up` runs it accelerated from 16:30 to 18:45 on release 0.1.28, and the design records the drops, recoveries and losses the run had, against the rate expected, and explains what falls short. | Unit (`RfqTapeTest`); integration (`RfqReconnectSmokeTest`: the report's counts against the agents'); a run of `up` (design, "Treasury Off-the-Run Mini"). Met (#131, 2026-11-03) |
| AC-19 | Met (T-0119, 2026-11-10). Treasury Off-the-Run Mini sends lists among its single requests, as R-14's Lists row has it, and is valid on release 0.1.30. `up` runs it accelerated from 16:30 to 18:45 New York time; its report gives, by security, list lines sent, refused, quoted, traded, passed, expired and forgotten, quotes per line, the hit ratio per line and the quoted and traded spreads to value per line, beside the single requests' columns, and, for the run, the lists sent and how many traded with 1, 2, 3, 4 and 5 or more dealers. The counts agree with the agents' own as the design lists. The design records the run: lists and lines against the rates set, the lines' hit ratio and spreads against the single requests', how many dealers lists traded with; and what falls short is explained, and anything the market lacks is filed in its project. | Unit (`RfqTapeTest`); integration (`RfqListsSmokeTest`); `validate`; a run of `up` (design, "Treasury Off-the-Run Mini") |
| AC-20 | T-0122. Treasury Off-the-Run Mini's clients choose their dealers as R-14's Dealer selection row has it, and it is valid on release 0.1.31 with every bundle (R-06a). `up` runs it accelerated from 16:30 to 18:45 New York time. Its report gives, per dealer, invitations, quoted, declined, won and the hit ratio, and, per client and dealer, the share of the client's requests naming the dealer; the counts agree with the agents' own as the design lists. The design records the run: dealers named a request against the 3 to 5 set, each client's dealers against its panel, the dealers' invitations and hit ratios by appetite, and quotes per request and the hit ratio against T-0119's run; what falls short is explained, and anything the market lacks is filed in its project. | Unit (`RfqTapeTest`); integration (`RfqDealerSelectionSmokeTest`); `validate`; a run of `up` (design, "Treasury Off-the-Run Mini") |
| AC-21 | T-0124. Treasury Off-the-Run Mini's clients ask two-way and its dealers quote two-way as R-14's Two-way row has it, and it is valid on release 0.1.32 with every bundle (R-06a). `up` runs it accelerated from 16:30 to 18:45 New York time. Its report gives, by security, the two-way requests sent and traded, the two-way quotes shown and the two-way width beside the one-way spread, and for the run the two-way share and the width against the one-way spread; the counts agree with the agents' own as the design lists. The design records the run: the two-way share against the chance set, by size and bid-offer, the width against the premium, and the hit ratio of two-way against one-way requests; what falls short is explained, and anything the market lacks is filed in its project. Unit: every new column, `two_way_sent`, `two_way_refused`, `two_way_quoted`, `two_way_traded`, `two_way_hit_ratio`, `two_way_quotes_shown`, `two_way_dealer_quoted`, `two_way_width_bps`, `two_way_traded_to_value_bps` and `one_way_spread_bps`, from a tape fed known requests, quotes and fills, with a two-way request refused, one quoted and not traded, one traded on each side, a one-sided quote not counted, and the empty values where nothing was quoted or traded; and the CSV and `report.txt` lines. | Unit (`RfqTapeTest`, `ReportWriterTest`); integration (`RfqTwoWaySmokeTest`); `validate`; a run of `up` (design, "Treasury Off-the-Run Mini") |
| AC-22 | T-0121. Treasury Off-the-Run Mini's clients counter and its dealers answer as R-14's Counters row has it, with negotiation on, and it is valid on release 0.1.32 with every bundle (R-06a). `up` runs it accelerated from 16:30 to 18:45 New York time. Its report gives, by security and for the run, the counters sent, accepted, re-quoted, declined and unanswered, the share of requests countered, and the price improvement of the counters accepted and of the re-quotes traded; the counts agree with the agents' own as the design lists. The design records the run: the counter rate against the design's figures, by size and bid-offer, how the dealers answered, and the improvement; what falls short is explained, and anything the market lacks is filed in the market's project. | Run (`up`, recorded in the design) |
| AC-23 | T-0121. The tape counts a client's counter in `counters_sent` for its security, a single request's and a list's line's alike, and the dealers' accept, re-quote and decline in their columns for the security each names; `counters_unanswered` is sent less the three, in `report-rfq.csv` and empty in the intervals file; `countered_share` is counters over the requests and lines sent; the client's fill under its counter's id ends its request traded and adds the countered price less the fill price, in bp of the value, to `counter_improvement_bps`, positive for the client on a buy and on a sell, two-way requests on the side the fill reports; a fill on a quote shown naming the client's counter adds to `requote_improvement_bps`; a security with no counter traded has the improvement columns empty; and `report.txt`'s RFQ paragraph gives the run's counters, share and answers. | Unit (`RfqTapeTest`, `ReportWriterTest`) |
| AC-24 | T-0123. Treasury Off-the-Run Mini's market tells losing dealers the cover and traded away (`dealer-feedback: COVER`) and its dealers learn from them as R-14's Covers row has it, and it is valid on release 0.1.32 with every bundle (R-06a). `up` runs it accelerated from 16:30 to 18:45 New York time. Its report gives, by security, the trades with a cover and the distance to it, and by dealer its covers, traded-aways and spread to value over the run and interval by interval; the counts agree with the agents' own as the design lists. The design records the run: the rates against what the design expects, the spreads against T-0121's run, and whatever falls short, explained. | Run (`up`, recorded in the design); the agreement as `RfqCoverSmokeTest` checks it |
| AC-25 | T-0123. The tape takes, at a client's fill, the best other live quote shown on the side traded as the cover, on a buy and a sell, a two-way request and a list's line, and adds the cover less the fill price (buying), or the fill less the cover (selling), in bp of the value, to `cover_distance_bps`, counting `covered_trades`; a quote removed or expired, or with no price on the side, is not a cover, and a trade with none counts in neither. It counts a dealer's 4 or 5 naming a quote of its it has not withdrawn in `covered` or `traded_away`, an earlier quote named while a revision is on its way included, and every quote's distance from value on the dealer's side in its `spread_to_value_bps`, over the run and the interval; the new columns are written in `report-rfq.csv`, the intervals file, `report-rfq-dealers.csv` and `report-rfq-dealer-intervals.csv`. | Unit (`RfqTapeTest`, `ReportWriterTest`) |

## Configuration

Built by T-0055, and specified in full in [api-contracts.md](../../system/api-contracts.md) sections 4.3, 4.4, 4.8, and 4.9. Every key the code does not implement is refused, as everywhere else in the configuration. `market.launch` is built (R-05, T-0057).

| Where | Absolute key | Relative key | Rounded to, and at least |
|-------|--------------|--------------|--------------------------|
| `instruments` | a list | `{ table, tick_size, lot_size, asset_class, fundamental }` | |
| instrument | | `lot_size` (default 1) | |
| `fundamental` | `sigma_s` (price) | `sigma_s_bps`, or `daily_volatility_pct` with `session_length` (default `6h30m`) | not rounded |
| `fundamental` | `kappa`, `r_bar`, `initial_value` | the `column` form | not rounded |
| `fundamental.jumps` | `rate_per_hour`; `size` (price) | the `column` form; `size_bps`, or `variance_share` of the volatility's variance | not rounded |
| `fundamental.stochastic_volatility` | `volatility_of_volatility` | the `column` form | not rounded |
| population | `instruments` | `instruments_per_agent` | |
| `MarketMakerAgent` | `half_spread_ticks` | `half_spread_bps` | a tick, one |
| | `quote_size` | `quote_notional` | a lot, one |
| | `inventory_limit` | `inventory_limit_notional` | a lot, one |
| | `skew_lot_size` | `skew_lot_notional` | a lot, one |
| | `skew_ticks_per_lot` | `skew_bps_per_lot` | a tick, zero |
| | `max_skew_ticks` | `max_skew_bps` | a tick, zero |
| `MomentumAgent` | `order_size`, `max_position` | `order_notional`, `max_position_notional` | a lot, one |
| `NoiseAgent` | `order_size` | `order_notional` | a lot, one |
| | `limit_price` (price) | the `column` form | a whole tick, required |
| `ValueAgent` | `threshold_ticks` | `threshold_bps` | not rounded |
| | `order_size`, `max_position` | `order_notional`, `max_position_notional` | a lot, one |
| `private_signal` | `sigma_n` (price) | `sigma_n_bps` | not rounded |

Every key in the last three columns' rows takes a number, `per_instrument`, or `column`. Settings of the agent as a whole — `wakeup_rate_hz`, `observation_rate_hz`, `requote_interval`, the momentum windows, `order_type`, `stop_after_wakeups` — take one number and no other form: they are not about an instrument. `reference_prices` keeps its own per-instrument map.

## Edge Cases

- **A price that is not a whole number of ticks** in the table: refused. Rounding a reference price silently would move every figure derived from it.
- **A relative parameter that rounds to zero** (a spread of 0.4 ticks, a size of 0.3 lots): raised to one tick or one lot, and the expanded scenario shows it. A bundle author who wants to know can read the expansion.
- **A table column a parameter refers to that the table lacks**: refused, naming the parameter and the column.
- **`up` on a bundle whose deployment has `connect_to`**: runs against that market and starts and stops none. `up` is then `run` with a bundle and a report.
- **The orchestrator is killed outright**: the market it started is left running. A normal stop signal is handled; a kill cannot be. The run directory records the market's process id (`market.pid`) so that it can be found and stopped by hand. A way for the market to stop itself when its parent dies is asked of the market project ([market-requests.md](market-requests.md), M-13).
- **Two bundles started at once** on one machine: each gets its own ports and its own run directory. Session names are per market, so they do not clash.
- **A market that takes its day from a schedule** and closes: the market's release 1.0.5 answered M-1 with continuous trading, which NASDAQ Mini's `market.yaml` sets (`trading-schedule.mode: CONTINUOUS`; until T-0079 the simulator gave it to every launched market). A bundle whose `market.yaml` sets `trading-schedule.mode: DAILY` gets a market with a day; checked by T-0057 with one whose day had ended, the run went on to its duration with every order refused and nothing traded, exit 0. The report (T-0058) is to say so. NYSE Mini (R-10) is such a bundle, its clock set so that its day is under way when it starts.

## Out of Scope (this feature)

- **What the agents do not read of the trading day.** Since T-0088 agents can act on the market's phases (F-005 R-14), and NASDAQ Regular and Full's do; NYSE Mini's and Treasury OTR's still do not. Left out: the market's imbalance and indicative-price messages, which the agents take as news; imbalance-only orders (the market has none; asked as its [T-0344](https://gitlab.com/soliscode/soliscode-market/-/work_items/344)); sizing an auction order to an imbalance; and NASDAQ's real pre-market and after-hours sessions, which wait for the market's extended hours (its T-0336) and the simulator's T-0092. No halt is scheduled in any bundle.
- **More than one simulator process**, and the control plane between them (ADR-003 topologies B and C).
- **Starting the market in containers**, or on another machine.
- **Correlated fundamentals.** Each symbol's fundamental is its own (constitution row 108). Fat tails and volatility clustering are built (T-0073).
- **Relative activity between symbols** as a target. Per-instrument arrival rates can be expressed with R-04 if wanted, and nothing here requires them.
- **Fetching market data** to build a table.
- **New agent kinds.** The four that exist are used.

## Dependencies

- [F-003](../003-market-connector/requirements.md), [F-005](../005-agent-behaviours/requirements.md), [F-006](../006-fundamental-value/requirements.md), [F-007](../007-scenario-configuration/requirements.md), [F-008](../008-running-a-scenario/requirements.md), [F-009](../009-deployment-configuration/requirements.md).
- [ADR-003](../../system/decisions/003-market-connectivity.md) (the managed market) and [ADR-009](../../system/decisions/009-scenario-configuration-model.md) (`market.launch`).
- The market project, for the items in [market-requests.md](market-requests.md).

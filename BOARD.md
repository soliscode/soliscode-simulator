# Simulator BOARD

Next task ID: T-0083

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0078

id: T-0078
feature: F-003 Market connector
component: simulator-connector + docs
tags: clordid, connector, fix
blocked-by: []
created: 2026-10-23
updated: 2026-10-23

**ClOrdIDs that never repeat: the simulator's own order identity, whatever market it runs against**

Found in T-0076 (2026-10-23): a connector made again for the same agent starts its ClOrdIDs at `<agent>-1` again, and the market project's venue refused the repeats as duplicates (`ordRejReason=6`). The simulator identifies its orders only by the ClOrdIDs it chooses (the connector issues them for the agent; the market's `OrderID`, tag 37, identifies nothing on the simulator's side), so its order identity is already independent of the market's IDs. But it must run against any FIX market, not only the market project's (user, 2026-10-23), and FIX venues commonly refuse a ClOrdID repeated on a session within a trading day, some for longer, some require it to increase. Today the IDs repeat with each new connector: a second `run` against the same market, a connector made again after a failed start, two runs using the same session names. The order-entry check's ClOrdIDs (F-003 R-18) repeat the same way.

Acceptance criteria:
- [ ] Every ClOrdID the simulator sends, the agent's and the order-entry check's, is unique for its session name across reconnects, connectors made again, and separate runs and processes, without asking the market anything or depending on how any one market numbers or retains IDs; and later IDs on a session sort after earlier ones, for venues that require it
- [ ] The scheme, its length against FIX's and common venues' limits on ClOrdID (tag 11), and what it assumes (for example a clock that does not go backwards between runs), are stated in F-003 and api-contracts; agents still see `ClOrdId` values only as opaque identifiers
- [ ] Tested: two connectors made one after another for the same agent, and two runs against the same embedded market, send no ClOrdID twice, and the market accepts the second's orders
- [ ] The install gate passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test -am verify` passes

### T-0082

id: T-0082
feature: F-003 Market connector + F-010 Scenario bundles
component: simulator-connector + simulator-app + docs
tags: market, release, sequence-numbers, resend, end-of-day
blocked-by: []
created: 2026-10-23
updated: 2026-10-23

**Move to the market's release 0.1.20: sequence numbers kept across logons, missed reports resent, and the end-of-day reset**

Split from T-0078 on 2026-10-23, when the user pointed out that the simulator's order identity must not depend on the market project's. Release 0.1.20 (T-0237) keeps an order-entry session's sequence numbers across logons within a trading day; a client that logs on continuing its numbers is resent, marked `PossDupFlag=Y`, the reports made while it was logged off; a Logon with `ResetSeqNumFlag=Y` or at `MsgSeqNum=1` starts afresh and receives nothing missed; and at each end of day (`EOD_CUT`) a logged-on client is sent a Logon with `ResetSeqNumFlag=Y`. These are standard FIX session behaviours that other venues have too, so the connector should handle them as FIX says, not as this market happens to. How the connector numbers a reconnect today, and whether a resent report could reach an agent twice, has not been looked at.

Acceptance criteria:
- [ ] What the connector does at a reconnect (continue its numbers or reset them) is established, and decided with the user where it is a choice: resent reports already delivered do not reach the agent twice, and one made while the session was down reaches it, or the choice to start afresh and lose them is stated
- [ ] A Logon with `ResetSeqNumFlag=Y` from the market during a run, as at an end of day, is answered as FIX requires and the run goes on (tested with the market's administrative cut, 0.1.19's `ADMIN_CUT`)
- [ ] `market.version` and NASDAQ Mini's `launch.release` move to 0.1.20 or later, with `spring.boot.version` matching; F-003, F-010's market-requests, and the docs that name the release are updated
- [ ] The install gate passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes

### T-0079

id: T-0079
feature: F-010 Scenario bundles (market settings)
component: simulator-config + simulator-app + scenarios + docs
tags: bundles, market, configuration, defaults
blocked-by: []
created: 2026-10-23
updated: 2026-10-23

**Pin every market setting in a bundle's `market.yaml`, rather than relying on the market's defaults**

The user asked on 2026-10-23 that each market's YAML configuration set every property explicitly, rather than rely on the market's defaults, which might change. NASDAQ Mini's `market.yaml` sets 13 keys (queues, the order pool, resting orders, risk limits out of the way); everything else, from matching rules to market-data depth, rate limits and the end of day, is whatever the launched release defaults to. A release that changes a default changes the bundle's market without any file of the bundle changing. The release's own `application.yml` (in its boot jar) holds some defaults; others are in the market's code.

Acceptance criteria:
- [ ] The set of settings a launched market reads is established for the release the build tests against: from the release's `application.yml`, its docs, and its code where those are silent; anything that cannot be found without reading the market's code is asked of the market in market-requests.md (for example, a published list of keys and defaults)
- [ ] NASDAQ Mini's `market.yaml` sets every one of them explicitly, each with its value and, where it is not obvious, why; settings that do not apply to a bundle's market (for example another topology's) are named as left out, and why
- [ ] A check fails when a bundle that launches a market leaves a setting unset: in `validate`, in `up` before the market starts, and in a test over every bundle in `scenarios/`, without naming any bundle in code (F-010's rule); a setting the release does not know is refused as before
- [ ] Moving to a new market release says which settings are new or gone, so that each bundle is brought up to date on purpose; build-and-test.md's steps for a new release include it
- [ ] F-010's requirements and design say the rule, the check, and how it was established
- [ ] The install gate passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes

### T-0077

id: T-0077
feature: F-008 Command line + F-010 Scenario bundles (test stability)
component: simulator-integration-test
tags: flake, tests, load
blocked-by: []
created: 2026-10-23
updated: 2026-10-23

**Make `ScenarioRunSmokeTest` and `UpCommandTest` reliable: a traded-count mismatch, and fixed timings under load**

Found in T-0075's 10 consecutive `mvn -pl simulator-integration-test -am verify` runs (2026-10-22 to 23, logs in `runs/t0075/`, git-ignored), three of which failed in tests other than the one T-0075 changed. (1) v02, load average 14 to 9: `ScenarioRunSmokeTest.runsABoundedScenarioToItsDurationAndLeavesCleanly`, line 104, "everything the takers traded, they traded with the maker": the maker's summary said 62 fills and 2,120 shares, the momentum and noise agents' 21 + 43 fills and 580 + 1,610 shares, while the positions (-180, +10, +170) net to zero. Either the two takers traded 35 shares with each other (the momentum agent sends IOC limits and the noise agent market orders, so neither should rest, unless the market rests a market order's remainder), or the maker missed one buy and one sell report. (2) v07, load rising to 55 from other work on the machine: `aSessionDroppedByTheMarketDoesNotFailTheRun`, line 183, "the market had the session to drop": the test drops `SIM_AGENT1.OE` at a fixed 2 s after starting the run, before the agent had logged on. (3) v08, the same load: `UpCommandTest.aStopEndsAnOpenEndedRunInOrder` and `aFailedLogonStopsTheMarket`: the launched market was not ready within 60 s; its web context alone took 25 to 29 s to start.

Acceptance criteria:
- [ ] The v02 mismatch's cause is found, from a run that reproduces it with each fill's counterparty or ClOrdID logged: a trade between the takers (then the assertion is corrected to what the scenario allows), or a fill report the maker did not count (then that is fixed, in the simulator or filed against the market in market-requests.md)
- [ ] `aSessionDroppedByTheMarketDoesNotFailTheRun` drops the session once the agent holds it, not at a fixed time
- [ ] `UpCommandTest`'s launched markets have a ready timeout that a loaded machine meets, or the tests wait on readiness some other way; the reason for the value is stated
- [ ] 10 consecutive runs of `mvn -pl simulator-integration-test -am verify` pass, with the load recorded
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` passes with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0073

id: T-0073
feature: F-006 Fundamental value / F-010 (return behaviour)
component: simulator-controller + simulator-config + docs
tags: fundamental, volatility, jumps, stochastic-volatility
blocked-by: []
created: 2026-10-22
updated: 2026-10-22

**Give the fundamental value jumps and volatility that changes over time**

T-0059 measured NASDAQ Mini over two 3-hour runs on market release 0.1.17. Volatility is close to the table's, but returns are nearly Gaussian (median excess kurtosis of 1-minute returns 0.5 to 1.4, pooled 3.8 to 4.1, against roughly 5 to 20 or more for real large stocks), and the clustering of volatility is short and unstable (autocorrelation of absolute 1-minute returns 0.16 to 0.31 at lag 1, gone by 30 minutes, against real clustering that lasts hours). What tails there are come from symbols that happen to trade thinly, and which symbols those are changes between runs of the same fundamental; the busiest symbols are Gaussian. With the fundamental held almost still, 91 of 100 symbols stopped trading, so the agents add no movement of their own. The user decided on 2026-10-22 to put the tails and the clustering into the fundamental: jumps, and a variance that moves over time. Correlation between symbols (zero in every run) is not part of this task; constitution row 108 stays as it is.

Acceptance criteria:
- [ ] The fundamental can have jumps: arrivals at a rate and sizes from a distribution, both set in the scenario per instrument, absolutely or relative to the instrument table like the other parameters (F-010), using the process's existing `jump`
- [ ] The fundamental's volatility can vary over time: a variance process per instrument whose long-run level is the volatility the scenario gives today, so a symbol's daily volatility still matches the table on average, with its speed and its own volatility set in the scenario
- [ ] Both are off unless the scenario asks for them: existing scenarios run unchanged, and a key the code does not implement is refused
- [ ] The scenario format, schema, loader, `validate --expand`, and api-contracts say what the new keys are and mean; F-006 says what is built
- [ ] Unit tests check the processes' moments against the parameters: the jump rate and size distribution, the long-run variance, and the decay of the autocorrelation of absolute increments, all seeded and deterministic
- [ ] NASDAQ Mini is given values for both, chosen and justified in the bundle's comments, and a run of at least 3 hours is measured with T-0059's analysis: kurtosis and clustering are compared with T-0059's figures and the approximate real ones, and per-symbol volatility still matches the table. The figures go in F-010
- [ ] The install gate, with no new ErrorProne findings, and `verify` of the integration tests pass

## In Progress

## Blocked

### T-0080

id: T-0080
feature: F-010 Scenario bundles (a new market)
component: scenarios + docs (+ simulator modules where the market needs it)
tags: bundles, nyse, equities, auctions
blocked-by: [T-0079]
created: 2026-10-23
updated: 2026-10-23

**An NYSE bundle: NYSE-listed stocks with NYSE's trading day, auctions, and market structure**

The user asked on 2026-10-23 for simulations of other markets, NYSE first. NASDAQ Mini (T-0057) is the pattern: a scenario bundle in `scenarios/`, with an instrument table, a scenario, a deployment that launches the market, and a `market.yaml`, run by `up`. NYSE differs from NASDAQ in ways the market may or may not be able to model: a trading day with a pre-open and an opening auction at 9:30 ET, continuous trading to a closing auction at 16:00 ET, one designated market maker per symbol alongside other liquidity providers, round lots of 100 shares with odd lots, tick sizes of $0.01 (smaller below $1), and limit-up/limit-down price bands. Blocked by T-0079 so that its `market.yaml` pins every setting from the start.

Acceptance criteria:
- [ ] What NYSE's market structure needs is set against what the market can do (its features 016 and 035 for phases and auctions, 033 for instrument groups, its price bands and lot sizes) and what the simulator's agents can do; what is modelled, what is approximated, and what is left out is written in the bundle's description and F-010, and anything the market lacks is asked of it in market-requests.md
- [ ] `scenarios/<name>/` holds the bundle: an instrument table of NYSE-listed stocks with figures typical of each, marked approximate and where they came from, as NASDAQ Mini's is; a scenario whose populations give each symbol a designated maker and other liquidity; a deployment that launches the release the build tests against; and a `market.yaml` setting every market setting (T-0079), with NYSE's trading day, auctions, and bands where the market supports them
- [ ] `validate` passes on it, and no class, schema, or production resource names it or its symbols (`BundlesNotNamedInCodeTest`)
- [ ] It is run by `up` long enough to pass through the opening auction, continuous trading, and the closing auction (or as much of the day as the market models), with the load and the timings recorded; its report shows every symbol traded, with spreads and volatilities against the table's; whatever falls short is explained
- [ ] F-010's requirements and design describe the bundle, as they do NASDAQ Mini
- [ ] The install gate passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes

### T-0081

id: T-0081
feature: F-010 Scenario bundles (a new market)
component: scenarios + docs (+ simulator modules where the market needs it)
tags: bundles, treasuries, fixed-income, rates
blocked-by: [T-0079]
created: 2026-10-23
updated: 2026-10-23

**A U.S. Treasury market bundle: on-the-run Treasuries on a general interdealer order book, not a particular venue**

The user asked on 2026-10-23 for a simulation of the U.S. Treasury market, a general one rather than a specific venue (BrokerTec, eSpeed, and the like). It differs from an equity market throughout: prices in points and fractions of a point (32nds, and halves and quarters of a 32nd), quantities in face value (typically $1 million lots), near-24-hour trading from Sunday evening to Friday evening New York time with an end of day at 17:00 New York (the market's administrative cut, 0.1.19), a handful of benchmark securities (the on-the-run 2-, 3-, 5-, 7-, 10-, 20-, and 30-year notes and bonds, perhaps bills) whose prices move together along the yield curve, and dealers as the main liquidity providers. The market holds prices as the wire price times 10,000, which cannot represent a 32nd of a point (0.03125) or smaller fractions exactly. Blocked by T-0079 so that its `market.yaml` pins every setting from the start.

Acceptance criteria:
- [ ] How Treasury prices and quantities are represented, between the scenario, the agents, FIX, and the market, is decided with the user: for example prices in a unit of a fraction of a point, or decimal prices rounded to the market's precision, and face value in lots; the choice and what it costs are written in F-010, and anything the market lacks is asked of it in market-requests.md
- [ ] What the Treasury market's structure needs is set against what the market and the agents can do (continuous trading through the week, the daily administrative cut, tick sizes by tenor, moves correlated along the curve, dealer quoting, and the market's RFQ engine, feature 011, if client-to-dealer trading is in scope); what is modelled, approximated, or left out is written in the bundle's description and F-010, with simulator work it needs either done here or filed with the user's agreement
- [ ] `scenarios/<name>/` holds the bundle: an instrument table of the benchmark securities (coupon, maturity, price or yield, typical spread and volatility), marked approximate and where it came from; a scenario of dealers and other participants; a deployment that launches the release the build tests against; and a `market.yaml` setting every market setting (T-0079), with the market's week and end of day
- [ ] `validate` passes on it, and no class, schema, or production resource names it or its securities (`BundlesNotNamedInCodeTest`)
- [ ] It is run by `up` across at least one end of day, with the load and the timings recorded; its report shows every security traded, with spreads and volatilities against the table's; whatever falls short is explained
- [ ] F-010's requirements and design describe the bundle
- [ ] The install gate passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

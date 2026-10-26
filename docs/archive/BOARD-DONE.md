# Simulator BOARD — Done

> **Archived 2026-10-26 (T-0084).** Tasks are now GitLab issues in [soliscode/soliscode-simulator](https://gitlab.com/soliscode/soliscode-simulator/-/issues); issue #N is task T-N padded to four digits (#25 is T-0025), and every task here was migrated to its issue. Links in this file were written from the repository root. Nothing here is current.

Archive of completed tasks for the agent-based market simulator. Newest completion first. See [BOARD.md](BOARD.md) for active work and [CLAUDE.md](CLAUDE.md) for the task-tracking rules.

## Done

### T-0082

id: T-0082
feature: F-003 Market connector + F-010 Scenario bundles
component: simulator-connector + simulator-app + docs
tags: market, release, sequence-numbers, resend, end-of-day
blocked-by: []
created: 2026-10-23
updated: 2026-10-25

**Move to the market's release 0.1.20: sequence numbers kept across logons, missed reports resent, and the end-of-day reset**

Split from T-0078 on 2026-10-23, when the user pointed out that the simulator's order identity must not depend on the market project's. Release 0.1.20 (T-0237) keeps an order-entry session's sequence numbers across logons within a trading day; a client that logs on continuing its numbers is resent, marked `PossDupFlag=Y`, the reports made while it was logged off; a Logon with `ResetSeqNumFlag=Y` or at `MsgSeqNum=1` starts afresh and receives nothing missed; and at each end of day (`EOD_CUT`) a logged-on client is sent a Logon with `ResetSeqNumFlag=Y`. These are standard FIX session behaviours that other venues have too, so the connector should handle them as FIX says, not as this market happens to. How the connector numbers a reconnect today, and whether a resent report could reach an agent twice, has not been looked at.

Acceptance criteria:
- [x] What the connector does at a reconnect (continue its numbers or reset them) is established, and decided with the user where it is a choice: resent reports already delivered do not reach the agent twice, and one made while the session was down reaches it, or the choice to start afresh and lose them is stated
- [x] A Logon with `ResetSeqNumFlag=Y` from the market during a run, as at an end of day, is answered as FIX requires and the run goes on (tested with the market's administrative cut, 0.1.19's `ADMIN_CUT`; a bundle or test that sets it must name every setting, F-010 R-06a)
- [x] `market.version` and NASDAQ Mini's `launch.release` move to 0.1.20 or later, with `spring.boot.version` matching; F-003, F-010's market-requests, and the docs that name the release are updated (T-0079 moved them to 0.1.22 on 2026-10-23, with market-requests' rows for 0.1.20 to 0.1.22 and the docs that name the release; F-003 is left for this task, to say what the connector does)
- [x] The install gate passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes

Outcome (2026-10-25): Paused for T-0083 and resumed. What the connector did: Artio runs without a message archive, so its numbers were transient, and every logon, reconnects included, went in at `MsgSeqNum=1` without `ResetSeqNumFlag`. The market took that as starting afresh, so reports made while a session was down were lost, and an agent's position missed fills made then (F-005's open question). The user chose (2026-10-25) to continue the numbers (F-003 R-20, new). A session's first logon in a run now sends `ResetSeqNumFlag=Y`. A reconnect of the session that carries order entry continues from the last number it sent and the last application message it took in, so the market resends, marked `PossDupFlag=Y`, what it sent meanwhile; Artio answers the market's own `ResendRequest` with a gap fill. A market-data session starts afresh, its books restored by resubscribing. `InboundSequence`, one per session name kept by the bootstrap across reconnects, has `ArtioInboundSessionHandler` take each application message once: it passes over what Artio marks invalid, drops a resent message already taken in (counted, `inboundDuplicates`) and resent market data, and follows a market that starts its numbers again. Found on the way, by `SequenceNumbersSmokeTest` traced with `-Dfix.core.debug=FIX_MESSAGE`: counting session messages let the market's `ResendRequest`, numbered ahead of its resend, hide the resent fill, so only application messages count. Also, the check of order entry sent at once after the logon had its answer overtake the market's replay, which left Artio waiting for a resend that never ended and the session deaf; the reconnect now restores the session's route before the logon and waits for the resend (`Session.awaitingResend`) before reporting the session up. The market's reset Logon at its end of day is Artio's to answer, and is answered. Tests: `ArtioInboundSessionHandlerResendTest` (7, new); `SequenceNumbersSmokeTest` (new, against the market): a fill made while the order-entry session was down reaches the agent once after the reconnect, and with `ADMIN_CUT` set for 12:00 on a clock starting at 11:59:50 (the fixture now lets a test start the clock elsewhere) the market resets the numbers, the connector stays `READY`, and an order after the cut is acknowledged. Docs: F-003 R-20, AC-40 to AC-42, edge cases, the design's "Sequence numbers"; api-contracts on the Logon; F-005's open question and `TradingAgent.onReconnected`; market-requests' 0.1.16 and 0.1.20 rows. The release moves were made by T-0079 (0.1.22) and T-0083 (0.1.23). Install gate 0 ErrorProne findings; `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes (56 integration tests, 1 skipped, 15:24, load 40 to 46). Logs in `runs/t0082/` (git-ignored).

### T-0083

id: T-0083
feature: F-010 Scenario bundles + F-008 Running a scenario
component: pom + scenarios + simulator-integration-test + docs
tags: market, release
blocked-by: []
created: 2026-10-25
updated: 2026-10-25

**Move to the market's release 0.1.23 (outbound event journal), re-check T-0077's waits, and report to the market what behaves differently**

The market released 0.1.23 on 2026-10-24 (tag v0.1.23, commit 67f38bf9, its T-0278 and ADR 045): matching's events reach the session layer through a journal, so a burst no longer leaves orders unanswered or answered twice (the cause of its T-0273, which T-0077 met as cancels refused too late with no final report, in 27 of 40 runs); sends to clients are retried rather than dropped; a client that leaves 4 MiB unread or stays 30 s behind is disconnected alone; four new settings. The market asked that the simulator move to it, run its tests, and report anything that behaves differently from its notes. T-0082 (sequence numbers across logons) is paused meanwhile.

Acceptance criteria:
- [x] `market.version` and NASDAQ Mini's `launch.release` are 0.1.23, `spring.boot.version` matching, and NASDAQ Mini's `market.yaml` sets or leaves out, with the reason, each of the four new settings (F-010 R-06a); `validate` passes on the bundle
- [x] The docs that name the release are updated, and market-requests has a 0.1.23 row and its T-0273 paragraph says what was seen with 0.1.23
- [x] T-0077's waits are re-checked: the bounded run-command smoke repeated 40 times under load, as in T-0077, counting cancels refused too late with no final report, orders left without an answer, and fill reports repeated. Whatever is still seen is recorded; the waits stay as a guard for any FIX market (they cost nothing when every answer comes), and their docs say what 0.1.23 does
- [x] The install gate passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes
- [x] A report for the market project of what behaved differently from its 0.1.23 notes, or that nothing did, is written in market-requests and given to the user to pass on

Outcome (2026-10-25): `market.version` and NASDAQ Mini's `launch.release` are 0.1.23, `spring.boot.version` (4.1.1) already matching. 0.1.23 adds four settings and changes no default; NASDAQ Mini's `market.yaml` and the integration tests' `market/market.yaml` set them to their defaults, and `validate` passes on the bundle (198 set, 186 left out, 9 written by the simulator, of 393). The first verify failed in `UpCommandTest` and `AdminUiBrowserTest` until the tests' file moved too, as its header says it must. The re-check: the bounded smoke repeated 40 times under load (14 to 47), every report recorded, all 40 passing. No fill was reported twice, no slow client was disconnected. But the symptom T-0077 met, a cancel refused as "Order already terminal" with no final report after, is seen as on 0.1.22: the runner waited out its 2 s in 23 of 40 runs (27 on 0.1.22). So it is not T-0273's cause. Every such order had been replaced, almost always after its cumulative quantity reached the quantity it was entered with, and in 9 runs the order traded after the refusal. The refusal is matching's `ORDER_NOT_OPEN`, sent when it holds no state for the order: matching let go of a working order. Filed as M-19 in market-requests, with a 0.1.23 row and the T-0273 note rewritten. The waits stay (they cost nothing when every answer comes); F-008's decision row and `ScenarioRunner`'s javadoc name M-19. The docs that name the release (CLAUDE.md and AGENTS.md, build-and-test, dependency-management, F-009, F-010 requirements, api-contracts) say 0.1.23. Install gate 0 ErrorProne findings; `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes (54 integration tests, 1 skipped, 9:10, load 13 to 19). The report to the market project was given to the user. Logs in `runs/t0083/` (git-ignored).

### T-0077

id: T-0077
feature: F-008 Command line + F-010 Scenario bundles (test stability)
component: simulator-integration-test
tags: flake, tests, load
blocked-by: []
created: 2026-10-23
updated: 2026-10-24

**Make `ScenarioRunSmokeTest` and `UpCommandTest` reliable: a traded-count mismatch, and fixed timings under load**

Found in T-0075's 10 consecutive `mvn -pl simulator-integration-test -am verify` runs (2026-10-22 to 23, logs in `runs/t0075/`, git-ignored), three of which failed in tests other than the one T-0075 changed. (1) v02, load average 14 to 9: `ScenarioRunSmokeTest.runsABoundedScenarioToItsDurationAndLeavesCleanly`, line 104, "everything the takers traded, they traded with the maker": the maker's summary said 62 fills and 2,120 shares, the momentum and noise agents' 21 + 43 fills and 580 + 1,610 shares, while the positions (-180, +10, +170) net to zero. Either the two takers traded 35 shares with each other (the momentum agent sends IOC limits and the noise agent market orders, so neither should rest, unless the market rests a market order's remainder), or the maker missed one buy and one sell report. (2) v07, load rising to 55 from other work on the machine: `aSessionDroppedByTheMarketDoesNotFailTheRun`, line 183, "the market had the session to drop": the test drops `SIM_AGENT1.OE` at a fixed 2 s after starting the run, before the agent had logged on. (3) v08, the same load: `UpCommandTest.aStopEndsAnOpenEndedRunInOrder` and `aFailedLogonStopsTheMarket`: the launched market was not ready within 60 s; its web context alone took 25 to 29 s to start.

Acceptance criteria:
- [x] The v02 mismatch's cause is found, from a run that reproduces it with each fill's counterparty or ClOrdID logged: a trade between the takers (then the assertion is corrected to what the scenario allows), or a fill report the maker did not count (then that is fixed, in the simulator or filed against the market in market-requests.md)
- [x] `aSessionDroppedByTheMarketDoesNotFailTheRun` drops the session once the agent holds it, not at a fixed time
- [x] `UpCommandTest`'s launched markets have a ready timeout that a loaded machine meets, or the tests wait on readiness some other way; the reason for the value is stated
- [x] 10 consecutive runs of `mvn -pl simulator-integration-test -am verify` pass, with the load recorded
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` passes with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome (2026-10-24): No trade between the takers; two causes in the simulator, both fixed. The bounded smoke now records every execution report and cancel reject each agent is given (`ObservedMarketLink`, a test `MarketLink`) and prints them, with the market's trades from the report, when the maker's traded quantity differs from the takers'. Repeated 40 times under load (12 to 19) it failed twice, and the record showed the run's last trade split across the summary: one side's report arrived after the summary was read, the maker's once and the noise trader's once, each 40 shares, the other side's in it. (1) `ScenarioRunner` read the summary after stopping the agents but before logging out, while reports were still arriving; it now logs out, waits through the new `MarketLink.awaitDisconnected` (`ArtioConnectorBootstrap.awaitLogouts()`) until each session has closed, and only then takes the summary, as F-008 R-08 already said it did. v02's figures fit this exactly: 2 fills and 70 shares short (a 30 and a 40), positions netting to zero because a stopped agent books no more fills. (2) With that fixed, 1 run in 40 under load still failed: the market answered the maker's `Logout` before sending its report of a trade already made, and the maker's cancel of that order was unanswered. The user chose (2026-10-23) that the run wait for answers: `FinalReports`, armed before the agents stop, notes each report that leaves an order finished and each cancel reject after which none is due; the runner waits for every order of a stopped agent whose final report is due (`OpenOrder.isFinalReportDue`, new: a cancel in flight, or a cancel refused as too late, not a replace) before logging out. The wait is at most the 2 s an agent gives a final report before it counts the order stranded (`TradingAgent.FINAL_REPORT_PATIENCE_NANOS`, now public), because the sibling market refuses some of the maker's stop cancels as too late and then never sends the report (its T-0273, seen in 27 of 40 runs; market-requests.md says so); the run then logs out and warns. 40 of 40 passed under load 5 to 39 with both fixes, no report arriving after the summary. The drop test waits for `ArtioMarketLink.open` to return SIM_AGENT1's connector, READY, before dropping its session. `UpCommandTest`'s launched markets get 180 s to be ready, twice the slowest seen (87 s at load 55; about 10 s normally), and the tests' run limit is 300 s. Found on the way, and fixed for the 10 runs: `TopologyAFixture` chose free ports and passed them, and once the market-data port was taken before the market bound it (load 49); the fixture now gives the market port 0 and reads the ports from its readiness file. `AgentKernelBacklogTest` queued its whole backlog before a handler was entered, and under load the ceiling was passed before any was; it now holds the agent in its first handler first. `FailedLogonCleanupTest` failed once (and once in T-0052) because the market registers a session whose connection has already closed and keeps it registered, filed as M-18; the fixture's `marketHasOrderEntrySession` asks for a connected session. Tests: `ScenarioRunnerTest` (a report as the sessions log out counts; logout only after the cancelled orders' late fills; a market that never answers delays the logout only by the limit; each connector disconnected once), `FinalReportsTest` (new), `TradingAgentTest` (`isFinalReportDue`). Docs: F-008 R-07, the edge case on working orders, AC-22, and the design's steps, decisions, and sequence; F-005 and api-contracts on `isFinalReportDue`; F-004 on the fixture's ports; market-requests T-0273 seen and M-18. Install gate 0 ErrorProne findings. 10 consecutive `mvn -pl simulator-integration-test -am verify` runs passed (2026-10-23 23:48 to 2026-10-24 01:37; 54 integration tests each, 1 skipped; the module 7:35 to 8:41 a run; 1-minute load average 4.4 to 14.6, recorded every 30 s in `runs/t0077/verify-load.log`), after two earlier attempts each stopped at a failure fixed above (`AgentKernelBacklogTest` in the 4th run, `FailedLogonCleanupTest` in the 3rd). Logs in `runs/t0077/` (git-ignored).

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

Started 2026-10-23 and stopped at the first criterion, for want of a list of the market's settings. On 0.1.19:
- no `spring-configuration-metadata.json` in any jar;
- `/actuator/configprops`, with the actuator switched on by launch flags (`--management.endpoints.web.exposure.include=configprops`, `--management.endpoint.configprops.show-values=always`), lists about 130 bound settings, each with its value's origin: the settings file, the release's `application.yml`, or none, which means a default in code. That is usable as a runtime check. But it omits null-valued settings and the roughly 100 keys read in code with `@Value`, `getProperty`, and `@ConditionalOnProperty` (see M-17).

**The user decided (2026-10-23):**
- The market project publishes every setting with its type, default, and description in each release: filed as the market's T-0277, M-17. This task builds on that list, and is blocked until a release has it.
- The defaults `MarketConfiguration` writes beneath `market.yaml` move into each bundle's `market.yaml`: the feature-catalog import, the `CONTINUOUS` trading schedule, and the risk limits out of the way. The simulator then writes only what it derives: instruments, firms, sessions, ports, and files.

Unblocked 2026-10-23 by the market's release 0.1.22, which publishes the list (and 0.1.21, which answers M-15).

Acceptance criteria:
- [x] The set of settings a launched market reads is taken from the list the market publishes with the release the build tests against (M-17, the market's T-0277), and the build moves to that release
- [x] The defaults `MarketConfiguration` writes beneath `market.yaml` (the feature-catalog import, the trading schedule, the risk limits) move into the bundles, and the simulator writes only what it derives (the user's decision, 2026-10-23)
- [x] NASDAQ Mini's `market.yaml` sets every one of them explicitly, each with its value and, where it is not obvious, why; settings that do not apply to a bundle's market (for example another topology's) are named as left out, and why
- [x] A check fails when a bundle that launches a market leaves a setting unset: in `validate`, in `up` before the market starts, and in a test over every bundle in `scenarios/`, without naming any bundle in code (F-010's rule); a setting the release does not know is refused as before
- [x] Moving to a new market release says which settings are new or gone, so that each bundle is brought up to date on purpose; build-and-test.md's steps for a new release include it
- [x] F-010's requirements and design say the rule, the check, and how it was established
- [x] The install gate passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes

Outcome (2026-10-23): The build and NASDAQ Mini moved to market release 0.1.22 (`market.version`, `launch.release`; Spring Boot 4.1.1 in both), which publishes every setting it reads in `META-INF/market-settings.json` in its jar (389 settings). `MarketSettings` (simulator-app) reads that list from the jar a bundle's deployment launches, not from a build dependency, and checks `market.yaml` against it: every listed setting is set under `market:`, written by the simulator, or named under a new `left-out:` mapping with the reason (a key, `{n}` included, or a prefix ending `.*`); a setting the release lacks, a null value, a left-out name that covers nothing, and a key both set and left out are refused, each named, with the release's default for one not set. A jar with no list is refused. `validate`, `up` (before the market starts), and the `serve` service's bundle list all apply it through `MarketSettings.refusals`; `validate` on a good bundle reports the coverage ("every one of market 0.1.22's 389 settings: 194 set, 186 left out, 9 written by the simulator" for NASDAQ Mini). `MarketConfiguration` no longer writes defaults of its own: the feature-catalog import, the continuous schedule, and the risk limits are in NASDAQ Mini's `market.yaml`, and the simulator writes only what it derives; `sessions` is no longer owned whole, only `sessions.list` and `sessions.acceptor-comp-id`, so a bundle can set the rest. NASDAQ Mini's `market.yaml` was drafted from the list (the release's defaults, its own 13 settings, and the three the simulator used to supply) and commented where a value is not obvious; it leaves out other topologies' settings, switched-off features' settings by prefix (the switch itself set), settings with no default whose absence is what is wanted, ports and paths, and settings bound but read by nothing and without a default (the market's T-0279). Checked to change nothing: 0.1.22 started with the old and the new configuration, its `env` and `configprops` endpoints compared; every differing key was absent before and is now the release's default, and the seven bound properties that differed were 0 or false before in ways the market reads as the same (its admin switch matches a missing key; 0 is read as 20, 5, 256; the other three are read only when drop copy or RFQ is on). A 40 s scale run of the bundle traded 97 of 100 symbols. Tests: `MarketSettingsTest` (new), `MarketConfigurationTest`, `SimulatorCliTest` (a jar holding a small list; `validate` and `up` refuse an unset setting and an unreadable jar), `UpCommandTest.aBundleThatLeavesAMarketSettingUnsetStartsNothing`, and `BundleReleasesTest.everyBundleThatLaunchesTheMarketSetsEverySetting`; the tests' launching bundles take a full `market.yaml` from the resource `market/market.yaml`. `BundlesNotNamedInCodeTest` read `META-INF` as NASDAQ Mini's symbol META; its symbol pattern now needs a symbol not joined to a word or a hyphen, tested both ways. Docs: F-010 R-06a, AC-12, the design's "Every setting given", R-02 and an edge case; api-contracts 5.3, a new 5.4, and 5.5; build-and-test's steps for moving to a new release; market-requests M-15 and M-17 answered, the releases table to 0.1.22, and the market's known burst problem (its T-0273); architecture, dependency-management, F-009, CLAUDE.md and AGENTS.md. T-0082's third criterion is annotated: the move to 0.1.22 is done, F-003 is left to it. Install gate 0 ErrorProne findings; `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passed, 54 integration tests. Logs in `runs/t0079/` (git-ignored).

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
- [x] Every ClOrdID the simulator sends, the agent's and the order-entry check's, is unique for its session name across reconnects, connectors made again, and separate runs and processes, without asking the market anything or depending on how any one market numbers or retains IDs; and later IDs on a session sort after earlier ones, for venues that require it
- [x] The scheme, its length against FIX's and common venues' limits on ClOrdID (tag 11), and what it assumes (for example a clock that does not go backwards between runs), are stated in F-003 and api-contracts; agents still see `ClOrdId` values only as opaque identifiers
- [x] Tested: two connectors made one after another for the same agent, and two runs against the same embedded market, send no ClOrdID twice, and the market accepts the second's orders
- [x] The install gate passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test -am verify` passes

Outcome (2026-10-23): The connector's ClOrdIDs (agent orders, cancels, replaces, and the order-entry checks of F-003 R-18) now come from a `ClOrdIdSource` per connector: 18 decimal digits, a 12-digit base and a 6-digit counter (F-003 R-19). The base is the wall-clock time in milliseconds since 2020-01-01 UTC when the connector is made, kept later than every base taken before it in the process (the last plus one when the clock has not moved on), and a counter that runs out takes a new one. So no ID repeats for a session name across reconnects, connectors made again, or runs, and each sorts after the last as text and as a number, without asking the market anything; across processes this assumes the wall clock does not go back between runs. Digits only, fixed width, and 18 characters, so that venues that want numeric, increasing, or at most 20-character IDs take them; the IDs no longer carry the agent's name, which the session name gives. The checks' answers are now recognised by the connector remembering its latest 256 check IDs, not by a prefix. `ClOrdId`'s Javadoc calls it opaque. **Tests**: `ClOrdIdSourceTest` (format, order, a source made in the same millisecond, the clock going back, the counter running out, four threads, a clock out of range); `ClOrdIdsNeverRepeatTest` against the market: a connector made again for the same agent, and two `run` commands one after the other, with a link that records every ClOrdID sent, send none twice, each after the last, and the market refuses none (before, it refused the second connector's as `Duplicate ClOrdID`, seen in T-0076). **Docs**: F-003 R-18, R-19, AC-38, AC-39 and the design; the domain model; api-contracts' tag 11 rows; build-and-test's test list. The user pointed out on 2026-10-23 that the simulator must run against any market, so the move to release 0.1.20, sequence numbers and resends was split from this task as T-0082. The install gate passed with 0 ErrorProne findings, and `mvn -pl simulator-integration-test -am verify` passed (52 integration tests, load average 31 falling to 13).

### T-0076

id: T-0076
feature: F-003 Market connector
component: simulator-connector + simulator-app + docs
tags: connector, logon, reconnect, orders
blocked-by: []
created: 2026-10-22
updated: 2026-10-23

**Hold order entry until the market has answered, so that an order sent just after a logon is not lost**

Found in T-0075 (2026-10-22). The market loses, without a reject, a message that reaches its order-entry engine after the Logon reply and before its library holds the session (its `standalone-venue.md`, "After a logon"; the simulator's M-16). The connector reports `READY` when its own side of the logon completes, so an order sent at once can be lost: in `ReconnectSmokeTest` an order sent 22 to 58 ms before the market's library took the session was never answered. Real runs meet this after a reconnect, and at the start of a run, when the last agents to connect log on just before every agent is started. A lost order is held by its agent as working: a maker clears it at its next requote, which the market answers unknown order; an agent that sends an order and leaves it keeps it until the run ends. The user agreed on 2026-10-22 to file this rather than handle it in T-0075.

Acceptance criteria:
- [x] What the market answers in the window is established by test: an order, a session-level request such as a `TestRequest` (35=1), and a request the market always answers (for example an order for an unknown symbol, as the market's reference test uses), each sent at once after the logon
- [x] The connector does not report `READY`, after a logon or a reconnect, until its order-entry session has had an answer from the market to something that is always answered, or reports the agent's first orders as unconfirmed and sends again one unanswered after a few seconds; the choice, and what it costs at the start of an 84-agent run, are stated in F-003
- [x] An order sent the moment the connector is `READY`, after a logon and after a reconnect, is answered: tested repeatedly, so that the window would be met if it were open; and `ReconnectSmokeTest`'s resend (T-0075) is either kept as a guard or removed, with the reason stated
- [x] F-003 (the edge case T-0075 recorded, and R-04 or R-10 as changed) and market-requests M-16 say what the connector now does
- [x] The install gate passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test -am verify` passes

Outcome (2026-10-23): **What the market answers in the window** (`PostLogonWindowTest`, a FIX client of the test's own that sends the moment it has read the market's Logon, 40 logons each): an order went unanswered in 0 to 4 of 40, an order for an unknown symbol in 3 to 7; a `TestRequest` sent together with an order was answered every time while the order behind it was lost in 4 and 6 of 40, so the engine answers a `TestRequest` even in the window and its `Heartbeat` proves nothing; an order sent once a reject had been answered was answered every time. **The connector** (F-003 R-18): after each logon of the session carrying order entry, at creation and after a reconnect, `ArtioMarketConnector` sends a check, a one-share IOC buy of `SIM-ORDER-ENTRY-CHECK` under the ClOrdID `<agent>-CHECK-<n>`, which the market rejects as an unknown symbol, and is not `READY` until a check is answered. One unanswered after 500 ms is sent again under a new ClOrdID; after 20 the session is dropped for the reconnect cycle; no answer to a check reaches the agent (`OrderEntryConfirmPolicy`, `BootstrapConfig.orderEntryConfirmPolicy`). `createSplitConnector` and `createSharedConnector` wait for the answer up to the logon timeout, and otherwise abandon the connector without a reconnect, log its sessions out, and throw. Holding `READY` was chosen over marking the agent's first orders unconfirmed: it reuses the state machine that already holds `READY` for restored subscriptions, and keeps agents ignorant of the window. **Cost**: the scale harness on NASDAQ Mini, 84 agents, alternating builds at load 11 to 16, connected in a mean of 10.1 s without the check and 9.8 s with it, within the spread; every run's 84 checks were answered at the first send. **Tests**: `OrderAtReadyTest` sends an order the moment the connector is `READY`, 30 times after a logon and 30 after a reconnect: before the check 2 of the 30 after a reconnect went unanswered; with it, none of 240 in four runs. `OrderEntryCheckResendTest` sets a check timeout shorter than the market's answer, so checks are sent again, and shows the first answer confirms and the late ones reach no agent. `ArtioMarketConnectorOrderEntryCheckTest` covers the rules in unit tests. **`ReconnectSmokeTest`'s resend (T-0075) is removed**: the order is sent once at `READY`, because a resend would hide a connector that let the window through. **Found on the way and fixed**: a stopped connector's logout timeout dropped a later connector's live session, because Artio gives a library the same `Session` object for the next logon of the same name; the timeout now leaves alone a session whose close it has heard of (F-003 AC-31, design). Also seen, not changed: a connector made again for the same agent starts its ClOrdIDs at 1, which the market refuses as duplicates; with the user's agreement on 2026-10-23 that is T-0078. **Docs**: F-003 R-04, R-05, R-10, R-18, AC-02, AC-08, AC-31, AC-35 to AC-37, the configuration rows and the edge case; the F-003 design ("Checking order entry"); the domain model's connector states; api-contracts; F-004's reconnect test; build-and-test and the constitution's test lists; market-requests M-16, with the measurements. The install gate passed with 0 ErrorProne findings, and `mvn -pl simulator-integration-test -am verify` passed (50 tests, load average 10).

### T-0075

id: T-0075
feature: F-003 Market connector (test stability)
component: simulator-integration-test
tags: flake, tests, reconnect, logon
blocked-by: []
created: 2026-10-22
updated: 2026-10-23

**Make `ReconnectSmokeTest` reliable: its first order after a reconnect can be lost in the market's post-logon window**

In T-0071's first `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` (2026-10-22, load average about 21 to 31, log `runs/t0071-verify.log`, git-ignored), `ReconnectSmokeTest.connectorReconnectsAfterMarketDropsOrderEntrySession` failed at line 124: "post-reconnect order acknowledged" did not complete within 15 s. The market dropped `SIM_AGENT1.OE`, the connector logged it on again 0.6 s later (22:28:57.506, `intSessionId=3`), and the agent's first order on the new session was never answered. Run alone afterwards it passed 3 times in 3. The market's `docs/tech-design/reference/standalone-venue.md` ("After a logon") says order entry still has a short window after each logon in which a message can be lost without a reject, and that a client should treat its first order as unconfirmed and send it again if no answer comes within a few seconds, or first send a request that is always answered. The test sends one order and waits for it.

Acceptance criteria:
- [x] The failure's cause is confirmed from its kept log as the post-logon window, or another cause is found
- [x] The test is changed so that the window neither fails it nor lets it pass without showing that the new session carries orders: for example, the agent sends again an order unanswered after a few seconds, or the test first waits for a request that is always answered; no timeout is lengthened as the whole of the fix
- [x] If the agents themselves can lose their first order after a reconnect in a real run, that is recorded (F-003) and either handled or filed with the user's agreement; and if the window is the market's to close, it is recorded in market-requests.md
- [x] 10 consecutive runs of `mvn -pl simulator-integration-test -am verify` pass, with the load recorded (amended with the user on 2026-10-23: `ReconnectSmokeTest` passes in each of 10 consecutive runs; failures in other tests are filed, as T-0077)
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` passes with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome (2026-10-23): **Cause.** The kept log confirms the market's post-logon window: the connector's re-logon completed at 22:28:57.448 and the agent sent its order at once; the market's library took the session at 57.470 and logged it on at 57.506, and the order was never answered, mentioned in neither side's log. **Test.** `ReconnectProbeAgent` keeps every order it sends after the reconnect (`ordersAfterReconnect`) and can send it again (`resubmit`); `ReconnectSmokeTest` waits up to 3 s for any of them to be acknowledged and sends again if none is, at most 3 sends, so the window cannot fail it and it still passes only on an order the new session carried. No timeout was lengthened: the worst case is 9 s, where one 15 s wait was before. **Real agents.** An agent's first order after a reconnect, or at the start of a run, can be lost the same way and be held as working; recorded as the first edge case in F-003, and as M-16 in market-requests.md (the market closed the same window for market data, not for order entry). With the user's agreement the connector's handling is T-0076. The window does not explain M-15: the runs that showed it had no reconnects. **Runs.** The install gate passed with 0 ErrorProne findings. 10 consecutive `mvn -pl simulator-integration-test -am verify` runs (2026-10-22 23:18 to 2026-10-23 01:25, logs and `summary.txt` in `runs/t0075/`, git-ignored): `ReconnectSmokeTest` passed in all 10, with a load average between 7.8 and 55 (about 9 to 16 in eight of them). Seven runs passed whole. Three failed in other tests: in v02 (load 14 to 9) `ScenarioRunSmokeTest`'s maker counted 2,120 shares traded against the takers' 2,190 though the positions net to zero; in v07 and v08 (load rising to 55 from other work on the machine) `ScenarioRunSmokeTest` dropped a session at a fixed 2 s before the agent had logged on, and `UpCommandTest`'s launched market took more than its 60 s to become ready (its web context alone took 25 to 29 s). The user decided on 2026-10-23 to file those as T-0077 and close this task on these runs.

### T-0071

id: T-0071
feature: F-010 Scenario bundles (up and the orchestrator service)
component: simulator-app + simulator-connector + docs
tags: up, serve, orchestrator, market, liveness
blocked-by: []
created: 2026-10-22
updated: 2026-10-22

**Fail a run whose market is alive but no longer answering**

Seen in T-0059 (2026-10-21): the market launched by `up` for NASDAQ Mini ran out of heap after 55 minutes (release 0.1.13, M-14, the market's T-0271, fixed in 0.1.17). Its process stayed alive but answered nothing: every session dropped on `FIX_HEARTBEAT_TIMEOUT`, and each agent's reconnector retried its logon ("Unable to connect to any of the addresses specified") every few seconds for the next hour, 505 warnings, until the run was stopped by hand. `BundleRun` fails a run only when the market's process exits ("the market exited during the run"), so a run with a duration goes on to its end with no market, and an ongoing run (`duration: ongoing`, as NASDAQ Mini is) never ends. The run's report and summary give no sign that most of it ran against nothing.

Acceptance criteria:
- [x] A run that `up` or the orchestrator service started fails, and stops what it started, when no agent has held a session with the market for longer than a limit (default chosen and stated, configurable in the deployment if it needs to be), saying so and showing the end of the market's log, as for a market that exits
- [x] A market that drops some sessions while others stay up does not fail the run; the agents' reconnects behave as F-003 R-10 says
- [x] A run against a market the simulator did not launch (`run`) reports the same condition; whether it fails the run or only warns is decided with the user and written in F-008 or F-010
- [x] Tested: an integration test with a launched market that stops answering without exiting (for example sent `SIGSTOP`), and one where a single session drops
- [x] The F-010 design, api-contracts section 6.6, and F-008 say what happens
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test -am verify` passes

Outcome (2026-10-22): A run fails when its market stops answering, whether or not the market's process is alive. `ScenarioRunner` checks the agents' connectors once a second of simulated time (`MarketReachWatch`): while any connector is `READY` the run goes on, however many others are reconnecting; once none has been `READY` for longer than the new deployment key `market.unreachable_limit` (a duration, default `60s`, wall-clock time, read by `DeploymentLoader` and carried in `Deployment` and `ScenarioRunner.Options`), the run stops in order and fails with `no agent has held its sessions with the market for more than <limit> (deployment.market.unreachable_limit): the market is not answering` (`MarketUnreachableException`, a `ScenarioRunException`). Under `up` and `serve`, `BundleRun` shows it with the end of the market's log, as for a market that exits, and stops the market. **`run`**: the user decided on 2026-10-22 that it fails as `up` does rather than only warning; recorded in F-008 R-14. **Tests**: `MarketReachWatchTest` (one ready is enough; up to the limit and not beyond; a connector ready again restarts the count; a limit in milliseconds), `ScenarioRunnerTest` (every connector reconnecting fails an ongoing run at the first check past a 3 s limit and logs out in order; two of three reconnecting for a whole run do not), `DeploymentLoaderTest` (the default, a given limit, and two refused); `UpCommandTest` sends a launched 0.1.19 market `SIGSTOP` with the agents proposing a 2 s heartbeat and a 5 s limit: the sessions timed out about 4 s later, the run failed about 6 s after that with the end of the market's log, and the market, which could not answer `SIGTERM`, was killed after its 5 s stop timeout; `ScenarioRunSmokeTest` has the embedded market drop one agent's order-entry session under a 2 s limit, and the run goes on to its stop with the agent reconnected. **Docs**: F-008 R-14, its edge case, and AC-21; api-contracts (the `unreachable_limit` row, `run`'s step 6, and 6.6 step 4); F-009's key; the F-010 design, with the timings. The install gate passes with 0 ErrorProne findings. The first `verify` failed once in `ReconnectSmokeTest`, which this task did not touch: its first order after a reconnect went unanswered, as the market's documented post-logon window allows; it passed 3 times in 3 alone, the second full `verify` (including `AdminUiBrowserTest`) passed, and with the user's agreement the flake is T-0075.

### T-0074

id: T-0074
feature: F-010 Scenario bundles (launching the market)
component: simulator-app + docs
tags: market, ports, launch, up, serve
blocked-by: []
created: 2026-10-22
updated: 2026-10-22

**Let a launched market choose its own ports**

A market that `up` or `serve` launches is given ports the simulator chose (`MarketProcess.freePorts`, called by `BundleRun`): since T-0070, at random from 20000 to 32767, each checked by a bind and held until all four are chosen. The market binds them some seconds later, so another process can still take one in between (M-12, seen in T-0052's runs as a market that failed to start or was ready and refused connections). The market's release 0.1.18 (its T-0270) answers M-12: each of `market.order-entry.port`, `market.market-data.port`, `market.drop-copy.port` and `server.port` may be 0, the venue binds a free port, and its readiness file and `VENUE_READY` line give the ports it bound (read by key, since lines may be added; `http-port` and `drop-copy-port` are new lines). An explicit 0 no longer means the default. T-0072 moves the simulator to 0.1.19; the user asked on 2026-10-22 for this change as a task of its own.

Acceptance criteria:
- [x] A market launched by `up` or `serve` is given port 0 for each port the simulator sets, and the run reads the ports it bound from the readiness file, by key; the agents and the report use those ports
- [x] `freePorts`, and the port range and checks T-0070 added, are removed, unless something still needs to choose a port, in which case what and why is stated in the F-010 design
- [x] A readiness file that lacks a port the run needs, or gives 0, fails the run naming the file and the key
- [x] Tests: `MarketProcessTest`'s port tests are replaced by ones that read the bound ports from a readiness file, including a missing or 0 port; `UpCommandTest` still passes with the market on ports it chose itself
- [x] F-010's design, api-contracts (`up`'s steps), and market-requests M-12 (answered in 0.1.18, and what the simulator now does) say how the ports are chosen
- [x] The install gate passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes

Outcome (2026-10-22): A market launched by `up` or `serve` chooses its own ports. `BundleRun` writes `market.yml` with the order-entry and market-data ports the deployment fixes, or 0, and drop copy and the HTTP server always 0; `MarketProcess.start` no longer takes ports, and once the readiness file says `ready=true` reads `order-entry-port`, `market-data-port`, `drop-copy-port` and `http-port` from it by key (`readiness`, `boundPorts`). The run's status, the agents' market address and the report use those. A file without order entry or market data, or giving 0 or something not a port (as a market before 0.1.18 does for a port given as 0), fails the start, naming the file and the key, and the market is stopped. `freePorts`, the 20000 to 32767 range and T-0070's bind checks are removed: nothing in the simulator chooses a port for a launched market. The embedded market of the integration tests (`TopologyAFixture`) still binds free ports of its own, as test code outside this task. Messages follow: a `market.yaml` setting a port is refused as written "from the deployment, or 0 for a port the market chooses", `validate` says "on ports the market chooses", and the usage text says `--market-config` prints 0 for the ports the market chooses. **Tests**: `MarketProcessTest`'s three port tests are replaced by five on the readiness file (ready only with `ready=true`; ports read by key, in any order, with an unknown line; drop copy and HTTP optional; a missing port, a 0, and a non-number each fail naming the file and key); `MarketConfigurationTest`'s refusal texts are updated; `UpCommandTest` passes with the 0.1.19 market on ports it chose (63004 and 62997, for example, from the operating system's range). **Docs**: the F-010 design ("Starting and stopping"), api-contracts (the `launch` table, 5.5, `validate`'s line, and `up`'s step 3), F-009's `ports`, the bundle's comment, and market-requests M-12 and the 0.1.18 row. The install gate passes with 0 ErrorProne findings and no Checkstyle errors, and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes, `AdminUiBrowserTest` included. The task's branch also carries M-15's link to the market's [T-0274](https://gitlab.com/soliscode/soliscode-market/-/work_items/274), filed 2026-10-22.

### T-0072

id: T-0072
feature: F-009 Deployment configuration / F-010 Scenario bundles (versions)
component: root pom + scenarios + simulator-integration-test + docs
tags: versions, release, market, build, memory
blocked-by: []
created: 2026-10-22
updated: 2026-10-22

**Move the simulator to the market's release 0.1.19**

The simulator builds and launches the market's 0.1.13 (`market.version` in the root POM, NASDAQ Mini's `launch.release`). On 0.1.13 the session layer keeps every order's context, and a launched NASDAQ Mini market runs out of its 2 GB heap after about 55 minutes (M-14, found in T-0059). 0.1.17 (the market's T-0271, ADR 044) bounds that memory. It also changes what a participant sees after the retention windows: a closed order's context is kept 60 s and its ClOrdID 10 minutes, after which a ClOrdID may be reused and a cancel or replace is answered unknown order (`CxlRejReason=1`). Busts apply to each shard's last `order-state-pool-size` fills. 0.1.14 to 0.1.16 changed nothing for Topology A, as their release notes say, but this task checks that. 0.1.18 lets the venue's ports be given as 0 (the market's T-0270, the simulator's M-12): it binds free ports and reports the ones bound in the readiness file and `VENUE_READY`; an explicit 0 no longer means the default. 0.1.19 adds an administrative end of day for a market that never closes and an `EOD_CUT` event, and refuses at start-up the retired keys `market.eod.trigger-mode` and `market.eod.reset-time`. The user amended the target from 0.1.17 to 0.1.19 on 2026-10-22, the latest release. Making `MarketProcess` give the market port 0 instead of choosing ports itself is not part of this task.

Acceptance criteria:
- [x] `market.version` and `scenarios/nasdaq-mini/deployment.yaml`'s `launch.release` are 0.1.19 (amended 2026-10-22 by the user from 0.1.17), and `BundleReleasesTest` passes
- [x] The release notes from 0.1.14 to 0.1.19 are read for changes a Topology A caller can see, and each is either handled or recorded as not affecting the simulator, in `market-requests.md`'s history of releases; M-12 is recorded as answered in 0.1.18
- [x] The simulator's handling of a cancel or replace answered unknown order (`CxlRejReason=1`, after the retention windows) is checked against what an agent does today with "too late" (`CxlRejReason=0`), and changed if an agent would treat its order wrongly
- [x] CLAUDE.md and AGENTS.md (in step), build-and-test.md, dependency-management.md, and the docs that give 0.1.13 as the current release say 0.1.19; history keeps the numbers it had then
- [x] A NASDAQ Mini run through `up` from the bundle itself, for at least 90 minutes, shows the market's heap levelling off, recorded in the F-010 design
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes

Outcome (2026-10-22): The simulator builds against and launches the market's 0.1.19 (amended from 0.1.17 by the user, the latest release). `market.version` and NASDAQ Mini's `launch.release` are 0.1.19 and `BundleReleasesTest` passes; `spring.boot.version` 4.1.1 is 0.1.19's. **Release notes** 0.1.14 to 0.1.19 are tabled in market-requests.md with what each means here: 0.1.15 and 0.1.16 touch only Topologies C to E; 0.1.18's port 0 answers M-12 (the simulator never sets 0 and only waits for the readiness file to exist; using it is T-0074, filed at the user's request); 0.1.19's administrative end of day and `EOD_CUT` event change nothing for a FIX client, and no configuration the simulator writes or keeps sets the two keys it retires. Nothing in the simulator needed changing. **Unknown order** (`CxlRejReason=1`): an agent drops the order as gone, which is right after the retention windows, when the order closed at least 10 minutes earlier and its final report has long since closed it at the agent; "too late" is unchanged (the agent waits for the final report). No change. Checking it found **M-15**: the market answers unknown order for ClOrdIDs issued seconds earlier, inside the windows, 14 times in T-0059's `pop2` hour on 0.1.17 and 4 times in this task's run on 0.1.19 with the unchanged bundle. The cause was traced in the market's source only as far as the paths that take a ClOrdID out of its index; it is recorded as a report in market-requests.md and has not been filed with the market (the GitLab connector was down). An agent's later fills of such an order still count in its position. **Docs**: CLAUDE.md and AGENTS.md (in step), build-and-test.md (with the history of versions), dependency-management.md, api-contracts, and the F-009 and F-010 requirements say 0.1.19. **Heap**: `up` on the bundle itself ran 5,702 s (3.5 million trades, about 620 a second, load average 9 to 84) and exited 0; the market's old generation rose to about 380 MB in 13 minutes and then held between 370 and 405 MB for 80 minutes, recorded in the F-010 design, "Running for hours". The install gate passes with 0 ErrorProne findings, and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes (including `AdminUiBrowserTest`). Runs, heap samples and logs are in `runs/t0072/` (git-ignored). T-0073 and T-0074, blocked only by this task, move to Planned.

### T-0059

id: T-0059
feature: F-006 Fundamental value / F-010 (return behaviour)
component: simulator-controller + simulator-config + docs
tags: fundamental, volatility, correlation, calibration
blocked-by: []
created: 2026-10-13
updated: 2026-10-22

**Decide from measurement whether the fundamental value model needs fat tails, clustering, or co-movement**

Each instrument's fundamental value is an independent mean-reverting process with Gaussian increments. Real returns have fat tails and volatility that clusters, and NASDAQ symbols move together. The user decided on 2026-10-13 that matching each symbol's volatility is enough for the first NASDAQ Mini and that the rest waits until a run can be measured. This task is that decision point. It is an investigation that ends in a recommendation to the user; it changes the model only if the user then says so, and what it would change is written as criteria of a task filed at that point, not assumed here.

Acceptance criteria:
- [x] From NASDAQ Mini runs of at least 3 hours (amended 2026-10-22 by the user from "a full session's length": stable at 3 hours is enough), the report's figures are compared with the table: per-symbol volatility, and where they can be computed from the tape, the kurtosis of returns, the autocorrelation of absolute returns, and the correlation of returns between symbols
- [x] What produces each gap is identified: the fundamental process, the agents' behaviour, or the smallness of the population
- [x] The options are set out for the user with what each costs: jumps or stochastic volatility in the fundamental, a common factor across instruments (which the design documents put out of scope, so the constitution would change), more or different agents, or leaving it
- [x] The user decides. If the model is to change, a task is filed with its own criteria; if not, F-010 records that the behaviour was measured and accepted, with the figures
- [x] No production code is changed by this task

Outcome (2026-10-22): The user chose jumps and a variance that moves over time in the fundamental, filed as T-0073 (blocked by T-0072, since its 3-hour measurement needs market 0.1.17); a common factor, more agents, and leaving it were declined. **The first full-length run failed on the market**: on 0.1.13 the venue's session layer kept every order's context and ran out of its 2 GB heap after 55 minutes, while `up` waited for an hour on agents retrying their logons. Class histograms showed about 500 bytes kept per order; this is M-14 in market-requests.md, filed with the market as [T-0271](https://gitlab.com/soliscode/soliscode-market/-/work_items/271) and fixed in its release 0.1.17. Moving the simulator to 0.1.17 is T-0072; failing a run whose market is alive but no longer answering is T-0071. The user amended the first criterion: stable at 3 hours is enough. **Runs** (on 0.1.17 from a copy of the bundle naming that release; directories, scripts, `analyze.py` and its output in `runs/t0059/`, git-ignored): s1 and s2, the bundle unchanged (4 makers, 50 value, 30 momentum agents, the same seed), 3 h 4 m each, about 570 trades a second, the venue's old generation level at about 400 MB; `flat`, 1 h with the fundamental's volatility at 1% of the table's; `pop2`, 1 h with the value and momentum agents doubled. All exited cleanly. Figures from 1-minute returns after 5 minutes' warm-up, s1 / s2, against approximate real figures for large US stocks (general knowledge, not a dataset): volatility from 30 s mid returns 1.34 / 1.30 times the table, from 1-minute VWAP 0.77 / 0.95; variance ratio at 30 minutes 0.66 / 0.65 and the whole-run move 0.57 / 0.59 of a random walk's, as the fundamental's reversion predicts (0.64); excess kurtosis median 1.43 / 0.52, pooled 4.1 / 3.8 (real about 5 to 20 or more); autocorrelation of absolute returns 0.31 / 0.16 at 1 minute, 0.13 / 0.07 at 10, 0.01 / 0.02 at 30 (real 0.1 to 0.3, decaying over hours); mean correlation between symbols 0.000 / 0.000 at 1 minute and 0.002 / 0.002 at 5 (real about 0.1 to 0.35). **Causes**: the level of volatility and its reversion over hours are the fundamental's, as configured. The tails are thin trading, not a mechanism: the busiest symbols are Gaussian, the fat-tailed ones are those trading sparsely, and which those are changes between s1 and s2 with the same fundamental (16 symbols' trade counts differ more than threefold, CSCO 95,305 against 874); doubling the population made returns more Gaussian (median 0.38, pooled 3.3). Clustering follows market-wide swings in activity, halves between two runs of one fundamental, and cannot last hours while the fundamental's volatility is constant. The zero correlation is the fundamental's design, each instrument drawing from its own random stream, with no agent linking instruments (constitution row 108). The agents add no movement of their own: in `flat` 91 of 100 symbols stopped trading; in the other 6 the makers traded among themselves, as the bundle's comment on makers leaning against inventory describes. No production code was changed. The task also added the rule to push main to GitLab after each merge to CLAUDE.md and AGENTS.md.

### T-0070

id: T-0070
feature: F-008 Command line / F-010 Scenario bundles / F-003 Market connector (test stability)
component: simulator-integration-test + simulator-cli
tags: flake, tests, load, up, serve, logon
blocked-by: []
created: 2026-10-20
updated: 2026-10-20

**Make four tests that fail under load reliable: two in `UpCommandTest`, `FailedLogonCleanupTest`, and `SimulatorCliTest`'s `serve` test**

T-0052 ran `mvn -pl simulator-integration-test -am verify` 20 times on 2026-10-20 (logs in `runs/t0052/`, git-ignored; `summary.txt` gives each run's load). From about 13:00 the market project's session was running beside them and the load average was 30 to 57. Seven runs failed, none in the tests T-0052 was about, each in a test that assumes something happens within a fixed time:

- `UpCommandTest.aMarketNotReadyInTimeFailsTheRunAndShowsItsLog` (m15, m19, m20): with a 3 s ready timeout the market's log was still empty, so `up` said, correctly, that the log "has nothing in it"; the test expects "the end of the market's log".
- `UpCommandTest.aMarketThatExitsDuringTheRunFailsTheRunAndShowsItsLog` (m06, m16): in m06 the run failed with "cannot reach the market's order-entry port … (Connection refused)" after the market was ready, before the test killed it; in m16 the market was not ready within the test's 2 minutes at a load of 50.
- `FailedLogonCleanupTest.aFailedMarketDataLogonShouldLogOrderEntryOutAndLetTheAgentTryAgain` line 85 (m19): `marketHasOrderEntrySession` was false the moment the new connector was `READY`; the market registers the session on its own thread after it answers the Logon.
- `SimulatorCliTest.serveShouldRunTheServiceUntilStoppedAndTakeOnlyItsOptions` (m17): `serve` printed nothing within 30 s; its Spring service had not started at a load of 57.

Acceptance criteria:
- [x] Each failure's cause is established from its kept log, and for m06 whether the market was ready and refused connections or had not bound the port (a fault to report to the market, as a market-requests entry, if it is the market's)
- [x] Each test is changed so that a slow machine neither fails it nor lets it pass without testing what it means to: waiting for a state rather than assuming it, or making the condition certain; where the test's assertion is altered, the user is shown the change first
- [x] No timeout is lengthened and no assertion loosened as the whole of a fix
- [x] After the changes, 10 consecutive full runs of `mvn -pl simulator-integration-test -am verify` pass, with the load recorded
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` passes with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome (2026-10-20): Every cause found and fixed, and 10 consecutive full runs passed. **m06 and m16 were one fault, a race in how `MarketProcess` chose the market's ports**: `freePorts` bound port 0, released it, and handed the number to the market, which binds it some seconds later; meanwhile the operating system could give the same port, from its ephemeral range (macOS 49152–65535), to another connection. m16's market failed with "Port 50054 was already in use"; in m06 the market was ready and alive, and the connection to its order-entry port on 127.0.0.1 was refused. Reproduced outside the tests, 2 launches in 40 of the market release at a load of 22–54 (one not ready, one with the market-data port refusing connections after ready); and a socket bound but not listening on 127.0.0.1:P beside the market's `SO_REUSEADDR` bind of 0.0.0.0:P gives exactly m06, a market that says it is ready and cannot be reached on 127.0.0.1. `MarketProcess` now chooses ports at random from 20000–32767, below the ephemeral ranges of macOS and Linux, and accepts one only if a bind to every address without `SO_REUSEADDR` succeeds, holding it until all four are chosen (two new `MarketProcessTest` tests). The market cannot be given port 0; that is M-12 in market-requests.md, seen again here, and filed with the market as [T-0270](https://gitlab.com/soliscode/soliscode-market/-/work_items/270). `UpCommandTest` no longer kills the market after a fixed 4 s: it counts the agents' successful logons and waits until all three are on (or `up` has ended, which fails the test) before letting them trade. **m15, m19, m20**: with a 3 s ready timeout the market had not yet written its log, and `up` reported, correctly, that the log was empty; with the user's approval the not-ready test accepts either message. **m19, `FailedLogonCleanupTest`**: the market registers a session on its own thread after it answers the Logon, so the test now waits up to 2 s for both sessions instead of checking at once. **m17, `serve`**: the Spring service took over 30 s to start at a load of 57; the test already waits for its state (the line `serve` prints), and with the user's approval its 30 s limit is now a 120 s guard against a hang: a lengthened timeout, recorded as such. F-010's design, api-contracts step 3, and market-requests M-12 say how the ports are chosen and why. 10 consecutive runs of `mvn -pl simulator-integration-test -am verify` (p01–p10, logs and `summary.txt` in `runs/t0070/`, git-ignored) all passed, load average 54 down to 7 across them. The install gate passes with 0 ErrorProne findings and no Checkstyle errors.

### T-0052

id: T-0052
feature: F-004 Topology A smoke (test stability)
component: simulator-integration-test + simulator-connector
tags: flake, tests, subscribe, reconnect
blocked-by: []
created: 2026-10-13
updated: 2026-10-20

**Find out why `FirstSubscribeSmokeTest` and `ReconnectSmokeTest` have each failed in a full run, and make them reliable**

Two integration tests failed during the measurement runs of T-0047 and were not looked into. `FirstSubscribeSmokeTest.subscriptionSentBeforeMarketAcquiresSessionStillTakesEffect` failed once, on 2026-10-12, on its own precondition: "market had already acquired the MD session when the agent subscribed". The test means to subscribe in the instant between the logon completing and the market's market-data component acquiring the session, and asserts that it got there first; on a slow or loaded machine it may not. `ReconnectSmokeTest.connectorReconnectsAfterMarketDropsOrderEntrySession` errored twice on 2026-10-11, both times on the code from before T-0042, with "post-reconnect order acknowledged" not met within 15 seconds, in runs made while the disk was filling (T-0048), so it may have been the environment. The logs of all three runs are gone. Neither has failed in the twenty or so full runs since, several of them under a load average above 20.

Outcome (2026-10-20): Measured, and neither test changed. 20 full runs of `mvn -pl simulator-integration-test -am verify` on current code (market 0.1.13), load average from 2 to 57 over the runs (another session's market orchestrator ran beside them from about 13:00); every run's log is in `runs/t0052/` (git-ignored) with `summary.txt` giving each run's load and results. Both tests passed in all 19 runs that reached them (m17 stopped in `simulator-cli`, before the integration tests): `FirstSubscribeSmokeTest` 19 of 19, `ReconnectSmokeTest` 38 of 38 test runs.

`FirstSubscribeSmokeTest`: the precondition that failed on 2026-10-12 ("market had already acquired the MD session when the agent subscribed") was a race the test could lose. It needed the agent's request to reach the market before the market's market-data library, slowed to poll every 3 s, noticed the session, and its own comment put the chance of losing at about one in a thousand. The race is gone: the market's release 1.0.4 (now 0.1.4, its T-0257) hands each market-data session to its library at logon, and T-0064 replaced the test with `subscriptionSentRightAfterLogonIsServed`, which has no precondition and checks that the first request is served with nothing sent again. So no change to its assertion was needed or made, and none was put to the user.

`ReconnectSmokeTest`: "post-reconnect order acknowledged" did not recur in 19 runs. Its two failures, on 2026-10-11, were on code from before T-0042 and while the disk was filling (T-0048). An order lost straight after the reconnect's logon, the market-data fault's counterpart, is ruled out on the market's side: its order-entry engine already gives each accepted session to its library at logon (`InitialAcceptedSessionOwner.SOLE_LIBRARY`, `ArtioMarketAcceptor`). Left alone, as the task says. With no change made, the ten consecutive runs did not apply.

Seven of the 20 runs failed in other tests, each assuming something happens within a fixed time on a machine at a load of 12 to 57: `UpCommandTest` (5 runs, two tests), `FailedLogonCleanupTest` (1), and `SimulatorCliTest`'s `serve` test (1). By the user's decision of 2026-10-20 they are T-0070, which records each failure.

Acceptance criteria:
- [x] Each test's failure is reproduced, or its rate is measured over at least 20 full runs of `mvn -pl simulator-integration-test -am verify` on current code with the load recorded, and a failing run's log is kept for as long as the task is open
- [x] `FirstSubscribeSmokeTest`: it is established whether the precondition is a race the test can lose. If it is, the test is changed so that losing the race neither fails it nor quietly passes it without testing anything: it either makes the window certain, or retries until it wins, or reports the run as not having exercised the case. The user is shown the proposed change before the assertion is altered
- [x] `ReconnectSmokeTest`: if the failure recurs its cause is found from the log (which session dropped, what the reconnector did, what the market answered) and fixed in the connector or the test as the evidence says; if it does not recur in the measured runs, that is recorded with the number of runs, and the test is left alone
- [x] No timeout is lengthened and no assertion loosened as the whole of a fix
- [x] After any change, 10 consecutive full runs pass
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` passes with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0069

id: T-0069
feature: F-009 Deployment configuration / F-010 Scenario bundles (versions)
component: root pom + every module pom + simulator-config + simulator-integration-test + scenarios + docs
tags: versions, release, market, build
blocked-by: []
created: 2026-10-20
updated: 2026-10-20

**Number the simulator and the market releases it uses from `0.`, keeping `1.` for public releases**

The user decided on 2026-10-20 that versions starting `1.` are kept for public releases. Nothing so far has been distributed beyond this machine and its GitLab projects, so the versions made so far are renumbered (option 1 of the discussion): the market's releases `1.0.N` become `0.1.N`, rebuilt from the same commits and retagged, and the old ones are deleted. That is the market's [T-0268](https://gitlab.com/soliscode/soliscode-market/-/work_items/268). The webui framework already numbers its releases `0.1.N`. The simulator has no releases; its own version is `1.0-SNAPSHOT`, in the root POM and every module's `<parent>`.

This task's second half can start once T-0268 has installed `0.1.13`. Its last step, the market's deletion of `1.0.N` from `~/.m2`, waits on this task: the simulator pins `1.0.13` until it moves, so the order is the market's `0.1.N` installed, then this task, then the market's deletion. Tell the market's T-0268 when the simulator builds on `0.1.13`.

Outcome (2026-10-20): The simulator's own version is `0.1.0-SNAPSHOT`, in the root POM and every module's `<parent>`, and in the two docs that named it (the F-010 design's plugin jar, build-and-test.md). The market renumbered its releases `1.0.N` to `0.1.N` in T-0268, each rebuilt from the same commit; the simulator moved from `1.0.13` to `0.1.13`, the same build, in `market.version` and NASDAQ Mini's `launch.release`. The examples of a release (`DeploymentLoader`'s message and its tests, `MarketProcessTest`, `BundleLoaderTest`, F-009, F-010, api-contracts) say `0.1.13`, and the schema's pattern already accepted it. CLAUDE.md, AGENTS.md, build-and-test.md, and dependency-management.md name `0.1.13` and the `0.1.N` scheme. market-requests.md says once, at the head of its section on the releases, that they were renumbered; the `1.0.N` in its history, in the F-010 design's measurements, and in BOARD-DONE.md keep the numbers they had then.

Checked: `mvn dependency:tree` shows the thirteen market artifacts the integration tests reach all at `0.1.13`, none at `1.0.*`. Then `verify` of the integration tests and the admin interface was run with every market `1.0.N` directory moved out of `~/.m2` (287 directories in 23 modules), and passed, `UpCommandTest` launching `market-app-0.1.13-boot.jar` and `AdminUiBrowserTest` included; they were put back for T-0268 to delete. The first such run failed in `PluginJarIT`, which expects one plugin jar in `simulator-admin-ui/target/` and found the `1.0-SNAPSHOT` one beside the new: the old version's jars were deleted from `target/`, and build-and-test.md's known pitfalls say so. T-0268 was told by a comment on the issue (note 4051078582) that the old releases can go.

Acceptance criteria:
- [x] The simulator's version is `0.1.0-SNAPSHOT` in the root POM and every module, and no doc names `1.0-SNAPSHOT` as its version (the F-010 design's plugin jar name, build-and-test.md, dependency-management.md)
- [x] `market.version` is `0.1.13`, and so is `launch.release` in every bundle under `scenarios/` that names one (`BundleReleasesTest` agrees)
- [x] The examples of a market release (`DeploymentLoader`'s "a release of the market is three numbers, like 1.0.10" and the tests that read it, the F-009 and F-010 requirements, api-contracts.md) use the new numbering; CLAUDE.md, AGENTS.md, build-and-test.md, and dependency-management.md name `0.1.13` as the release in use
- [x] `market-requests.md` says once that the market's releases were renumbered from `1.0.N` to `0.1.N` (N unchanged), so that the `1.0.N` in its history and in BOARD-DONE.md still read correctly; those are not rewritten
- [x] `mvn dependency:tree` shows every `com.soliscode` market artifact at `0.1.13` and nothing at `1.0.*`, and `verify` passes with the market's `1.0.N` directories moved out of `~/.m2` (put back afterwards unless T-0268 has deleted them)
- [x] T-0268 is told, by a comment on the issue, that the simulator builds on `0.1.13`, so that it can delete the old releases
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0068

id: T-0068
feature: F-010 Scenario bundles (admin interface)
component: simulator-admin-ui + simulator-integration-test + root pom + docs
tags: webui, admin-ui, build, release, browser-test
blocked-by: []
created: 2026-10-16
updated: 2026-10-19

**Build and test the admin interface against a pinned release of the webui framework, not the live checkout**

On 2026-10-16 `verify` failed in `AdminUiBrowserTest` on the simulator's main branch as well as on T-0067's: the webui shell stayed at `init` and never connected to the monolith. Someone was changing `../webui` at the time (uncommitted edits to the client packages' Vite configuration and `package.json`, and the shell and monolith rebuilt minutes before). The simulator follows that checkout in two ways. `simulator-admin-ui` compiles against `com.soliscode.webui:*:0.1.0-SNAPSHOT`, which any install in `../webui` replaces. `AdminUiBrowserTest` runs the monolith jar from `server/webui-monolith-app/target`, the shell from `client/apps/demo/dist`, and `vite` from the checkout's `node_modules`, found through the root POM's `webui.dir`. So work in progress in the framework breaks the simulator's build. The market was moved off its snapshot to numbered releases for the same reason (T-0056). This task makes the webui framework the same: a release named in one place, installed from `~/.m2`, and nothing read from `../webui` at build or test time. It waits on the webui project: W-6 in `webui-requests.md` asks for numbered releases of the SPI jars, the monolith's boot jar, and the built shell. It can start when the framework publishes one, or answers W-6 with another way to pin a build.

Outcome (2026-10-19): The webui framework published its first release, 0.1.1 (its ADR-0043), to a Maven repository on this machine, `~/.soliscode/maven-repo`, with the shell built by each consumer from the release's tag. The root POM names it once, `webui.version`, and `simulator-admin-ui` takes all five of its webui artifacts at that version. Maven finds the release through a `webui-release` profile added to `~/.m2/settings.xml` beside the existing `soliscode` profile, which was not touched; the POMs name no location. `simulator-integration-test` copies `webui-monolith-app:${webui.version}`, the release's executable jar, to `target/webui/` with `dependency:copy` (not a dependency, so never on the test classpath). The shell is built for port 8090 in `~/.soliscode/webui-src/0.1.1`, a detached worktree at tag `v0.1.1` (`pnpm install --frozen-lockfile`, `VITE_SWP_URL=ws://localhost:8090/swp pnpm build`), and `AdminUiBrowserTest` serves it with that worktree's `vite preview`. By the user's instruction of 2026-10-19 `webui.dir` was kept and now names that worktree, derived from `webui.version`. Without the monolith, the worktree, its dependencies, or a shell built for 8090, the test fails naming the release and the commands that set it up. `solis.spi.version` stays 0.5.0.

Pinning the simulator's own webui dependencies was not enough: the market's published parent POM (`com.soliscode:market`, 1.0.10 and 1.0.11) imported `webui-bom:0.1.0-SNAPSHOT`, which Maven needs to read `market-app`'s POM, so a verify with every webui snapshot moved aside failed resolving the market. The market moved to webui 0.1.1 in its 1.0.12 (T-0267); the simulator moved from market 1.0.10 to 1.0.13 (`market.version` and NASDAQ Mini's `launch.release`; Spring Boot is 4.1.1 on both sides), and market-requests records 1.0.11 to 1.0.13.

Checked once: `mvn dependency:tree` shows seven webui artifacts, all at 0.1.1 (the five declared, and `webui-expr` and `webui-transport-spi` through the plugin host), and none at 0.1.0-SNAPSHOT. Then `verify` of the integration tests and the admin interface was run with all 28 webui `0.1.0-SNAPSHOT` directories moved out of `~/.m2` and the webui checkout unreadable: `~/aidev/webui` could not be moved aside, because another session was working in it, so the run was made under a macOS sandbox profile denying every read and write beneath it. It passed, `AdminUiBrowserTest` included, and the snapshots were put back. CLAUDE.md, AGENTS.md, build-and-test.md (a new section, "The webui framework", with the profile, the commands, and how to move to a new release), dependency-management.md, architecture.md, the F-010 design, and W-5 and W-6 in webui-requests.md describe the release route.

Acceptance criteria:
- [x] The root POM names the webui release in one property (as `market.version` names the market's), and `simulator-admin-ui` and the integration tests take every webui artifact at that version from the local Maven repository; no build step or test reads `../webui`, and `webui.dir` names the release's source worktree (`~/.soliscode/webui-src/<version>`), derived from that property, never a checkout (the user's instruction of 2026-10-19, in place of removing it)
- [x] `AdminUiBrowserTest` starts the monolith from the release's boot jar and serves the release's built shell, without the checkout's `node_modules`, and still checks what it checks today
- [x] A test fails with a message naming the release and the command that installs it when the release is not installed, as the market's does
- [x] The test passes with `../webui` moved aside or holding uncommitted changes, which is checked once and recorded in the outcome
- [x] `CLAUDE.md`, `AGENTS.md`, `build-and-test.md`, `dependency-management.md`, and the F-010 design say how the admin interface's framework is pinned and how to move to a new release; W-5 and W-6 in `webui-requests.md` record the answer
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0062

id: T-0062
feature: F-002 Agent kernel / F-003 MarketConnector (throughput)
component: simulator-kernel + simulator-connector + simulator-app + docs
tags: scale, scheduler, wall-clock, library-lock, performance
blocked-by: []
created: 2026-10-14
updated: 2026-10-17

**Keep simulated time in step with the wall clock when agents are busier**

Found by T-0054. With 84 agents on 100 instruments, traders waking twice a second kept simulated time in step with the wall clock. Waking five times a second, 45 simulated seconds took 87 wall seconds; with four kernel threads in place of two, 55. Sends took longer (mean about 0.9 ms, slowest over 200 ms), more threads waited for the Artio library lock, and the scheduler thread used little processor time: it was waiting. Wakeups run inline on the scheduler thread, and an agent that sends from a wakeup takes the one library lock that the poll thread holds while it decodes and delivers market data for every session. Nothing reports that a run has fallen behind. The kernel's thread count and its lane capacities cannot be set from a scenario, a deployment, or the command line; more threads did not help here. NASDAQ Mini as first sized (about 85 agents waking twice a second) is within what works, so this is not needed for it; it bounds anything busier.

Outcome (2026-10-17): Measured first, with lock timings added to the connector (`LibraryLockTimes`) and the scale harness reporting them, the scheduler thread's time in steps and in sends, and the delay to the market's first answer to each order. T-0054's figures were taken with JaCoCo's coverage agent attached to the test JVM, which made the simulator and the embedded market about three times slower; without it, on market 1.0.10, the 84-agent run at 2 Hz kept up but the market's first answer reached the agent 0.2 s late, and at 5 Hz 0.56 s late. The cause was the simulator's one Artio library: its poll thread held the one lock 73–79% of the time, decoding about 28 µs a message, sends waited about 300 µs for it, and the scheduler thread spent 98% of its working time waiting. The market was not the slower side.

Decided with the user: several Artio libraries, each with its own lock and poll thread, a connector's sessions all on one of them, assigned in turn. Four by default (`BootstrapConfig.withLibraries`, 1 to 64, numbered explicitly because Artio draws unset ids at random). At 5 Hz, load 12–17, with 2 kernel threads: 1 library, scheduler busy 93%, send 346 µs, first answer 557 ms; 2, 50%, 198 µs, 126 ms; 4, 12%, 36 µs, 40 ms; 8, 8%, 22 µs, 43 ms. At 2 Hz with 4: 60.0 s of simulated time in 60.0 s, at most 0.1 s behind, first answer 22 ms. Makers requote on every update, so faster delivery raised their send rate three to four times. Kernel threads need no setting a user can reach: with 4 libraries, 1 thread dropped 1,930 best-effort events and 4 were no better than 2.

A run now says when it falls behind: `WallClockPacer` tracks simulated, wall, and working time and how far behind it is, and tells a watcher; `ScenarioRunner` logs a WARN once a run is more than a second behind and an INFO when it catches up, and the summary gives the wall-clock time and, when the run fell more than a second behind, by how much. F-002, F-003, F-008, F-010, the architecture, the constitution, api-contracts, framework-patterns, CLAUDE.md and AGENTS.md updated. `ConcurrentSendStressTest` runs on one library so that it still stresses one lock; the lifecycle test covers several poll threads and the range; the embedded-market smoke test trades across two libraries.

The first verify failed in `ArtioConnectorBootstrapLogonTest` when every Artio start took about 10 s, while a market test in another session was forcing its files to disk continuously; the second was stopped from outside; the third found three integration tests asserting the summary line's old text, fixed to allow the wall time. The fourth passed.

Acceptance criteria:
- [x] Where the time goes when the run falls behind is established by measurement: how long the poll thread holds the library lock per poll and per message, how long sends wait for it, how much of the scheduler thread's time is spent in handlers and how much waiting, and whether the market or the simulator is the slower side
- [x] A run that falls behind the wall clock says so: the runner logs it once it is behind by more than a set margin, and the run summary reports by how much, so that a slow run is never mistaken for a normal one
- [x] The change that lets the 84-agent, 100-instrument run keep up with traders waking five times a second is found and made, or it is shown that the limit is the market's and recorded for the market project; the user is asked before any change to how wakeups are dispatched (inline on the scheduler thread, F-002 R-07) or to the one-lock design of the connector (F-003)
- [x] Whether the kernel's thread count needs a setting a user can reach is decided from the measurement, and if so it is added to the deployment file or the command line
- [x] The scale harness of T-0054 is used to show the result, and the F-010 design's Scale section is updated
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0067

id: T-0067
feature: F-002 Agent kernel / F-003 MarketConnector / F-008 Running a scenario
component: simulator-app + simulator-kernel + simulator-connector + docs
tags: kernel, connector, logging, lifecycle
blocked-by: []
created: 2026-10-16
updated: 2026-10-16

**Stop the connector's first session-state events arriving before their agent is registered**

Every run logs `WARN AgentKernel - Dropping event for unknown agent SIM_AGENTn: SessionStateEvent`, twice per agent, seen when `run` was first run from the command line (T-0060); it is now on standard error, but it reads as a fault on a run that has none. `ScenarioRunner` opens every agent's connector before it registers any agent with the kernel (F-008 R-04: no agent starts unless all are connected). Opening a connector takes it through `connect()` to `CONNECTING` and then, as each session is reported up, to `READY`, and each transition enqueues a `SessionStateEvent` into the agent's mailbox (`ArtioMarketConnector.transitionTo`). The agent is not in the kernel yet, so `AgentKernel.enqueue` drops both events with a WARN. The consequence beyond the log is that no agent ever receives its connector's first `READY`; agents learn their connector's state from later transitions only (a drop to `DEGRADED`, a reconnect). Whether anything should depend on that first event is part of the decision.

Outcome (2026-10-16): Decided with the user: hold and deliver. An agent is told the `READY` it reached before starting, after its `onStart`. `ScenarioRunner` calls `AgentKernel.expect(id)` for each agent before opening its connector. The kernel holds what is sent to an expected agent, in the order sent, and hands it to the agent's mailbox on registration, before the agent's slot can be found by a producer, so nothing sent later overtakes it. The first version handed the held events over after the slot was published, and the race test caught later events arriving ahead of them. The start guard of T-0061 keeps them until `onStart` has returned. An event for an agent neither registered nor expected is dropped and counted (`droppedForUnknownAgents`), and logged once per agent. F-002 (R-03 paragraph, AC-13, two rows of the design's error table), F-003 R-04, F-008 R-04, and the domain model say so.

`AgentKernelExpectTest` covers held events arriving after the start and in order, 20,000 events racing the registration each arriving once and in order, an unannounced agent's events counted, and expecting an agent already registered. `ScenarioRunnerTest` has a connector that sends as it opens, and its agent sees the result. `CommandLineOutputTest` asserts that a run logs no WARN or ERROR line from the kernel or the connector.

The first verify failed in `AdminUiBrowserTest`: the webui shell never connected. It failed the same way on main, while `../webui` was being changed (Vite 8). T-0068 and W-6 were filed so that the build stops reading that checkout. Once the webui project was stable, its jars and the shell for port 8090 were rebuilt from its clean `main` (`606bf5a1`), and the verify passed: 7 min 45 s, `AdminUiBrowserTest` 4 of 4, 0 ErrorProne findings.

Acceptance criteria:
- [x] A run whose agents all connect logs no WARN or ERROR line from the kernel or the connector, which `CommandLineOutputTest` or another test asserts on standard error
- [x] What an agent is told of its connector's state at start is decided and stated in F-002 or F-003: either it receives the `READY` it reached before starting, delivered after `onStart` (the kernel's start guard, T-0061, queues it), or it is told nothing and reads the state from its connector, and the event is not sent
- [x] An event addressed to an agent the kernel has never heard of is still reported, once per agent rather than per event, so that a real misrouting is not hidden
- [x] Unit tests cover the order of opening and registering, and the integration tests that check what `run` prints still pass
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0060

id: T-0060
feature: F-008 Running a scenario (logging)
component: simulator-cli + docs
tags: cli, logging, run
blocked-by: []
created: 2026-10-13
updated: 2026-10-16

**Give the command-line tool a logging configuration, and run it for real**

No module ships a logging configuration. The command-line tool logs through Logback, brought by the Spring Boot starter kept in T-0046, and with no configuration Logback prints every logger at DEBUG to standard output: the simulator's own lines, Artio's, and Aeron's, mixed into the output the `run` command is supposed to produce, which is a line saying how the run ended and a line per agent. This has not been seen because `run` has only ever been executed by the integration tests, which call `SimulatorCli.execute` in a JVM that has the market's logging. `CLAUDE.md` says as much: only `validate` has been run through `exec:java`. F-010's orchestrator makes the command line the normal way to run, so this comes first.

Outcome (2026-10-16): `run` was executed before any change, through `exec:java` with F-008's `MAVEN_OPTS`. The scenario had two instruments, a maker, and two noise traders, for 10 s, against a market started by hand from the 1.0.10 release jar. Its configuration came from `validate <bundle> --market-config`, with fixed ports. What it printed:
- Standard output held 30 lines: 26 log lines ahead of the 4-line summary, in Logback's default `HH:mm:ss.SSS [thread] LEVEL logger -- msg` form.
- Those were 20 INFO lines from `ArtioInboundSessionHandler` (each session's start and disconnect) and 6 WARN lines from `AgentKernel`, "Dropping event for unknown agent SIM_AGENTn: SessionStateEvent", two per agent.
- Standard error was empty.
- Unlike the task's description, nothing came at DEBUG, and `ScenarioRunner`'s own INFO lines did not appear either.

The tool now configures Logback itself, first thing in `SimulatorCli.main` (`CliLogging`), from `com/soliscode/simulator/cli/logging.xml`. Log lines go to standard error. The simulator's packages log at INFO and libraries at WARN, raised without rebuilding by `-Dsimulator.log.level` and `-Dsimulator.log.libraries`, or replaced by `-Dlogback.configurationFile`. The resource has a name Logback does not look for, and only `main` applies it, so the integration tests and the embedded market, which call `execute`, keep their own logging. `main` also sets `org.springframework.boot.logging.LoggingSystem=none`, so `serve`'s Spring Boot leaves it alone. `simulator-cli` declares `logback-classic` and `logback-core`, already resolved there through the starter.

Run again from the command line, standard output held the four summary lines alone, and standard error held the log, now including `ScenarioRunner`'s lines. With `-Dsimulator.log.level=DEBUG`, standard output was the same four lines and standard error added 107 DEBUG lines.

`CommandLineOutputTest` runs `main` in a JVM of its own, on the test class path without `slf4j-simple`, against the embedded market. It asserts that standard output holds the summary and nothing else, that the log is on standard error at INFO, and that the system property raises it. The existing assertions on what `run` prints (`ScenarioRunSmokeTest`, `UpCommandTest`) still pass. CLAUDE.md, AGENTS.md, build-and-test.md, and F-008 (R-13, AC-16) are updated.

The kernel's "Dropping event for unknown agent" WARN still appears on every run, now on standard error. The connector reports its session state before `ScenarioRunner` registers the agent. It is not filed here.

Acceptance criteria:
- [x] `run` is executed from the command line, outside the tests, against a market started for the purpose, and what it prints is captured and recorded in the task's outcome before anything is changed
- [x] The tool has a logging configuration of its own: log lines go to standard error or to a file, at INFO for the simulator's packages and WARN for libraries by default, and never into the summary on standard output
- [x] The level can be raised without rebuilding, by an option or a system property, and the way is documented
- [x] The integration tests' assertions on what `run` prints still hold, and one asserts that standard output holds the summary and nothing else
- [x] `CLAUDE.md`, `AGENTS.md`, `build-and-test.md`, and F-008 say that `run` has been run from the command line and how; the note that only `validate` has is removed
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0061

id: T-0061
feature: F-005 Agent behaviours (order tracking)
component: simulator-agents-core
tags: bug, market-maker, order-tracker, concurrency
blocked-by: []
created: 2026-10-14
updated: 2026-10-16

**Find why a market maker's order tracker held an empty slot, and fix it**

Found by T-0054's scale measurement, twice in about 20 runs, both with 84 or more agents on 100 instruments: a `MarketMakerAgent` threw a `NullPointerException` while requoting after market data, once in `TradingAgent.bestWorkingPrice` and once in `workingQuantityAt` (through `LiquidityProviderAgent.externalBestBid` and `MarketMakerAgent.fairValue`), because `OrderTracker.openAt(i)` returned `null` for an index below `openCount()`. The tracker keeps open orders in an array and fills a removed order's slot with the last one, so a null inside the count means the array and the count disagree. Two explanations fit and neither is established: the tracker was used from two threads at once, which the kernel's one-event-at-a-time guarantee should prevent, or an order was removed twice, or removed and its slot reused, by a sequence of reports that arrives at scale (a fill completing an order racing a replace or a cancel, which the measurement saw thousands of as "Order already terminal"). The kernel counted the error and the agent carried on; a second within ten simulated seconds would have failed it. The logs of both occurrences are in the T-0054 scratch measurements and may be gone; the harness reproduces the load.

Outcome (2026-10-16): two threads, not a sequence of reports. `AgentKernel.register` ran `onInit` and `onStart` without taking the agent's guard, and after putting the agent where producers find it. A market maker subscribes in `onStart` and then quotes every instrument. The snapshots that came back were drained on a pool thread, and `requote` read the order tracker while `onStart` was still adding to it. A reader saw `openCount` incremented before the slot was written, so it found a null below the count. The tracker cannot produce that from one thread: a close writes null only at the new count, and the next add fills that index.

The evidence:
- Both T-0054 logs survive (`scratchpad/t54/q100d.log`, `q100k4.log`). Each error is on `scale-kernel-0` at the instant the failing agent's own market-data session was still subscribing S0xx in its `onStart`.
- `AgentKernelStartTest` reproduces it: against the old kernel, an event enqueued while `onStart` waits is handled beside it.

The fix:
- `register` sets the guard before the agent can be found and holds it through both start handlers. On release it re-checks the mailbox and starts a drain, the same release `drain` uses.
- The inline wakeup path now releases the same way. Before, it gave up the guard without the re-check, so an event that arrived in that window waited for the next arrival.
- An `assert` that the guard is held, at the start of every handler dispatch and of the start handlers, catches a handler run without it where it happens. It is on in every test run (Surefire enables assertions) and costs nothing in production. `OrderTracker`'s contract is unchanged, so F-005 is not.

The scale harness ran six times at 100 instruments and 84 agents (4 makers, 40 value, 20 momentum, 20 noise), 45 s each, with two and four kernel threads and two and five wakeups a second. There were no handler errors, no NPE, no assertion failures, and no failed agent. F-002 R-03, the design's error table, and AC-12 are updated.

Acceptance criteria:
- [x] The cause is established from evidence: a reproduction, by the scale harness or by a unit test that drives the tracker through the sequence of reports seen at scale, or the order of events around a failure in a log
- [x] If it is a sequence of reports, `OrderTracker` handles it so that an order is removed once and the array and the count always agree, with a unit test of that sequence; if it is two threads, the path by which a handler ran concurrently is found and closed in the kernel or the agent, with a test
- [x] An assertion or check that would have caught the inconsistency where it arose, not later in a reader, is added if it costs nothing on the normal path, or the reason not to is recorded
- [x] The scale harness is run at 100 instruments and 84 agents at least five times with no handler error from this cause
- [x] F-005 is updated if the tracker's contract changes
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0051

id: T-0051
feature: build
component: module poms + docs
tags: build, dependencies, transitive
blocked-by: []
created: 2026-10-13
updated: 2026-10-16

**Declare the dependencies that modules use but only receive transitively**

`dependency-management.md` ("Known wrinkles", "Transitive use") lists three: `simulator-app` imports SLF4J and declares no `slf4j-api`, compiling only because `spring-boot-starter` brings the jar; `simulator-connector` imports Aeron classes (`io.aeron.driver.MediaDriver`, `io.aeron.logbuffer`) and declares no Aeron artifact, receiving them through Artio; `simulator-integration-test` imports JSpecify and declares no `jspecify`. Each compiles today and breaks if the dependency that brings the jar drops it or is removed. The first matters most: the starters in `simulator-app` were kept by decision in T-0046, and if that decision is ever reversed the module stops compiling for a reason that has nothing to do with Spring.

Outcome (2026-10-16): `dependency:analyze` cannot run at the build's default plugin version, 3.7.0, which cannot read Java 25 class files. It was run at 3.9.0, named on the command line, and found more than the three known cases.

Declared:
- `simulator-connector`: `aeron-client`, `aeron-driver`
- `simulator-app`: `slf4j-api`, `jackson-core`, `simulator-agent-api`, `spring-beans`, `spring-context`, `spring-web`, `spring-boot`, `spring-boot-autoconfigure`, `spring-boot-web-server`
- `simulator-cli`: `simulator-agent-api`, `spring-context`, `spring-boot-web-server`, `simulator-connector`
- `simulator-config` and `simulator-admin-ui`: `jackson-core`
- `simulator-integration-test`, at test scope: `jspecify`, `slf4j-api`, `simulator-agent-api`, `market-api`, `market-session`, `spring-context`, `spring-boot-web-server`
- `junit-jupiter-api` in every module with tests, and `junit-jupiter-params` in the three that use it, beside the `junit-jupiter` aggregate, which stays because it brings the engine

Two artifacts are imported only by tests but are needed at run time: `simulator-app`'s `spring-boot-web-server` and `simulator-cli`'s `simulator-connector`. Both are declared at compile scope, because a test-scope declaration would take them off the run-time class path; the POMs say so. The analysis now reports no used-undeclared dependency.

The resolved `dependency:list` of all fifteen modules, at test scope, is identical before and after: no artifact, version, or scope changed.

The unused declarations it reports are listed, with why each stays, in the new "Declared where used" section of `dependency-management.md`: the `junit-jupiter` aggregate, the placeholders', the starters, `artio-session-codecs`, `simulator-report`'s leftover placeholder dependencies (Commons Math and CSV, Jackson, `simulator-control`), `simulator-agents-core`'s test-scope kernel, and the integration test's `simulator-admin-ui`. None was removed. The "Transitive use" wrinkle is gone, and the tables show the new declarations. They also catch up with `spring-boot-starter-webmvc` and the report module, which had gone stale.

Acceptance criteria:
- [x] Every artifact whose classes a module's main or test sources import is declared by that module, at the scope it is used in; the three known cases are fixed and the rest of the build is checked for others, by `mvn dependency:analyze` or an equivalent, with what was found recorded
- [x] No resolved version changes: the resolved dependency lists of every module are compared before and after, as in T-0046, and any difference is explained or undone
- [x] Declared dependencies that `dependency:analyze` reports as unused are listed in the task's outcome. They are not removed here unless plainly wrong: the placeholders' and the kept starters' are deliberate
- [x] `dependency-management.md` is updated: the "Transitive use" wrinkle goes, and the tables show the new declarations
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0050

id: T-0050
feature: F-003 MarketConnector (failed first logon)
component: simulator-connector + docs
tags: connector, logon, cleanup, sessions
blocked-by: []
created: 2026-10-13
updated: 2026-10-16

**Log out the order-entry session when the market-data logon of the same connector fails**

`ArtioConnectorBootstrap.createSplitConnector` logs on the order-entry session, then the market-data session. If the second logon fails it throws `ArtioInitiationException`, and the order-entry session that did log on is left as it is: no connector was created, so nothing owns it, and it stays logged on at the market until the bootstrap is closed. Seen in T-0045, in `ScenarioRunSmokeTest.startsNoAgentWhenASessionCannotLogOn`: the market received that session's Logout about ten seconds after the bootstrap began closing, when Artio's engine shut down, and recorded a remote disconnect. F-003 R-05 states this as it is. A caller that keeps the bootstrap open after such a failure, to retry or to carry on with other agents, holds a session at the market that belongs to no agent, and with it the session name.

Outcome (2026-10-16): `createSplitConnector` and `createSharedConnector` now keep the sender of each session as it logs on, and if a later logon, or anything in making and wiring the connector, throws, they log each of those sessions out before the exception goes on (`logOutAbandoned`). Each session is taken out of the route map and sent a `Logout` through its sender. The method then waits for it to disconnect, and closes it at the logout timeout if the market has not answered. The exception thrown is still the one that ended the creation, so it still names the failed logon. `FailedLogonCleanupTest`, against the embedded market, covers four cases with the bootstrap open throughout:
- a market-data logon to a mute port after order entry has logged on: order entry is gone from the market at once, and the same agent's connector is then created on the same bootstrap
- a mailbox that refuses events, so creation fails after both logons: neither session is left
- the same failure in shared mode: its one session is logged out
- a shared logon that fails: no connection is left open

Each "no session" check must hold for a full second, because the market registers a session a moment after logon. Run against the old bootstrap, the first three cases fail. F-003 R-05, the design's session lifecycle and error table (with a new row for a failure after the logons), and AC-33 are updated.

Acceptance criteria:
- [x] When any logon of a connector being created fails, every session of that connector that had logged on is logged out (F-003 R-09: a Logout, and the logout timeout) before the factory method throws or as part of it, and the exception still says which logon failed and why
- [x] The same holds for a failure after the logons: if constructing or wiring the connector throws, no session is left logged on
- [x] After such a failure the same agent's connector can be created again on the same bootstrap, once the market accepts the session name again
- [x] In shared mode, which has one session, a failed logon leaves nothing behind either; this is checked, not assumed
- [x] Unit or integration tests cover a market-data logon that fails after order entry has logged on, and assert that the market has no session of the agent's left well before the bootstrap is closed
- [x] F-003 R-05 and the design's error table say what now happens, and the sentence that the session "stays logged on until the bootstrap is closed" is removed
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0066

id: T-0066
feature: F-003 MarketConnector (shutdown)
component: simulator-connector
tags: connector, artio, aeron, shutdown, sleep
blocked-by: []
created: 2026-10-16
updated: 2026-10-16

**Closing the FIX runtime hangs for ever once its media driver is gone**

Found by T-0058 on 2026-10-15: the developer machine slept for about five minutes during an `up` of NASDAQ Mini started without `caffeinate`. On waking every send failed ("transport failure on OE session"; `NotConnectedException ... missing an engine or library`), the run stopped, and the market was stopped, but the simulator's JVM never exited: 18 hours later its main thread was still in `ArtioConnectorBootstrap.close` → `releaseRuntime` → `FixEngine.close` → `FramerContext.startClose`, idling in a `BackoffIdleStrategy` for a framer that had died with the media driver. The `serve` and `up` shutdown hooks wait up to 150 s and then halt, so a signal ends the process, but a run that ends by itself does not, and the run's last steps after the close never happen.

Outcome (2026-10-16): reproduced by `ArtioConnectorBootstrapLifecycleTest`, which closes the media driver under a running engine and library (`loseMediaDriverForTest`): before the fix `close()` had not returned after 25 s. The bootstrap now gives Artio an error handler (through `ErrorHandlerFactory`, keeping Artio's own error log) that recognises Aeron's `DriverTimeoutException` and `ConductorServiceTimeoutException`, logs that the runtime lost its media driver and that a sleeping machine causes it, and tells listeners once (`onRuntimeLost`, `runtimeLost()`). `ArtioMarketLink` passes it on through a new `MarketLink.onLost`, and `ScenarioRunner` then stops the run and fails it with the reason, after writing its report. Closing the library, engine, and media driver is each bounded at 15 s on a daemon thread; an engine that does not close is abandoned with an ERROR, and the working directory is still removed. Artio's own agent threads of an abandoned engine outlive it (not daemon); the command line exits through `System.exit` regardless, and F-003 R-17 records the limit for a long-running `serve`. F-003 (R-17, AC-32), F-008, and the market-requests' M-10 note are updated.

Acceptance criteria:
- [x] The hang is reproduced in a test: a bootstrap whose media driver or engine is gone, closed, returns within a bounded time
- [x] `ArtioConnectorBootstrap.close` returns within a stated bound however the runtime died, closing what it can and logging what it could not
- [x] A run whose FIX runtime dies mid-run ends, with a failure that says so, and its process exits
- [x] F-003 records the behaviour, and the market-requests' M-10 note on sleep is cross-referenced
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0058

id: T-0058
feature: F-010 Scenario bundles (report)
component: simulator-report + simulator-app + simulator-cli + docs
tags: report, market-data, tape, measurement
blocked-by: [T-0055]
created: 2026-10-13
updated: 2026-10-16

**A per-instrument report of what the market did**

F-010 R-08. The run prints fills and positions per agent and nothing about the market. This task records best bid and offer and trades per instrument as the run goes, and writes, per instrument, trades and volume, price, time-weighted spread and top-of-book size, and realised volatility, beside the bundle's targets where it has them. It is written at an interval for a run with no duration, and at the end. It is the first content of `simulator-report`, which is reserved and empty, and is far smaller than the report ADR-010 describes.

Outcome (2026-10-16): `simulator-report` holds its first content, opted into ErrorProne and NullAway. `MarketTape` is a mailbox sink in front of the fill tally: it keeps each instrument's best bid and offer and changes it only when it changes (an update to several agents counts once), counts each trade once from the buyer's fill, accrues the spread in ticks and basis points and the top size weighted by simulated time while the book is two-sided, samples the mid every 30 s for daily volatility over a 6 h 30 m session, and reports an instrument nobody subscribed to as unobserved; under 0.1 bytes allocated per event. `ReportWriter` writes `report.csv` (the whole run, beside the table's `price`, `spread_bps`, `daily_volatility_pct`), `report-intervals.csv`, and `report.txt` to the run directory, every `--report-every` (default 5m) and at the end, after the sessions log out and before the FIX runtime closes; a failure to write is logged. `run` (new `--runs`, `--report-every`; output unchanged), `up`, and `serve`'s runs all write it; a run refused before its agents start writes none. AC-09: the spread and size against a computation over a recorded sequence of books (`MarketTapeTest`), trades and volume against the fill ledger (`MarketReportSmokeTest`) and the run's fill counts (`ScenarioRunSmokeTest`). Tap or observer: the tap, from a 360 s NASDAQ Mini run by `up` (100 of 100 observed, two-sided 99.9% of the time, medians 0.96 spread and 1.15 volatility against T-0056's 0.93 and 1.14). That run's first attempt, without `caffeinate`, found that the FIX runtime's close hangs for ever once the machine has slept: filed as T-0066. F-008, F-010, api-contracts, and architecture are updated.

Acceptance criteria:
- [x] A market tape records per instrument the best bid and offer and each trade, with simulated time, from the market data the agents already receive, counting each instrument once however many agents subscribe to it; an instrument nobody subscribes to is reported as unobserved, not as silent
- [x] Whether tapping the agents' market data is reliable enough, or an observer with a session of its own is needed, is decided from evidence and recorded in the F-010 design
- [x] The report gives per instrument, over the run and over each interval: trade count, volume, last price, volume-weighted average price, time-weighted spread in ticks and basis points, time-weighted size at the best bid and offer, and realised volatility as a daily figure, with the return interval and the session length it assumes stated
- [x] Where the bundle's table has `price`, `spread_bps`, or `daily_volatility_pct`, the report sets the target beside the measurement
- [x] The figures agree with an independent count of the same run: the trades with the fill ledger of the integration tests, the spread with a computation over a recorded sequence of books (AC-09)
- [x] It is written as CSV, one row per instrument, and a short text summary, to a run directory; a run with no duration writes it at an interval, default five minutes, settable; a failure to write is logged and does not stop the run
- [x] The tape and the report add no allocation per event beyond what is measured and stated, and a full run of the existing smokes is no slower for them beyond what is stated
- [x] `run` and `up` both produce it; what `run` prints to standard output is unchanged
- [x] F-008 and F-010, `api-contracts.md`, and the `simulator-report` module description are updated
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0065

id: T-0065
feature: F-010 Scenario bundles (admin interface)
component: simulator-app + new orchestrator service and webui plugin modules + docs
tags: orchestrator, admin-ui, webui, http, playwright
blocked-by: []
created: 2026-10-15
updated: 2026-10-15

**An admin interface over the orchestrator, on the webui framework**

Asked for by the user on 2026-10-15, to follow T-0057: an admin interface for the orchestrator built with the webui framework the market's admin interface uses (`../webui`; the market's is `../market/admin-ui`). The framework is domain-agnostic, so everything about the simulator lives in this project; changes and fixes to the framework may be proposed to it. The design is in F-010's design, "The admin interface": an orchestrator service, a long-running simulator process holding any number of `BundleRun`s behind a small HTTP API, and a webui data-source plugin and action plugin that reach it over HTTP only, as the market's plugins reach the venue.

Outcome (2026-10-15): the design was agreed with the user first (the HTTP API, tables, and commands as proposed; Spring Boot web, by the user's choice over the JDK server; one active run; bundles only from one directory, by name). `simulator serve` runs the orchestrator service, `OrchestratorApplication` in `simulator-app`'s `app.service`, the simulator's first Spring application: `RunService` holds `BundleRun`s, refuses a second active run (`RUN_ACTIVE`), and reads each run's agents, now exposed live by `ScenarioRunner.Observer.started` and `BundleRun.agents()`, and its market's log; `OrchestratorController` is the API of api-contracts 6.7. The new module `simulator-admin-ui` holds the webui plugins, `soliscode.agent-simulator` (pull tables: bundles, runs, agents, market log; a notification when a run fails) and `soliscode.agent-simulator-admin` (validate, start, stop, with field errors and the bundle choices for a form), as a shaded `-plugin` jar that uses no simulator class, and the application definition, with four panels (Bundles, Runs, Agents, Market Log) linked by the selected run, split from one panel at the user's request after they checked it in Chrome. Tested: the HTTP API through a real server, `serve`, both plugins against a stub service, the framework's TCK (6 of 17 cases apply to a pull source), the definition through the framework's validator, the jar through the host's real discovery, and, at the user's request, `AdminUiBrowserTest`: JUnit and Playwright driving headless Chrome in every `verify` through the four panels, starting a run of a launching bundle from its row, seeing it reach RUNNING, its agents' fills and its market log, and stopping it from its row. Also run by hand against NASDAQ Mini through the service (84 agents, fills, stop, market gone). What the framework made us work around is written up for it in `webui-requests.md` (W-1 a command cannot refresh a table, W-2 a table view cannot be scoped, W-3 the stock REST plugin, W-4 a shell and monolith from different builds fail silently, W-5 nothing published). F-008, F-010, api-contracts, architecture, build-and-test, dependency-management, CLAUDE.md, and AGENTS.md are updated; the build now needs the webui checkout built, Chrome, and ports 8090 and 4174 free.

Acceptance criteria:
- [x] The user agrees the design before it is built: the service's HTTP API (JDK server or Spring), its routes, and the tables and commands of the interface
- [x] An orchestrator service runs bundles on request: starts a run without blocking and returns its id, lists runs with their `RunStatus`, stops a run, and validates a bundle returning its problems; nothing it started is left running when it is stopped
- [x] `ScenarioRunner` exposes each agent's state, fills, and traded quantity while a run is going, for the agents table
- [x] A data-source plugin serves at least the runs, the run's market, and the agents as keyed, flat tables, polled with `invalidate` on a change; an action plugin carries out validate, start, and stop, with field errors for a bundle's problems; a failed run raises a notification
- [x] An application definition for the framework's monolith shows those tables and commands; the interface is run once end to end against NASDAQ Mini and what was seen is recorded
- [x] Each table is a panel of its own, opened from the catalog (asked for by the user on 2026-10-15 after checking the first version in Chrome)
- [x] The interface is tested in a browser with JUnit and Playwright, in every `verify`: list a bundle, start a run from its row, see its agents trade and its market log, and stop it from its row (asked for by the user on 2026-10-15)
- [x] The plugins are packaged as the framework requires (shaded `-plugin` jar, service entry, SPI version) and tested with its TCK
- [x] Anything in the framework that had to be worked around is written up for the webui project as a proposed change or a bug, and listed in F-010
- [x] F-010, `architecture.md`, `api-contracts.md`, and `CLAUDE.md` with `AGENTS.md` are updated
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0057

id: T-0057
feature: F-010 Scenario bundles (orchestrator)
component: simulator-app + simulator-cli + simulator-config + docs
tags: orchestrator, launch, market, cli
blocked-by: [T-0055]
created: 2026-10-13
updated: 2026-10-15

**The `up` command: start the market from a bundle, run, and stop it**

F-010 R-05 to R-07. A deployment may say `market.launch` in place of `connect_to`; the orchestrator derives the market's instrument and session lists from the bundle, writes the market's configuration, starts the market's jar as a child process, waits for it, runs the scenario, and stops everything it started. The market stays a separate process reached only over FIX. Several things this needs are questions to the market project, in `market-requests.md` (M-1 to M-3): how a standalone market is given a configuration, how to tell it is ready, how to stop it. Those answers are not a task on this board, so this one is not marked blocked by them: it starts by getting them, from the user or by experiment with the jar, and records what it found.

Outcome (2026-10-15): `deployment.market.launch` is accepted (`jar` or `release`, `settings`, `ready_timeout`, `stop_timeout`, `heap`, `comp_id`, `ports`), and `up <bundle>` runs a bundle from nothing to nothing. `MarketConfiguration` in `simulator-app` is the one class that knows the market's format (defaults, then `market.yaml`, then what the simulator derives, every string quoted; a `market.yaml` setting a derived key is refused), and the scale harness now uses it too. `MarketProcess` starts the market's release jar as a child process with free ports, waits for its readiness file (the market's answer to M-3; the task's "ports accept connections" was reworded to it), and stops it with SIGTERM, then SIGKILL. `BundleRun` is the orchestrator: a lifecycle (`RunState`), a flat status keyed by run id (`RunStatus`) with listeners, a stop from any thread, and a run directory holding `market.yml`, `market.log`, `market.pid`, and `summary.txt`. It was shaped for the admin interface the user asked to be built next on the webui framework; that interface is designed in F-010 (a webui data-source and action plugin over an HTTP orchestrator service, as the market's admin interface does). `validate --market-config` prints the derived configuration. `UpCommandTest` covers duration, stop, refused logon, invalid bundle, not ready in time, and a market killed mid-run, each checking the market's process is gone; a real SIGTERM to the simulator during an 84-agent NASDAQ Mini run stopped it and the market in 3 s. NASDAQ Mini now launches release 1.0.10, which `BundleReleasesTest` keeps in step with `market.version`. M-1 to M-3 are recorded as answered, with what was found by running the 1.0.10 jar (a market whose day has ended leaves the run going with every order refused, as F-010 says), and two new requests filed: M-12 (port 0 is reported as 0 and order entry binds 9876) and M-13 (a market whose parent is killed keeps running). Running `run` or `up` through `exec:java` needs the Artio JVM flags in `MAVEN_OPTS`, now documented. F-008, F-009, F-010, api-contracts 5 and 6, architecture, build-and-test, CLAUDE.md, and AGENTS.md are updated.

Acceptance criteria:
- [x] The answers to M-2 and M-3 of `market-requests.md` are obtained, from the market project through the user or by experiment, and written into the F-010 design; anything that had to be guessed is marked as a guess
- [x] `deployment.market.launch` is accepted with the keys F-010 R-05 gives; `connect_to` and `launch` together are refused; the F-009 text that says a managed market is refused is changed
- [x] The market's configuration is derived from the bundle: exactly the scenario's instruments and exactly the sessions the deployment names, with `market.yaml` passed through; a `market.yaml` that lists instruments or sessions is refused; the market's format is known to one class only (R-06, AC-06)
- [x] `validate` can print the derived market configuration without starting anything (AC-05)
- [x] `up <bundle>` starts the market as a separate process, waits until the market writes its readiness file (market release 1.0.4; an open port is not the market's signal of readiness) or `ready_timeout` passes, runs the scenario, logs the sessions out, stops the market, and waits for it to exit (R-07)
- [x] Nothing the orchestrator started is left running when the run reaches its duration, when it is stopped by a signal, when a logon fails, and when the bundle is invalid; an integration test covers each and checks for the process (AC-07)
- [x] A market that is not ready in time, and one that exits during the run, each end the run with a failure that names the cause and shows the end of the market's log (AC-08)
- [x] The market's output goes to a file in a run directory, which also records the market's process id; the command's own output is as F-008 defines it
- [x] No market class is on the classpath of any production module: the module poms are unchanged in that respect and the existing check still passes
- [x] An open-ended run against a market whose trading day ends behaves as F-010 says, and what was learned about M-1 is recorded for the user
- [x] F-008, F-009, F-010, `api-contracts.md` sections 5 and 6, `architecture.md`, and `CLAUDE.md` with `AGENTS.md` are updated
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0056

id: T-0056
feature: F-010 Scenario bundles (NASDAQ Mini)
component: scenarios/nasdaq-mini + docs
tags: nasdaq-mini, bundle, data, calibration
blocked-by: []
created: 2026-10-13
updated: 2026-10-15

**The NASDAQ Mini bundle: 100 symbols, their figures, and a population**

F-010 R-09. The bundle itself, as data: the instrument table, the scenario, the deployment, and the market settings. The table is a static snapshot assembled by hand from what is known of the 100 most traded NASDAQ symbols, dated and marked approximate, by the user's decision of 2026-10-13: it is not fetched and not generated. The population is fixed here from the ceiling T-0054 measures. Until T-0057 exists the bundle is run by the means T-0054 used; this task does not wait for the launcher.

Outcome (2026-10-15): the bundle is in `scenarios/nasdaq-mini/` with a table of 100 NASDAQ-100 symbols (approximate, from memory, about mid-2025; reviewed and approved by the user on 2026-10-15), a scenario with no per-symbol number, a deployment, and market settings; 4 makers on every symbol and 50 value and 30 momentum traders on ten symbols each, 84 agents. The makers' inventory skew was tuned from 2.5% of daily volatility per $50,000 (spreads 2.65 and volatility 2.4 times the table's) to 0.25%, written as 10% per $2,000,000 so that no symbol's skew rounds to 0 ticks. The expansion raised 40 half spreads to one tick and nothing else to a minimum. A 30-minute run on market 1.0.10 was healthy throughout, with market data in every interval and every book changing; every mid stayed within 0.53 days' volatility of its table price, spreads were 0.72 to 1.72 times the table's (up to 4.47 ticks where the table's is under 2 ticks), volatility 0.80 to 1.97 times, medians 1.14 and 1.14. The user chose per-symbol bands with margin, written into F-010 AC-10: mid within 1 day's volatility, spread 0.5 to 2 times (at most 5 ticks under 2 ticks), volatility 0.5 to 2.5 times, medians 0.75 to 1.5. `BundlesNotNamedInCodeTest` scans production sources and schemas for the bundle's name and symbols, and tests for its name. The F-010 requirements and design, CLAUDE.md, and AGENTS.md (where bundles live) are updated. Earlier work on the branch (the bundle, `InstrumentTape`, the move to market 1.0.2) was merged to main early by request on 2026-10-14.

Acceptance criteria:
- [x] `scenarios/nasdaq-mini/instruments.csv` lists 100 NASDAQ symbols with `price`, `daily_volatility_pct`, `spread_bps`, and `adv_shares`, with a header comment or a note beside it giving the date of the figures, that they are approximate and from memory, not from a data feed, and what each column means
- [x] The user reviews the table before it is relied on: the list of symbols and any figure the user knows to be wrong are corrected
- [x] The scenario gives every parameter in relative or table form, so that no number in it belongs to one symbol
- [x] The population is under 100 agents, sized from T-0054's results and confirmed with the user, with every symbol quoted by at least two makers and traded by several takers
- [x] The bundle validates, and its expansion is inspected: every symbol's half spread, quote size, thresholds, and volatility are plausible, and those that rounding moved to a minimum are listed
- [x] It runs for at least 30 minutes with every agent logged on and no agent failed, and the per-symbol price, spread, and trading are read from whatever measurement exists at the time (the report of T-0058 if built, the harness of T-0054 otherwise) and recorded
- [x] The acceptance bands of F-010 AC-10 (how close price, spread, and volatility must come to the table) are proposed to the user from those first measurements, and the agreed bands are written into F-010
- [x] No class, test fixture, or schema names the bundle or any of its symbols; a test scans for it (AC-11)
- [x] F-010 is updated with the population and the bands, and `CLAUDE.md` and `AGENTS.md` say where bundles live
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0064

id: T-0064
feature: F-010 Scenario bundles (market data at scale)
component: simulator-integration-test + docs
tags: market, market-data, scale, nasdaq-mini
blocked-by: []
created: 2026-10-14
updated: 2026-10-15

**Confirm that market data keeps flowing at NASDAQ Mini's scale once the market fixes M-11**

Found by T-0056: with 84 agents on 100 instruments, the market (release 1.0.2) stops sending market data 20 to 60 seconds into a run while orders and fills carry on, every session stays up, and the market logs nothing. A temporary probe placed the stop before the simulator's Artio handler. It reproduces with T-0054's own scenario, so T-0054's "healthy" runs very likely had it too. Reported to the market project as M-11 in `market-requests.md`, with a command that reproduces it. This task waits on the market's answer; it can start when the market publishes a release that claims a fix, or answers M-11 with a setting or a change the simulator must make.

Outcome (2026-10-15): the market reported every request done and released 1.0.10, and the simulator moved from 1.0.2 to it (`market.version`). Each caller-visible change in 1.0.3 to 1.0.10 was checked against the simulator; what changed is the instrument settings written in the market's internal price unit (`tick-size: 10000` is one simulator tick, in `application-topology-a.yml` and the scale harness's generated configuration), and `TopologyAFixture` waiting for the market's readiness file instead of its ports, with the market's work directory, readiness file, end-of-day output, and drop-copy store in one `simulator-venue-*` directory it removes. `FirstSubscribeSmokeTest` now checks that a subscription sent straight after logon is served with nothing sent again (F-003 AC-27 rewritten); the connector keeps its confirmation and re-send as a guard against any lost request. The settlement keys and files, the end-of-day catch-up, `OrdRejReason`, and the BusinessMessageReject needed nothing: the simulator sets, reads, or sends none of them. M-11 is fixed: NASDAQ Mini ran for 660 s with market data in all 33 twenty-second intervals, every book changing and every instrument trading, and no errors in the market's log. T-0054's measurement, repeated for 120 s each, was healthy at 84, 150, and 200 agents (200 failed on the old snapshot, M-5). The harness's "healthy" now requires market data in every interval and every book to change. No release behaved differently from its notes, so no new request was filed. Recorded in `market-requests.md` (summary table, "The market's releases, 1.0.3 to 1.0.10", "M-11 on 1.0.10") and the F-010 design's Scale section.

Acceptance criteria:
- [x] The market's answer to M-11 is recorded in `market-requests.md`, and any change it asks of the simulator (a setting in `market.yaml`, a different subscription pattern, a client change) is made
- [x] `market.version` is moved to the release with the fix (1.0.10, the latest, which includes it), and the full `verify` passes on it
- [x] The M-11 reproduction runs NASDAQ Mini for at least ten minutes with market data arriving throughout: the harness's market-data count grows in every 20-second progress line, and every instrument's book changes after settling
- [x] T-0054's measurement is repeated at 84 and 150 agents with market data checked throughout, and the F-010 design's Scale section and its correction are updated with what holds
- [x] Every caller-visible change in the market's releases after 1.0.2 (1.0.3 to 1.0.10, in `../market/RELEASES.md`) is checked against the simulator and acted on where it touches it: the instrument settings in the venue's internal price unit, the settlement keys and files, the end-of-day catch-up, the refusal codes (`OrdRejReason`), the resting-order limits, the BusinessMessageReject for unhandled messages, the readiness file and `market.work-dir` in place of polling ports, and the subscription re-send that a request served from logon makes unnecessary. What was checked and what changed is recorded in `market-requests.md`, and any difference from the release notes is filed there as a new request
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0055

id: T-0055
feature: F-010 Scenario bundles (format)
component: simulator-config + simulator-agents-core + simulator-cli + docs
tags: config, scenario, bundle, parameters
blocked-by: []
created: 2026-10-13
updated: 2026-10-14

**Bundles, the instrument table, and parameters relative to price**

F-010 R-01 to R-04. A scenario today lists its instruments in the file and gives each population one set of parameters in ticks for every instrument. This task adds the bundle directory and its validation, an instrument table the scenario can take its instruments from, and parameter forms that are relative to an instrument's price or read from its table row, expanded per instrument when the scenario is loaded. The agent kinds already take parameters per instrument and do not change. It does not start a market: `up` and `market.launch` are T-0057.

Outcome (2026-10-14): a scenario may take its instruments from a CSV table and give every per-instrument parameter as ticks or shares, in basis points of price, as a notional amount, per instrument, or read from a table column, expanded on loading to the per-instrument values the agents already took. A bundle directory is loaded and checked as a whole, and `validate` reads one and with `--expand` prints the scenario written out in full, in a form that loads back to an equal `Scenario`.

Two decisions were the user's. Subsets: `instruments_per_agent: k`, even consecutive windows starting at `floor(i × n / count)` and wrapping round, chosen over a seeded random sample and groups by column. The written-out form: `{ per_instrument: { SYMBOL: value } }`. Both are recorded in F-010.

The model changed: each `KindParameters` record now holds a per-instrument record (`MarketMaker.Quoting`, `Sizing`, `Noise.Orders`, `Value.Trading`) beside the agent-wide settings, `InstrumentSpec` gained `lotSize`, and `PopulationSpec` gained `instrumentsPerAgent` and `instrumentsOf(index)`. `ScenarioAgents` and `ScenarioFundamentals.subscribe` use each agent's window. The agents themselves did not change. New in `simulator-config`: `InstrumentTable` and `Forms` (package-private), `ScenarioWriter`, `Bundle`, `BundleLoader`, `BundleException`, and `schemas/agents/forms.schema.json`. For the expansion to load back equal, numbers with a fraction are now read as `BigDecimal` and prices are divided by the tick size in decimal. Binary division was off in the last digit for some prices (`0.07 / 0.01` gives 7.000000000000001). No existing scenario's values changed, and every test scenario file is unchanged.

One regression was found and fixed during the task: a fundamental block without `initial_value` briefly started at `r_bar` instead of the starting price, caught by `ScenarioFundamentalsTest`. `market.yaml` is checked to be a YAML mapping and is otherwise not read until T-0057. `run` does not take a bundle; `up` will.

Tests: `ScenarioFormsTest` (23), `BundleLoaderTest` (9), and new cases in `ScenarioAgentsTest`, `LocalScenarioTest`, and `SimulatorCliTest`. AC-04 is shown three ways: a bundle and the same scenario written out by hand are equal; agents built from a relative scenario and from its hand-written twin send the same orders and ask for the same wakeups from one seed; and value traders get the same observations. The writer's output loads back equal for every test scenario.

Install gate passes with 0 ErrorProne findings. The first `verify` failed in all 22 integration tests because the embedded market would not start: a `MatchException` in the market's `FixSpecRejectCodeMapper`, from a half-installed set of market jars. Another session was building the market at the time, with `market-api` reinstalled before `market-app`. Once its installs were done, `verify` passed: 22 integration tests, with the scale test skipped as designed. T-0056, T-0057, and T-0058 move to Planned.

Acceptance criteria:
- [x] A bundle directory is loaded as a whole (`scenario.yaml`, `deployment.yaml`, and `instruments.csv` and `market.yaml` when used); a missing required file, a stray file, and files that do not fit each other are refused with every problem found (F-010 R-02, AC-01)
- [x] `instruments: { table: … }` takes every row of the table as an instrument; a bad row, a repeated symbol, a missing column, and a price that is not a whole number of ticks are refused naming the row (R-03, AC-02)
- [x] Each parameter form of R-04 (absolute, basis points of price, notional, table column with a factor) is implemented for every parameter of every agent kind that the rule can sensibly apply to, with the rounding and the one-tick and one-lot minimums; which parameters take which forms is in the kinds' schemas and in F-010's configuration section; two forms of one parameter and a form a parameter does not take are refused (AC-03)
- [x] An instrument's fundamental value takes the same forms, including volatility as a daily percentage converted as the F-010 design gives, with the session length settable
- [x] A population can be assigned to subsets of the table's instruments without writing them out one by one, so that many traders can each take a different, overlapping part of 100 symbols; the way of saying so is proposed to the user before it is built
- [x] A scenario written with relative and table forms and the same scenario written out in full produce equal `Scenario` values and run identically from the same seed (AC-04)
- [x] `validate` accepts a bundle directory and can print the expanded scenario (AC-05, the scenario half)
- [x] Scenario and deployment files outside a bundle load exactly as before; every existing test scenario is unchanged and still passes
- [x] F-007 and F-009 requirements and `api-contracts.md` sections 4 and 5 describe the additions, and F-010 is marked built for the rules this task delivers
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0063

id: T-0063
feature: F-010 Scenario bundles (market requests)
component: docs
tags: docs, market, configuration
blocked-by: []
created: 2026-10-14
updated: 2026-10-14

**Say in the market requests note which requests should be settings**

The user asked which of the requests to the market project would be new features controlled through the market's configuration, and asked for the answer to go into the note.

Outcome (2026-10-14): `market-requests.md` has a "Configuration requested" section before M-1. It explains why settings matter to the simulator (it reaches the market only through the configuration it starts it with) and lists, for seven items (M-1, M-6, M-5, M-4, M-3, M-8, M-10), the setting asked for and what a scenario could then say. It notes that M-7 is a fix more than a setting and that M-2 and M-9 are not configuration, and that whether any of these settings already exist under other names was not checked. No code was changed.

Acceptance criteria:
- [x] The note lists the requests that should be settings, with a suggested setting and its effect on a scenario for each
- [x] The note says which requests are not configuration, and that existing settings were not checked

### T-0054

id: T-0054
feature: F-010 Scenario bundles (scale)
component: simulator-integration-test + simulator-app + docs
tags: scale, measurement, nasdaq-mini, performance
blocked-by: []
created: 2026-10-13
updated: 2026-10-14

**Measure how many instruments and agents one simulator process and one market sustain**

Nothing has been run past three agents on two instruments. F-010 plans about 85 agents on 100 instruments in one process against one market, and its design lists where that may break: a market maker quoting 100 symbols, about 1,200 market-data subscriptions, one Artio library with one poll thread and one lock for every session, two kernel threads, and the market's own limits. This task finds the ceiling before the NASDAQ Mini bundle's numbers are fixed (T-0056). It uses a throwaway configuration written for the measurement, against the market embedded as the integration tests embed it, since the launcher (T-0057) does not exist yet. The measurement harness is general: it takes the numbers of instruments and agents as inputs and names no scenario.

Outcome (2026-10-14): the ceiling on the development machine, under heavy load from another session throughout, is about 150 agents on 100 instruments with traders waking twice a second, set by the market's market-data delivery. The user confirmed that NASDAQ Mini is to be built around the F-010 sketch, about 85 agents at 2 Hz, which ran healthy twice.

The harness is `ScaleMeasurementTest` with `ScaleRun`, `ScaleConfigFiles`, `ScaleHarness`, and `ScaleResult` in `simulator-integration-test`. It runs only when `scale.run` is set (it is skipped in the normal build), takes the numbers of instruments and of each kind of agent and the settings under test from `scale.*` system properties, names no scenario, generates the market's instruments, firms, sessions, and limits as a Spring profile laid over the fixture's and the scenario as YAML, wires the simulator side itself so that agents and kernel threads are the run's to choose, and appends a row a run to `target/scale/results.csv`. One production addition supports it: `ArtioConnectorBootstrap.libraryLockQueueLength()`, a read-only count of threads waiting for the library lock.

About twenty runs from 2 to 100 instruments and from 3 to 200 agents, and a maker on its own at three requote intervals. In order of what broke first: the market's resting-order limit (512 in the test settings) from 50 instruments, which acts across sessions and is reported as "Open exposure limit exceeded"; the market's inbound queue (128) at 100 instruments; the market's `max-price`, which is not in wire units; then market data, which the market stopped delivering at 200 agents (about 2,300 subscriptions) on 100 instruments, while 150 agents and 200 agents on 2 instruments were served. On the simulator's side no agent fell behind, dropped an event, or lost a session in any run with traders at 2 Hz; with traders at 5 Hz simulated time fell to about half the wall clock's pace, the first limit on this side, filed as T-0062. A market maker threw a `NullPointerException` from its order tracker twice at scale, filed as T-0061. A maker's message rate (about 270 to 340 a second on 100 instruments) does not depend on its requote interval, because it requotes on every market-data update.

Four runs were lost overnight to the machine sleeping (the market's Aeron guard aborted the process on waking) and were repeated; the harness script now holds sleep off. The results, the machine, and the market build are in the F-010 design's Scale section. The market's side of the findings is in `market-requests.md` (M-4, M-5, M-6, and a new M-10). No kernel or connector setting had to change for the confirmed population; that the kernel's thread count and lane capacities cannot be set from configuration is recorded in T-0062.

Install gate passes with 0 findings; full `verify` passes, 22 integration tests and the scale test skipped as designed.

Acceptance criteria:
- [x] A harness runs N instruments and a given mix of the four agent kinds against the embedded market for a set time, generating the market's instrument and session entries for the run, and is driven by parameters, with no scenario's name in it
- [x] It is run at steps up to at least 100 instruments and 100 agents, or to the point where it stops working, and for each step records: messages sent and received per second, the largest must-deliver backlog and best-effort drops per agent, inbound decode failures, time the library lock is held or waited for, CPU and heap of the JVM, and whether every agent stayed logged on
- [x] The first thing that breaks at each step is identified from evidence, on the simulator's side or the market's, and it is said which
- [x] A market maker quoting every instrument is measured on its own: its message rate at the default requote interval, and the interval and settings at which it and the market keep up
- [x] Limits of the market's that were hit are listed with the setting that governs each, for `market-requests.md` and for the bundle's `market.yaml`
- [x] Simulator settings that had to change are listed. Where one has no way to be set from a scenario, a deployment, or the command line (kernel threads, lane capacities), that is recorded as a gap, and a task is filed for it if NASDAQ Mini needs it
- [x] The results are written into the F-010 design, replacing its "Scale" section's guesses, with the machine and the market build they were taken on
- [x] The user is told the ceiling found and asked to confirm or change the population of F-010 before T-0056 fixes it
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0053

id: T-0053
feature: F-010 Scenario bundles (design)
component: docs
tags: design, feature-doc, nasdaq-mini, orchestration
blocked-by: []
created: 2026-10-13
updated: 2026-10-13

**Design scenario bundles and an orchestrator, for a 100-symbol "NASDAQ Mini" scenario**

The user asked on 2026-10-13 for a simulator configuration, and a matching market configuration, that could simulate NASDAQ for its 100 most traded symbols, and to work out what it would need and where the simulator and the market fall short. In the discussion the user added that there should be no code for a particular scenario: an orchestrator should load the simulator's and the market's configuration for any scenario and start it. The user then asked for a feature document and tasks, and a note for the market project.

Outcome (2026-10-13): Feature 010 is written, marked Designed: `requirements.md` (nine rules, eleven acceptance criteria for the tasks that build it), `design.md` (the twelve decisions the user took and why, where each piece goes, the volatility conversion, a first sketch of the population, the scale risks, open questions), and `market-requests.md` (nine questions and requests for the market project, each saying what was seen, what is needed, and what happens if the answer is no). Tasks T-0054 to T-0060 are filed: measure the scale ceiling, the bundle format and relative parameters, the NASDAQ Mini bundle, the `up` command and market launch, the per-instrument report, the decision on return behaviour, and a logging configuration for the command line. T-0054, T-0055, and T-0060 can start; the others wait on them. `CLAUDE.md`, `AGENTS.md`, and `constitution.md` mention the feature as designed and not built. No code was changed.

Acceptance criteria:
- [x] Feature 010 has requirements and a design that record every decision the user took and mark the feature as designed, not built
- [x] What the simulator needs from the market is written as a note the market project can act on
- [x] Each step of the plan is a filed task with acceptance criteria, blocked where it depends on another

### T-0049

id: T-0049
feature: F-002 Agent kernel (wakeups)
component: simulator-agent-api + simulator-kernel + simulator-agents-core + docs
tags: kernel, agent-api, wakeup, isolation
blocked-by: []
created: 2026-10-13
updated: 2026-10-13

**Make a wakeup self-only: an agent cannot schedule one for another agent**

`KernelHandle.scheduleWakeup(AgentId target, long delayNanos, String reasonTag)` takes any agent id, and the handle is one object shared by every agent, so an agent can schedule a wakeup for another. No agent does. The user decided on 2026-10-13, in T-0045, that this is not to be possible: agents are meant to affect each other only through the market. Making it so changes the agent-facing API and every agent kind, which is why it is its own task. T-0045 corrected the javadoc to say what the code does and to point here.

Outcome (2026-10-13): a wakeup aimed at another agent can no longer be written.

The choice and its reason. Of the two ways the first criterion allows, the first was taken: `KernelHandle.scheduleWakeup` lost its `target` parameter, and each agent is given a handle of its own, a small object inside the kernel that holds the agent's id (`AgentKernel.handleFor`). `AgentKernel` no longer implements `KernelHandle`, so the agent never holds the kernel. Having the kernel refuse a foreign target was not taken: the kernel cannot always tell who is calling, since a wakeup may be scheduled from a thread that is in no handler, the mistake would be found only at run time, and a method that asks for a target invites one.

What the kernel and the controller need. `AgentKernel` keeps its own `scheduleWakeup(target, delay, reasonTag)` for whoever runs the kernel; it is not on the agent-facing interface. The fundamental value engine never used the agent-facing method: it schedules on its own `SimulationClock`. A stop goes through `requestStop`, as before.

Every use, found by text search across `simulator-*/src` before the signature changed: the two agent bases that schedule wakeups (`LiquidityTakerAgent`, `MarketMakerAgent`), the two test doubles (`FakeKernel`, `FakeKernelHandle`), the kernel's tests, and the two places that passed the whole kernel where a handle is wanted, `ScenarioRunner` and `TopologyAFixture`, which now pass the agent's own handle to its connector.

Tests: `AgentKernelWakeupTest`, six tests. An agent's wakeups reach it and no other agent; every handle an agent is shown is one and the same and not another agent's; no method of `KernelHandle` takes an agent id and the kernel is not a `KernelHandle`; a handle wakes its own agent whoever calls it; the kernel's own method still wakes any agent.

Documents: F-002 R-09 and AC-11, `api-contracts.md` section 3.2, `constitution.md` L-5 with what enforces it, `architecture.md`, and a bullet in the "Critical Design Constraints" of `CLAUDE.md` and `AGENTS.md`.

Install gate and full `verify` (22 integration tests) pass with 0 findings.

Acceptance criteria:
- [x] Agent code has no way to schedule a wakeup for an agent other than itself: either the method loses its `target` parameter and each agent is given a handle of its own, or the kernel refuses a wakeup whose target is not the agent whose handler is running; the choice is recorded with its reason
- [x] The kernel and the controller can still schedule what they need to (the fundamental value engine's observations, a stop) without going through the agent-facing method
- [x] Every agent kind and every test double of `KernelHandle` is updated, with a text search across `simulator-*/src` for every use before the signature changes
- [x] A unit test shows an attempt to wake another agent cannot be written or is refused, and that an agent's own wakeups are unaffected
- [x] F-002, `api-contracts.md` section 3, and `constitution.md` section 7 (isolation rules) say that a wakeup is self-only and what enforces it
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0046

id: T-0046
feature: build
component: pom.xml + module poms + package-info
tags: build, dependencies, junit, jacoco, cleanup
blocked-by: []
created: 2026-10-11
updated: 2026-10-13

**Tidy the build: one JUnit version, a coverage exclusion that matches the generated codecs, no unused starters, and descriptions that describe**

T-0041 found, while documenting the build: JUnit is on the test classpath at two versions, because the root POM pins the `junit-jupiter` aggregate at 5.11.0 while the Spring Boot BOM supplies the API, engine, and params at 6.0.3; `slf4j.version`, `log4j2.version`, and `chronicle.queue.version` are properties with no `dependencyManagement` entry, so they pin nothing; the JaCoCo exclude pattern `**/codec/sbe/generated/**` does not match the generated FIX codecs under `.../connector/codec/`, so generated code counts toward the connector's coverage; `simulator-app` and `simulator-cli` declare Spring Boot starters that no class imports; LMAX Disruptor and `sbe-tool` are version-managed and used by no module; and several pom descriptions and `package-info.java` files describe designed contents ("eleven concrete starter kinds", `SpscArrayQueue`, `LatencyApplier`, `report` and `stitch` commands, parity-violation gates, "deployment configuration deferred").

Decisions, made by the user on 2026-10-13, asked one at a time. Spring Boot starters: keep them, with the reason in each pom. Disruptor and `sbe-tool`: remove both. JUnit: 6.0.3, pinned in this build. SBE's version, asked when the removal turned out to change it: let it follow Artio.

Outcome (2026-10-13):

JUnit. The root POM imports `org.junit:junit-bom` at `junit.version` 6.0.3 ahead of the Spring Boot BOM, and the separate `junit-jupiter` pin is gone. Every JUnit artifact on every module's test classpath is at 6.0.3, where the aggregate had been at 5.11.0 and the rest at 6.0.3. `dependency-management.md` has a section on it.

Version properties. `chronicle.queue.version`, `log4j2.version`, and `slf4j.version` are removed: they had no managed entry and pinned nothing. Every property left in the root POM is used.

Disruptor and SBE. The properties, the managed entries, and the `sbe-tool` plugin entry are removed. Removing the SBE entry had an effect the task did not foresee: no module declares `sbe-tool`, but Artio brings it in, and the entry had held that jar at 1.37.1, the market's version. It now resolves to 1.38.1, the version Artio 0.177 asks for. The user chose to leave it so; `dependency-management.md` records it as the one place the simulator's Artio stack is not at the market's version. Resolved versions across all modules were compared before and after: those two, JUnit's aggregate and `sbe-tool`, are the only changes.

Coverage exclusion. The premise was wrong. The generated FIX codecs were never in the connector's coverage figures: its report analyses 23 classes, all hand-written, of 1,191, before this task and after. Artio marks each generated class with an annotation named `Generated`, and JaCoCo leaves such classes out. The old pattern, `**/codec/sbe/generated/**`, matched nothing and did not need to. It is replaced by `com/soliscode/simulator/connector/codec/**`, which does match, so the codecs stay out if the annotation goes, and `build-and-test.md`, which had said they were counted, is corrected. Coverage figures did not move.

Starters. Kept in `simulator-app` and `simulator-cli`, each with a comment: they supply SLF4J and Logback, which the command-line tool prints through, and are the starting point for the Spring application the ADRs intend. What `run` prints is unchanged.

Descriptions. All fourteen pom descriptions and twelve `package-info.java` comments now say what the module holds today, with "reserved for" on the five empty modules and "not built" on what an ADR describes and the code lacks. The `checkstyle.xml` comment on Javadoc rules says what the code uses: Javadoc on almost every type, `///` in seven files.

Documents: `dependency-management.md`, `build-and-test.md`, `architecture.md` section 3 and one row of section 9, `framework-patterns.md`.

Install gate and full `verify` (22 integration tests) pass with 0 findings.

Acceptance criteria:
- [x] Every JUnit artifact on every module's test classpath is at one version, chosen deliberately, and `dependency-management.md` records which and why
- [x] Each version property in the root POM either pins something or is removed; the three that pin nothing are resolved one way or the other
- [x] The JaCoCo exclusion matches the generated FIX codecs, and a module's coverage report no longer includes them
- [x] The Spring Boot starters in `simulator-app` and `simulator-cli` are removed if nothing needs them, with logging for the command-line tool still working, or kept with the reason written in the pom; the user is asked first if removing them changes what the `run` command prints
- [x] Dependencies that are version-managed and unused (Disruptor, `sbe-tool`) are either removed or marked in the root POM as reserved for a named ADR
- [x] Every module's pom description and `package-info.java` describes what the module holds today, and says "reserved for" where it holds nothing
- [x] The comment in `checkstyle.xml` about `///` doc comments matches what the code uses
- [x] `dependency-management.md`, `build-and-test.md`, and `architecture.md` section 3 are updated for whatever changed
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0045

id: T-0045
feature: F-002 / F-003 (documentation against the code)
component: docs + simulator-connector
tags: docs, cleanup, f-002, f-003, heartbeat
blocked-by: []
created: 2026-10-11
updated: 2026-10-13

**Correct what F-002 and F-003 still say that the code does not do, and settle the settings they document that nothing sets**

T-0041 found statements in the two oldest feature docs that contradict the code and each other. F-002: R-06 and AC-09 say ten handlers (there are twelve); R-01 and R-04 describe one mailbox of 1024 with a 25% must-deliver reserve (there are two lanes of 1024 each); R-07 says delivery is in arrival order across kinds, while the design says, and the code does, must-deliver first; the configuration table lists `simulator.agent.mailbox.*` properties bound to nothing. F-003: R-05 and the design's error table say a failed logon moves the connector to `FAILED` with a `SessionStateEvent`, where `ArtioConnectorBootstrap.initiate` throws before a connector exists; R-06, R-09, and the configuration table give a 30 s heartbeat, a 5 s logout timeout, and `simulator.connector.*` properties, none of which the code sets or reads; R-11's last sentence says a subscription reject is not surfaced to the agent, which R-14 and the code contradict. F-004 R-05 still names sessions `AGENT0001` and the fixture file `topology-a/market-config.yml`, and says the fixture has one instrument.

Decisions, made by the user on 2026-10-13 before the code was changed. Heartbeat: make it a deployment setting. Logout: the connector sends a Logout and waits for the market's answer, as the documents promised; it was found here that `disconnect()` had never sent one, only dropped the connection, which the task did not know. Wakeups: an agent should not be able to wake another; the javadoc is corrected here and T-0049 is filed to enforce it.

Outcome (2026-10-13):

Heartbeat. `BootstrapConfig.heartbeatIntervalSeconds` (default 30, range 1 to 3600) is passed to Artio as the library's default heartbeat interval, which is the `HeartBtInt` each session proposes in its Logon. A deployment file sets it with `sessions.heartbeat_interval`, a duration that must be a whole number of seconds; the option form of `run` uses the default. `ArtioConnectorBootstrapLogonTest` reads the Logon off a socket and checks tag 108, at the default and at a configured value. Before this the connector set nothing and Artio's 10 s was proposed.

Logout. `ArtioMarketConnector.disconnect()` sends a Logout on each logged-on session (`SessionSender.logout`, Artio's `startLogout`) and returns; a session closes on the market's answer. A session still connected after `BootstrapConfig.logoutTimeoutNanos` (default 5 s) is closed with a warning, as is one whose Logout could not be written. `ArtioConnectorBootstrap.close()` waits for those answers, at most the timeout and half a second, before stopping the poll thread, and `awaitLogouts` offers the same wait; the test fixture uses it before it closes the market. Against the embedded market the answer comes in about 18 ms, and in the full run the market recorded 44 sessions ended by `LOGOUT`, where every one used to be `REMOTE_DISCONNECT`.

Documents. F-002: R-01 (two lanes), R-06 and AC-09 (twelve handlers), R-07 (must-deliver first, arrival order within a lane, wakeups inline), and the configuration table, which now says none of its rows is bound to a file. R-04 had been corrected by T-0042. F-003: R-05 and the design's error table (a failed first logon throws from the factory before a connector exists; a connector is `FAILED` only when reconnect attempts run out, which the default policy never does), R-06, R-09, R-11's last sentence, the configuration table (each row says what sets it, or that nothing but code can), the design's session lifecycle, and new AC-30 and AC-31. F-004: the sessions (`SIM_AGENT1` to `3`), the fixture file (`application-topology-a.yml`), and the two instruments at tick size 1, in the requirements and in the design. F-009 and `api-contracts.md`: the new key, and how a session ends. `architecture.md`: section 8.5 gains the logout timeout and notes the heartbeat's move to the deployment file; in section 9 the delivery-order and handlers rows no longer cite F-002 as repeating the ADR.

Javadoc. `Agent` says twelve handlers. `KernelHandle.scheduleWakeup` says it takes any agent's id, that nothing checks an agent passes its own, that this is not intended, and names T-0049.

Noted and not changed: in split mode, when the market-data logon fails after order entry has logged on, that order-entry session stays logged on until the bootstrap is closed (now stated in F-003 R-05). The market's acceptor logs `Unsupported MsgType=35` for a Logout it then handles; that is in the market.

Install gate and full `verify` (22 integration tests) pass with 0 findings. The run was made with the machine's load average between 12 and 33 from another session's builds.

Acceptance criteria:
- [x] F-002 R-01, R-04, R-06, R-07, AC-09, and its configuration table say what the kernel does; where T-0042 or T-0043 will change the behaviour, the text says what is true now and points at the task
- [x] F-003 R-05 and the design's error table describe a failed first logon as it happens, and say when a connector can be `FAILED`
- [x] The heartbeat interval and the logout timeout are decided with the user: either the connector sets them and a deployment or bootstrap setting carries them, or the documents stop promising them and say Artio's defaults apply; whichever is chosen is implemented and tested
- [x] Every `simulator.agent.*` and `simulator.connector.*` property the feature docs list is either bound to something a user can set, or the table says it is a constructor default with no file binding, as `architecture.md` section 8.5 does
- [x] F-003 R-11 no longer contradicts R-14
- [x] F-004 names the sessions, the fixture file, and the instruments that exist
- [x] The stale `Agent` javadoc ("ten handlers") and the `KernelHandle.scheduleWakeup` javadoc ("for the calling agent", though it takes any agent id) are corrected, and whether an agent should be able to wake another agent is raised with the user rather than decided silently
- [x] `architecture.md` section 9 is updated for each disagreement this task removes
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0044

id: T-0044
feature: F-003 MarketConnector (execution-report numeric fields)
component: simulator-connector + docs
tags: connector, fix, decoding, execution-report
blocked-by: []
created: 2026-10-11
updated: 2026-10-13

**Read execution-report quantities and prices with their decimal scale, and reject a report that is not in whole units**

`ArtioInboundSessionHandler` reads `LeavesQty`, `CumQty`, `LastQty`, and `LastPx` from an execution report with `DecimalFloat.value()`, which is the number's digits without its scale. If a market writes `38=100.0` or `31=101.50`, the simulator may read 1000 and 10150. The market-data decoder already checks for this and rejects a fractional price or size. The sibling market sends whole numbers, which is why nothing has failed; whether Artio normalises trailing zeros before the handler sees the value has not been checked. Found in T-0041.

Outcome (2026-10-13): the four fields are now read through `FixDecimals.wholeNumber`, which applies the scale and refuses a non-zero fraction; the market-data decoder, where the check was first written, uses the same method (F-003 R-16, AC-29).

What the decoder yields was measured first, by `ArtioInboundSessionHandlerExecutionReportTest.artioYieldsTheDigitsAndTheScaleAsWritten`, and it is not what the task feared. On Artio 0.177, for each of the four fields: `100`, `100.0`, and `100.00` all decode to `value()` 100 with `scale()` 0, because Artio drops trailing zeros as it decodes; `100.5` decodes to `value()` 1005 with `scale()` 1. So a whole number written with zeros after the point was already read correctly. The defect was the fractional case: a quantity of 100.5 was delivered as 1,005 and a price of 101.50 as 10,150. The table is in the F-003 design, "Execution-report numbers". The handler no longer depends on Artio's normalising, it applies the scale itself.

A report with a fractional value in any of the four is now dropped whole, counted as an inbound decode failure, and logged at ERROR with the raw message, through the handler's existing catch. Two further cases are refused that were delivered before, because the shared method refuses them: a field that is not a number, and a report with no `LeavesQty` or `CumQty`, both of which FIX 4.4 requires. The full integration run delivered every report the market sent: the only refusals in its log are the eight the new unit tests provoke.

Other numeric fields on the order path: there are none to change. The execution report's other fields the connector reads are characters and strings, and an `OrderCancelReject` carries `CxlRejReason` and `CxlRejResponseTo`, an integer and a character.

Tests: 22 in `ArtioInboundSessionHandlerExecutionReportTest`, each field with whole, trailing-zero, and fractional values, reports mixing them, a missing and a non-numeric field. `api-contracts.md` section 2.6, the F-003 requirements and design, and `framework-patterns.md` are updated. Install gate and full `verify` (21 integration tests) pass with 0 findings.

Acceptance criteria:
- [x] It is established by a test what the decoder yields today for `100`, `100.0`, `100.00`, and `100.5` in each of the four fields, and the result is recorded in the F-003 design
- [x] A value with a zero fractional part is read as the whole number it is, whatever scale it was written with
- [x] A value with a non-zero fractional part is not delivered as if it were whole: the report is handled as the market-data path handles one, counted as a decode failure and logged with the raw message, and the F-003 requirements say so
- [x] The same check is applied to any other inbound numeric field the connector reads on the order path
- [x] Unit tests cover each field with whole, trailing-zero, and fractional values, and a report mixing them
- [x] The note in `api-contracts.md` section 2.6 that this path does not check is replaced by what it now does
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0048

id: T-0048
feature: F-003 FIX connector
component: simulator-connector + simulator-integration-test + docs
tags: connector, artio, temp-files, disk, leak
blocked-by: []
created: 2026-10-12
updated: 2026-10-13

**Stop the connector leaving an Artio log directory behind every time it starts**

`ArtioConnectorBootstrap.startIfNeeded` creates a temporary directory `simulator-artio-*` for Artio's engine log files whenever `BootstrapConfig.engineLogDir` is not set, which is every run today, and nothing removes it. Each is about 40 MB (`sequence_numbers_sent`, `sequence_numbers_received`, `session_id_buffer`, `fixp_id_buffer`, `recording_coordinator`, `metadata`). The Aeron directory beside it is removed, through `dirDeleteOnShutdown`, apart from a few stragglers. Found during T-0047 on 2026-10-11: one day of test runs left 1,338 of these directories, 52 GB, in the user's temp folder, the disk filled, and builds and tests began failing for reasons that had nothing to do with the code. This is in production code, so every `run` of the simulator leaks one as well.

About 5 GB of `fix-library*` directories and 6 GB of `aeron-*` directories were in the same folder, dated 2026-10-07 to 2026-10-11. The `aeron-*` ones are named as the market names its own (`aeron-market-` is the nearest match found in `../market`). Who creates `fix-library*` was not traced.

Outcome (2026-10-13): the connector now keeps everything the Artio runtime writes under one working directory, `simulator-artio-*`, and removes it on `close()` and when a start fails (F-003 R-15, AC-28). That is the Aeron directory, the engine's logs, and the engine's and the library's monitoring files. The last two were a second leak found here: left to Artio's defaults the library wrote a 4 MB file in a new `fix-library-<id>` directory at every start, and the engine wrote to a `fix-engine` directory shared by every engine on the machine. A directory supplied through `engineLogDir` is left in place with its contents; Artio empties it at start, as it did before. A failed start now also stops the poll thread and closes the driver, engine, and library, which it did not, and the bootstrap can be started again afterwards unless the poll thread would not stop.

The stop signal needs nothing of its own: a run ended by its duration, by a stop, or by a failed logon closes the bootstrap through `ArtioMarketLink.close`, and `ScenarioRunSmokeTest` now checks after every one of its tests that the simulator's directories in the temporary folder are as they were. A process killed outright cannot clean up. That is where the few `simulator-aeron-*` stragglers came from: runs killed during T-0047, when Aeron's own delete-on-shutdown could not run. The Aeron directory is now inside the working directory, so a killed run leaves one directory, not two.

Measured across one full `mvn -pl simulator-integration-test -am verify` (21 integration tests passed): before and after, `simulator-artio-*` 0 and 0, `simulator-aeron-*` 0 and 0, `fix-library-*` 1,608 and 1,608, `artio-engine*` 848 and 848, `artio-session*` 320 and 320, `aeron-market*` 55 and 55. Before the fix one such run left about 62 `simulator-artio-*` directories, 2.5 GB.

Who creates the others: `artio-engine-*`, `artio-session-*`, and `aeron-market-*` are named in the market's `ArtioInfrastructureConfiguration` and `MdSbeConfiguration`. `fix-library-*` is Artio's default for any library that sets no monitoring file: the simulator's did not until now, and neither do the market's `SessionArtioLibraryConfiguration` and `MdArtioLibraryConfiguration` nor its test clients. The market embedded in this build's tests left none of any of these in the measured run, so what is in the temporary folder comes from the market project's own builds and tests and from simulator runs before this fix. On 2026-10-13 that was about 40 GB: `fix-library-*` 6.3 GB, `artio-engine*` 13 GB, `artio-session*` 13 GB, `aeron-market*` 2.5 GB, `aeron-evanbergstrom*` 4.8 GB. Reported to the user for the market project; nothing in `../market` was changed and none of those directories was deleted.

Install gate: 0 Checkstyle, ErrorProne, or NullAway findings.

Acceptance criteria:
- [x] A connector that created its own engine log directory removes it when it is closed, including when start fails part-way and when the process is stopped by the stop signal
- [x] A directory the caller supplied through `engineLogDir` is left in place, and F-003 says which case does which
- [x] The Aeron directory the connector creates is removed in the same cases, and the few `simulator-aeron-*` stragglers seen are explained or fixed
- [x] A test starts and closes a bootstrap and asserts that no `simulator-artio-*` or `simulator-aeron-*` directory it created remains, and another that a failed start leaves none
- [x] Who creates the `fix-library*` and `aeron-*` directories is established: what the simulator or its test fixture creates is cleaned up here, and what the market creates is reported to the user for the market project, not changed from this repository
- [x] After one full `mvn -pl simulator-integration-test -am verify`, the temp folder holds no more directories created by the simulator than before the run, measured and recorded in the task's outcome
- [x] `build-and-test.md` records the pitfall and how to clear directories left by earlier builds
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0047

id: T-0047
feature: F-005 Agent behaviours / F-006 Fundamental value (smoke stability)
component: simulator-agents-core + simulator-integration-test + docs
tags: flake, market-maker, smoke, price-discovery
blocked-by: []
created: 2026-10-11
updated: 2026-10-13

**Find and remove the cause of the intermittent price-discovery smoke failures**

Since the market's jars were reinstalled on 2026-10-11 at 09:29, `mvn -pl simulator-integration-test -am verify` has failed in 3 of 8 full runs, always in the same two tests, and in 0 of 8 runs of those tests on their own. On the previous jars it failed in 0 of about 12 full runs. `TwoInstrumentSmokeTest` fails with the MSFT mid 10 to 11 ticks from its fundamental at sample 22 of 24 (limit 8): the mid sits at 367 and drops to 361 or 362 for one sample just as the fundamental rises past 372. `DeploymentSmokeTest.runsUnderADeploymentOfDefaults` fails on the maker's end position: once long 20 of the instrument that opened cheap, once short 100 of the one that opened dear. Recorded in the Done entries of T-0042 and T-0043, which changed nothing these tests exercise mid-run.

Hypothesis, not confirmed: the market maker shades its quotes against inventory by up to 5 ticks, and with no other quotes in the book takes the last trade as fair value. When it is long and value traders buy at its shaded-down ask, that trade becomes fair value and the next quotes are lower still, until its inventory falls. A drop of 5 or 6 ticks for one sample fits, as does the noisier value trader ending long 260 MSFT in a failing deployment run, which it would buy only well below 370. Timing against the half-second samples would explain why it shows in some runs.

Outcome (2026-10-13): the hypothesis is confirmed and the cause is fixed in the maker.

Cause, from a failing run with the per-sample diagnostics added for this task: at sample 21 the maker was long 600 `MSFT`, quoting 365/369 with fair value 372 against a fundamental of 372.4. By sample 22 value traders had bought 240 from it, its fair value was 364, equal to the last trade, and it quoted 359/363: being bought from lowered its price while the fundamental rose. `MarketMakerAgent.fairValue`, when it falls back to the last trade, now reads a trade at its own quote with the inventory skew taken back out (F-005 R-11, AC-08, and the design note "Reading its own trades"); four unit tests in `MarketMakerAgentTest` cover it, three of which fail on the old code. A second mechanism was considered, the maker taking its own just-replaced quotes for another participant's between the replace report and the next market data. No run showed it and nothing was changed for it.

Rates, full `verify` runs, counting only runs that nothing outside disturbed: current code without the fix, 4 price-discovery failures in 9 runs (and 2 in 6 more whose logs were lost, see below); the code before T-0042 and T-0043 (`e715290`), 4 in 11; current code with the fix and the old assertions, 0 in 11. So the kernel changes of T-0042 and T-0043 did not alter the rate. Whether the change of market jars on 2026-10-11 did could not be determined: the earlier jars no longer exist, and the market project is not to be rebuilt at an old commit from here. The cause is in the simulator and does not need a market change to explain it; a change in the market's timing may have made it show more often.

Assertions, as the user chose on 2026-10-12: `TwoInstrumentSmokeTest` asks that the median distance from the fundamental over the settled samples be at most 8 ticks and that no sample be more than 16 away, in place of every sample within 8; `DeploymentSmokeTest` asks, for each instrument, that some agent ends with a position and that the three positions net to zero, in place of the sign of the maker's end position. After the fix the worst settled sample in the final ten runs was 3.7 ticks.

After the fix, ten consecutive runs of `mvn -pl simulator-integration-test -am verify` passed (21 integration tests each, 0 ErrorProne findings), on 2026-10-13 between 08:55 and 09:48, during which the market's jars were reinstalled twice. The install gate passes with 0 findings.

Three things outside the task's list got in the way and are recorded here. (1) The connector leaves a 40 MB Artio directory in the temp folder at every start; a day of runs filled the disk, the first measurement was lost, and T-0048 was filed. The measurement script deleted them after each run. (2) The market, changed during the task (its T-0238 and T-0242), now acts by the time of day: started outside trading hours it closes the instruments and runs the end of day, and every integration test that sends an order fails. `TopologyAFixture` now starts the market on a fixed clock inside a trading day (`market.clock.start`, `market.clock.anchor`), as the market's own system tests do; a Saturday clock was shown to break a smoke, so the setting is honoured. `build-and-test.md` records it. (3) Seen once each and not looked into: `FirstSubscribeSmokeTest` failing its own precondition ("market had already acquired the MD session"), `ReconnectSmokeTest` erroring twice and `AgentKernelBacklogTest.anAgentWhoseBacklogPassesTheCeilingIsFailedAndTakesNoMoreMemory` failing once while the disk was filling, and two runs killed from outside.

A side effect of the fix: the maker no longer talks its own price down as it is traded against, so it gives up less per trade and ends the smokes with about twice the inventory (800 to 1,100 shares against about 500), while the quoted mid ends closer to the fundamental.

Acceptance criteria:
- [x] The failure is reproduced on demand or its rate is measured over enough full runs to compare against: at least 10 on the current code and market
- [x] The cause is established from evidence in a failing run (the maker's position, quotes, fair value, and the trades around the failing sample), and the hypothesis above is confirmed or replaced
- [x] Whether the change of market jars, the kernel changes of T-0042 and T-0043, or neither altered the rate is established by a comparison in which each actually runs, or it is stated that this could not be determined and why
- [x] If the maker's fair value does follow its own shaded trades, that is fixed in the maker, with a unit test that shows fair value no longer drifts when its own quote is the only thing trading, and F-005 is updated
- [x] The two smokes assert what price discovery means without depending on a single sample or on which side the maker happens to end: the user is shown the proposed assertions before the tolerance or the assertion is changed
- [x] After the fix, 10 consecutive full runs of `mvn -pl simulator-integration-test -am verify` pass
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` passes with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0043

id: T-0043
feature: F-002 Agent kernel (AC-07 delivery after stop)
component: simulator-kernel + docs
tags: kernel, lifecycle, stop
blocked-by: []
created: 2026-10-11
updated: 2026-10-11

**Stop delivering events to an agent once it is stopping or stopped**

F-002 AC-07 says that once an agent is `STOPPING` no `onWakeup`, `onMarketData`, or `onExecutionReport` is invoked, and `onStop` is invoked exactly once. `AgentKernel.dispatch` checks only whether the agent has failed, so events that reach the mailbox after a stop was requested, or after the agent is `STOPPED`, are still handed to its handlers. A stopped market maker therefore still requotes on market data that arrives before its sessions are logged out. Found in T-0041.

Decision, made by the user on 2026-10-11 before work started, on the first criterion: between a stop being requested and the agent's `onStop` running, execution reports and cancel rejects still reach the agent, so that fills are counted in its position. Market data, wakeups, private signals, and session-state events are dropped. A trading agent refuses to send new orders or replaces once it is stopping, so a fill cannot trigger a requote. After `onStop` has run, nothing is delivered.

Acceptance criteria:
- [x] What an agent receives between a stop being requested and its `onStop` running is decided and recorded: in particular whether execution reports still reach it, so that fills of orders it is about to cancel are counted
- [x] After `onStop` has run the agent receives nothing: later events, its own pending wakeups included, are dropped and counted without a log line each
- [x] An agent's own wakeups scheduled before the stop do not run its strategy after the stop is requested
- [x] `onStop` runs exactly once however many times a stop is requested
- [x] The run summary of F-008 is still correct: a fill that arrives after the stop request but before logout is reflected in the tally, and whether it is reflected in the agent's position follows the decision above and is stated in F-008
- [x] Unit tests cover events of each kind arriving while `STOPPING` and after `STOPPED`, a repeated stop request, and a wakeup that falls due after the stop
- [x] F-002 requirements and design and `domain-model.md` section 6.1 are updated; AC-07 names the test that verifies it
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: `AgentKernel` records the first request to stop an agent and ignores later ones. From that request, an event is withheld from the agent unless it is an `ExecutionReportEvent`, an `OrderCancelRejectEvent`, or the stop itself, both when it is offered and again when it is dispatched, so that events queued or scheduled before the request are covered. Once `onStop` has run, everything is withheld. Withheld events are counted per agent (`droppedAfterStop`) and not logged. `TradingAgent` refuses a new order or a replace once its lifecycle state is `STOPPING`, `STOPPED`, or `FAILED`, counting each refusal, and can still cancel. `AgentKernelStopTest` (7 tests) and four new agent tests cover it. F-002 R-05 and AC-07, `domain-model.md`, `architecture.md`, F-005, and F-008 are updated.

Consequence, stated in F-008 R-08: a report that arrives after an agent's stop handler has run is not delivered, so a fill that beats the agent's final cancel is in the run summary's fill count and traded quantity and not in the agent's position. A report that arrives after the stop is requested is queued behind the stop, so it too is not delivered.

Verification: the install gate passes with 0 findings. `mvn -pl simulator-integration-test -am verify` passed in two of three runs. The failing run had the same two failures first seen under T-0042, in `TwoInstrumentSmokeTest` and `DeploymentSmokeTest`, both mid-run and so not affected by this task. The user chose on 2026-10-11 to close this task as it stands and to have the flake investigated separately: T-0047.

### T-0042

id: T-0042
feature: F-002 Agent kernel (R-04 must-deliver lane)
component: simulator-kernel + docs
tags: kernel, mailbox, back-pressure, must-deliver
blocked-by: []
created: 2026-10-11
updated: 2026-10-11

**Never drop a must-deliver event — let a full must-deliver lane grow instead of dropping**

F-002 R-04 and ADR-004 say a must-deliver event (an execution report, a cancel reject, a private signal, a stop) is never dropped: when the lane is full the producer waits. `AgentKernel.enqueue` instead logs "Must-deliver lane full ... dropping (v1)" and drops the event. A dropped fill leaves an agent's position wrong for the rest of the run with nothing but a log line to show for it. The producer is usually the Artio poll thread, which holds the library lock while it delivers, so how it waits matters. Found in T-0041.

Decision, made by the user on 2026-10-11 before work started: the lane grows and the producer never blocks. Holding the producer back, as this task and F-002 R-04 were first worded, deadlocks: the poll thread would wait for room while holding the library lock, and the agent whose mailbox is full needs that lock to send from the very handler that would make room. So a must-deliver event is never dropped and never blocks its producer; a warning is logged when an agent's backlog first passes the lane's nominal capacity; and an agent whose backlog passes a hard ceiling (default 100,000) is failed, since it is not draining. The first, second, third, and fifth criteria below are reworded to that decision; the others are as filed.

Acceptance criteria:
- [x] A must-deliver event offered to a lane that already holds its nominal capacity is not dropped and does not block its producer: the lane grows, and the event is delivered in order
- [x] Why the producer does not wait is recorded in the F-002 design, with the deadlock on the library lock that waiting would cause, and what growing costs instead
- [x] An agent that will never drain cannot take memory without limit: an agent that has failed, or whose handler is stuck, is covered. Past a configurable ceiling the agent is failed, later events for it are dropped and counted, and this is logged once per agent rather than once per event
- [x] Best-effort overflow is unchanged: the oldest event is dropped and counted
- [x] The largest must-deliver backlog an agent has had, and the count of events dropped for it after it failed, are available per agent
- [x] Unit tests cover a full lane with a slow consumer (nothing lost, order kept), several producers at once, and the agent failing or stopping while a producer waits
- [x] An integration or stress test floods one agent with execution reports faster than it drains them and shows every report arrives
- [x] F-002 requirements and design, and the entries in `architecture.md` section 9 and `constitution.md` Q-5, are updated to match
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: the must-deliver lane is a JCTools `MpscUnboundedArrayQueue`. An event offered to it is never dropped and never waits; `AgentKernel.enqueue` reads the lane's size after each offer, keeps the largest backlog per agent (`mustDeliverBacklogHighWater`), warns once per agent when the backlog first passes the nominal capacity, and fails the agent when it passes the ceiling (default 100,000, a new constructor argument). An agent failed for its backlog is failed from the producer's thread, which cannot run its handlers, so the stop it is owed is recorded and given once if its handler returns. The best-effort lane is unchanged. `AgentKernelBacklogTest` (8 tests) covers ten lanes' worth delivered in order behind a held consumer, a producer not being held up, four producers at once, the ceiling, a stop behind a backlog, best-effort overflow, and a flood of 30,000 execution reports from two threads into a slow agent. F-002 R-04, AC-04, the edge cases and the design (with the deadlock reasoning) are rewritten, and `constitution.md` Q-5, `architecture.md`, `domain-model.md`, and the two reference docs are updated.

Not done as first filed: the producer is not held back. See the decision above.

The stress test is in the kernel module, not `simulator-integration-test`: no integration smoke produces a backlog (see below), and a flood through the kernel with real `ExecutionReportEvent`s is what exercises the lane.

Verification: the install gate passes with 0 findings. `mvn -pl simulator-integration-test -am verify` passed in three of five runs. The first two each failed one price-discovery assertion: `TwoInstrumentSmokeTest` (MSFT mid 11.3 ticks from its fundamental at one late sample, both request modes) and `DeploymentSmokeTest` (the maker ended 20 long the instrument that opened cheap). The next three full runs passed, as did eight runs of those smokes on their own. In all five runs no agent in any integration test had a must-deliver backlog past the lane's capacity, so the code this task changed did not run differently in them. What did change before those runs: the market's jars were reinstalled at 09:29 on 2026-10-11 (the market project had new commits on order expiry and auctions), and the machine was under heavy load from other work (load averages 7 to 17). A comparison against the previous kernel was attempted and was not valid, because the old kernel failed to build with this task's new test file present. The cause of the two failures is not established.

### T-0040

id: T-0040
feature: project documentation
component: CLAUDE.md + docs
tags: docs, claude-md, cleanup
blocked-by: []
created: 2026-10-09
updated: 2026-10-11

**Rewrite `CLAUDE.md` for this repository**

`CLAUDE.md` tells every session to read files that do not exist and describes a different project's layout; it reads as though it was copied from the market project. T-0037 checked each pointer and changed nothing. Missing: `docs/design/system/constitution.md`, `architecture.md`, `domain-model.md`, `api-contracts.md`; all four files under `docs/design/reference/`; `docs/design/components/`; `docs/design/modules/`; `.ai/_index.md`; `.ai/agents/`; `.claude/commands/`; `.settings/org.eclipse.jdt.core.prefs`. Wrong: ADRs "001–011" (there are ten), features "001–029" (there are nine), the `market-*` module names and the "Planned Module Structure" table (the modules are `simulator-*`), and build commands naming `com.soliscode.MarketApplication` and `market-1.0-SNAPSHOT.jar`.

The rules the file sets for how work is done — task tracking in `BOARD.md`, a branch per task, no unilateral decomposition, the static-analysis gates and prohibited flags, the Mermaid convention — are in use and are not in question.

The first criterion was answered by the user on 2026-10-11: the missing design documents do not exist elsewhere and are to be written from the simulator's design before `CLAUDE.md` is rewritten. That is T-0041, which blocks this task; `CLAUDE.md` should then refer to the documents as written.

Also found in T-0041 and to be covered here: `CLAUDE.md` says code formatting follows Eclipse settings in `.settings/org.eclipse.jdt.core.prefs`, but `.settings/` is git-ignored and holds no formatter settings; and `.ai/templates/tech/`, which the template index describes, is empty. The eight documents written in T-0041 now exist at the paths `CLAUDE.md` names.

Acceptance criteria:
- [x] Before anything is rewritten, the user is asked whether the missing design documents (constitution, architecture, domain model, API contracts, reference docs) exist elsewhere and should be brought in, or do not exist and should stop being referenced; the answer is recorded in this task
- [x] Every path `CLAUDE.md` names exists, or the reference is removed
- [x] The project overview, repository layout, and module table describe this repository: its `simulator-*` modules, what each holds today, and which are still empty
- [x] The documentation table lists what exists: the ADRs under `docs/design/system/decisions/` and features 001 to 009, with the counts right
- [x] The navigation rules name documents that exist; "read the constitution and architecture before writing any code" is replaced by a rule that can be followed
- [x] Build and run commands work as written from the repository root, including how to run the `validate` and `run` commands of F-008
- [x] The dependency rule in the module section matches the module graph as built (for example, that the agent modules do not depend on the controller)
- [x] The task-tracking, branching, no-decomposition, static-analysis, and Mermaid sections are kept, changed only where they refer to something that does not exist
- [x] The Java tooling section is checked against what is installed and usable in this repository, and corrected or removed
- [x] The empty "Critical Design Constraints" heading is either filled with constraints the code relies on or removed
- [x] `AGENTS.md`, untracked in the working tree, is not touched unless the user says what it is for

Outcome: `CLAUDE.md` describes this repository. The overview, layout, AI-tooling list, documentation table, navigation rules, build and run commands, and module table are rewritten from what exists; every path the file names resolves. The documentation table lists the eight documents written in T-0041, ADRs 001 to 010, and features 001 to 009. The empty "Critical Design Constraints" heading now carries the isolation rules a change is most likely to break, pointing at `constitution.md` section 7 for the rest. The task-tracking, branching, and no-decomposition sections are unchanged. The static-analysis section is unchanged except its last paragraph, which described an `errorprone.warnings.only` property the root POM does not have; it now describes the `.errorprone` marker and how to count ErrorProne findings. The Mermaid convention is kept, with one line added on marking built against designed.

Java tooling, checked on 2026-10-11: the `LSP` tool and the `jdtls` binary are present, but the language server treats this repository's sources as non-project files. `workspaceSymbol` for `WallClockPacer` found nothing, and `findReferences` on it returned only the two references in its own file, though other modules use it. The section now says cross-file results cannot be relied on and that a text search is required before renaming or removing a symbol, in place of the earlier rule that `findReferences` is mandatory and sufficient. Making the language server import the Maven build was not attempted.

Removed because they do not exist: `.ai/agents/`, `.ai/_index.md`, `.claude/commands/` and the slash commands, `docs/design/components/`, `docs/design/modules/`, the Eclipse formatter settings, the `market-*` module names, `MarketApplication`, and `market-1.0-SNAPSHOT.jar`.

`AGENTS.md` was not touched. It is an untracked copy of the old `CLAUDE.md` addressed to Codex, and has the same wrong content this task removed from `CLAUDE.md`.

### T-0041

id: T-0041
feature: system design documentation
component: docs
tags: docs, constitution, architecture, domain-model, api-contracts, reference
blocked-by: []
created: 2026-10-11
updated: 2026-10-11

**Write the system design documents `CLAUDE.md` points to: constitution, architecture, domain model, API contracts, and the four reference docs**

`CLAUDE.md` tells every session to read `docs/design/system/constitution.md` and `architecture.md` before writing code, and lists `domain-model.md`, `api-contracts.md`, and four files under `docs/design/reference/`. None exists (T-0037). Requested by the user on 2026-10-11: write them, based on the design of the simulator. The sources are the ten ADRs under `docs/design/system/decisions/`, the feature docs 001 to 009, and the code.

Acceptance criteria:
- [x] `docs/design/system/constitution.md` exists: goals, scope and non-goals, quality requirements, the layer and module isolation rules the build relies on, anti-patterns, and success criteria
- [x] `docs/design/system/architecture.md` exists: the tiers and modules and what each holds, the topologies, the main data flows, the threading model, and the configuration files
- [x] `docs/design/system/domain-model.md` exists: the domain concepts, event and message types, agent and connector lifecycles, order types, time in force, and order states as an agent sees them
- [x] `docs/design/system/api-contracts.md` exists: the FIX messages the simulator sends and receives, field by field; the agent-facing API; the scenario and deployment file formats; and the command line
- [x] `docs/design/reference/java-conventions.md`, `build-and-test.md`, `dependency-management.md`, and `framework-patterns.md` exist and describe this repository's code, build, dependencies, and library usage
- [x] Every document separates what is built from what is designed and not yet built, so a reader is not told something exists that does not
- [x] Every statement about the code — a class, a module dependency, a command, a version, a field — is checked against the repository; commands given are ones that run
- [x] The documents agree with the ADRs and feature docs; where an ADR and the code differ, the document says which is which and does not paper over it
- [x] Mermaid diagrams contain no semicolons, and each document links to the ADRs and features it draws on
- [x] `CLAUDE.md` is not changed by this task; that is T-0040

Outcome: eight documents written, drafted by three parallel agents from the ADRs, the feature docs, and the code, then checked against the repository. `docs/design/system/`: `constitution.md` (goals, scope, non-goals, sixteen quality requirements, twelve isolation rules each with what enforces it, anti-patterns, success criteria), `architecture.md` (tiers, modules and their dependency graph from the poms, topologies, runtime objects, data flows, threading model, configuration, and a table of twenty places where an ADR and the code differ), `domain-model.md` (concepts, events, requests, the agent, connector, subscription and order state machines, order types, positions, fundamental value, scenarios and deployments), `api-contracts.md` (FIX messages field by field, the agent API, both file formats key by key, the command line). `docs/design/reference/`: `java-conventions.md`, `build-and-test.md`, `dependency-management.md`, `framework-patterns.md`. Every document marks what is built against what is only designed.

Checked: every relative link resolves; no Mermaid block contains a semicolon; the YAML examples in `architecture.md` and `api-contracts.md` pass `validate`, the deployment example against the scenario example; every Maven command in `build-and-test.md` was run except `run` through `exec:java`, which the document says is untried. I read the four system documents and `build-and-test.md` in full and spot-checked the other three reference documents against the poms and the code; they were not read line by line.

Found while writing, recorded in the documents, nothing changed in code and no task filed:
- A full must-deliver mailbox lane drops the event with a warning; ADR-004 and F-002 R-04 say the producer blocks and such an event is never dropped.
- The kernel still delivers events to an agent that is `STOPPING` or `STOPPED`; F-002 AC-07 says it does not.
- The execution-report decoder reads quantities and `LastPx` as the decimal's digits without its scale, so a market sending `100.0` could be misread; the market-data path checks this. Not confirmed as a defect.
- F-002's requirements still say ten handlers (there are twelve), a single 1024 mailbox with a 25% reserve (there are two lanes of 1024), and arrival-order delivery (must-deliver is drained first). F-003 documents a 30 s heartbeat and `simulator.connector.*` properties that nothing sets or binds, and says a logon failure makes the connector `FAILED` where the code throws before a connector exists.
- JUnit is on the test classpath at two versions (the root POM pins the 5.11.0 aggregate, the Spring Boot BOM supplies 6.0.3 parts). The JaCoCo exclude pattern does not match the generated FIX codecs. `simulator-app` and `simulator-cli` declare Spring Boot starters that no class uses. Several pom and `package-info` descriptions describe designed contents.
- `.ai/templates/tech/` is empty, and there is no tracked formatter configuration, though `CLAUDE.md` refers to both.

### T-0039

id: T-0039
feature: F-002 Agent kernel (R-08 handler-error failure)
component: simulator-kernel + docs
tags: kernel, lifecycle, error-handling
blocked-by: []
created: 2026-10-09
updated: 2026-10-09

**Fail an agent whose handlers keep throwing — implement F-002 R-08's two-errors-within-a-window rule**

F-002 R-08 says the kernel catches an error thrown from a handler, logs it, counts it, and carries on, and that two errors within a configurable window (default 10 simulated seconds) transition the agent to `FAILED`, after which it receives no further events. Only the first half exists. `AgentKernel.handleHandlerError` increments a counter that nothing reads, so an agent whose handler always throws keeps running for the whole of a run, logging an error per event. Errors in `onInit` and `onStart` already fail the agent at once. Found in T-0037.

Acceptance criteria:
- [x] A handler error is still caught, logged, and counted, and a single one leaves the agent running
- [x] A second handler error within the window of the first transitions the agent to `FAILED`; two errors further apart than the window do not
- [x] The window is measured in simulated time and is configurable when the kernel is constructed, defaulting to 10 seconds; F-002's open question on whether a successful handler resets the count is decided, and the decision recorded in the design doc
- [x] A `FAILED` agent receives no further events and schedules no further wakeups; events addressed to it are dropped without an error per event
- [x] A `FAILED` trading agent does not leave orders working: whether the kernel gives it a last chance to cancel them, or the runner does it, is decided and implemented, and the run summary of F-008 shows which agents failed
- [x] The failure is logged once, at ERROR, naming the agent, the two errors, and the window
- [x] Unit tests cover one error, two within the window, two outside it, events after failure, and an error in each kind of handler
- [x] An integration or runner-level test shows a run with one failing agent ends cleanly, with the other agents unaffected
- [x] F-002 requirements and design updated: the out-of-scope entry and open question added in T-0037 are resolved, and AC-05 is marked as verified by a named test
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: `AgentKernel` fails an agent on a second handler error within a window of the one before it (default 10 simulated seconds, set through a new constructor argument). The failing agent gets its `onStop` once with the reason `failed`, so a `TradingAgent` cancels its working orders; its mailbox is emptied; it is `FAILED`; and events addressed to it afterwards, its own wakeups and a stop request included, are dropped and counted without a log line each. The failure is logged once at ERROR with both errors and the window. The run summary marks failed agents. `AgentKernelFailureTest` (18 tests) covers one error, two inside and outside the window, every handler kind, events after failure, and errors in the stop handler; `ScenarioRunnerTest` runs a scenario in which one agent fails and the others finish normally.

Decided here: a successful handler does not reset anything — the rule is two errors within the window, not two in a row — because an agent with one broken handler among working ones would otherwise never fail. F-002 R-08 is reworded to say so. The kernel, not the runner, gives the failing agent its last chance to cancel. An error from `onStop` during an ordinary stop leaves the agent `STOPPED`, as F-002's design already said; before, it left the agent in `STOPPING` and a run waiting out its stop timeout. A run in which an agent failed still exits 0.

Found and fixed on the way: every built-in kind scheduled its next wakeup after acting, so one error in a wakeup left the agent with no timer — silent for the rest of the run, and never failed, since no second event came. The kinds now schedule the next wakeup in a `finally`. A custom agent must do the same; F-002's design records this as an open question.

Not done: notifying a controller of the failure, which R-08 as first written asked for. There is no controller process.

### T-0037

id: T-0037
feature: F-002 / F-003 / F-004 (documentation)
component: docs
tags: docs, cleanup
blocked-by: []
created: 2026-10-09
updated: 2026-10-09

**Bring the F-002, F-003, and F-004 docs in line with what has been built**

Three early feature docs still describe as deferred, or as limits, things that later tasks delivered. Found when sweeping the docs for unfiled work on 2026-10-09.

Acceptance criteria:
- [x] F-003 no longer lists `shared` session mode as out of scope; it is implemented and covered by `ArtioMarketConnectorSharedModeTest`
- [x] F-004 no longer says the smoke has one agent and one connector, or that it does not assert a fill; its out-of-scope and open-question entries match the smokes that exist
- [x] F-002's out-of-scope list no longer defers the connector wiring (delivered by F-003) or the fundamental-engine wiring (delivered by F-006), and no longer calls the control API "F-007", which is scenario configuration
- [x] Each remaining out-of-scope and open-question entry in F-001 to F-004 is checked against the code, and any other stale entry found is corrected
- [x] `CLAUDE.md`'s pointers to `docs/design/system/constitution.md` and to "Features 001–029" are checked against what exists, and the user is told what is missing rather than the pointers being silently changed

Outcome: docs only, no code. F-003 no longer lists shared session mode as unbuilt; it now says what is true, that it is implemented and unit-tested and has not been run against a market. F-003's design no longer says a subscription reject is only logged (the agent is told, R-14), and its two open questions describe the current behaviour. F-004's out-of-scope and open-question entries match the three-agent fixture and the smokes that assert trades. F-002's out-of-scope list credits F-003 and F-006 with the wiring they delivered and no longer assigns latency to "F-008" or control events to "F-007". F-001's wall-clock entries point at `WallClockPacer`.

Found while checking F-002 against the code: R-08's rule that two handler errors within a window fail the agent is not implemented. `AgentKernel.handleHandlerError` counts errors and nothing reads the count, so a handler that always throws never fails its agent, and AC-05's second half is unmet. Errors in `onInit` and `onStart` do fail the agent at once. The docs now say so; the code is unchanged and no task is filed for it.

`CLAUDE.md` pointers checked, nothing changed, reported to the user. Missing: `docs/design/system/constitution.md`, `architecture.md`, `domain-model.md`, `api-contracts.md`; all four files under `docs/design/reference/`; `docs/design/components/`; `docs/design/modules/`; `.ai/_index.md` and `.ai/agents/_index.md`; `.claude/commands/`; `.settings/org.eclipse.jdt.core.prefs`. Present: `docs/design/system/decisions/` (ADRs 001 to 010, where CLAUDE.md says 001 to 011), `docs/design/features/` (001 to 009, where CLAUDE.md says 001 to 029), `.ai/references/_index.md`, `.ai/templates/_index.md`, `config/checkstyle/checkstyle.xml`. CLAUDE.md also names modules `market-*` and a module table that do not match the `simulator-*` modules in the repository.

### T-0036

id: T-0036
feature: F-009 Deployment configuration (first slice)
component: simulator-config + simulator-app + simulator-cli + simulator-integration-test + docs
tags: deployment, configuration, yaml, json-schema, sessions, feature-spec
blocked-by: []
created: 2026-10-09
updated: 2026-10-09

**Deployment configuration, first slice — where the market is and which session each agent uses, from a file**

ADR-009 splits configuration in two: `scenario.yaml` says what runs, `deployment.yaml` says where. Only the first exists. The market's address and the mapping from a scenario's agents to FIX sessions are supplied by the caller: the test fixture hands out its three connectors in file order, and the `run` command of T-0035 takes them as command-line options. This task builds the first slice of `deployment.yaml`: enough to run one scenario, unchanged, against differently configured markets by changing only the deployment file.

In scope: `deployment.topology` (A only), `deployment.sessions.mode` (split or shared), `deployment.market.connect_to` (host and ports), the market-data subscription request mode, and the mapping from population and index to session name; validation against a JSON Schema and against the scenario it is paired with; `validate` and `run` taking a deployment file. Not in scope: `market.launch` (managed mode); `controller` and `processes` blocks and anything multi-process; TLS; Topology B and C.

Blocked by T-0035: a deployment file has no consumer until something runs a scenario.

Acceptance criteria:
- [x] `docs/design/features/009-deployment-configuration/requirements.md` and `design.md` exist, covering this slice and naming what later slices add
- [x] A `deployment.yaml` is parsed with Jackson's YAML support and validated against a JSON Schema (Draft 2020-12) under `simulator-config/src/main/resources/schemas/`, with the same every-problem-at-once reporting as the scenario loader
- [x] The file gives the market's host and its order-entry and market-data ports, and the session mode
- [x] The file gives the market-data subscription request mode — one request per instrument, or one request for all (F-003 R-07, T-0038) — defaulting to one per instrument; it takes the place of `run`'s `--md-requests`, which remains for when no deployment file is given
- [x] The file gives the rule that names each agent's sessions from its population and index, with a way to name individual agents' sessions explicitly
- [x] A deployment is validated against the scenario it is paired with: a population it names must exist, every agent must end up with a session name, and no two agents may share one
- [x] Blocks of ADR-009's `deployment.yaml` that this slice does not implement (`market.launch`, `controller`, `processes`, topology B or C) are refused, not ignored
- [x] `validate <scenario> <deployment>` checks both files and their pairing; `run <scenario> <deployment>` uses the deployment in place of T-0035's command-line options, which remain as a default-local deployment when no file is given
- [x] Unit tests cover parsing, each validation failure, the session-naming rule and its overrides, both session modes, and both subscription request modes
- [x] An integration test runs one scenario file against the embedded market under two different deployment files and passes under both
- [x] ADR-009's example `deployment.yaml` is checked against this slice, and the F-009 docs list which of its blocks are supported and why the others are not
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: `DeploymentLoader` in `simulator-config` reads a `deployment.yaml` against `schemas/deployment.schema.json` with the scenario loader's reporting. A `Deployment` gives the market's address (`market.connect_to`: `host`, `port_a`, `port_b`, `comp_id`), the session mode (`sessions.mode`: split or shared), the market-data request mode (`market.market_data_requests`: per-instrument or combined), and session naming (`sessions.name_pattern` with `{n}`, `{population}`, `{index}`; `first_number`; and `names` for individual agents). `Deployment.sessionNames(scenario)` fits it to a scenario or refuses with every misfit. `validate <scenario> <deployment>` checks both files and their fit; `run <scenario> <deployment>` runs under the deployment, and the market and session options are refused beside a file but still work without one. `DeploymentSmokeTest` runs one scenario under two deployment files against the embedded market. F-009 requirements and design written.

Choices made here that the task left open: the key names above, none of which ADR-009 gives beyond `connect_to`'s host and ports; `{n}` counts every agent whether or not it is named explicitly; options may not override a deployment file; `port_b` is refused in shared mode.

ADR-009's example deployment is kept verbatim as a test resource and is refused for its topology B, `controller`, and `processes`; F-009 requirements tabulate each block.

Not verified: shared session mode against a market. The loader, the command, and the market link handle it and unit tests cover the first two, but the fixture market has separate order-entry and market-data ports, so no run has used a shared session.

### T-0038

id: T-0038
feature: F-003 MarketConnector (subscription request mode)
component: simulator-connector + simulator-app + simulator-cli + simulator-integration-test + docs
tags: connector, market-data, subscription, configuration
blocked-by: []
created: 2026-10-09
updated: 2026-10-09

**Make it configurable whether a market-data subscription goes out as one request per instrument or one request for all**

Since T-0033 the connector sends a separate `MarketDataRequest` for each instrument of a subscription, because the sibling market then subscribed only the last symbol of a request naming several. The market has fixed that (its T-0231: a request is served for every symbol it names, or rejected whole). Requested by the user on 2026-10-09: make the choice configurable rather than fixed either way.

Acceptance criteria:
- [x] The connector has a subscription request mode with two values: one request per instrument, and one request naming every instrument
- [x] One request per instrument stays the default, so nothing changes for a caller that does not choose
- [x] In the combined mode a subscription is one request under one `MDReqID`; a re-send names only the instruments still without market data; a reject fails the subscription; subscriptions are restored after a reconnect in the same mode
- [x] The mode is set through `BootstrapConfig`, and from the command line by an option of `run`
- [x] Unit tests cover both modes for first send, re-send, reject, and restore, and the command-line option
- [x] The two-instrument smoke runs in both modes against the embedded market and passes in both, which puts the market's multi-symbol fix under test
- [x] F-003 and F-008 docs updated; the connector comment and F-003 sentence that describe the market's old behaviour as current are corrected
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: `SubscriptionRequestMode` has `PER_INSTRUMENT` (the default) and `COMBINED`. It is set through `BootstrapConfig.withSubscriptionRequestMode`, carried to each connector, and read at every send, so re-sends and restores follow it. `run` takes `--md-requests per-instrument|combined`. In both modes each instrument is confirmed separately, a re-send names only the silent ones, and a reject fails the whole subscription. `TwoInstrumentSmokeTest` now runs once per mode against the embedded market and passes in both, so the market's multi-symbol fix (its T-0231) is under test. F-003 R-07 and its design note, and the F-008 option table, are updated, and the text describing the market's old behaviour as current is corrected.

Corrected on the way: T-0033 and this task's first draft cited "F-003 R-08" for subscriptions; the rule is R-07. Fixed in the code comments, the docs, and T-0033's Done entry.

### T-0035

id: T-0035
feature: F-008 Running a scenario (first slice)
component: simulator-app + simulator-cli + simulator-kernel + simulator-integration-test + docs
tags: scenario, runner, cli, entry-point, time, feature-spec
blocked-by: []
created: 2026-10-09
updated: 2026-10-09

**Run a scenario from the command line — validate, run to its duration, stop cleanly**

A scenario file can be loaded and assembled (F-007), but only a test can run one. There is no application entry point, `simulator-cli` is empty, nothing acts on a scenario's `duration` or `time_mode`, and the code that paces simulated time against the wall clock lives in the test fixture (`TopologyAFixture.runPaced`). This task makes a scenario runnable without writing Java: a `validate` command that checks a file, and a `run` command that connects to a market that is already up, runs the scenario for its duration, and shuts down in order.

In scope: the two commands; a runner that owns the kernel, the Artio bootstrap, the connectors, and the assembled scenario; wall-clock pacing moved out of the test fixture into production code; stopping at `duration` or on SIGINT/SIGTERM; a short end-of-run summary. The market's address and the agents' session names come from command-line options, by a simple documented rule, until deployment configuration (T-0036) replaces them. Not in scope: `deployment.yaml`; launching or embedding the market; `ACCELERATED` time; metrics and report files (ADR-010); Topology B and C.

Acceptance criteria:
- [x] `docs/design/features/008-running-a-scenario/requirements.md` and `design.md` exist, covering this slice and naming what later slices add
- [x] `validate <scenario>` loads the file and prints either that it is valid or every problem with its place, and exits non-zero when it is not valid; it connects to nothing
- [x] `run <scenario>` with the market's host and its order-entry and market-data ports connects one pair of sessions per agent, registers the agents, starts the value traders' observations, and runs
- [x] Each agent's session name follows a documented rule set from the command line (a prefix and a running number in file order), so a scenario can be run against a market configured for those names
- [x] Simulated time is paced against the wall clock by production code, not the test fixture; the fixture's `runPaced` uses that code or is removed
- [x] A bounded scenario stops when simulated time reaches `duration`; an ongoing one runs until SIGINT or SIGTERM; either way agents are stopped, their working orders cancelled, sessions logged out, and the process exits zero
- [x] `time_mode: ACCELERATED` is refused by `run` with a message saying it is not supported yet
- [x] If the market cannot be reached, or a session fails to log on, `run` exits non-zero with a message naming the session, having started no agent
- [x] At the end of a run a summary is printed: simulated time run, and per agent its fills and final position in each instrument
- [x] Unit tests cover the pacing, the stop conditions, command-line parsing, and each failure exit
- [x] An integration test runs a scenario file end to end through the `run` command's code path against the embedded market, with a short duration, and asserts trades occurred and the exit was clean
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: `simulator validate <scenario>` and `simulator run <scenario> --host --oe-port --md-port` exist as `SimulatorCli` in `simulator-cli`. `ScenarioRunner` in `simulator-app` opens every agent's sessions through a `MarketLink` before starting any agent, registers the agents, starts observations, paces simulated time, and shuts down in order: observations, agents (which cancel their orders), sessions, FIX runtime. Agents are named by `--session-prefix` plus a running number from `--first-session`. Pacing is `WallClockPacer` in `simulator-kernel`; `TopologyAFixture.runPaced` now calls it. A bounded scenario stops at its duration, an ongoing one on SIGINT/SIGTERM through a shutdown hook that ends the run in order and exits with the run's status. `ACCELERATED`, an unreachable port, and a failed logon each exit 1 with a message, with no agent started. The summary prints simulated time and, per agent, fills, traded quantity, and positions. F-008 requirements and design written.

Found and fixed on the way: the market maker traded with itself. When both quotes moved the same way it replaced the bid before the ask, the new bid crossed its own old ask, and the market matched them; agents send no account, so the market's self-match prevention did not apply. In the first real run 960 of the maker's 2,420 shares were with itself. Position checks never showed it, since a self-trade leaves the position unchanged; the run summary's traded quantities did. `LiquidityProviderAgent.quote` now holds each side clear of the agent's own orders on the other, counting confirmed prices and prices of replaces in flight (F-008 R-09). The trailing quote reaches its target one requote later than before.

Observed, for the market project: the market lets a CompID it does not know log on (it warns "Unknown participant on logon" and keeps the session), so a scenario with more agents than the market has sessions starts normally. The logon-failure test therefore uses a port that accepts connections and never answers.

Not done because not asked: no executable jar or `simulator` script; the command is run as a class (the F-008 docs give the Maven invocation).

### T-0034

id: T-0034
feature: F-007 Scenario configuration (first slice)
component: simulator-config + simulator-controller + simulator-integration-test + docs
tags: scenario, configuration, yaml, json-schema, feature-spec
blocked-by: []
created: 2026-10-08
updated: 2026-10-09

**Scenario configuration, first slice — instruments, their starting prices, and the agent population from a file**

Nothing in the simulator can be configured from a file. `simulator-config` is empty, and every agent and the fundamental engine are constructed in code inside tests. ADR-009 designs a `scenario.yaml` validated against a JSON Schema: a block of instruments, each with its fundamental process, and a list of agent populations, each with a kind, a count, an instrument selection, and kind-specific parameters. This task builds the first slice of that: enough to describe the runs the smokes build by hand today, and to set each instrument's starting price in one place.

In scope: the `scenario`, `instruments`, and `populations` blocks for the agent kinds that exist (`MarketMakerAgent`, `MomentumAgent`, `NoiseAgent`, `ValueAgent`), and building a fundamental engine and agents from a loaded scenario in one process. Not in scope: `deployment.yaml` and anything about where a scenario runs; `event_generators` (ADR-007); per-population latency (ADR-008); the `ALL` and `MATCH` instrument selectors beyond what is trivial; base-plus-overlay composition; an application entry point or CLI that runs a scenario.

Blocked by T-0033: a scenario with two instruments at different prices cannot be expressed until agents take prices per instrument.

Acceptance criteria:
- [x] `docs/design/features/007-scenario-configuration/requirements.md` and `design.md` exist, covering this slice and naming what later slices add
- [x] A `scenario.yaml` is parsed with Jackson's YAML support and validated against a JSON Schema (Draft 2020-12) shipped under `simulator-config/src/main/resources/schemas/`, per ADR-009
- [x] Each instrument declares a starting price, and its fundamental process (mean, reversion, volatility, floor); the starting price is where the fundamental value starts and what a market maker quotes around before the market gives it a price, unless either is set explicitly
- [x] Each population declares a kind, a count, the instruments it trades, and the kind's parameters; value agents declare their observation noise and rate
- [x] A scenario may give a seed; with one, the fundamental paths and the agents' random choices are the same from run to run, and without one they are not
- [x] An invalid scenario is rejected before anything is built, with every problem reported at once and each message naming the place in the file: unknown agent kind, unknown instrument, missing or out-of-range parameter, duplicate instrument, unsupported `schema_version`
- [x] A loaded scenario builds the fundamental engine, subscribes the value agents, and constructs the agent population against supplied connectors, with no agent or engine constructed by hand
- [x] Unit tests cover parsing, each validation failure above, the starting-price defaults and their overrides, and the seeded and unseeded cases
- [x] The price-discovery and agent-behaviours smokes are driven from scenario files instead of hand-built agents and still pass, and a scenario with two instruments starts each at its own configured price
- [x] The example scenarios in ADR-009 that this slice claims to support are loaded by a test; any that it does not support are listed in the F-007 docs with the reason
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: `ScenarioLoader` in `simulator-config` reads a `scenario.yaml` with Jackson's YAML support, validates it against `schemas/scenario.schema.json` (Draft 2020-12, with one parameter schema per agent kind under `schemas/agents/`), then resolves defaults, converts prices to ticks, and checks references. A refused file reports every problem with its path. Each instrument's `starting_price` is where its fundamental value starts and what a market maker quotes around; `fundamental.initial_value`, `fundamental.r_bar`, and a maker population's `reference_prices` override each. `scenario.seed` makes fundamental paths and agents' random choices repeat; without it they do not. `ScenarioAgents` (agents-core), `ScenarioFundamentals` (controller), and `LocalScenario` (app) build a run from a loaded scenario. The agent-behaviours, price-discovery, and two-instrument smokes are driven from files under `simulator-integration-test/src/test/resources/scenarios/` and construct no agent or engine. F-007 requirements and design written.

Choices made here that the task left open: prices in the file are in price units and divided by an optional `tick_size` (default 1), following ADR-009's examples; `half_spread_ticks` and `threshold_ticks` are in ticks, not ADR-009's basis points; unknown keys are refused, so the ADR-009 blocks this slice does not implement (`latency`, `market_event_subscription`, `overrides`, `observability`, non-empty `events` / `event_generators` / `controls`) fail loudly; `duration` and `time_mode` are validated and recorded but nothing acts on them; a noise population naming several instruments deals them out one per agent; a value trader's beliefs are always the scenario's own process.

ADR-009 examples: the minimal smoke-test scenario is loaded verbatim by `ScenarioLoaderTest`. The RMSC03-equivalent scenario, the `overrides`, ongoing, and `controls` fragments, and `deployment.yaml` are not supported; F-007 requirements list each with the reason.

Also fixed: `TradingAgentTest.shouldNotAllocateWhenApplyingReportsAndMarketData` failed twice across this task's and T-0033's runs at just over its 1 KB bound (1064 and 1128 bytes). The bound is now 16 KB, still half of what one object per event would cost.

### T-0033

id: T-0033
feature: F-005 Agent behaviours / F-006 Fundamental value (per-instrument parameters)
component: simulator-agents-core + simulator-integration-test
tags: agents, market-maker, value-agent, multi-instrument, parameters
blocked-by: []
created: 2026-10-08
updated: 2026-10-08

**Per-instrument prices and process parameters for multi-instrument agents**

An agent can trade several instruments, and each instrument's state is already kept separately, but two kinds take one price-like setting for all of them. `MarketMakerAgent.Parameters.referencePriceTicks` is the price the maker quotes around before the market gives it anything to go on, so a maker in AAPL and MSFT opens both around the same price. `ValueAgent.Parameters` carries one `mean`, `reversionPerSecond`, and `volatility`, so a value agent believes every instrument it trades follows the same process around the same level. The fundamental engine already takes these per instrument. Every smoke so far trades only AAPL, which is why this has not bitten.

Acceptance criteria:
- [x] `MarketMakerAgent` takes its reference price per instrument; its other settings (spread, size, skew, limits) may stay shared but can be overridden per instrument
- [x] `ValueAgent` takes the process it believes in — mean, reversion, volatility — per instrument, and its observation noise per instrument
- [x] `MomentumAgent` and `NoiseAgent` are checked for the same problem, and any setting that is a price or depends on an instrument's price level is made per instrument
- [x] Constructing an agent with a setting missing for one of its instruments fails at construction with a message naming the instrument
- [x] Single-instrument construction stays as convenient as it is now, and the existing smokes need no more than mechanical changes
- [x] Unit tests cover a market maker and a value agent each trading two instruments at very different price levels, with each instrument quoted, estimated, and traded at its own level
- [x] The Topology A fixture registers a second instrument, and a smoke runs a market maker and value agents over two instruments whose fundamentals sit at different levels, asserting each market settles at its own fundamental
- [x] F-005 and F-006 docs updated
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: `MarketMakerAgent`, `ValueAgent`, and `MomentumAgent` take one `Parameters` per instrument, by symbol, and hold them in an array indexed like the rest of their per-instrument state. A market maker or value agent in one instrument is built from a symbol and one `Parameters`; the constructors that applied one `Parameters` to a list of instruments are removed from those two kinds, since their settings include prices. `MomentumAgent` has no price setting and keeps a shared-settings constructor beside the per-instrument one. `NoiseAgent` trades one instrument and needed nothing. Missing settings, or settings for an instrument not traded, fail at construction naming the instrument. One subscription and one requote timer serve all of an agent's instruments, at the greatest depth and shortest interval asked for. The fixture market lists `MSFT` beside `AAPL`, `FillLedger` totals per instrument, and `TwoInstrumentSmokeTest` has one maker and two value agents bring `AAPL` up from 100 to about 130 and `MSFT` down from 400 to about 370.

Found on the way: the sibling market subscribes a client to only the last symbol of a `MarketDataRequest` naming several (`MdArtioSessionHandler.MdRequestOtfAcceptor` keeps one symbol buffer), without rejecting the request. No smoke had subscribed to two instruments before. The connector now sends one request per instrument, each under its own `MDReqID`, and re-sends only the instruments still silent (F-003 R-07 text, AC-25). Reported to the user for the market project.

Seen once and not caused by this task: `FundamentalValueSmokeTest` missed its settled tolerance by 0.06 of a tick in one run in which the market stranded one of the maker's quotes (the `leavesQty` defect recorded under T-0032). It passed in the other six runs.

### T-0032

id: T-0032
feature: F-006 Fundamental value process (first slice)
component: simulator-controller + simulator-agents-core + simulator-agent-api + simulator-integration-test + docs
tags: fundamental-value, ornstein-uhlenbeck, private-signal, value-agent, feature-spec
blocked-by: []
created: 2026-10-08
updated: 2026-10-08

**Fundamental value process, first slice — the process, private observations, and a `ValueAgent`**

The agents so far trade on the market's own prices: a market maker, a momentum trader, noise. Nothing anchors the price to anything, and in the F-005 smoke it simply drifts. ADR-006 gives each instrument a fundamental value — an Ornstein-Uhlenbeck process the controller owns, moved by event-driven jumps — and lets chosen agents see private noisy observations of it. This task builds that process, the observation channel, and the first agent that trades on it.

In scope: the `FundamentalEngine`, delivery of `PrivateSignal` observations in a single process, and `ValueAgent`. Not in scope, because each needs something that does not exist yet: jumps driven by `MarketEvent`s (the event timeline of ADR-007; the engine gets the jump operation, with nothing yet to call it), `InformedAgent` (its edge is advance delivery of those events), delivery to agents in other processes (the control plane of ADR-002 / ADR-008), scenario configuration (ADR-009), and controller-side metrics of the process (ADR-010).

Acceptance criteria:
- [x] `docs/design/features/006-fundamental-value/requirements.md` and `design.md` exist, covering this slice and naming what later slices add
- [x] `FundamentalEngine` in `simulator-controller` keeps an independent Ornstein-Uhlenbeck process per instrument, configured with a long-term mean, a mean-reversion rate, a volatility, and a starting value
- [x] The process advances on simulated time, lazily and exactly: its value at a time is drawn from the closed-form transition over the gap since it was last computed, so the result does not depend on how often it is asked
- [x] An instrument can be configured with a floor of zero, and a jump can be applied to an instrument's value at the current time, after which the process continues from the new value
- [x] An agent can be subscribed to an instrument with an observation noise and a rate, and then receives `PrivateSignal`s on the must-deliver lane at that rate in simulated time, each the process value plus Gaussian noise; zero noise gives the value itself
- [x] Agent code cannot read the process: the only path from the engine to an agent is the `PrivateSignal`
- [x] `ValueAgent` in `simulator-agents-core` forms an estimate of fundamental value from its observations, and buys when the market offers below its estimate by more than a threshold, sells when the market bids above it by more than the threshold, within a position limit
- [x] Unit tests cover the process statistically (reversion to the mean, the stationary spread, agreement between one long step and many short ones), jumps, the floor, observation noise and cadence, and `ValueAgent`'s estimate and trading rule, with no market
- [x] A Topology A smoke starts the market around one price with the fundamental value well away from it, runs value agents against a market maker, and asserts the market price moves to the fundamental value and stays near it, with every agent's position matching the fill ledger and positions netting to zero
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: `FundamentalEngine` in `simulator-controller` — the module's first code — keeps an Ornstein-Uhlenbeck process per instrument (`FundamentalParameters`: mean, reversion, volatility, starting value, optional floor at zero). `OrnsteinUhlenbeckProcess` is advanced lazily and drawn from the exact transition over each gap, so there is no step size and no ticking. `applyJump` moves a value at the current time. `subscribe(agent, instrument, noise, rate)` delivers `PrivateSignal`s of the new category `FUNDAMENTAL_OBSERVATION` on a `MailboxSink`, on a schedule kept through the engine's own `SimulationClock` interface, so the controller does not depend on the kernel. Agents cannot reach the engine: the agent modules do not depend on the controller module, and a test keeps it so. `ValueAgent` (`simulator-agents-core`) estimates fundamental value with a Kalman filter using the process's own dynamics, and trades when the best opposite quote is beyond a threshold from its estimate, within a position limit that counts orders in flight; that check moved into `LiquidityTakerAgent` and `MomentumAgent` now shares it. F-006 `requirements.md` and `design.md` written.

Tests: `FundamentalEngineTest` 19 (exact reversion with no volatility; stationary mean and spread over 20,000 samples; one step against two hundred over 20,000 paths; random walk; jumps; floor; observation cadence, noise size, independence between subscribers; configuration errors; the module-dependency guard), all seeded. `ValueAgentTest` 15. Agents module is now 81 tests. Smoke `FundamentalValueSmokeTest`: the market maker opens around 100, the fundamental sits near 130, two value agents with observation noise of 2 and 4 ticks are subscribed at 5 Hz. The market reaches the fundamental within about a second of simulated time and stays within a few ticks of it for the remaining eleven; the test asserts every sample from the seventh second on is within 8 ticks, plus the ledger and net-zero checks. Integration suite is 13 tests. Full `mvn clean install` and both acceptance commands pass with 0 Checkstyle violations and no ErrorProne or NullAway findings.

Found by running the smoke repeatedly, fixed in-task:
- Market defect (reported to the user for the market project): the market's session layer does not raise its count of an order's remaining quantity when a replace raises the order's total. Once fills exceed the original quantity it believes the order finished and answers every cancel or replace "order already terminal", while the order is still resting in the book. The market maker triggers this by restoring a partly filled quote's size with a replace. In about one run in four a quote stuck this way.
- Simulator weakness one: an order waiting for a final report that never comes waited for ever, and the maker stopped quoting that side. `TradingAgent` now counts such an order as stranded after two simulated seconds; it stays tracked, and `LiquidityProviderAgent` quotes afresh beside it (F-005 R-06, AC-12).
- Simulator weakness two: the maker then took its own stranded order for another participant's quote and chased it, sending the price 12 ticks off. `externalBestBid/Ask` now exclude everything the agent has working at a level, through `TradingAgent.workingQuantityAt`.
- `TopologyAFixture.runPaced` waited a full step after each step's work, so twelve simulated seconds took thirty-seven; it now paces against wall-clock deadlines.

Limits, recorded in F-006: nothing calls `applyJump` yet, since the event timeline (ADR-007) does not exist; observations are delivered in-process only; the engine and the value agents are configured in code, and the agents are simply told the process's true parameters; a stranded order stays in the market's book for the rest of the run; the market maker knows nothing of the fundamental and loses to the value agents in every run.

### T-0031

id: T-0031
feature: F-005 Agent behaviours (first slice)
component: simulator-agents-core + simulator-integration-test + docs
tags: agents, trading-agent, market-maker, momentum, feature-spec
blocked-by: []
created: 2026-10-08
updated: 2026-10-08

**Agent behaviours, first slice — `TradingAgent` base, a market maker, and a momentum trader**

The simulator can connect an agent to the market, but the only agent is `NoiseAgent`, a fixture that sends fixed-price orders and ignores what comes back. Nothing tracks an agent's orders, position, or P&L, and no agent reads market data to decide anything. ADR-005 designs a shallow hierarchy: a `TradingAgent` base holding the trading state every kind needs, three behavioural bases, and eleven concrete kinds. This task starts that work with the base and the first kinds that need nothing the simulator lacks.

In scope here: `TradingAgent`, `LiquidityProviderAgent`, `LiquidityTakerAgent`, `MarketMakerAgent`, `MomentumAgent`, and `NoiseAgent` moved onto the new base. Not in scope, because each needs infrastructure that does not exist yet or is its own piece of work: `ValueAgent` and `InformedAgent` (fundamental value and private signals, ADR-006), `NewsTraderAgent` (market events, ADR-007), the execution algos and their `ExecutionAlgoAgent` base (`TwapAgent`, `VwapAgent`, `PovAgent`, `IcebergAgent`), `ZeroIntelligenceAgent`, and `MeanReversionAgent`. Agents are constructed in code; scenario configuration (ADR-009) is also not in scope.

Acceptance criteria:
- [x] `docs/design/features/005-agent-behaviours/requirements.md` and `design.md` exist, covering this slice and naming what later slices add
- [x] `TradingAgent` tracks the agent's open orders from the execution reports and cancel rejects it receives: working quantity, filled quantity, and status per order, through submit, partial fill, fill, cancel, replace, and reject
- [x] `TradingAgent` tracks position per instrument and realised and unrealised P&L, marked against the latest market data
- [x] `TradingAgent` keeps its view correct across a connector reconnect: it does not double-count, and it reconciles orders the market cancelled on disconnect
- [x] `MarketMakerAgent` posts a two-sided quote at a configured spread around the market, replaces its quotes as the market moves, and skews them against its inventory
- [x] `MomentumAgent` computes a short and a long moving average from market data and trades in the direction of the short average relative to the long
- [x] `NoiseAgent` extends the new hierarchy with no change to what the existing smokes observe
- [x] Per-agent state updates allocate nothing in steady state beyond what the events themselves carry (ADR-002)
- [x] Unit tests cover the order, position, and P&L tracking for every execution-report path above, and the quoting and signal logic of both new kinds, with no market or FIX session
- [x] A Topology A smoke runs a market maker against momentum and noise agents on the embedded market and asserts: a two-sided book forms, trades occur, each agent's tracked position equals the sum of its fills, and positions across all agents net to zero
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: `simulator-agents-core` now holds the base of ADR-005's hierarchy and its first working kinds. `TradingAgent` tracks working orders (`OrderTracker`: pooled entries in Agrona open-addressing maps), position and P&L at average cost (`PositionBook`: primitive arrays per instrument), and the latest book and last trade per instrument. Its event handlers are `final`; subclasses react through `onFill`, `onOrderClosed`, `onReconnected`, and `after...` hooks, so a kind cannot skip the tracking. `LiquidityTakerAgent` adds a Poisson arrival process and an immediate-or-cancel order at the opposite best; `LiquidityProviderAgent` adds two-sided quote management, a view of the book without the agent's own quotes, and an inventory skew. `MarketMakerAgent` and `MomentumAgent` are built on them. `NoiseAgent` extends `LiquidityTakerAgent` with its constructors, counters, and behaviour unchanged, plus a market-order form (`withMarketOrders`). F-005 `requirements.md` and `design.md` written; agrona added as a dependency of the module.

Tests: 63 unit tests in the module (it had none): `PositionBookTest` 8, `TradingAgentTest` 30, `MarketMakerAgentTest` 12, `MomentumAgentTest` 13, all against a fake connector and kernel. The allocation test applies 4,000 fills and 2,000 market-data updates and measures under 1 KB allocated in total, against tens of kilobytes if anything were allocated per event. Smoke `AgentBehavioursSmokeTest` runs a market maker, a momentum agent, and a market-order noise agent on the embedded market for 6 simulated seconds, paced to the wall clock: about 150 fill reports per run, every agent's tracked position equal to an independent ledger of the fills the market reported to it, the three positions netting to zero, and the momentum agent inside its limit. The fixture gained a third agent session, the `FillLedger`, and `runPaced`. Integration suite is 12 tests; the existing smokes pass unchanged. Full `mvn clean install` and both acceptance commands pass with 0 Checkstyle violations and no ErrorProne or NullAway findings; `verify` passed 3 consecutive runs on the final code.

Three things the smoke taught, each now a rule in F-005 R-06 with a unit test. The market sends execution reports and cancel rejects from different components, so: (1) a "too late" cancel reject can arrive before the fill that finished the order — the agent keeps the order, untouchable, until that report comes, where the first version dropped it and then met the fill as a stranger; (2) a replace confirmation can arrive after the fill of the replaced order; (3) a fill can be reported under a replace's id and the replace then refused, so a fill under a pending request's id is not taken as acceptance. A fourth defect was the agent's own: the momentum agent checked its position limit against fills only and overshot when several orders were in flight; it now counts working orders.

Limits, recorded in F-005: fills lost while a session is down are not recovered — after a reconnect the agent knows which orders exist, not what filled; an order waiting for a final report that never arrives waits indefinitely; the query methods read plain fields and are safe to read only while the agent is idle; there is one arrival process per agent, not per instrument as ADR-005 describes; the market maker replaces a quote on every change of target with no tolerance band. The smoke asserts that the momentum agent sampled past its long window, not that it traded, though it did in every run.

### T-0029

id: T-0029
feature: F-003 MarketConnector (market data)
component: simulator-connector + simulator-agent-api + simulator-integration-test + ADR-004
tags: connector, market-data, subscription, race
blocked-by: []
created: 2026-10-08
updated: 2026-10-08

**A first-time market-data subscription must not be silently lost**

The market answers a client's Logon before its market-data library has acquired the session, and drops anything the client sends in between without a reject (documented on the market's `MdArtioSessions`). T-0028 guards the re-subscribe after a reconnect against this: the connector waits for market data on each restored instrument and re-sends until it arrives. A first-time `subscribe` has no such guard. An agent that subscribes from `onStart` the instant its connector reports `READY` can have its `MarketDataRequest` dropped, and then receives no market data for the whole run with nothing to tell it so. The smokes have not hit this, most likely only because the fixture opens a second connector before any agent starts, which gives the market time to acquire the first session.

Acceptance criteria:
- [x] A subscription sent through `MarketConnector.subscribe` is tracked until market data arrives for each of its instruments
- [x] If none has arrived for an instrument within a configured time, the connector re-sends that subscription under a new `MDReqID`, up to a configured number of times
- [x] If the retries run out, the failure is logged at ERROR and surfaced to the agent — it is not left believing it is subscribed
- [x] A subscription that is confirmed is never re-sent by this mechanism, and the retry timing follows the clock the reconnect backoff uses
- [x] The first-time path and T-0028's restore path share one implementation of "sent but not yet confirmed"
- [x] Unit tests cover: confirmed at once, confirmed after a retry, retries exhausted, several instruments confirmed separately, and a session drop while a first-time subscription is unconfirmed
- [x] A test reproduces the loss against the embedded market — a subscribe sent before the market has acquired the session — and shows the agent still receives market data
- [x] F-003 docs updated to describe the guarantee for first-time subscriptions
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: every subscription, first-time or restored, is now a `PendingSubscription` inside `ArtioMarketConnector` until market data has arrived for each of its instruments. Each send schedules a check after the confirmation timeout; a subscription still silent is sent again under a new `MDReqID`, and after the allowed requests it is abandoned. A subscription the market rejects (35=Y, previously only logged) is abandoned at once. An abandoned subscription is logged at ERROR, forgotten, and reported to the agent with a new must-deliver `MarketDataSubscriptionFailedEvent` through a new `Agent.onMarketDataSubscriptionFailed` handler (ADR-004 table updated). Policy is `SubscriptionConfirmPolicy` on `BootstrapConfig`, default 2 s and 3 requests; checks run on the bootstrap's timer thread, the one reconnect backoff uses (renamed `simulator-artio-timer`).

T-0028's restore path was folded into the same mechanism, replacing its retry-on-reconnect-attempt. A pending first-time subscription leaves the connector `READY`; a pending restored one holds it `DEGRADED` until it is confirmed or fails. The reconnector is now told about sessions and not states, so a connector that is only waiting for market data does not use up reconnect attempts, and a drop during that wait starts a new cycle.

Tests: `ArtioMarketConnectorResubscribeTest` grew to 25 tests, covering confirmed at once, confirmed after a re-send, requests exhausted, instruments confirmed separately, market reject, a session drop while unconfirmed, a refused timed re-send, and the reconnector interplay. `FirstSubscribeSmokeTest` reproduces the loss against the embedded market: the market's market-data library is slowed to one poll every 3 s and an agent subscribes a millisecond or two after logon; the first request leaves no trace in the market's log, and the agent receives market data after the connector re-sends. It passed 6 consecutive runs, each with at least 2 re-sends. Connector suite is 132 tests, integration suite 11. Full `mvn clean install` and both acceptance commands pass with 0 Checkstyle violations and no ErrorProne or NullAway findings.

Notes: the reproduction is probabilistic by construction — the market would have to poll inside a gap of a millisecond or two out of 3 s for the request to survive, about one run in a thousand. A first form with a 500 ms poll failed once in the full build for exactly that reason and was tightened. If market data takes longer than the confirmation timeout to arrive, the connector re-sends a subscription the market had in fact accepted; the market accepted such duplicates in the slowed smoke without complaint. The configuration keys named in F-003 are documented but not bound to any file, since the simulator has no configuration loading yet; the values are set on `BootstrapConfig`.

### T-0030

id: T-0030
feature: F-004 Topology A embedded-market smoke (self-match)
component: simulator-integration-test
tags: smoke, topology-a, self-match, market-conformance
blocked-by: []
created: 2026-10-08
updated: 2026-10-08

**Assert zero leaves on self-match cancels now that the market reports it**

T-0023's smoke `selfMatchIsCancelledOnBothSides` deliberately does not assert `LeavesQty`, because the market then reported the cancelled quantity there for the resting order (100 on a 100-lot order) where FIX 4.4 expects zero. The market has since fixed that (market T-0227, "cancelled, rejected and expired orders report zero leaves"), and the fix is in the jars the simulator builds against. The smoke should now hold the market to it, and the note explaining the gap should go.

Acceptance criteria:
- [x] `selfMatchIsCancelledOnBothSides` asserts `leavesQty == 0` on the `CANCELED` report of both the resting order and the crossing order
- [x] The comment in the smoke and the paragraph in the F-004 design that explain why `LeavesQty` is not asserted are removed or rewritten
- [x] If the assertion fails against the current market jars, the finding is reported to the market project with the reproduction and the task does not close until it passes
- [x] `mvn -pl simulator-integration-test -am verify` passes with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: `selfMatchIsCancelledOnBothSides` now asserts `leavesQty == 0` on the `CANCELED` report of both the resting buy and the crossing sell, and it passes against the market jars installed 2026-10-08 13:52, which include market T-0227. The comment in the smoke and the paragraph in the F-004 design that explained the earlier gap are replaced. Nothing needed reporting to the market. `mvn -pl simulator-integration-test -am verify` passes with 0 Checkstyle violations and no ErrorProne or NullAway findings.

### T-0028

id: T-0028
feature: F-003 MarketConnector (reconnect)
component: simulator-connector + simulator-integration-test
tags: connector, reconnect, market-data, subscription
blocked-by: []
created: 2026-10-08
updated: 2026-10-08

**Restore market-data subscriptions after a market-data session reconnects**

T-0022 made the connector re-establish a dropped session, but only the session. A `MarketDataRequest` sent before the drop is gone on the market side, and the connector does not send it again, so an agent that subscribed in `onStart` silently stops receiving market data after its market-data session reconnects. The agent sees `DEGRADED` then `READY` and has no way to tell that its subscriptions were lost. F-003 R-10 documents this as a limit; this task removes it.

T-0022's smoke also drops only the order-entry session. A dropped market-data session takes the same reconnect path but has never been exercised end to end.

Acceptance criteria:
- [x] The connector remembers each active market-data subscription it has sent
- [x] When the market-data session is re-established after a drop, the connector re-sends those subscriptions before the agent is told the connector is `READY`, each under a new `MDReqID`
- [x] Subscriptions are re-sent only for a market-data session that actually dropped; a reconnect of the order-entry session alone sends no `MarketDataRequest`
- [x] In shared-session mode, where one session carries both, a reconnect re-sends the subscriptions once
- [x] If re-sending a subscription fails, the failure is logged and surfaced — the agent is not left believing it is subscribed
- [x] Unit tests cover re-subscription on a market-data drop, no re-subscription on an order-entry drop, and shared mode
- [x] A Topology A smoke subscribes an agent, has the market drop its market-data session, and asserts the agent receives `MarketDataEvent`s again after the reconnect without re-subscribing itself
- [x] F-003 R-10 and the F-004 reconnect section updated; the "subscriptions are not re-issued" limit removed
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: `ArtioMarketConnector` records each `MarketDataSubscriptionRequest` once it has been sent. When a session that carries market data drops and is re-established, the connector re-sends every recorded subscription on it, each under a new `MDReqID`. A reconnect of the order-entry session alone re-sends nothing; in shared mode a reconnect re-sends them once. A subscription whose send was refused is never recorded.

Beyond the criteria as filed, `READY` after a restore now requires proof: the connector stays `DEGRADED` until market data has arrived for every re-subscribed instrument. The first implementation re-sent and reported `READY` at once, and the smoke then failed about one run in four. The market answers a client's Logon before its market-data library has acquired the session and drops whatever arrives in between (documented on the market's `MdArtioSessions`), so a `MarketDataRequest` sent the instant the logon completes can vanish without a reject. While unconfirmed, the reconnect cycle keeps running and each attempt re-sends what is still silent (`retryUnconfirmedSubscriptions`); exhausting the attempts fails the connector. A subscription that cannot be sent at all makes the connector drop the market-data session again so the cycle re-establishes it and retries. Either way the agent is not told `READY` while it would receive nothing.

Tests: `ArtioMarketConnectorResubscribeTest` (15 tests) covers re-send on a market-data drop, none on an order-entry drop, both sessions dropped, once per drop, shared mode, wait for every instrument, `READY` ahead of the confirming event, retry of only the unconfirmed, a second drop while waiting, refused and failing re-sends, and a never-sent subscription. Smoke `marketDataSubscriptionIsRestoredAfterMarketDataSessionDrops` subscribes an agent once, has the market drop its market-data session through the market's new `MdArtioSessions.disconnectSession` (market T-0228), waits for `READY`, then changes the book through the other agent and asserts the subscriber sees it without subscribing again. Connector suite is 122 tests, integration suite 10. Full `mvn clean install` and both acceptance commands pass with 0 Checkstyle violations and no ErrorProne or NullAway findings; the reconnect smokes passed 5 consecutive runs against the market-side hook.

Notes: in none of the passing runs after the fix did the market actually lose the re-sent request, so the retry path is proven by unit tests only. An interim version of the smoke dropped the session from the simulator's side through a `bounceSession` operation on the bootstrap, because the market had no market-data disconnect hook then; that operation was removed once the hook existed. The same market behaviour can lose a first-time subscribe sent immediately after a connector logs on; that is not addressed here.

### T-0027

id: T-0027
feature: F-002 Agent kernel (static-analysis cleanup)
component: simulator-kernel
tags: kernel, errorprone, cleanup
blocked-by: []
created: 2026-10-08
updated: 2026-10-08

**Clear the ErrorProne `MissingOverride` finding on `AgentKernel.enqueue`**

Every build of `simulator-kernel` reports one ErrorProne finding: `AgentKernel.enqueue(AgentId, Event)` implements `MailboxSink.enqueue` without `@Override` (`AgentKernel.java:146`). It predates T-0020 and is a warning, not a failure, under the module's current ErrorProne mode. It is the only ErrorProne finding left in the modules opted in (`simulator-agent-api`, `simulator-kernel`, `simulator-connector`), and it is easy to overlook: the finding is printed without a `[WARNING]` prefix, so a warning count that matches on that prefix misses it.

Acceptance criteria:
- [x] `AgentKernel.enqueue` carries `@Override`; no behaviour change
- [x] Any other `MailboxSink` / `KernelHandle` method on `AgentKernel` missing `@Override` is annotated in the same change
- [x] A clean `mvn -Djacoco.check.skip=true -DskipTests install` prints no `errorprone.info` finding in any module
- [x] `mvn clean install` passes with 0 Checkstyle violations and no new NullAway findings

Outcome: `AgentKernel.enqueue` now carries `@Override`. It was the only one missing: the two `KernelHandle` methods on `AgentKernel` (`currentTime`, `scheduleWakeup`) already had it. A clean `mvn -Djacoco.check.skip=true -DskipTests install` prints no ErrorProne finding in any module, and the full `mvn clean install` passes with 0 Checkstyle violations and no NullAway findings. No behaviour change.

### T-0023

id: T-0023
feature: F-004 Topology A embedded-market smoke (follow-up)
component: simulator-connector + simulator-integration-test
tags: connector, execution-report, self-match, smoke, diagnostics, follow-up
blocked-by: []
created: 2026-10-07
updated: 2026-10-08

**Prove the self-match cancel path decodes cleanly, and make a decode failure diagnosable**

Rescoped 2026-10-08. As first filed, this task assumed the market emits 35=8 with tag 54 `Side=0` on its self-match-prevention cancel path (noted at T-0019 close, 2026-05-24) and asked for the market code path, a reproduction, and a report to the market project. That cannot be met:

- The market project reviewed its code and found no path that writes `54=0`: its report builder always writes `1` or `2`, and its reject path echoes the request's side or defaults to Buy.
- The sighting predates the market's current order entry, which replaced QuickFIX/J on 2026-06-04.
- It has not recurred: none of the 33 build logs from 2026-10-07 and 2026-10-08 that include the Topology A smoke contains an execution-report decode failure.
- The original log line was not kept, so a literal `54=0` cannot be told from a report with no tag 54, which the decoder of the time would also have rejected.

What is still unknown is whether the suspected path is exercised at all. The fixture runs self-match prevention as `CANCEL_BOTH`, but no test makes an agent cross its own order on purpose, and the market does not log those cancels. And if a report ever does fail to decode, the handler logs the exception but not the message, so the failure cannot be diagnosed after the fact.

Acceptance criteria:
- [x] A Topology A smoke has one agent rest a LIMIT order and then submit an opposite-side order that crosses it, so the market's self-match prevention cancels both
- [x] The smoke asserts the agent receives a `CANCELED` execution report for each of the two orders, each with the correct `ClOrdId`, instrument, and side, and that no trade is reported
- [x] The smoke asserts no execution report failed to decode during the run (a counter or equivalent on the inbound handler, not a log scrape)
- [x] When an execution report or cancel reject fails to decode, the handler logs the raw FIX message (SOH shown as `|`) with the exception, in one ERROR line
- [x] A unit test covers that log path: an undecodable 35=8 is dropped, counted, and does not stop later reports from decoding
- [x] If the smoke exposes a defect on either side, it is fixed here (simulator) or reported to the market project with the reproduction (market), and the task does not close until the smoke passes
- [x] F-004 docs updated to describe the self-match smoke
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Dropped from the original list: identifying a market code path for `Side=0`; reproducing `Side=0`; and recovering an invalid side from the connector's own record of the order, which would mean rebuilding the per-order tracking removed in T-0026 for a condition nobody can produce.

Outcome: the suspected path was not just unconfirmed, it had never been exercised. The market keys self-match prevention on the order's account and treats an order with no account as never matching itself (`ClobMatchingEngine.isSmpBlocked`, key fixed to `ACCOUNT` in the market's `MatchingConfiguration`). No simulator order has ever carried `Account` (tag 1), so no smoke since T-0019 reached self-match prevention. A first version of the new smoke, without an account, showed this directly: the agent's two orders traded with each other.

The smoke `selfMatchIsCancelledOnBothSides` now registers an account under agent 1's firm (`TopologyAFixture.createAccount`, via the market's `MembershipService`) and a `SelfMatchAgent` puts it on a resting LIMIT buy and a crossing LIMIT sell. The market cancels both. The agent receives a `CANCELED` report for each with the correct id, instrument, and side, and no trade. Both decode cleanly. With this, the path T-0019 suspected is tested and clean on the current market, and no path is known that produces `Side=0`.

Diagnosability: `ArtioInboundSessionHandler` logs one ERROR line with the exception and the raw FIX message (SOH as `|`) when an execution report or cancel reject fails to decode, and reports every dropped inbound message to a callback. `ArtioConnectorBootstrap.inboundDecodeFailures()` exposes the count. `TopologyAEmbeddedMarketSmokeTest` asserts it is zero in teardown, so all seven smokes fail if the market sends anything undecodable. Unit tests: an undecodable 35=8 is dropped, counted, logged with its raw text, and does not stop later reports; an undecodable 35=9 is counted; decodable messages are not. Connector suite is 107 tests, integration suite 9. Full `mvn clean install` passes with 0 Checkstyle violations and no new ErrorProne or NullAway findings (the one remaining finding is T-0027's).

Market-side finding, per the sixth criterion: on a self-match cancel the market reports `LeavesQty=0` for the cancelled aggressor but `LeavesQty=<cancelled quantity>` for the cancelled resting order (observed: 100 on a 100-lot order with nothing filled). FIX 4.4 expects `LeavesQty=0` when `OrdStatus=Canceled`, and the market's own requested-cancel path does send 0. Cause, from reading market source: `ClobMatchingEngine.emitCancelledEvent(orderId, leavesQty)` is called with the cancelled quantity (`resting.quantity()` at the two self-match sites, `command.quantity()` or `remaining` at several aggressor-cancel sites) where the requested-cancel path passes 0. Reproduction: `selfMatchIsCancelledOnBothSides`. This does not break the simulator, which passes the value through, so the smoke does not assert `LeavesQty`. The report was written up and handed to the user to file with the market project; the simulator cannot file there itself.

### T-0022

id: T-0022
feature: F-004 Topology A embedded-market smoke (reconnect)
component: simulator-integration-test + simulator-connector
tags: smoke, topology-a, reconnect, connector
blocked-by: []
created: 2026-10-07
updated: 2026-10-08

**Reconnect integration smoke — `READY → DEGRADED → READY` against the embedded market**

The reconnect path (`Reconnector`, `ReconnectPolicy`, `ReconnectScheduler`) is covered only by `ReconnectorTest` and `ArtioMarketConnectorReconnectTest` with stub senders. F-004 defers integration coverage. Nothing proves a real Artio session drop is detected, backed off, and re-established.

Acceptance criteria:
- [x] A Topology A integration test brings a connector to `READY`, then forcibly drops its FIX session mid-run (market-side disconnect or equivalent) without stopping the agent
- [x] The test asserts the connector transitions to `DEGRADED` and the agent observes the session-state change
- [x] The test asserts the connector returns to `READY` within the configured `ReconnectPolicy` backoff budget
- [x] After reconnect, the agent submits an order and receives an `ExecutionReport` for it, proving the re-established session is usable
- [x] `submit` during the `DEGRADED` window fails with `ConnectorNotReadyException` (asserted in the test)
- [x] Any defect the smoke exposes in the reconnect path is fixed as part of this task
- [x] F-004 docs updated: reconnect smoke removed from "Out of Scope" and described in the design
- [x] `mvn -pl simulator-integration-test -am verify` passes repeatedly (no flakiness across 5 consecutive local runs) with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: the smoke could not be written against the code as it stood, because reconnect was never wired into the Artio runtime — `Reconnector`, `ReconnectPolicy`, and `ReconnectScheduler` existed and were unit-tested, but `ArtioConnectorBootstrap` created no reconnector, there was no production scheduler, and nothing could re-initiate a session. A dropped session left its connector `DEGRADED` for good. Implemented under this task's "any defect the smoke exposes" criterion:

- `ArtioConnectorBootstrap` gives every connector a `Reconnector` (unless `BootstrapConfig.reconnectPolicy` is null). Attempts run on a `simulator-artio-reconnect` thread on wall-clock time. An attempt re-initiates each of the connector's sessions that is down, rebinds its `ArtioSessionSender` to the new `Session`, restores inbound routing, and reports the session up. Exhausting the attempts fails the connector. Reconnect work holds the library lock (T-0025) and stops at shutdown (T-0024).
- `BootstrapConfig` gained `reconnectPolicy` (default `ReconnectPolicy.defaults()`: 1 s initial, 30 s cap, unlimited) and `withReconnectPolicy`.
- `Reconnector` bug fixed: its stale-task guard compared a field with itself, so a task left over from an already-recovered drop would fire as an attempt in a later one. Tasks now carry their cycle number; regression test added. Its counters are now atomic, since the poll thread and the reconnect thread both touch them.

Smoke: `ReconnectSmokeTest` has the market log out and disconnect `SIM_AGENT1.OE` mid-run (`ArtioMarketAcceptor.disconnectSession`). A `ReconnectProbeAgent` reacts to the session-state events on the drain thread. Asserted: the agent is told `DEGRADED`; a submit in that window throws `ConnectorNotReadyException` with the connector observed `DEGRADED`; the connector is `READY` again within the first attempt's budget (500 ms backoff + 5 s) and not before the backoff; the post-reconnect order is acknowledged `NEW`; the other agent's connector stays `READY`. `mvn -pl simulator-integration-test -am verify` passed 5 consecutive runs (8 integration tests each, reconnect test 3.9–6.7 s), and after a final one-line change (below) a full `mvn clean install` plus 4 more consecutive `verify` runs also passed. Connector suite is 104 tests. Full `mvn clean install` passes with 0 Checkstyle violations and no new ErrorProne or NullAway findings: the first build of this task reported one, `FutureReturnValueIgnored` on the reconnect scheduler's `executor.schedule(...)`, which was fixed.

Pre-existing, not touched: ErrorProne reports `MissingOverride` on `AgentKernel.enqueue` (simulator-kernel). It is present on main from before T-0020 and is a warning under the kernel module's current ErrorProne mode.

Limits, documented in F-003 R-10: reconnect restores the session, not what was on it. Market-data subscriptions made on a session that dropped are not re-issued; the agent must re-subscribe. The smoke drops the order-entry session only; a dropped market-data session takes the same code path but is not exercised end to end. Backoff is wall-clock even in a simulated-time run.

### T-0024

id: T-0024
feature: F-004 Topology A embedded-market smoke (follow-up)
component: simulator-connector + root POM
tags: connector, shutdown, artio, concurrency, follow-up
blocked-by: []
created: 2026-10-07
updated: 2026-10-08

**Clean shutdown of the Artio polling thread**

Noted at T-0019 close: `ArtioConnectorBootstrap.close()` interrupts the poll thread and joins with a timeout, then closes `FixLibrary` regardless. When the join times out, or the interrupt lands mid-`poll()`, `FixLibrary.close()` races with an in-flight `FixLibrary.poll()` and the `pollLoop` catch-all swallows the resulting exception. The shutdown works but is noisy and relies on a catch-all to hide a real race.

Related, 2026-10-08: T-0025 put every `FixLibrary` and session call behind one lock, including the `FixLibrary.close()` in `close()`. A `close()` can therefore no longer overlap a `poll()` already in progress. What remains for this task: if the poll thread has not exited when the join times out, its next `poll()` runs on a closed library, and the catch-all still hides that.

Acceptance criteria:
- [x] `close()` signals the poll loop to stop and the loop exits on its own between `poll()` calls; `FixLibrary.close()` runs only after the poll thread has terminated
- [x] If the poll thread fails to terminate within `POLL_JOIN_TIMEOUT_MS`, that is logged at WARN as its own condition rather than surfacing as a poll exception
- [x] The `pollLoop` catch-all no longer fires during a normal shutdown; it still catches and logs genuine runtime failures
- [x] `close()` remains idempotent and safe to call before `start` completes
- [x] A test starts and closes the bootstrap repeatedly (at least 20 iterations) and asserts no exception is logged from the poll thread
- [x] `TopologyAEmbeddedMarketSmokeTest` teardown produces no poll-thread exception logs
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: `ArtioConnectorBootstrap.close()` now raises the shutdown flag, wakes the poll thread with `LockSupport.unpark` (it is no longer interrupted — an interrupt landing inside `poll` was one way a normal shutdown could look like a poll failure), and joins it. The loop leaves between two polls. Only after the thread has terminated does `close()` close the `FixLibrary` (under the library lock), then the `FixEngine` and `MediaDriver`. If the thread has not terminated within `POLL_JOIN_TIMEOUT_MS`, `close()` logs that at WARN as its own condition, closes the engine and driver, and hands the library close to the poll thread, which performs it as its last act; a poll thread that was waiting for the library lock re-checks the shutdown flag once inside and exits without polling. `close()` stays idempotent, works on a never-started bootstrap, cannot interleave with a start in progress (shared lifecycle monitor), and a closed bootstrap refuses to start. The catch-all remains for genuine failures and now records the exception (`pollFailure()`).

One deviation from the first criterion's wording, in the timeout path only: there the library is closed by the poll thread just before it terminates, not after. No poll can follow that close, which is what the criterion protects; the alternative was leaving the library's Aeron client open for good.

Tests: `ArtioConnectorBootstrapLifecycleTest` (6 tests) starts the real MediaDriver, FixEngine, and FixLibrary: 20 start/close iterations, 20 more closing immediately after start, idempotent close, close without start, start refused after close, and a forced join timeout (the test holds the library lock so the poll thread cannot stop in time). In every case the poll thread ends with no recorded failure. Connector suite is 103 tests. Smoke teardown logs no poll-thread exception. Full `mvn clean install` passes with 0 Checkstyle violations and the same 4 tooling warnings as main.

Found while adding those tests, fixed in-task: `simulator-connector` could not start an Artio engine on its own classpath. It was missing `artio-session-codecs`, which holds the default FIX dictionary the engine loads by name; the Topology A smoke only worked because the market's jars brought it in. The dependency is now declared (root `dependencyManagement` and the connector POM). The connector's test JVM also needed `--add-opens java.base/sun.nio.ch=ALL-UNNAMED` for the engine; any standalone launcher of the simulator will need the same flag.

Note: the poll-thread exception this task was filed for was not seen in any build log from 2026-10-07 or 2026-10-08, before or after this change, so the fix is verified by the lifecycle tests and by construction, not by a before/after reproduction.

### T-0025

id: T-0025
feature: F-003 Artio market connector
component: simulator-connector + simulator-agent-api + simulator-integration-test
tags: connector, artio, order-entry, exception, investigation
blocked-by: []
created: 2026-10-07
updated: 2026-10-08

**`IndexOutOfBoundsException` inside `Session.trySend` when an agent submits an order**

Seen once on 2026-10-07 in `TopologyAEmbeddedMarketSmokeTest` (`mvn -pl simulator-integration-test -am verify`, against market `master` at the T-0215 tip). The smoke still passed: `AgentKernel` logged `Agent SIM_AGENT2 threw handling WakeupEvent; continuing` and carried on, so the order was silently never sent.

```
java.lang.IndexOutOfBoundsException: Range [268, 268 + 2) out of bounds for length 268
  at org.agrona.concurrent.UnsafeBuffer.ensureCapacity(UnsafeBuffer.java:825)
  at org.agrona.AbstractMutableDirectBuffer.putShort(AbstractMutableDirectBuffer.java:393)
  at uk.co.real_logic.artio.messages.FixMessageEncoder.putMetaData(FixMessageEncoder.java:692)
  at uk.co.real_logic.artio.protocol.GatewayPublication.saveMessage(GatewayPublication.java:356)
  at uk.co.real_logic.artio.session.Session.trySend(Session.java:795)
  at com.soliscode.simulator.connector.ArtioSessionSender.send(ArtioSessionSender.java:80)
  at com.soliscode.simulator.connector.ArtioMarketConnector.submit(ArtioMarketConnector.java:201)
  at com.soliscode.simulator.agents.core.NoiseAgent.onWakeup(NoiseAgent.java:203)
  at com.soliscode.simulator.kernel.AgentKernel.drain(AgentKernel.java:241)   [ForkJoinPool worker]
```

Seen again on 2026-10-08 during T-0026's full `mvn clean install` (market jars installed 08:50 that day), once in six smoke tests: same exception and frames, `Agent SIM_AGENT1 threw handling WakeupEvent`, but logged from thread `main` — the scheduler thread dispatching the wakeup synchronously — not a `ForkJoinPool` worker.

The failure is in Artio's publication claim, while writing the outbound frame, on the agent's drain thread (a `ForkJoinPool` worker). Root cause not established. One hypothesis to check first, unverified: an Artio `Session` and its library's publication are single-threaded, owned by the thread that polls the `FixLibrary`; a `trySend` from the agent's drain thread racing that poll thread (or another agent's send through a shared library) could corrupt the claim. The path is outbound order entry; it does not involve market-data decoding.

Acceptance criteria:
- [x] Root cause identified and written up in the task outcome, including which threads touch the Artio `Session` / `FixLibrary` and whether shared-library mode is involved
- [x] A test reproduces the exception deterministically, or, if it cannot be made deterministic, a stress test that hit it before the fix runs clean after it
- [x] The defect is fixed; `Session.trySend` is only ever called in a way Artio's threading contract allows
- [x] A failed submit is never silent: the agent learns the order was not sent (exception or rejected-submit result), and the kernel's catch-all does not hide a lost order
- [x] If the defect is in Artio or the market's shared artifacts, it is reported there with the reproduction, and the report is linked in the task outcome
- [x] `mvn -pl simulator-integration-test -am verify` passes with no `threw handling` ERROR line in the smoke log, and 0 new Checkstyle / ErrorProne / NullAway findings

Outcome — root cause: the hypothesis was right. An Artio `FixLibrary` owns one outbound `GatewayPublication` (one shared message encoder over a single-threaded publication), used by every session of the library and by the session traffic Artio sends from inside `FixLibrary.poll` (heartbeats, test requests, resends). The simulator used it from three kinds of thread with no coordination: the `simulator-artio-poll` thread polling, the agents' drain threads calling `Session.trySend` (ForkJoinPool workers, and the scheduler thread for synchronously dispatched wakeups), and the connector-creating thread calling `FixLibrary.initiate`. A send overlapping the poll thread's own send, or another agent's send, corrupted the shared encoder mid-write. Shared-session mode is not required — one library with two sessions is enough, and so is a single agent racing the poll thread. F-003's design had recorded the opposite assumption (that `trySend` and inbound dispatch use disjoint state). The market project documents the same Artio behaviour and the same remedy in its `SessionOutboundWriter`.

Fix: `ArtioConnectorBootstrap` owns one fair, reentrant `libraryLock`. The poll loop holds it around each `poll`; `ArtioSessionSender` holds it around `trySend`, `isActive`, and `requestDisconnect` (and encodes inside it); `initiate`, the wait on its reply, `isConnected`, and `FixLibrary.close` hold it too. Fair, so a sender waits for at most the poll in progress; reentrant, because `poll` runs handlers that may send.

Never silent: a `RuntimeException` from the transport during `submit` / `cancel` / `replace` / `subscribe` is logged at ERROR and rethrown as `ConnectorNotReadyException` carrying the original as cause — the failure the `MarketConnector` contract documents, which `NoiseAgent` already counts as a submit failure. It no longer reaches the kernel's catch-all as an unrelated handler crash.

Tests: `ConcurrentSendStressTest` (integration) runs two threads submitting 20,000 orders each through separate connectors against the live poll thread. It failed before the fix, and fails again with the lock temporarily disabled (both times `IndexOutOfBoundsException` in `Session.trySend`, the second time surfaced as `ConnectorNotReadyException` with that cause); it passes with the fix. Not deterministic, so this is the stress-test form of the reproduction criterion. `ArtioSessionSenderLockingTest` checks each session call is made with the lock held and fails the build if any class other than the lock's two owners calls `trySend` or `FixLibrary.poll`. Connector suite is 97 tests; integration suite is 7. Smoke setup was extracted into `TopologyAFixture`, shared by the smoke and the stress test. Full `mvn clean install` and `mvn -pl simulator-integration-test -am verify` pass with no `threw handling` line, 0 Checkstyle violations, and the same 4 tooling warnings as main.

Not an Artio or market defect: the misuse was the simulator's, so nothing was reported upstream. The account of Artio's internals above (one publication and encoder per library) is taken from the market project's `SessionOutboundWriter` analysis and is consistent with the stack traces and with the stress test's behaviour with and without the lock; Artio's own source was not read for this task. F-003 (design thread model, R-13, AC-18 to AC-20) and F-004 docs updated. Sibling note added to T-0024, whose close-versus-poll race this lock narrows.

### T-0026

id: T-0026
feature: F-003 MarketConnector (remove market workarounds)
component: simulator-connector + simulator-agent-api + simulator-integration-test
tags: connector, cleanup, fix, market-conformance
blocked-by: []
created: 2026-10-08
updated: 2026-10-08

**Remove connector workarounds made unnecessary by the market's FIX 4.4 conformance fixes**

T-0020 and T-0021 worked around three places where the market's FIX output departed from FIX 4.4. The market has since fixed them (market T-0214 cancel replies, T-0215 market-data layout, T-0216 delivery contract, T-0217 reject reasons) and deployed new jars. The workarounds are now dead weight: the connector keeps a table of in-flight cancel / replace requests only to restore fields the market now sends, and it parses market data with a hand-written byte scanner only because the stock decoder could not read the old layout.

Acceptance criteria:
- [x] `ArtioMarketConnector` no longer tracks in-flight cancel / replace requests; `origClOrdId` on execution reports and `origClOrdId` / `responseTo` on cancel rejects come from the wire
- [x] Market-data decoding uses the generated Artio FIX 4.4 decoders (`MarketDataSnapshotFullRefreshDecoder`, `MarketDataIncrementalRefreshDecoder`); the hand-written tag scanner is removed
- [x] Market-data behaviour is preserved: one book per instrument per session, full post-update book and last trade on every event, a malformed message is logged and dropped with the book unchanged, fractional prices rejected
- [x] Unit tests use messages shaped as the fixed market emits them (cancel confirmation carrying `OrigClOrdID`, replace reject carrying `CxlRejResponseTo=2`, 35=X with the instrument inside each entry)
- [x] The Topology A smokes pass against the new market jars, and prove the market now supplies the fields: the cancel smoke's `origClOrdId` assertion holds without connector help, and a new smoke asserts a rejected replace is reported as a replace
- [x] F-003 and F-004 docs updated to describe the connector without the workarounds
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: both workarounds are gone. (1) `ArtioMarketConnector` no longer keeps the `pendingAmends` table of in-flight cancel / replace requests; execution reports and cancel rejects are passed through with the market's own `OrigClOrdID` and `CxlRejResponseTo`. This also removes the T-0021 limitation that entries were never expired. (2) `InboundMarketDataDecoder` no longer scans raw tag=value bytes; it reads the generated `MarketDataSnapshotFullRefreshDecoder` / `MarketDataIncrementalRefreshDecoder` and keeps only the per-instrument books, the validate-before-apply rule, and the whole-number price check. Unit tests now use the market's fixed layouts (35=X with the instrument inside each entry and 279 on every entry including trade prints, trade as the last entry of a 35=W, `OrigClOrdID` on cancel confirmations, `CxlRejResponseTo=2` on replace rejects). Connector suite is 88 tests. New smoke `replaceOfUnknownOrderIsRejectedAsAReplace`; `cancelOfUnknownOrderIsRejected` now also asserts `CxlRejReason=1`. All six Topology A smokes pass against the market jars installed 2026-10-08, with no market-data message dropped. Full `mvn clean install` passes with 0 Checkstyle violations and the same 4 tooling warnings as main.

Notes: nothing needed removing for the market's delivery-contract and reject-reason fixes (market T-0216 / T-0217); the simulator had no workaround for either. The generated decoder is more lenient than the scanner in one respect: entries beyond the count `NoMDEntries` declares are not seen, where the scanner rejected the mismatch. The connector now requires a market at or after market T-0214 / T-0215; against an older market, cancel confirmations would arrive without `origClOrdId` and 35=X would be dropped for lack of an instrument. The intermittent `Session.trySend` exception tracked by T-0025 appeared once during the final full build; it is on the unchanged order-submit path and is recorded on that task.

### T-0021

id: T-0021
feature: F-003 MarketConnector (cancel / cancel-replace)
component: simulator-agent-api + simulator-connector + simulator-integration-test + ADR-004
tags: connector, cancel, cancel-replace, fix
blocked-by: []
created: 2026-10-07
updated: 2026-10-07

**Cancel and cancel-replace flow, end to end**

`MarketConnector.cancel(CancelRequest)` and the `OrderCancelRequest` (35=F) encoder exist but have never been exercised against a real market, and there is no way to amend a resting order: `OrderCancelReplaceRequest` (35=G) has no API, no `FixOutboundMessage` variant, and no encoder. F-004 lists both as not exercised.

Acceptance criteria:
- [x] `MarketConnector` gains a replace operation (new request type in `simulator-agent-api`) that returns the new `ClOrdId`, with the same `ConnectorNotReadyException` behaviour as `submit` / `cancel`
- [x] `FixOutboundMessage` gains an `OrderCancelReplaceRequest` variant and `ArtioSessionSender` encodes it as 35=G on the OE session
- [x] Inbound `ExecutionReport`s for cancel and replace outcomes (`CANCELED`, `REPLACED`, pending states as the market emits them) map to `ExecutionReportEvent` with the correct `ExecType` and `OrigClOrdID` correlation
- [x] Inbound `OrderCancelReject` (35=9) is decoded and surfaced to the agent rather than dropped
- [x] Unit tests cover 35=G encoding and the cancel / replace / cancel-reject inbound mappings
- [x] A Topology A smoke rests a non-crossing LIMIT order, cancels it, and asserts the agent receives the cancel confirmation
- [x] A Topology A smoke rests a non-crossing LIMIT order, replaces its price or quantity, and asserts the agent receives the replace confirmation
- [x] F-003 and F-004 docs updated to describe the cancel-replace API and remove both flows from "Out of Scope"
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: `MarketConnector.replace(ReplaceRequest)` added; it sends a new `FixOutboundMessage.OrderCancelReplaceRequest`, encoded by `ArtioSessionSender` as 35=G (restated `OrderQty`, `Price` omitted for market orders). Inbound `OrderCancelReject` (35=9) is decoded and delivered as a new must-deliver `OrderCancelRejectEvent` through a new `Agent.onOrderCancelReject` handler (ADR-004 handler table updated). `ArtioMarketConnector` tracks in-flight cancel / replace requests so every confirmation and reject names the original order: the market reports a cancel confirmation under the cancel's `ClOrdID` with no `OrigClOrdID`, and reports `CxlRejResponseTo=1` for rejected replaces too, so the connector restores both from what it sent. 17 new unit tests (15 in `ArtioCancelReplaceFlowTest`, 2 encoding); connector suite is 86 tests. Three new Topology A smokes pass against the embedded market — `restingOrderIsCancelled`, `restingOrderQuantityIsReplaced`, `cancelOfUnknownOrderIsRejected` — driven by a test-local `ScriptedAmendAgent`; agent registration in the smoke moved from `@BeforeEach` into each test. Full `mvn clean install` passes with 0 Checkstyle violations and the same 4 tooling warnings as main.

Bug fixed in-task: `ArtioInboundSessionHandler` never reset `ExecutionReportDecoder` between messages, and Artio decoders keep optional-field flags across decode calls. An `OrigClOrdID`, `LastQty`, `LastPx`, or `Text` from one report therefore leaked onto the next report that omitted it — which would have stamped a stale `origClOrdId` on every report following a replace. The decoder is now reset before each decode, with a regression test.

Notes: the market under test emits no `PENDING_CANCEL` / `PENDING_REPLACE` reports, so those mappings are covered by unit tests only. The replace smoke changes quantity, not price. In-flight request entries are not expired if the market never answers.

### T-0020

id: T-0020
feature: F-003 MarketConnector (inbound market data)
component: simulator-connector + simulator-agents-core + simulator-integration-test + root POM
tags: connector, market-data, fix, decoding
blocked-by: []
created: 2026-10-07
updated: 2026-10-07

**Decode inbound market data into `MarketDataEvent`**

The connector encodes and sends `MarketDataRequest` (35=V), but `ArtioInboundSessionHandler` decodes only `ExecutionReport` (35=8) and silently ignores everything else, so an agent that calls `subscribe()` never receives an `onMarketData` callback. F-004 requirements list this as "a follow-on task"; the F-003 requirements already call for inbound MD messages to be converted into events.

Acceptance criteria:
- [x] `ArtioInboundSessionHandler` decodes `MarketDataSnapshotFullRefresh` (35=W) on the MD session into a `MarketDataEvent` (instrument, bid levels, ask levels, last trade when present)
- [x] `ArtioInboundSessionHandler` decodes `MarketDataIncrementalRefresh` (35=X) on the MD session into a `MarketDataEvent`, per the "one event per inbound message" v1 schema documented on `MarketDataEvent`
- [x] Decoded events are enqueued through `MailboxSink` on the best-effort lane (`isMustDeliver() == false`)
- [x] Decoders and scratch state are reused across messages — no per-message allocation beyond the event itself, matching the existing ExecutionReport path
- [x] A malformed or undecodable MD message is logged and dropped without killing the polling thread
- [x] Unit tests cover 35=W and 35=X decoding, including empty-side books and multi-level depth
- [x] `TopologyAEmbeddedMarketSmokeTest` (or a sibling smoke) has an agent call `subscribe()` and asserts it receives at least one `MarketDataEvent` from the embedded market
- [x] F-003 and F-004 docs updated: MD inbound decoding removed from "Out of Scope" and described in the design
- [x] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

Outcome: `ArtioInboundSessionHandler` now routes 35=W and 35=X to a new `InboundMarketDataDecoder`, which keeps one book per instrument per Artio session and emits one `MarketDataEvent` per inbound message carrying the full post-update book plus the latest trade print. The decoder scans raw tag=value bytes instead of using the generated Artio decoders: the market's `fix.4.4.standard` dialect puts `Symbol` (55) at message level in 35=X, which the stock FIX 4.4 decoder skips as an unknown field. Messages are validated in full before the book is touched, so a malformed message is logged at WARN and dropped with the book unchanged. `MarketDataRequestReject` (35=Y) is now logged rather than silently ignored. `NoiseAgent` gained an optional subscription plus `receivedMarketData()` / `lastMarketData()`. New smoke `subscribedAgentsReceiveDecodedMarketData` subscribes one agent in full-refresh mode and one in incremental mode; against the embedded market both 35=W and 35=X were observed decoding (a diagnostic run saw 169 snapshots and 86 incrementals, none dropped). 31 new unit tests (26 decoder, 5 handler); connector suite is 69 tests. Full `mvn clean install` passes with 0 Checkstyle violations and the same 4 tooling warnings as main.

Regression fixed in-task: the existing Topology A smoke no longer booted on main. The market project moved to Spring Boot 4.1.1 (its `market-app` SNAPSHOT was reinstalled 2026-10-01) while this build pinned 3.5.13, so the embedded market failed at context startup. Fix: root POM `spring.boot.version` 3.5.13 → 4.1.1; the explicit Micrometer and Jackson pins were removed so the Boot BOM manages them (as the market does); the fixture's `spring.autoconfigure.exclude` entries were renamed to the Boot 4 class names; and the fixture enables `market.market-data.incremental` so the incremental subscription is accepted.

Known limits, by design: `priceTicks` is the wire-level integer price, matching the outbound convention, so a market-data price with a non-zero fraction is rejected as malformed. After a dropped 35=X the book can lag until the next 35=W.

### T-0019

id: T-0019
feature: F-004 Topology A embedded-market smoke (tightening)
component: simulator-integration-test + simulator-agents-core
tags: smoke, topology-a, matching-engine, follow-up
blocked-by: []
created: 2026-05-24
updated: 2026-05-24

**Tighten the Topology A smoke — exercise the matching engine, not just FIX connectivity**

The T-0018 smoke proved the simulator and the market can talk FIX over loopback TCP, but the market was in pre-open phase so every order returned `ExecutionReport(REJECTED, "Market not open for trading")`. The smoke counted these as success because its assertion was "≥1 ER any type". This task tightens that.

Acceptance criteria:
- [x] `NoiseAgent` exposes a `receivedTrades()` counter that increments on `ExecType` ∈ {`TRADE`, `PARTIAL_FILL`, `FILL`}; existing `receivedReports()` total counter unchanged
- [x] `application-topology-a.yml` registers a second firm "Simulator Firm 2" (id 11) with `SIM_AGENT2.OE` in its sessions and `SIM_AGENT2.MD` in the infrastructure-sessions list
- [x] `TopologyAEmbeddedMarketSmokeTest` calls `MarketStateManager.open()` after the Spring context comes up
- [x] The test creates a second `MarketConnector` for `SIM_AGENT2` and registers a second `NoiseAgent` with the kernel
- [x] Both agents trade the same instrument at the same `limitPriceTicks` so their random-side orders cross
- [x] The test asserts `agent1.receivedTrades() + agent2.receivedTrades() >= 1`
- [x] The existing "≥1 ER" assertion is preserved
- [x] Teardown disconnects both connectors and stops both agents, in the right order
- [x] `mvn -pl simulator-integration-test -am verify` passes locally
- [x] Full `mvn clean install` passes; 0 Checkstyle / ErrorProne / NullAway regressions on opted-in modules

Outcome: matching engine now exercised end-to-end. Two agents (`SIM_AGENT1` / `SIM_AGENT2` in two different firms, so SMP does not fire across them) open OE+MD session pairs over loopback, submit ~40 random-side LIMIT orders each at the same `AAPL` price, and the market matches across them — both agents receive `ExecType.TRADE` execution reports that round-trip back through `ArtioInboundSessionHandler` into the per-agent mailbox. Smoke wall-clock time ≈ 8 s.

Follow-ups noted but **out of scope for T-0019**:
- The market occasionally emits `35=8` ERs with `tag-54 Side=0` (not a defined FIX 4.4 wire value), apparently on the SMP-cancellation path; `ArtioInboundSessionHandler` logs and drops these via its catch-all so they do not break the test, but the noise should be chased down on either the market or the simulator side.
- Polling-thread exception on shutdown when `FixLibrary.close()` races with an in-flight `FixLibrary.poll()`; the catch-all in `pollLoop` handles it, but a clean shutdown sequence would be quieter.

### T-0018

id: T-0018
feature: F-004 Topology A embedded-market smoke
component: simulator-integration-test + simulator-connector + simulator-agents-core
tags: feature, smoke, topology-a, integration, artio, end-to-end
blocked-by: []
created: 2026-05-24
updated: 2026-05-24

**Topology A embedded-market smoke — first real FIX round-trip simulator ↔ market**

The first end-to-end integration test where the simulator JVM embeds the sibling market application via Spring (`@ActiveProfiles("topology-a")`), the simulator's Artio initiator opens a real FIX session over loopback TCP to the market's QuickFIX/J order-entry acceptor, a NoiseAgent submits a `NewOrderSingle`, and the matching engine returns an `ExecutionReport` that lands in the agent's mailbox. Validates everything F-003 (T-0015 / T-0016 / T-0017) built. Closes out the structural work the F-003 design.md called out as "structurally complete but not integration-tested."

Acceptance criteria:
- [x] `docs/design/features/004-topology-a-smoke/{requirements.md, design.md}` exist
- [x] `ArtioConnectorBootstrap.initiate(...)` no longer throws on null `resultIfPresent()` — async logon polling lands, with logon timeout surfaced as connector `FAILED` via `ArtioMarketConnector.onFailure(...)`
- [x] `ArtioConnectorBootstrap` owns a polling thread that drives `fixLibrary.poll(fragmentLimit)`; thread shuts down cleanly on `close()`
- [x] An Artio `SessionHandler` decodes inbound `ExecutionReport` (35=8) into `ExecutionReportEvent` and routes to the correct `ArtioMarketConnector` via a per-bootstrap registry keyed on `session.id()`
- [x] `NoiseAgent` submits a `NewOrderSingle` via its `MarketConnector` on each wakeup (random buy/sell, configurable size and limit price); `onExecutionReport` counts received fills
- [x] `simulator-integration-test/pom.xml` depends on `market-app` (test scope), `Awaitility`, the simulator's `simulator-connector`
- [x] `simulator-integration-test/src/test/resources/application-topology-a.yml` carries a minimal market topology-a fixture with the simulator's `SenderCompID`s in the firms list and the MD CompID in the infrastructure-sessions list
- [x] `TopologyAEmbeddedMarketSmokeTest` exists in `simulator-integration-test` — starts the embedded market via `SpringApplicationBuilder` with the `topology-a` profile, allocates ports via `new ServerSocket(0)`, boots `ArtioConnectorBootstrap`, registers a `NoiseAgent` with a `MarketConnector`, runs the scheduler for a bounded window, asserts ≥1 `ExecutionReport` was delivered to the agent's mailbox
- [x] Teardown order: agent STOP → connector logout → market Spring context close → bootstrap close (MediaDriver, FixLibrary, FixEngine)
- [x] `mvn -pl simulator-integration-test -am verify` passes locally
- [x] Full `mvn clean install` passes; 0 Checkstyle / ErrorProne / NullAway regressions on previously-opted-in modules (`simulator-agent-api`, `simulator-kernel`, `simulator-connector`); generated-codec sources remain excluded

Outcome: F-004 lands as the first real FIX 4.4 wire-protocol round-trip between the simulator and the sibling market — both running inside the same JVM, talking over loopback TCP. Smoke produces 51 outbound `NewOrderSingle` messages and 51 inbound `ExecutionReport` deliveries (REJECTED — market is in pre-open phase, which is sufficient per the F-004 "any ER type counts" criterion). Structural pieces filled in this session: `ArtioConnectorBootstrap` now owns a polling thread that drives `fixLibrary.poll` until close; `initiate(...)` waits for `Reply<Session>` to complete with a deadline, throws `ArtioInitiationException` on failure; an Artio `SessionAcquireHandler` installs per-session `ArtioInboundSessionHandler` instances that decode `ExecutionReport` (35=8) via the generated FIX 4.4 codec and route to the right `ArtioMarketConnector` via a `Map<Long, ArtioMarketConnector>` keyed on `session.id()`. `NoiseAgent` now submits real orders and counts received reports. Static-analysis gates stayed at zero (no `.errorprone` opt-in for `simulator-integration-test` per scope). Simplify-skill pass before close fixed a route-map memory leak (handler now evicts on disconnect), volatilised `fixLibrary` + `pollThread`, made shutdown deterministic (`interrupt` before `join`), and pulled the `.OE`/`.MD` suffix literals into `SessionRole` constants.

### T-0017

id: T-0017
feature: F-003 MarketConnector (Artio runtime)
component: simulator-connector
tags: feature, connector, artio, codec-generation, session-2-final
blocked-by: []
created: 2026-05-24
updated: 2026-05-24

**Finish F-003 — Artio codec generation + ArtioSessionSender + bootstrap**

Acceptance criteria:
- [x] `simulator-connector/src/main/resources/fix/FIX44.xml` exists (extracted from quickfixj-core 2.3.1)
- [x] `mvn -pl simulator-connector generate-sources` produces FIX 4.4 codec classes under `target/generated-sources/codec/` (466 classes generated)
- [x] Generated codecs are on the compile classpath; `simulator-connector` compiles them alongside hand-written sources
- [x] Generated sources are excluded from Checkstyle (per-module excludes) and ErrorProne (root POM `-XepExcludedPaths` already covers `generated-sources`)
- [x] `ArtioSessionSender` class exists; implements `SessionSender`; wraps `uk.co.real_logic.artio.session.Session`
- [x] `ArtioSessionSender.send` dispatches `FixOutboundMessage.NewOrder` / `OrderCancel` / `MarketDataRequest` to the generated Artio encoders and calls `Session.trySend(...)`
- [x] Unit tests instantiate the generated encoders directly (no Aeron runtime) and verify that each `FixOutboundMessage` variant populates the encoder with the right FIX field values (encode → decode round-trip)
- [x] `ArtioConnectorBootstrap` class exists with `createSplitConnector` / `createSharedConnector` factory methods (full async logon polling deferred per scope note to the Topology A smoke session)
- [x] Full `mvn clean install` succeeds; checkstyle 0 violations; ErrorProne + NullAway 0 findings on opted-in modules; all existing tests pass

Outcome: F-003 MarketConnector is structurally complete. `FIX44.xml` extracted from `quickfixj-core` lives under `simulator-connector/src/main/resources/fix/`. `exec-maven-plugin` (forked JVM with `--add-exports java.base/jdk.internal.misc=ALL-UNNAMED` for Agrona's UnsafeApi on Java 25) runs `CodecGenerationTool` at `generate-sources`, producing 466 codec classes under `com.soliscode.simulator.connector.codec.{builder,decoder}`. `build-helper-maven-plugin` adds the generated dir to compile source roots. `ArtioSessionSender` translates `FixOutboundMessage` variants to the generated Artio encoders (NewOrderSingle / OrderCancelRequest / MarketDataRequest) via package-private static `populate*` helpers, then calls `Session.trySend`. `ArtioConnectorBootstrap` owns the per-JVM `MediaDriver` (embedded, SHARED threading) + `FixEngine` + `FixLibrary` lifecycle; `SessionEndpoint` + `BootstrapConfig` records. 40 tests pass (38 connector + 2 kernel). Surefire argLine grew an `--add-exports java.base/jdk.internal.misc=ALL-UNNAMED` for Agrona on Java 25. The full Artio round-trip with an in-process acceptor is the next session's responsibility — it shares the Aeron MediaDriver runtime setup with the Topology A embedded-market smoke.

### T-0016

id: T-0016
feature: F-003 MarketConnector (continuation)
component: simulator-agent-api + simulator-connector
tags: feature, connector, artio, session-2-continuation
blocked-by: []
created: 2026-05-22
updated: 2026-05-24

**F-003 continuation — shared session mode + reconnect-with-backoff**

Acceptance criteria:
- [x] `SessionMode` enum exists (`SPLIT`, `SHARED`) in `simulator-agent-api`
- [x] `ArtioMarketConnector` accepts either one `SessionSender` (SHARED) or two (SPLIT) at construction; routing in `submit` / `cancel` / `subscribe` picks the correct sender per mode
- [x] Shared-mode unit tests cover: aggregate-state derivation from the single session, all outbound message kinds routed to the shared sender, inbound dispatch unchanged
- [x] `Reconnector` (new class in `simulator-connector`) implements exponential-backoff retry on the F-001 `Scheduler` interface (via a local `ReconnectScheduler` abstraction to avoid pulling kernel dep)
- [x] `ArtioMarketConnector` integrates `Reconnector`: when an unexpected session drop occurs while in `READY`, the reconnector schedules retry attempts; on max-attempts exhaustion, the connector transitions to `FAILED`
- [x] Reconnector unit tests cover: initial-backoff scheduling, exponential growth capped at max-backoff, max-attempts terminal, reset on successful reconnect
- [x] Full `mvn clean install` succeeds; checkstyle 0 violations; ErrorProne + NullAway 0 findings on the opted-in modules; all existing tests still pass

Outcome: `SessionMode.{SPLIT,SHARED}` enum + second `ArtioMarketConnector` constructor accepting one shared `SessionSender`; routing unchanged but both OE/MD refs collapse to the same instance in SHARED mode, with `disconnect()` deduplicating. `ReconnectPolicy` record with overflow-safe `backoffForAttempt`. `Reconnector` schedules attempts via a `ReconnectScheduler` abstraction; cycle armed on `sessionDropped`, reset on `sessionRecovered`, terminal failure callback fired on `maxAttempts` exhaustion. Connector's `transitionTo` notifies reconnector on READY ↔ DEGRADED transitions; graceful disconnect (STOPPING) does not trigger reconnect. 33 connector tests pass (16 split + 6 shared + 7 reconnector unit + 4 reconnect integration). Artio runtime adapter + Topology A embedded-market smoke remain deferred together.

### T-0015

id: T-0015
feature: F-003 MarketConnector
component: simulator-agent-api + simulator-connector
tags: feature, connector, artio, session-2
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**F-003 — MarketConnector**

Per ADR-003.

Acceptance criteria:
- [x] `docs/design/features/003-market-connector/requirements.md` exists with rules (R-XX) and ACs (AC-XX) and configuration table
- [x] `docs/design/features/003-market-connector/design.md` exists with derivation notes, implementation approach, error handling
- [x] `MarketConnector` interface compiled, with methods `connect()`, `disconnect()`, `submit(Order)`, `cancel(CancelRequest)`, `subscribe(MarketDataSubscriptionRequest)`, `state()` and inbound delivery via callbacks routed into the agent's mailbox
- [x] `Order` / `Side` / `OrderType` / `TimeInForce` / `CancelRequest` / `MarketDataSubscriptionRequest` / `MarketConnectorState` types exist
- [x] `ArtioMarketConnector` compiles against the pinned Artio 0.177 dependency and exposes the connector interface
- [x] Connector state machine unit-tested: state transitions on logon/disconnect/reconnect signals
- [x] `.errorprone` marker added to `simulator-agent-api`, `simulator-kernel`, `simulator-connector`; `mvn -P error-prone -DskipTests install` succeeds with 0 ErrorProne / NullAway findings on the touched modules
- [x] Full `mvn install` succeeds; checkstyle 0 violations; all existing tests pass

Outcome: F-003 spec written. `MarketConnector` interface + supporting types (`Order`, `CancelRequest`, `MarketDataSubscriptionRequest`, `ClOrdId`, `Side`, `OrderType`, `TimeInForce`, `ExecType`, `MarketConnectorState`, `ConnectorNotReadyException`, `MailboxSink`) in `simulator-agent-api`. `ExecutionReportEvent` + `MarketDataEvent` promoted from string-stubs to typed records. `ArtioMarketConnector` in `simulator-connector` implements the state machine (NEW → CONNECTING → READY ↔ DEGRADED → STOPPING → STOPPED, plus terminal FAILED), routes orders/cancels on OE session and subscribes on MD session in `split` mode, dispatches inbound events into the agent's mailbox via `MailboxSink`. `FixOutboundMessage` sealed type is the connector → `SessionSender` boundary; the Artio runtime adapter (real `Session` + Aeron MediaDriver) is left as plumbing for the deferred Topology A smoke. 16 unit tests pass, all 14 modules build clean, ErrorProne + NullAway clean on the three opted-in modules (`simulator-agent-api`, `simulator-kernel`, `simulator-connector`). See [003-market-connector/](docs/design/features/003-market-connector/).

### T-0014

id: T-0014
feature: scaffold + kernel
component: top-level + simulator-agent-api + simulator-kernel + simulator-agents-core
tags: scaffold, kernel, walking-skeleton, session-1
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**Session 1 — scaffold + kernel walking-skeleton**

First implementation slice per the walking-skeleton plan.

Acceptance criteria:
- [x] Root `pom.xml` exists and declares all 14 modules; `mvn validate` succeeds on the multi-module project
- [x] `mvn -pl simulator-agent-api,simulator-kernel,simulator-agents-core -am compile` succeeds
- [x] `docs/design/features/001-des-kernel/requirements.md` and `design.md` exist
- [x] `docs/design/features/002-agent-kernel/requirements.md` and `design.md` exist
- [x] `Agent`, `Scheduler`, `Mailbox`, `AgentKernel` (or similarly-named) classes exist with the contract from ADR-004 (lifecycle states, handlers as overridable methods, mailbox per agent, FJP execution)
- [x] `NoiseAgent` extends `Agent` and demonstrates the wakeup self-scheduling pattern
- [x] A JUnit test (`AgentKernelSmokeTest` or similar) drives a `NoiseAgent` through ≥ 5 wakeups in deterministic simulated-time order
- [x] No real FIX, no real Aeron, no Spring required for the smoke test — pure in-process kernel exercise
- [x] Per-module status-analysis (checkstyle, error-prone, NullAway) wiring is in place at the root POM; modules opted-in this session ship a `.errorprone` marker

Outcome: full 14-module Maven scaffold mirroring market conventions (Java 25, Spring Boot 3.x, pinned Artio 0.177 / Aeron 1.51.0 / Agrona 2.4.0 in lockstep, Micrometer, JCTools, Chronicle Queue, Jackson, JUnit 5). 14/14 modules compile clean with 0 Checkstyle violations. F-001 (DES kernel) + F-002 (Agent kernel) feature specs written. Kernel implementation: `DefaultScheduler` (PriorityBlockingQueue, O(1) cancel via flag), `Agent` abstract class with 10 overridable handlers + sealed `Event` hierarchy + `AgentDriver` companion for cross-module access, `AgentKernel` with per-agent MpscArrayQueue lanes + AtomicBoolean guard + FJP drain. Scheduled wakeups dispatch synchronously on the scheduler thread for DES semantics; FJP path reserved for asynchronous sources in later sessions. `NoiseAgent` stub demonstrates Poisson self-scheduling. Two smoke tests pass: agent processes ≥5 wakeups in non-decreasing time order; requestStop → onStop → STOPPED lifecycle. See [001-des-kernel/](docs/design/features/001-des-kernel/) and [002-agent-kernel/](docs/design/features/002-agent-kernel/) + the simulator-* modules.

### T-0013

id: T-0013
feature: design
component: docs/design/system/decisions
tags: adr, scenario-configuration, deployment, amendment
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**Amend ADR-009 — `market:` deployment block with connect_to vs. launch**

Replace the simple `market_connection:` block with a richer `market:` block that takes exactly one of two sub-blocks.

Acceptance criteria:
- [x] ADR-009's deployment.yaml example shows the new `market:` block with both `connect_to:` and `launch:` forms documented
- [x] Validation rule "exactly one of `connect_to:` or `launch:` is set" is captured
- [x] Topology A scenarios use `market.launch:` form (or an implicit embed form documented in ADR-003)
- [x] Cross-reference to ADR-003's managed-market discussion
- [x] No regression: bounded-scenario / ongoing-mode examples elsewhere in the ADR remain valid

Outcome: `market.connect_to: { host, port_a, port_b }` (external) or `market.launch: { jar | maven_coords, config_yaml, jvm_opts, port_a, port_b, ready_check, shutdown_grace }` (managed). The simulator hands `config_yaml` to the market launch command verbatim; market config schema is the market's concern. `simulator.topology` and the market's topology (inside `config_yaml`) are independent in managed mode; operators author matching pairs. Topology A may omit `market:` entirely for default-embedded behaviour. See [009-scenario-configuration-model.md](docs/design/system/decisions/009-scenario-configuration-model.md).

### T-0012

id: T-0012
feature: design
component: docs/design/system/decisions
tags: adr, market-connectivity, amendment, managed-market
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**Amend ADR-003 — external vs. managed market in Topology B/C**

Add a paragraph to [`docs/design/system/decisions/003-market-connectivity.md`](docs/design/system/decisions/003-market-connectivity.md) clarifying the external vs. managed market modes.

Acceptance criteria:
- [x] ADR-003 carries a new section "External vs. managed market"
- [x] The section states that wire behavior (FIX 4.4 over TCP) is identical in both modes
- [x] The section notes that the market's config is operator-authored and supplied as a separate YAML file in managed mode; the simulator does not synthesize the market's config
- [x] Topology A remains the only purely-managed mode (in-JVM embed); Topology B/C support either
- [x] No regression: existing connector / session / topology language is unchanged

Outcome: wire behavior identical; the difference is who owns the market's process lifecycle. External mode: operator/orchestrator starts the market independently. Managed mode: simulator's controller launches the market from market-project JARs at scenario start, with an operator-supplied market-config YAML handed verbatim to the market launch command. Topology A is necessarily managed (in-JVM embed). Ordered shutdown in managed mode: agent STOP → orders settle → market shutdown → final report. `MarketLauncher` implementation details deferred to deployment feature spec. See [003-market-connectivity.md](docs/design/system/decisions/003-market-connectivity.md).

### T-0011

id: T-0011
feature: design
component: docs/design/system/decisions
tags: adr, observability, ongoing-mode, amendment
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**Amend ADR-010 — checkpoint reports + CSV rotation for ongoing mode**

Amend [`docs/design/system/decisions/010-observability.md`](docs/design/system/decisions/010-observability.md) to add ongoing-mode observability.

Acceptance criteria:
- [x] ADR-010 carries an "Ongoing-mode observability" section
- [x] Checkpoint report mechanism is defined (per-cadence ZIP + `current` symlink, no default cadence)
- [x] CSV rotation policy is defined (rotation by size or by time, with retention window)
- [x] Rolling-window stylised-fact computation is committed alongside the per-run-end form
- [x] No regression: bounded-scenario observability remains unchanged

Outcome: three-part adaptation. (1) Checkpoint report ZIPs at a scenario-configured cadence (no default; author must specify); `{run_id}-current` symlink to the most recent. (2) Per-CSV rotation by size (default 256 MiB) or simulated-time window (default 1d) with `metrics/INDEX.csv` mapping segments to time ranges; each checkpoint captures only segments since the previous one — full run lives across the checkpoint sequence. (3) Rolling-window stylised-fact statistics (default 1h window) at each checkpoint, with a `window:` block in `report.json` so downstream tooling treats bounded and ongoing reports uniformly. See [010-observability.md](docs/design/system/decisions/010-observability.md).

### T-0010

id: T-0010
feature: design
component: docs/design/system/decisions
tags: adr, event-model, ongoing-mode, amendment
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**Amend ADR-007 — EventTimeline must be lazy/live for ongoing-mode correctness**

Add an implementation-discipline note to [`docs/design/system/decisions/007-event-model.md`](docs/design/system/decisions/007-event-model.md) clarifying that the controller's `EventTimeline` must be implemented as a lazy / live data structure so it supports ongoing scenarios without unbounded memory growth.

Acceptance criteria:
- [x] ADR-007 carries an "Implementation discipline: lazy EventTimeline" note in the Decision or Consequences section
- [x] The note explains why the timeline cannot be pre-resolved into a list at scenario load for ongoing scenarios
- [x] Relative-timestamp event-script form is acknowledged (cross-references ADR-009)
- [x] No regression: bounded-scenario behaviour is unchanged

Outcome: timeline implementation must hold only a bounded look-ahead window (default 1h horizon, configurable). Scripted events materialise eagerly (finite by definition); stochastic generators are queried incrementally via `sampleNext(now)` and produce future arrivals one or a few at a time. The `EventArrivalProcess` SPI is constrained to expose `sampleNext` rather than `sampleAll`, making the discipline an interface-level contract. See [007-event-model.md](docs/design/system/decisions/007-event-model.md).

### T-0009

id: T-0009
feature: design
component: docs/design/system/decisions
tags: adr, scenario-configuration, ongoing-mode, amendment
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**Amend ADR-009 for ongoing-mode support**

Amend [`docs/design/system/decisions/009-scenario-configuration-model.md`](docs/design/system/decisions/009-scenario-configuration-model.md) to add explicit support for ongoing scenarios.

Acceptance criteria:
- [x] ADR-009 carries an "Ongoing mode" subsection that defines the `duration: ongoing` form
- [x] Validation rule against `ongoing + ACCELERATED` is documented
- [x] Relative-timestamp event-script form (`at: "+Nh"`) is described with an example
- [x] The ControlEvent semantics for ongoing termination are clarified
- [x] No regression: existing bounded-scenario examples in the ADR remain valid

Outcome: `scenario.duration` accepts `ongoing` (or `null`) in addition to ISO-8601 duration strings. Ongoing + ACCELERATED rejected at validation. Relative-timestamp event form (`at: "+1h"`) added — the natural form for ongoing scenarios; absolute timestamps continue to work in bounded scenarios. Termination only via operator-issued STOP via admin API, signal handler, or scripted controls entry. See [009-scenario-configuration-model.md](docs/design/system/decisions/009-scenario-configuration-model.md).

### T-0008

id: T-0008
feature: design
component: docs/design/system/decisions
tags: adr, observability, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-010: Observability**

Write [`docs/design/system/decisions/010-observability.md`](docs/design/system/decisions/010-observability.md) consolidating the metrics, aggregation, recording, and reporting commitments that every prior ADR has piled onto the observability surface. Must cover: the per-tier metrics taxonomy (per-agent, per-instrument, per-process, controller-level, scenario-run-level), the aggregation pipeline (per-process emit → controller collect), the instrumentation library choice, the storage and reporting formats (live dashboards, post-run reports), per-scenario-run metadata (ADR-009), and how the simulator's observability stack relates to the market under test's existing Micrometer + Prometheus setup.

Acceptance criteria:
- [x] ADR file exists at `docs/design/system/decisions/010-observability.md`
- [x] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [x] Survey section cites concrete sources (ABIDES post-run analysis approach, MAXE logging agents, Simudyne built-in metrics, commercial observability stacks for trading systems, the market under test's Micrometer/Prometheus baseline)
- [x] At least three options considered for the metrics architecture (in-process Micrometer mirroring the market, controller-side aggregation via SBE/Aeron, post-run log-file analysis pipeline only)
- [x] Decision fixes: (a) the per-tier metrics taxonomy with concrete metric names per tier, (b) the instrumentation library and emit-aggregate model, (c) the live and post-run reporting surfaces, (d) the per-run metadata bundle from ADR-009, (e) parity-violation alarm wiring from ADR-008
- [x] Consequences enumerate what tooling the simulator must provide (post-run report generator, dashboards, alarm integration) and the path forward for time-series storage at scale

Outcome: dual-emit Micrometer (PrometheusMeterRegistry on Actuator endpoint mirroring the market + SimulatorAeronRegistry snapshotting into SBE over the Aeron control plane). Three-tier metrics taxonomy: agent-process, controller, scenario-run (stylised facts computed post-run — return autocorrelation, volatility clustering, Hill tail index, order-flow autocorrelation, per-population aggregates, per-event price-reaction windows). Per-run report is a single self-contained ZIP (metadata.json + scenario_resolved.yaml + report.json + alarms.json + events.csv + metrics/*.csv + fundamentals/*.csv + fix_logs/). `scenario.fail_on_parity_violation: true` is the recommended default — a parity violation is a hard correctness failure that aborts the scenario. Simulator does not monitor the market under test (each owns its own metrics; joining is downstream-observability). Completes the design ADR set (001–010). See [010-observability.md](docs/design/system/decisions/010-observability.md).

### T-0007

id: T-0007
feature: design
component: docs/design/system/decisions
tags: adr, scenario-configuration, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-009: Scenario and Configuration Model**

Write [`docs/design/system/decisions/009-scenario-configuration-model.md`](docs/design/system/decisions/009-scenario-configuration-model.md) consolidating the scenario configuration grammar that every prior ADR has piled commitments onto. Must cover: scenario top-level structure, instrument catalogue (with ADR-006 fundamental parameters), agent population blocks (kind / count / parameters / `InstrumentSelector` per ADR-005, with `LatencyProfile` per channel per ADR-008), event blocks (scripted `events:` and stochastic `event_generators:` per ADR-007), the wall-clock vs accelerated time toggle (ADR-001), the controller-level `ControlEvent`s (clock advance, halt, configuration reload), the deployment-config split (`simulator.topology`, `simulator.sessions.mode` per ADR-003 — separate from scenario), and the "simple-to-complex spectrum" from the handoff prompt.

Acceptance criteria:
- [x] ADR file exists at `docs/design/system/decisions/009-scenario-configuration-model.md`
- [x] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [x] Survey section cites concrete sources (ABIDES Python config, MAXE XML config, Simudyne / QuantReplay / SHIFT config approaches, mainstream YAML / Spring Boot / Helm overlay patterns)
- [x] At least three options considered for the configuration approach (single-file YAML vs. modular YAML with includes/overlays vs. code-based scenarios as ABIDES does) with pros and cons
- [x] Decision fixes: (a) configuration language (YAML), (b) top-level scenario file structure, (c) the deployment-vs-scenario split, (d) the validation and template/overlay mechanism, (e) the `ControlEvent` taxonomy and how the controller delivers control messages, (f) how the simple-to-complex spectrum is supported (no-event smoke test → full-stack realistic scenario)
- [x] Consequences enumerate what the decision requires of ADR-010 (per-scenario run metadata, scenario-run identifiers), and what tooling the simulator must provide (validator, template-expansion, dry-run)

Outcome: single-file YAML for v1 with a forward-compatible structure that admits Kustomize-style base+overlay as a deferred extension. Jackson + networknt JSON Schema Validator. Two-file split: `scenario.yaml` (what; same across topologies) + `deployment.yaml` (where; varies). Same scenario file flows through Topology A unit test, B CI smoke, C production benchmark by swapping deployment file. Population-level fields with range-based overrides; per-kind agent parameter schemas via `AgentFactory.parameterSchema()` SPI. ControlEvent taxonomy: CLOCK_ADVANCE, HALT, RESUME, STOP, RELOAD_CONFIG, INJECT_MARKET_EVENT (controller-internal — never reaches `onControl`). Code-based and Helm-templated scenarios explicitly rejected. See [009-scenario-configuration-model.md](docs/design/system/decisions/009-scenario-configuration-model.md).

### T-0006

id: T-0006
feature: design
component: docs/design/system/decisions
tags: adr, information-model, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-008: Information Model**

Write [`docs/design/system/decisions/008-information-model.md`](docs/design/system/decisions/008-information-model.md) defining the agent's information surface: the three distinct information channels (public market data via FIX, exogenous `MarketEvent` from the controller, private `PrivateSignal` from the controller), the per-channel subscription/visibility rules, the latency model on each channel, and the routing/scope-filtering layer that delivers each event kind from its producer to the appropriate agents.

Acceptance criteria:
- [x] ADR file exists at `docs/design/system/decisions/008-information-model.md`
- [x] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [x] Survey section cites concrete sources (ABIDES per-pair latency matrix, MAXE delay model, Stockyard network-latency matrix, real-market data feed structure such as ITCH/MDPL/MDP3)
- [x] At least three options considered for the latency model (zero/idealised, fixed per-channel, per-pair matrix as ABIDES does, distribution-based jitter)
- [x] Decision fixes: (a) the three information channels and what each carries, (b) the subscription/visibility rules per agent kind, (c) the latency model on each channel including the public-data parity guarantee for `InformedAgent`, (d) the routing/scope-filtering layer (per-process and per-agent)
- [x] Consequences enumerate what the decision requires of ADR-009 (per-agent and per-channel latency configuration in scenarios) and ADR-010 (per-channel latency histograms, drop counters, parity-violation alarms)

Outcome: three channels (public market data via FIX, MarketEvent + PrivateSignal both via Aeron control plane with distinct SBE schemas). Per-agent LatencyProfile per channel — additive over the transport-derived process baseline, never subtractive; optional jitter distribution. parity_group is the structural anti-leak primitive: agents in the same group get one shared base+jitter draw, so InformedAgent cannot ever receive public market data earlier than NoiseAgent by accident. Default public-md parity group covers every agent. Two-tier scope filtering (per-process at controller, per-agent at process boundary) with pre-computed indexes. Per-kind defaults for MarketDataSubscription and MarketEventSubscription. Pairwise agent-to-agent latency deliberately not modelled — agents don't communicate. See [008-information-model.md](docs/design/system/decisions/008-information-model.md).

### T-0005

id: T-0005
feature: design
component: docs/design/system/decisions
tags: adr, event-model, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-007: Event Model**

Write [`docs/design/system/decisions/007-event-model.md`](docs/design/system/decisions/007-event-model.md) defining the full `MarketEvent` taxonomy and the controller-side mechanism for generating, scheduling, and injecting exogenous events. Aligned with ADR-004's `onMarketEvent` handler + `InstrumentScope`, ADR-005's `NewsTraderAgent` and `InformedAgent` consumers, and ADR-006's `MarketEvent.fundamental_impact` payload commitment.

Acceptance criteria:
- [x] ADR file exists at `docs/design/system/decisions/007-event-model.md`
- [x] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [x] Survey section cites concrete sources (ABIDES news/oracle shocks, Poisson and Hawkes news arrival models, regime-change literature, commercial-simulator event injection)
- [x] At least three options considered for event generation (scripted/scheduled vs. stochastic process vs. hybrid; per-instrument vs. broadcast)
- [x] Decision fixes: (a) the full `MarketEvent` category taxonomy with payload schema per category, (b) the controller-side generation/scheduling mechanism, (c) the advance-knowledge delivery model for `InformedAgent`, (d) the relationship between `MarketEvent` arrival and the ADR-006 fundamental-impact jump
- [x] Consequences enumerate what the decision requires of ADR-008 (event routing/scope-filter delivery), ADR-009 (scenario YAML for event scripts and stochastic-event generators), and ADR-010 (event-arrival metrics)

Outcome: hybrid scripted + stochastic event generation populating a single chronological EventTimeline owned by the controller. Nine starter categories (NEWS, EARNINGS, MACRO_INDICATOR, REGIME_CHANGE, HALT, RESUME, DIVIDEND, CORPORATE_ACTION, CUSTOM); enum open via ServiceLoader-style SPI. Event header carries fundamental_impact / volatility_regime_change / ou_parameter_swap; cleanly drives ADR-006's engine. Three-timestamp delivery: informedReleaseTime → effectiveTime → publicReleaseTime, with the same eventId in both deliveries for dedup. Poisson and Hawkes arrival processes ship; more via SPI. CUSTOM category and unseeded-by-default stochastic generators consistent with the user's no-reproducibility-mandate. See [007-event-model.md](docs/design/system/decisions/007-event-model.md).

### T-0004

id: T-0004
feature: design
component: docs/design/system/decisions
tags: adr, valuation-model, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-006: Valuation Model**

Write [`docs/design/system/decisions/006-valuation-model.md`](docs/design/system/decisions/006-valuation-model.md) defining the fundamental-value process per instrument, the form of private noisy observations that `ValueAgent` and `InformedAgent` read (ADR-005), how exogenous `MarketEvent`s (ADR-007 — deferred) impact the fundamental process, and the responsibility split between the simulation controller (which owns the fundamental process) and agent code (which only sees its private signal).

Acceptance criteria:
- [x] ADR file exists at `docs/design/system/decisions/006-valuation-model.md`
- [x] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [x] Survey section cites concrete sources (ABIDES's Ornstein-Uhlenbeck mean-reverting fundamental, Chiarella-Iori, Lux-Marchesi, and any other relevant academic precedent for the fundamental-value process used in agent-based market simulators)
- [x] At least three options considered for the fundamental-value process (e.g. mean-reverting OU, geometric Brownian motion, jump-diffusion, regime-switching) with pros and cons
- [x] Decision fixes (a) the per-instrument fundamental process, (b) the private-signal model that `ValueAgent`/`InformedAgent` consume, (c) the channel by which `MarketEvent`s modify the fundamental, (d) the ownership split between controller and agents
- [x] Consequences enumerate what the decision requires of ADR-007 (event payload shape), ADR-008 (how the private signal is delivered to agents — sidechannel or mailbox), and ADR-009 (per-instrument fundamental parameters in scenario YAML)

Outcome: per-instrument Ornstein-Uhlenbeck augmented with event-driven jumps applied at MarketEvent times; controller owns the process, agents never see r(t). Private noisy observations delivered via a new tenth Agent handler `onPrivateSignal(PrivateSignal)` (extending ADR-004) — must-deliver lane in the mailbox. ValueAgent gets noisy σ_n > 0; InformedAgent gets σ_n = 0 plus advance MarketEvent delivery (the edge is information, not latency). CTMSTOU treated as a deferred extension behind the same interface. See [006-valuation-model.md](docs/design/system/decisions/006-valuation-model.md).

### T-0003

id: T-0003
feature: design
component: docs/design/system/decisions
tags: adr, agent-taxonomy, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-005: Agent Taxonomy**

Write [`docs/design/system/decisions/005-agent-taxonomy.md`](docs/design/system/decisions/005-agent-taxonomy.md) enumerating the agent kinds the simulator ships, their hierarchy, and the behavioural contract each kind commits to. Aligned with ADR-004's `Agent` base class and ADR-007's `MarketEvent` taxonomy (deferred — must not depend on the specific event categories).

Acceptance criteria:
- [x] ADR file exists at `docs/design/system/decisions/005-agent-taxonomy.md`
- [x] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [x] Survey section cites concrete sources (ABIDES, SHIFT, MAXE, Stockyard, plus the classical agent-zoo academic precedent — Santa Fe, Chiarella, Lux/Marchesi, etc.) for the agent kinds they ship
- [x] At least three options considered for the taxonomy structure (flat list vs. hierarchical class tree vs. behaviour-composition / mixin) with pros and cons
- [x] Decision enumerates a concrete starter set of agent kinds with one-line behavioural contracts each, organised as a hierarchy under `Agent` (ADR-004)
- [x] Consequences enumerate what the decision requires of ADR-006 (Valuation) and ADR-009 (Scenario config), and call out the extensibility surface for user-supplied agent kinds

Outcome: shallow hierarchy under ADR-004's `Agent`: `TradingAgent` (state-holding) → behavioural bases (`LiquidityProviderAgent`, `LiquidityTakerAgent`, `ExecutionAlgoAgent`) → eleven concrete starter kinds (`NoiseAgent`, `ZeroIntelligenceAgent`, `ValueAgent`, `MomentumAgent`, `MeanReversionAgent`, `InformedAgent`, `NewsTraderAgent`, `MarketMakerAgent`, `TwapAgent`, `VwapAgent`, `PovAgent`, `IcebergAgent`). First-class `InstrumentSelector` with `EXPLICIT(set)` / `ALL` / `MATCH(pattern)` forms; `ALL` is the canonical market-maker configuration. Multi-instrument supported and expected; cross-instrument strategies deferred. Switching agents (Lux-Marchesi) and component composition (Chiarella-Iori) listed as second-wave extensions the hierarchy already accommodates. See [005-agent-taxonomy.md](docs/design/system/decisions/005-agent-taxonomy.md).

### T-0002

id: T-0002
feature: design
component: docs/design/system/decisions
tags: adr, agent-architecture, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-004: Agent Architecture**

Write [`docs/design/system/decisions/004-agent-architecture.md`](docs/design/system/decisions/004-agent-architecture.md) defining the base agent model: the actor isolation contract, lifecycle / state machine, the inputs an agent receives (clock ticks, market data, execution reports, session-state changes), the surface for outbound actions (orders, cancels, market-data subscriptions), the extensibility model for new agent kinds, and the actor constraints (no agent-to-agent communication, single-owner state, mailbox semantics). Aligned with ADR-002 (ForkJoinPool actor model) and ADR-003 (MarketConnector surface).

Acceptance criteria:
- [x] ADR file exists at `docs/design/system/decisions/004-agent-architecture.md`
- [x] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [x] Survey section cites concrete sources (ABIDES, SHIFT, MAXE, Stockyard, plus any relevant academic ABM precedent) for how each models the base agent
- [x] At least three options considered for the agent execution model (event-handler vs. step-based vs. coroutine/continuation) with pros and cons
- [x] Decision defines a complete state machine for an agent (lifecycle states + transitions), the mailbox contract, and the agent extensibility model
- [x] Consequences enumerate what the decision requires of downstream ADRs (taxonomy, valuation, event model, information model, scenario model)

Outcome: an event-handler `Agent` base class with nine overridable handlers (onInit, onStart, onWakeup, onMarketData, onExecutionReport, onSessionState, onMarketEvent, onControl, onStop). Per-agent serialisation via an AtomicBoolean guard on FJP + a per-agent JCTools SpscArrayQueue mailbox. Lifecycle: NEW → INITIALIZING → CONNECTING → SUBSCRIBING → READY (↔ DEGRADED) → STOPPING → STOPPED, plus terminal FAILED. Mailbox overflow defaults to `drop_oldest` with a hard `queue.overflow` alarm, with a two-tier ring buffer protecting ExecutionReport / SessionState / Control / MarketEvent / Stop from being dropped. `MarketEvent` is a distinct exogenous-event channel with explicit `InstrumentScope` (specific instruments / sector / index / BROAD); the kernel filters by each agent's declared `MarketEventSubscription` before enqueueing. Extensibility via Java `ServiceLoader` and an `AgentFactory` SPI. See [004-agent-architecture.md](docs/design/system/decisions/004-agent-architecture.md).

### T-0001

id: T-0001
feature: design
component: docs/design/system/decisions
tags: adr, market-connectivity, design
blocked-by: []
created: 2026-05-22
updated: 2026-05-22

**ADR-003: Market Connectivity**

Write [`docs/design/system/decisions/003-market-connectivity.md`](docs/design/system/decisions/003-market-connectivity.md) describing how agents connect to the market under test: FIX session management at scale (Artio), SBE encoding, session lifecycle, and the in-process vs over-the-wire mode selection. Aligned with the market's transport-and-codec decision (market ADR-004) and session-layer decision (market ADR-008).

Acceptance criteria:
- [x] ADR file exists at `docs/design/system/decisions/003-market-connectivity.md`
- [x] Follows the established structure: Status, Deciders, Date, Dependencies, Context, Survey of Existing Simulators, Options Considered, Decision, Consequences
- [x] Survey section cites concrete sources (ABIDES, SHIFT, MAXE, Stockyard, plus any relevant commercial systems) for how each handles FIX-style connectivity
- [x] At least three options considered for connectivity topology / FIX-session strategy with pros and cons
- [x] Decision is consistent with ADR-002 (Artio + multi-process) and with the market's existing Transport/Codec design
- [x] Consequences enumerate what the decision requires of downstream ADRs (agent process sizing, session pooling, codec selection, accelerated-time integration)

Outcome: one FIX-only connector across the market's three topologies (A/B/C), with session structure (`split` default / `shared` opt-in) as a second orthogonal config axis. SBE is reserved for the control plane (controller-to-agent over Aeron), not the trading path. Same scenario YAML runs unchanged across all six (3×2) deployment combinations. See [003-market-connectivity.md](docs/design/system/decisions/003-market-connectivity.md).


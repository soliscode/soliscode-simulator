# Simulator BOARD

Next task ID: T-0048

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0047

id: T-0047
feature: F-005 Agent behaviours / F-006 Fundamental value (smoke stability)
component: simulator-agents-core + simulator-integration-test + docs
tags: flake, market-maker, smoke, price-discovery
blocked-by: []
created: 2026-10-11
updated: 2026-10-11

**Find and remove the cause of the intermittent price-discovery smoke failures**

Since the market's jars were reinstalled on 2026-10-11 at 09:29, `mvn -pl simulator-integration-test -am verify` has failed in 3 of 8 full runs, always in the same two tests, and in 0 of 8 runs of those tests on their own. On the previous jars it failed in 0 of about 12 full runs. `TwoInstrumentSmokeTest` fails with the MSFT mid 10 to 11 ticks from its fundamental at sample 22 of 24 (limit 8): the mid sits at 367 and drops to 361 or 362 for one sample just as the fundamental rises past 372. `DeploymentSmokeTest.runsUnderADeploymentOfDefaults` fails on the maker's end position: once long 20 of the instrument that opened cheap, once short 100 of the one that opened dear. Recorded in the Done entries of T-0042 and T-0043, which changed nothing these tests exercise mid-run.

Hypothesis, not confirmed: the market maker shades its quotes against inventory by up to 5 ticks, and with no other quotes in the book takes the last trade as fair value. When it is long and value traders buy at its shaded-down ask, that trade becomes fair value and the next quotes are lower still, until its inventory falls. A drop of 5 or 6 ticks for one sample fits, as does the noisier value trader ending long 260 MSFT in a failing deployment run, which it would buy only well below 370. Timing against the half-second samples would explain why it shows in some runs.

Acceptance criteria:
- [ ] The failure is reproduced on demand or its rate is measured over enough full runs to compare against: at least 10 on the current code and market
- [ ] The cause is established from evidence in a failing run (the maker's position, quotes, fair value, and the trades around the failing sample), and the hypothesis above is confirmed or replaced
- [ ] Whether the change of market jars, the kernel changes of T-0042 and T-0043, or neither altered the rate is established by a comparison in which each actually runs, or it is stated that this could not be determined and why
- [ ] If the maker's fair value does follow its own shaded trades, that is fixed in the maker, with a unit test that shows fair value no longer drifts when its own quote is the only thing trading, and F-005 is updated
- [ ] The two smokes assert what price discovery means without depending on a single sample or on which side the maker happens to end: the user is shown the proposed assertions before the tolerance or the assertion is changed
- [ ] After the fix, 10 consecutive full runs of `mvn -pl simulator-integration-test -am verify` pass
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` passes with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0044

id: T-0044
feature: F-003 MarketConnector (execution-report numeric fields)
component: simulator-connector + docs
tags: connector, fix, decoding, execution-report
blocked-by: []
created: 2026-10-11
updated: 2026-10-11

**Read execution-report quantities and prices with their decimal scale, and reject a report that is not in whole units**

`ArtioInboundSessionHandler` reads `LeavesQty`, `CumQty`, `LastQty`, and `LastPx` from an execution report with `DecimalFloat.value()`, which is the number's digits without its scale. If a market writes `38=100.0` or `31=101.50`, the simulator may read 1000 and 10150. The market-data decoder already checks for this and rejects a fractional price or size. The sibling market sends whole numbers, which is why nothing has failed; whether Artio normalises trailing zeros before the handler sees the value has not been checked. Found in T-0041.

Acceptance criteria:
- [ ] It is established by a test what the decoder yields today for `100`, `100.0`, `100.00`, and `100.5` in each of the four fields, and the result is recorded in the F-003 design
- [ ] A value with a zero fractional part is read as the whole number it is, whatever scale it was written with
- [ ] A value with a non-zero fractional part is not delivered as if it were whole: the report is handled as the market-data path handles one, counted as a decode failure and logged with the raw message, and the F-003 requirements say so
- [ ] The same check is applied to any other inbound numeric field the connector reads on the order path
- [ ] Unit tests cover each field with whole, trailing-zero, and fractional values, and a report mixing them
- [ ] The note in `api-contracts.md` section 2.6 that this path does not check is replaced by what it now does
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0045

id: T-0045
feature: F-002 / F-003 (documentation against the code)
component: docs + simulator-connector
tags: docs, cleanup, f-002, f-003, heartbeat
blocked-by: []
created: 2026-10-11
updated: 2026-10-11

**Correct what F-002 and F-003 still say that the code does not do, and settle the settings they document that nothing sets**

T-0041 found statements in the two oldest feature docs that contradict the code and each other. F-002: R-06 and AC-09 say ten handlers (there are twelve); R-01 and R-04 describe one mailbox of 1024 with a 25% must-deliver reserve (there are two lanes of 1024 each); R-07 says delivery is in arrival order across kinds, while the design says, and the code does, must-deliver first; the configuration table lists `simulator.agent.mailbox.*` properties bound to nothing. F-003: R-05 and the design's error table say a failed logon moves the connector to `FAILED` with a `SessionStateEvent`, where `ArtioConnectorBootstrap.initiate` throws before a connector exists; R-06, R-09, and the configuration table give a 30 s heartbeat, a 5 s logout timeout, and `simulator.connector.*` properties, none of which the code sets or reads; R-11's last sentence says a subscription reject is not surfaced to the agent, which R-14 and the code contradict. F-004 R-05 still names sessions `AGENT0001` and the fixture file `topology-a/market-config.yml`, and says the fixture has one instrument.

Acceptance criteria:
- [ ] F-002 R-01, R-04, R-06, R-07, AC-09, and its configuration table say what the kernel does; where T-0042 or T-0043 will change the behaviour, the text says what is true now and points at the task
- [ ] F-003 R-05 and the design's error table describe a failed first logon as it happens, and say when a connector can be `FAILED`
- [ ] The heartbeat interval and the logout timeout are decided with the user: either the connector sets them and a deployment or bootstrap setting carries them, or the documents stop promising them and say Artio's defaults apply; whichever is chosen is implemented and tested
- [ ] Every `simulator.agent.*` and `simulator.connector.*` property the feature docs list is either bound to something a user can set, or the table says it is a constructor default with no file binding, as `architecture.md` section 8.5 does
- [ ] F-003 R-11 no longer contradicts R-14
- [ ] F-004 names the sessions, the fixture file, and the instruments that exist
- [ ] The stale `Agent` javadoc ("ten handlers") and the `KernelHandle.scheduleWakeup` javadoc ("for the calling agent", though it takes any agent id) are corrected, and whether an agent should be able to wake another agent is raised with the user rather than decided silently
- [ ] `architecture.md` section 9 is updated for each disagreement this task removes
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

### T-0046

id: T-0046
feature: build
component: pom.xml + module poms + package-info
tags: build, dependencies, junit, jacoco, cleanup
blocked-by: []
created: 2026-10-11
updated: 2026-10-11

**Tidy the build: one JUnit version, a coverage exclusion that matches the generated codecs, no unused starters, and descriptions that describe**

T-0041 found, while documenting the build: JUnit is on the test classpath at two versions, because the root POM pins the `junit-jupiter` aggregate at 5.11.0 while the Spring Boot BOM supplies the API, engine, and params at 6.0.3; `slf4j.version`, `log4j2.version`, and `chronicle.queue.version` are properties with no `dependencyManagement` entry, so they pin nothing; the JaCoCo exclude pattern `**/codec/sbe/generated/**` does not match the generated FIX codecs under `.../connector/codec/`, so generated code counts toward the connector's coverage; `simulator-app` and `simulator-cli` declare Spring Boot starters that no class imports; LMAX Disruptor and `sbe-tool` are version-managed and used by no module; and several pom descriptions and `package-info.java` files describe designed contents ("eleven concrete starter kinds", `SpscArrayQueue`, `LatencyApplier`, `report` and `stitch` commands, parity-violation gates, "deployment configuration deferred").

Acceptance criteria:
- [ ] Every JUnit artifact on every module's test classpath is at one version, chosen deliberately, and `dependency-management.md` records which and why
- [ ] Each version property in the root POM either pins something or is removed; the three that pin nothing are resolved one way or the other
- [ ] The JaCoCo exclusion matches the generated FIX codecs, and a module's coverage report no longer includes them
- [ ] The Spring Boot starters in `simulator-app` and `simulator-cli` are removed if nothing needs them, with logging for the command-line tool still working, or kept with the reason written in the pom; the user is asked first if removing them changes what the `run` command prints
- [ ] Dependencies that are version-managed and unused (Disruptor, `sbe-tool`) are either removed or marked in the root POM as reserved for a named ADR
- [ ] Every module's pom description and `package-info.java` describes what the module holds today, and says "reserved for" where it holds nothing
- [ ] The comment in `checkstyle.xml` about `///` doc comments matches what the code uses
- [ ] `dependency-management.md`, `build-and-test.md`, and `architecture.md` section 3 are updated for whatever changed
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

## In Progress

_(empty)_

## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

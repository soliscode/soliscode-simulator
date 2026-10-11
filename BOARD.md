# Simulator BOARD

Next task ID: T-0047

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0042

id: T-0042
feature: F-002 Agent kernel (R-04 must-deliver lane)
component: simulator-kernel + docs
tags: kernel, mailbox, back-pressure, must-deliver
blocked-by: []
created: 2026-10-11
updated: 2026-10-11

**Never drop a must-deliver event — make a full must-deliver lane hold the producer back, as F-002 R-04 says**

F-002 R-04 and ADR-004 say a must-deliver event (an execution report, a cancel reject, a private signal, a stop) is never dropped: when the lane is full the producer waits. `AgentKernel.enqueue` instead logs "Must-deliver lane full ... dropping (v1)" and drops the event. A dropped fill leaves an agent's position wrong for the rest of the run with nothing but a log line to show for it. The producer is usually the Artio poll thread, which holds the library lock while it delivers, so how it waits matters. Found in T-0041.

Acceptance criteria:
- [ ] A must-deliver event offered to a full lane is not dropped: the producer is held back until there is room, and the event is then delivered in order
- [ ] The way the producer waits is decided and recorded in the F-002 design, with its effect on the Artio poll thread and the library lock stated: what else is stalled while it waits, and for how long at most
- [ ] A producer cannot wait for ever on an agent that will never drain: an agent that has failed or stopped, or whose handler is stuck, is covered, and what happens to the event in that case is defined, counted, and logged once per agent rather than once per event
- [ ] Best-effort overflow is unchanged: the oldest event is dropped and counted
- [ ] A count of must-deliver events that had to wait, and of any that were given up on, is available per agent
- [ ] Unit tests cover a full lane with a slow consumer (nothing lost, order kept), several producers at once, and the agent failing or stopping while a producer waits
- [ ] An integration or stress test floods one agent with execution reports faster than it drains them and shows every report arrives
- [ ] F-002 requirements and design, and the entries in `architecture.md` section 9 and `constitution.md` Q-5, are updated to match
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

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

Acceptance criteria:
- [ ] What an agent receives between a stop being requested and its `onStop` running is decided and recorded: in particular whether execution reports still reach it, so that fills of orders it is about to cancel are counted
- [ ] After `onStop` has run the agent receives nothing: later events, its own pending wakeups included, are dropped and counted without a log line each
- [ ] An agent's own wakeups scheduled before the stop do not run its strategy after the stop is requested
- [ ] `onStop` runs exactly once however many times a stop is requested
- [ ] The run summary of F-008 is still correct: a fill that arrives after the stop request but before logout is reflected in the tally, and whether it is reflected in the agent's position follows the decision above and is stated in F-008
- [ ] Unit tests cover events of each kind arriving while `STOPPING` and after `STOPPED`, a repeated stop request, and a wakeup that falls due after the stop
- [ ] F-002 requirements and design and `domain-model.md` section 6.1 are updated; AC-07 names the test that verifies it
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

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

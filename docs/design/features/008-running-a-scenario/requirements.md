# Feature 008 — Running a scenario: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Purpose

A scenario file describes a run (F-007), but until this feature only a test could run one. This feature makes a scenario runnable from the command line: `validate` checks a file, and `run` connects to a market that is already up, runs the scenario for its duration or until interrupted, shuts down in order, and prints what happened. It also moves the pacing of simulated time against the wall clock out of the test fixture and into production code.

## Rules

### R-01 — `validate` checks a scenario and connects to nothing

`simulator validate <scenario.yaml>` loads the file as F-007 specifies. If it is valid it prints one line saying so, with the scenario's id and its counts of instruments, agents, and populations, and exits 0. If not, it prints every problem with its place and exits 1. It opens no connection.

Given a directory, `validate` loads it as a scenario bundle ([F-010](../010-scenario-bundles/requirements.md) R-02), and prints a line for the bundle and one for each of its files. With `--expand`, which `validate` alone takes, those lines are printed as YAML comments and are followed by the scenario written out in full (F-007 R-12), so that the output loads as a scenario; a population with `instruments_per_agent` is followed by comment lines giving each agent's instruments. The exact output is in [api-contracts.md](../../system/api-contracts.md) section 6.4.

With `--market-config`, which also only `validate` takes and only for a bundle whose deployment launches the market, those lines are followed by the configuration the market would be started with ([F-010](../010-scenario-bundles/requirements.md) R-06), with a port of 0 where the simulator chooses it when it starts the market. A bundle whose `market.yaml` sets what the simulator derives is refused, naming each key.

### R-02 — `run` runs a scenario against a market that is already up

`simulator run <scenario.yaml> --host <host> --oe-port <port> --md-port <port>` loads and validates the file, then connects to the market at that address. It does not start the market. An invalid scenario is refused as `validate` refuses it, before anything is connected.

### R-03 — Each agent's session name is a prefix and a running number

Agents are numbered in the scenario's order: populations in file order, and within a population by index. An agent's id is `--session-prefix` (default `SIM_AGENT`) followed by its number, starting from `--first-session` (default 1). Its FIX sessions are that id with `.OE` and `.MD` appended, to the CompID given by `--market-comp-id` (default `MARKET`). The market must be configured for those names.

### R-04 — No agent starts unless every agent is connected

`run` first checks that both of the market's ports accept a connection. It then opens every agent's sessions, one agent after another. If a port cannot be reached, or any session does not log on, the run is refused: the sessions already opened are logged out, the message names what failed, and the exit status is 1. No agent has been started and no order sent. Each agent is announced to the kernel before its sessions are opened, so what its connector sends before the agent is registered, its first `READY` among it, reaches it after its `onStart` (F-002 R-03, T-0067).

### R-05 — Simulated time keeps step with the wall clock, or a multiple of it

During a run simulated time advances at the rate of the wall clock (ADR-001 `WALL_CLOCK`). Time moves in steps of `--step-ms` (default 50): each step runs everything due within it, then waits until the wall clock has covered the same span since the run began. A step whose work overran is not waited for, so the run catches up instead of falling steadily behind.

A run that cannot keep up says so (T-0062). Once it is more than a second behind the wall clock at the end of a step, the runner logs a warning naming how far behind it is; once it is back within a step it logs that it caught up, and how far behind it had been. The next time it falls behind it warns again. Its summary gives the wall-clock time the run took, and, if it was ever more than a second behind, a line saying by how much at most, so that a slow run is not taken for a normal one.

A scenario with `time_mode: ACCELERATED` runs its simulated time at its `time_rate` times the wall clock (T-0081): the pacer waits, after each step, until the wall clock has covered the step divided by the rate, and counts how far behind it is in simulated time. It needs a market whose clock runs at the same rate, which only a market `up` launches has ([F-010](../010-scenario-bundles/requirements.md) R-06); `run`, and `up` against a market already running, refuse it before any session is opened. `validate` accepts it. Everything an agent does is on simulated time, so it does it `time_rate` times as often a wall-clock second: a bundle's sustainable rate is what the machine and the market can carry, measured in the F-010 design. What stays on the wall clock: logon, heartbeat, logout and reconnect timeouts, the check of order entry, the wait for final reports as the run ends, and the unreachable limit.

### R-06 — A run ends at its duration, or when asked

A scenario with a `duration` stops when simulated time reaches it. A scenario without one runs until the process receives an interrupt or termination signal (Ctrl-C, `SIGINT`, `SIGTERM`). A signal also ends a bounded run early. The run ends at the next step boundary.

### R-07 — A run shuts down in order and exits 0

However it ends, a run that started:

1. stops the fundamental engine's observations;
2. asks every agent to stop, and waits for each to do so — an agent cancels its working orders as it stops;
3. waits for the market's final report of each order the agents cancelled (T-0077), and for the answer to each RFQ message they are owed one for, an execution report, a status, a response or a business reject naming it: an acceptance sent, a quote withdrawn (T-0087, [F-005](../005-agent-behaviours/requirements.md) R-15); a counter sent, answered also by a status naming it as its `QuoteRespID` or a re-quote naming it, and a counter accepted, answered by the accepted quote's fill (T-0121, F-005 R-22);
4. logs out every session, and waits until each has closed;
5. releases the FIX runtime.

It then prints its summary, taken once the sessions have closed (T-0077), and exits 0. After a signal the exit status is still the run's own, not the signal's. If an agent has not stopped within ten seconds, its sessions are logged out anyway; so they are if a cancelled order's final report, or an RFQ answer, has not come within 2 s, the patience an agent gives one before it counts the order as stranded.

### R-08 — A run reports what it did

The summary gives the scenario id, the simulated time run, the wall-clock time it took, and whether the run reached its duration or was stopped; and, for a run that fell more than a second behind the wall clock, how far behind it fell (R-05). For each agent it gives the session name, population and index, kind, the protocols its order-entry and market-data sessions spoke (`oe=`, `md=`; T-0136, F-009 R-11), the number of fill reports the market delivered to it, the total quantity of those fills, its final position in each instrument it trades, how many instruments it took to trade because the market had not said their phase in time (`phases-assumed`, only when there are any, with a line for the run's total; F-005 R-14, T-0088), for a dealer the invitations it declined because it could not answer within their window (`windows-missed`, only when there are any; F-005 R-24, T-0129), and `FAILED` if the kernel took it out of service. Fill counts and quantities are taken from the reports as they arrive, independently of the agents' own bookkeeping.

The two can differ by what trades in the last moments of a run. The fill count and traded quantity include every fill report the market delivered until the sessions were logged out. An agent's position includes the fills that reached it before its stop handler ran, and not ones after (F-002 R-05). So an order that fills in the short interval between an agent stopping and its cancel taking effect shows in that agent's traded quantity and not in its position.

### R-10 — `up` runs a bundle from nothing to nothing

Added by [F-010](../010-scenario-bundles/requirements.md) R-07 (T-0057). `simulator up <bundle directory> [--step-ms <n>] [--runs <dir>]` loads and validates the bundle as `validate` does, refusing it with every problem before anything starts. If the bundle's deployment launches the market, `up` starts it, waits until it is ready, runs the scenario against it as `run` does (R-04 to R-08), and stops it; if the deployment connects to a market already running, `up` runs the scenario against that one and leaves it running.

Each `up` makes a run directory under `--runs` (default `runs`, relative to the working directory), named by the scenario's id and the time, holding the market's configuration (`market.yml`), its output (`market.log`), its process id (`market.pid`), its readiness and working files (`venue/`), and the summary (`summary.txt`).

The command's own output is `run`'s: on success the summary, on standard output, and exit 0, whether the run reached its duration or was stopped; on failure one line on standard error, `cannot run <bundle>: <why>`, and exit 1. When the market is the cause (it could not be started, was not ready in time, or exited during the run), the line is followed by the last 20 lines of the market's log, or a note that the log is empty. An interrupt or termination signal ends the run in order, as for `run`.

### R-12 — A run reports on its instruments

Added by [F-010](../010-scenario-bundles/requirements.md) R-08 (T-0058). `run`, `up`, and the runs of `serve` write a per-instrument report of what the market did ([api-contracts.md](../../system/api-contracts.md) 6.8) to the run's directory, every `--report-every` of simulated time (default `5m`) and at the end. For `run` the directory is `<runs>/<scenario id>-<time>` (`--runs`, default `runs`), made when the report is first written; a run refused before its agents start writes none. What `run` prints is unchanged.

### R-11 — `serve` runs the orchestrator service

Added by T-0065 ([F-010 design](../010-scenario-bundles/design.md), "The admin interface"). `simulator serve [--port <n>] [--bundles <dir>] [--runs <dir>] [--step-ms <n>]` starts the orchestrator service the admin interface talks to, on 127.0.0.1 (port default 8095), and prints `Orchestrator service on http://127.0.0.1:<port>/api, running bundles from <dir>; interrupt to stop`. It runs bundles from `--bundles` (default `scenarios`) on request, one at a time ([api-contracts.md](../../system/api-contracts.md) 6.7). An interrupt or termination signal stops every run it holds, and the markets they started, then exits 0. A port already in use fails at once with exit 1. Tested by `SimulatorCliTest` and `OrchestratorServiceTest`.

### R-09 — A market maker does not trade with itself

`LiquidityProviderAgent` never sends a quote to a price that would trade with the agent's own orders on the other side of the same instrument, counting each such order at the price the market last confirmed and at the price any replace in flight asks for. When both quotes move the same way, the leading side moves at once and the trailing side stops one tick short of the leading side's standing price, completing on a later requote.

This rule belongs to F-005. It is recorded and delivered here because the run summary of R-08 is what showed its absence: see design.md.

### R-13 — The tool logs to standard error

Added by T-0060. Run from the command line, the tool's log lines go to standard error, never to standard output, which holds only what the command prints: the summary of `run` and `up`, what `validate` reports. The simulator's own packages (`com.soliscode.simulator`) log at INFO and every library (Artio, Aeron, Spring) at WARN. The levels are raised without rebuilding, by system properties: `-Dsimulator.log.level=<level>` for the simulator's packages and `-Dsimulator.log.libraries=<level>` for the rest, given on the `mvn` line under `exec:java` or to `java` otherwise. `-Dlogback.configurationFile=<file>` uses a Logback configuration of the user's own in its place.

The configuration is the resource `com/soliscode/simulator/cli/logging.xml` in `simulator-cli`, applied by `SimulatorMain.main` (`CliLogging`) before anything else. Logback does not find it on its own, so a caller of `SimulatorCli.execute`, such as an integration test with the market embedded beside it, keeps the logging it has. `main` also tells Spring Boot to leave logging alone (`org.springframework.boot.logging.LoggingSystem=none`), so `serve` logs the same way.

`run` was first run this way in T-0060, against a market started by hand from its release jar. Before the change standard output held 26 log lines, INFO from the connector's session handler and WARN from the kernel, ahead of the four lines of summary, and standard error held nothing.

### R-14 — A run against a market that no longer answers fails

Added by T-0071. While a run goes on, once a second of simulated time, it looks at its agents' connectors. While at least one is `READY` (all its sessions logged on) the market is answering, however many others are reconnecting (F-003 R-10): a market that drops some sessions does not end the run. Once none has been `READY` for longer than `deployment.market.unreachable_limit` (default `60s`, wall-clock time), the run stops in order and fails: `cannot run <scenario>: no agent has held its sessions with the market for more than <limit> (deployment.market.unreachable_limit): the market is not answering`, exit 1. This is the same for `run`, `up` and the runs of `serve`; for `run`, against a market the simulator did not start, the user decided on 2026-10-22 that it fails as `up` does rather than only warning, since an ongoing run against nothing would never end, and a deployment that expects its market to be restarted can raise the limit. For a market the simulator started, the failure also shows the end of the market's log, and the market is stopped (F-010 R-07).

The limit runs from the last moment any connector was seen `READY`, so the time to notice a market that has stopped answering is how long the sessions take to find the silence, about two heartbeat intervals (F-003 R-06), plus the limit. In T-0059 a market out of heap stayed alive but answered nothing for an hour, while every agent retried its logon, before the run was stopped by hand.

### R-15 — Sessions drop at a rate the scenario gives (Built, T-0131)

Added by T-0131 (2026-11-03), decided with the user that day: drops come at a real-world rate, not more often to show recovery off. A FIX session spans connections, and a participant's connection drops now and then (a network fault, a gateway restart), after which its system reconnects and resynchronises (the FIX Trading Community's session layer standard; F-005 R-18 for RFQ).

- **The rate.** A population's `session_drops_per_hour` (a number of at least 0; default 0, none) is the mean number of drops per agent per hour of simulated time. A rate per hour of connection reads the same for a bundle whose sessions last 6h30m as for one whose sessions last 23 hours, where a rate per day would not.
- **The times.** Each agent's drops come at the arrivals of a Poisson process of that rate. They are drawn from a random stream of its own, from `SeedSource` under a stream name of the drops' own and the agent's index, as the agents' streams are. So a run with the same seed drops at the same times, and a scenario with no seed drops at different times on each run. Any kind may have it.
- **A drop.** At each arrival the run drops the agent's connection (F-003 R-25): every session, without a `Logout`, as a network fault at the participant's side would. The connector reconnects under its policy (F-003 R-10). An arrival that comes while the agent's connector is not `READY` passes and is counted as skipped.
- **Told.** The run's summary gives the drops made and skipped, by population (api-contracts 6.4). The log has a line at INFO for each drop.
- **Refused.** A negative or non-numeric rate is refused when the scenario is loaded. A rate above 0 with reconnect off (`simulator.connector.reconnect.enabled=false`) is refused when the run starts, before any session is opened: such an agent would never come back.

**The figure, and where it comes from.** No published figure for how often a participant's FIX session drops unplanned was found: venues publish their availability, not their clients' disconnects, and the FIX standards say only that a session may span several connections.
- **The estimate.** About once in 20 trading days for a session connected through a trading day of about 23 hours, as Treasury's is: 1 / (20 × 23) ≈ 0.002 an hour. It is approximate.
- **Why that order.** A firm's session that dropped every day would be a fault its operators would fix. One that never dropped would need no recovery in the systems that connect to venues, and they all have it.
- A bundle that sets the rate says so (F-010).

## Acceptance Criteria

| ID | Criterion | Verified by |
|----|-----------|-------------|
| AC-01 | `validate` prints that a valid scenario is valid and exits 0; prints every problem of an invalid one and exits 1; reports an unreadable file; and never connects. | Unit (`SimulatorCliTest`) |
| AC-16 | `validate` reads a bundle directory and reports every problem in it; with `--expand` it prints the scenario written out in full, which loads as an equal scenario; a bundle given with a second file, or to `run`, is a usage error. | Unit (`SimulatorCliTest`) |
| AC-17 | `validate --market-config` prints the market's configuration for a bundle that launches the market, and refuses one that does not; a `market.yaml` that sets what the simulator derives is refused by `validate` and by `up`, before anything starts. | Unit (`SimulatorCliTest`) |
| AC-18 | `up` takes exactly one bundle directory, and `--step-ms` and `--runs` only; it runs a bundle that connects to a market already running against that market, and reports a failure as `run` does. | Unit (`SimulatorCliTest`) |
| AC-19 | `up` on a bundle that launches the market: reaches its duration and prints its summary; is stopped in order; fails with the cause on a refused logon, on a market not ready in time, and on a market that exits during the run, showing the end of the market's log for the last two; refuses an invalid bundle before starting anything. In every case the market's process is gone when `up` returns. | Integration (`UpCommandTest`) |
| AC-02 | `run` dials the host, ports, and CompID it was given, with the CompID defaulted; it does not dial for an invalid scenario. | Unit (`SimulatorCliTest`) |
| AC-03 | A wrong command line — no command, unknown command or option, missing or repeated option, missing or out-of-range value, wrong number of files — prints what is wrong and the usage, and exits 2. | Unit (`SimulatorCliTest`) |
| AC-04 | The pacer covers a duration in steps, runs tasks at their simulated times, keeps step with the wall clock, does not wait for a step that overran, stops at the next step when asked, and continues from where the scheduler is. | Unit (`WallClockPacerTest`) |
| AC-05 | A bounded run stops at its duration; an ongoing run stops when asked; a bounded run stops early when asked. | Unit (`ScenarioRunnerTest`) |
| AC-06 | Agents are numbered in the scenario's order from the configured first number. | Unit (`ScenarioRunnerTest`) |
| AC-07 | Shutdown is in order: nothing is sent before every agent is connected, and no session is logged out before the agents' cancels are sent. | Unit (`ScenarioRunnerTest`) |
| AC-08 | When one agent's sessions cannot be opened, the sessions already open are closed, nothing was sent, and the run never started. | Unit (`ScenarioRunnerTest`) |
| AC-09 | `ACCELERATED` is refused before any session is opened by `run`, against a market whose clock the simulator did not set; against one `up` launches, simulated time runs at `time_rate` times the wall clock, and the market's clock as fast. | Unit (`ScenarioRunnerTest`, `SimulatorCliTest`, `WallClockPacerTest`), Integration (`UpCommandTest`) |
| AC-10 | The summary names each agent's session, population, kind, fills, traded quantity, and positions, and, when there are any, the instruments taken to trade without a phase (`phases-assumed`, and the run's total), and a dealer's missed windows (`windows-missed`, T-0129). | Unit (`ScenarioRunnerTest`, `RunSummaryTest`) |
| AC-11 | Through the `run` command against the embedded market, a five-second scenario runs for five seconds of wall time, trades, prints its summary, exits 0, and leaves no session logged on; everything the takers traded they traded with the maker. | Integration (`ScenarioRunSmokeTest`) |
| AC-12 | Through the `run` command, a scenario with no duration runs until stopped, and then exits 0 with no session left logged on. | Integration (`ScenarioRunSmokeTest`) |
| AC-13 | Through the `run` command, a market-data session that cannot log on fails the run with a message naming the agent and session, exit 1, no summary, and the order-entry session that did log on logged out again. | Integration (`ScenarioRunSmokeTest`) |
| AC-14 | Through the `run` command, a market that is not listening fails the run with a message naming the port, exit 1. | Integration (`ScenarioRunSmokeTest`) |
| AC-15 | A market maker whose quotes both move up, or both down, keeps the trailing quote clear of its own leading quote's standing price and of a price a replace in flight asks for. | Unit (`MarketMakerAgentTest`, `MultiInstrumentAgentsTest`) |
| AC-16 | `run`, started through `main` in a JVM of its own, prints the summary and nothing else on standard output and its log on standard error, at INFO; with `-Dsimulator.log.level=DEBUG` standard error carries DEBUG lines and standard output is unchanged. | Integration (`CommandLineOutputTest`) |
| AC-20 | A run whose steps overran by more than a second warns once as it falls behind and logs when it catches up; its summary gives the wall-clock time it took and how far behind it fell at most. A run that keeps pace says nothing of falling behind. | Unit (`WallClockPacerTest`, `ScenarioRunnerTest`) |
| AC-21 | A run with which no agent has held its sessions for longer than the limit fails, saying so, and logs out in order; a run in which some agents are reconnecting and one holds its sessions goes on. Through `up`, a launched market sent `SIGSTOP` fails the run with the end of its log and is stopped; through `run`, a session the market drops does not fail the run, and the agent reconnects. The limit is read from the deployment, with its default. | Unit (`MarketReachWatchTest`, `ScenarioRunnerTest`, `DeploymentLoaderTest`); integration (`UpCommandTest`, `ScenarioRunSmokeTest`) |
| AC-22 | The summary is taken once the sessions have closed, so it counts a report that arrives as they log out; the sessions are logged out only once the final reports of the orders cancelled as the agents stopped have come, or 2 s have passed; under load, the maker's traded quantity in the bounded smoke equals the takers' (T-0077). | Unit (`ScenarioRunnerTest`, `TradingAgentTest`); integration (`ScenarioRunSmokeTest`) |
| AC-23 | Met (T-0131). A population with `session_drops_per_hour` has each agent's connection dropped at the arrivals of a Poisson process of that rate in simulated time, the same times for the same seed, and the agents reconnect; an arrival while the agent is not `READY` is skipped; the summary gives drops made and skipped by population; a negative or non-numeric rate is refused at load, and a rate above 0 with reconnect off at the start of the run. | Unit (`SessionDropsTest`, `ScenarioRunnerTest`, `ScenarioLoaderTest`) |

## Configuration

`run`'s options when it is given no deployment file. With one, only `--step-ms` applies ([F-009 R-08](../009-deployment-configuration/requirements.md)). The scenario file itself is F-007's.

| Option | Default | Meaning |
|--------|---------|---------|
| `--host` | required | The market's host. |
| `--oe-port` | required | Its FIX order-entry port. |
| `--md-port` | required | Its FIX market-data port. |
| `--market-comp-id` | `MARKET` | The CompID the market answers to. |
| `--session-prefix` | `SIM_AGENT` | Agents' ids are this plus a number. |
| `--first-session` | `1` | The first agent's number. |
| `--step-ms` | `50` | Simulated time per pacing step, 1 to 60000. |
| `--md-requests` | `per-instrument` | How a subscription to several instruments is requested: `per-instrument`, one market-data request for each; or `combined`, one for all, for a market that serves every symbol a request names ([F-003 R-07](../003-market-connector/requirements.md)). |

`up` takes `--step-ms` as `run` does, and `--runs <dir>`, where run directories are made (default `runs`). `run`, `up`, and `serve` take `--report-every <duration>` (default `5m`), and `run` takes `--runs` too (R-12).

Exit status: 0 for a valid scenario or a completed run, 1 for an invalid scenario or a run that could not start, 2 for a wrong command line.

The command is the class `com.soliscode.simulator.cli.SimulatorMain`. From the repository root, after `mvn install`:

```
mvn -q -pl simulator-cli exec:java -Dexec.mainClass=com.soliscode.simulator.cli.SimulatorMain \
    -Dexec.args="validate path/to/scenario.yaml"
```

`run` and `up` start the simulator's Artio runtime, which needs the JVM flags the integration tests give their JVM. Under `exec:java` the command runs inside Maven's own JVM, so they go in `MAVEN_OPTS`:

```
MAVEN_OPTS="--enable-preview --sun-misc-unsafe-memory-access=allow -XX:+EnableDynamicAgentLoading \
    --add-exports java.base/jdk.internal.ref=ALL-UNNAMED --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
    --add-opens java.base/sun.nio.ch=ALL-UNNAMED" \
mvn -q -pl simulator-cli exec:java -Dexec.mainClass=com.soliscode.simulator.cli.SimulatorMain \
    -Dexec.args="up scenarios/nasdaq-mini"
```

Without them `up` fails with "Failed to start Artio runtime" after starting the market, and stops the market again.

## Edge Cases

- **A scenario asking for more agents than the market has sessions for** — depends on the market. The sibling market lets an unknown CompID log on and warns in its own log, so the run starts and that agent's orders are refused. The run does not detect this.
- **A stop requested before the first step** — the run starts its agents, covers no simulated time, and shuts down in order.
- **A run interrupted while agents are still connecting** — the stop takes effect at the first step. Connecting is not interrupted.
- **The market goes away mid-run** — the connectors reconnect as F-003 specifies. The run continues while any agent holds its sessions, and ends at its duration or on a signal; once none has for longer than the limit, it fails (R-14).
- **The simulator's own FIX runtime is lost mid-run** (its Aeron media driver given up for dead, as when the machine sleeps; T-0066) — no session can work again, so the run stops in order and fails: `cannot run <scenario>: the FIX runtime lost its Aeron media driver (...)`, exit 1. Closing the runtime then takes at most 15 s a part ([F-003](../003-market-connector/requirements.md) R-17).
- **An agent that fails** — the kernel takes it out of service after two handler errors within its window (F-002 R-08), having let it cancel its orders, and the run continues with the rest. At the end it counts as stopped, its summary line ends `FAILED`, and its figures are as of when it failed. The exit status is still 0: the run completed.
- **Working orders at the end** — each agent sends cancels for them as it stops. The run waits for the market's answer to each, the cancel or a fill that beat it, before logging out, up to 2 s: a market can answer a `Logout` before sending reports already due, and the report would be lost to the run (T-0077). A stopped agent is not told of the answers: a fill that beat its cancel counts in its fills and traded quantity, not its position (R-08). An order with a replace in flight as its agent stops is not cancelled, and is not waited for.

## Out of Scope (this slice)

- **`deployment.yaml`** — delivered in [F-009](../009-deployment-configuration/requirements.md): `run <scenario> <deployment>` takes the market's address, session mode, request mode, and session names from a file, and the options below remain for when there is none.
- **Starting the market from `run`** — `run` needs the market up. `up` starts it, for a bundle (R-10).
- **`ACCELERATED` time as ADR-001 describes it** — simulated time driven as fast as events allow by a controller's clock broadcast, which a market would follow. What is built is a fixed rate (T-0081, above).
- **Report files and metrics** — the summary is printed, not written. ADR-010.
- **An executable jar or installed `simulator` script** — the command is run as a class.
- **Shared session mode from the options** — the options describe split sessions; a deployment file can ask for shared ([F-009](../009-deployment-configuration/requirements.md)).
- **Topology B and C** — one process.
- **Controls during a run** — halt, resume, and injected events (ADR-009). A run can only be stopped.

## Dependencies

| Feature | Relationship |
|---------|--------------|
| [F-007 — Scenario configuration](../007-scenario-configuration/requirements.md) | The scenario a run loads, and `LocalScenario`, which assembles it. |
| [F-003 — MarketConnector](../003-market-connector/requirements.md) | The sessions a run opens. |
| [F-002 — Agent kernel](../002-agent-kernel/requirements.md) | The kernel and scheduler a run drives. |
| [F-005 — Agent behaviours](../005-agent-behaviours/requirements.md) | The agents; R-09 here amends its quote management. |
| [F-004 — Topology A smoke](../004-topology-a-smoke/requirements.md) | The embedded market the integration test runs against. |

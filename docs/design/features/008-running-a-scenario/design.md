# Feature 008 — Running a scenario: Design

## Summary

`SimulatorCli`, in `simulator-cli`, parses a command line and either validates a scenario or hands it to `ScenarioRunner`, in `simulator-app`. The runner builds a kernel, opens each agent's sessions through a `MarketLink`, assembles the scenario on them (F-007's `LocalScenario`), paces simulated time with `WallClockPacer` from `simulator-kernel` until the duration or a `StopSignal`, then shuts down in order and returns a `RunSummary`.

## Scope

**In scope (this slice):**
- The `validate` and `run` commands
- `ScenarioRunner`, `MarketLink` and its Artio implementation, `StopSignal`, `RunSummary`
- `WallClockPacer`, and the test fixture's use of it
- Signal handling that ends a run in order
- A fix to quote management found through the run summary (requirements R-09)

**Out of scope:** see requirements.md. In short: deployment configuration, starting the market, accelerated time, report files.

## Derivation Notes

| Question | Decision | Why |
|----------|----------|-----|
| Where does pacing live? | `WallClockPacer` in `simulator-kernel`, beside the scheduler it drives. | It was `TopologyAFixture.runPaced`, test code. A run needs it and the fixture now calls it, so tests pace exactly as runs do. |
| How is pacing tested without waiting? | The pacer takes a `WallClock` — current time and park — defaulting to the JVM's. | Tests supply one on which parking advances the time. The runner passes it through, so runner tests take milliseconds. |
| How does the runner reach the market? | Through a `MarketLink` interface: open a connector for an agent id, and close. | The runner's logic — order of start-up and shutdown, when it ends, what it refuses — is then testable with a fake market. `ArtioMarketLink` is the one real implementation. |
| Who names the agents? | The runner: prefix plus running number, from options. | The connector derives CompIDs from the agent id, so naming the agent names its sessions. A rule simple enough for a command line; T-0036 replaces it with a mapping from a file. |
| What stops a run? | A `StopSignal`, a flag any thread can set, checked each step. | The duration is the pacer's bound. Everything else — a signal, a test — is one mechanism. |
| How does Ctrl-C lead to an orderly end? | A JVM shutdown hook sets the stop signal, waits for the run to finish, then halts the process with the run's exit status. | A hook is the supported way to see `SIGINT` and `SIGTERM`. Without the halt the JVM would exit with the signal's status (130), although the run ended cleanly. |
| When are sessions opened? | All of them before any agent is registered. | Registering an agent starts it. Opening first means a failure on the last agent's sessions leaves no agent that has already traded. |
| Why probe the ports first? | A refused TCP connection fails in milliseconds with a clear cause. An Artio logon to a dead port fails after its ten-second timeout with a generic one. | The commonest mistake is a wrong port or a market that is not up. |
| When may sessions be logged out? | After every agent has reached `STOPPED`. | An agent's stop handler sends the cancels for its working orders. They are on the session before the logout because the stop is processed first. |
| Where do fill counts come from? | A `FillTally` between the connectors and the kernel's mailboxes. | The same idea as the test fixture's `FillLedger`: totals that do not rest on the agents' arithmetic. |
| When may sessions be logged out, given a market can answer a `Logout` before sending reports already due? | Once the final report of every order the agents cancelled as they stopped has come, or 2 s have passed (T-0077). | FIX obliges a market to answer a cancel, with the cancel or with the fill that came first. A market may answer the `Logout` before sending such a report: seen 1 run in 40 under load against the sibling market, the maker missing its last fill. The agents have stopped and see no more reports, so the runner waits for them, through `FinalReports`. It waits 2 s at most, because the same market sometimes says an order is finished (a cancel refused as too late) and never sends the report that finished it: which the maker's cancels as it stops met in 27 of 40 of the bounded smoke's runs under load on its release 0.1.22, and in 23 of 40 on 0.1.23 (M-19 in F-010's market-requests; T-0083). An order with a replace in flight is not cancelled as its agent stops (F-005), and is not waited for. |
| When is the summary taken? | Once every session has logged out and closed (T-0077). | A trade's two reports come on two sessions, each at its own moment. Taken sooner, as it was until T-0077, the summary could count one side of the run's last trade and not the other: the maker's traded quantity then differed from the takers' by one fill, either way. After the logout, nothing more arrives. |
| Argument parsing library? | None; about eighty lines by hand. | Two commands and seven options do not justify a dependency. |

## Implementation Approach

### Modules

```
simulator-kernel   WallClockPacer
simulator-app      ScenarioRunner, MarketLink, ArtioMarketLink, StopSignal,
                   RunSummary, ScenarioRunException, FillTally
simulator-cli      SimulatorCli                  (now depends on simulator-app)
```

### The pacer

`WallClockPacer.run(durationNanos, stop)` notes the scheduler's time and the wall time at the start. Each iteration adds one step to the elapsed simulated time (less for the last step of a bounded run), runs the scheduler to that time, and parks for whatever remains until the wall clock reaches start plus elapsed. It returns the simulated time covered. `Long.MAX_VALUE` as the duration means until stopped; the elapsed time is advanced by `min(step, duration − elapsed)`, which cannot overflow.

### The runner

`ScenarioRunner.run(scenario, link, stop)`:

1. Refuse `ACCELERATED`.
2. Create a `DefaultScheduler`, a `ForkJoinPool`, an `AgentKernel`, a `FillTally` wrapping the kernel, and a `FinalReports` in front of the tally (and of the market tape, when the run reports) as the mailbox.
3. `LocalScenario.assemble`, with a connector source that numbers the agents and calls `link.open` for each, keeping every connector opened.
4. Register each agent with the kernel, in the scenario's order, and start observations.
5. Pace until the duration or the stop signal.
6. Stop the fundamental engine, arm `FinalReports`, request every agent to stop, and poll until each is `STOPPED` or `FAILED`, or the stop timeout passes.
7. Wait until every order of a stopped agent whose final report was due has had it (T-0077): those cancelled as their agents stopped, and those whose cancel the market refused as too late, but not those the agent already counts as stranded. `OpenOrder.isFinalReportDue` says which; `FinalReports`, which notes each report that leaves an order finished and each cancel reject after which no report is due, says when. The wait is at most `TradingAgent.FINAL_REPORT_PATIENCE_NANOS`, 2 s, the patience an agent gives a final report, or the stop timeout if shorter: a market can say an order is finished and never send the report, and the run then logs out regardless, with a warning naming one of the orders.
8. Log out every agent's sessions, and wait, through `link.awaitDisconnected()`, until each has closed: the market answered its `Logout`, or the logout timeout dropped it (T-0077).
9. Build the summary from the tally and the agents' positions.

**Session drops** (Built, T-0131; R-15).
- **`SessionDrops`**, in `simulator-app`, is built at step 4 for each population with `session_drops_per_hour` above 0. One is made per agent, each with its own `java.util.Random` from `SeedSource.random("drops:" + population, index)`, as the agents' streams are; a scenario with no seed gives unseeded streams.
- **Scheduling.** It draws exponential gaps of mean 3,600 s / rate in simulated time, and schedules each arrival on the `DefaultScheduler` (`scheduleAt`). At an arrival it calls `link.drop(agentId)` and schedules the next. `MarketLink.drop` returns whether the connection was dropped: `ArtioMarketLink` calls `dropConnection()` on the agent's connector (F-003 R-25), and the test links record the call.
- **Counting.** A drop made, or skipped because the connector was not `READY`, is counted by population, and the summary gives both counts.
- **Reconnect off.** Before step 3 the run refuses a positive rate when the link says reconnect is off (`MarketLink.reconnects()`, from the bootstrap's configuration).
- **Timing.** The arrivals run on the scheduler's thread, between agent steps, so a drop comes at a simulated time and the run with the same seed drops at the same times. The reconnect itself takes wall-clock time (F-003 R-10).

A `finally` block disconnects every connector not yet disconnected, closes the link, and shuts the pool down. It runs on every path, so a refusal at step 1 or a failure at step 3 leaves nothing behind.

`ArtioMarketLink.connect(address)` probes both ports and creates an `ArtioConnectorBootstrap`, which starts its media driver and FIX engine only when the first connector is asked for. `open` calls `createSplitConnector`, turns any failure into a `ScenarioRunException` naming the agent and both of its sessions, and waits for the connector to report `READY`.

### The command line

`SimulatorCli.execute(args, out, err, stop, markets)` is the whole command with its inputs and outputs as parameters; `main` supplies the standard streams, a fresh `StopSignal`, and `ArtioMarketLink::connect`, and installs the shutdown hook. Tests call `execute` with a fake or real market. Parsing produces an `Arguments` record or a usage message.

### Self-trading by the market maker

The first real run printed this summary:

```
SIM_AGENT1  market_maker[0]  fills=53  traded=2420  positions={AAPL=660}
SIM_AGENT2  momentum[0]      fills=10  traded=280   positions={AAPL=-280}
SIM_AGENT3  noise[0]         fills=31  traded=1180  positions={AAPL=-380}
```

The positions net to zero, but the maker traded 2,420 shares and the two takers 1,460 between them. The other 960 the maker traded with itself. When fair value moved, `LiquidityProviderAgent.quote` replaced the bid and then the ask. Moving up, the new bid could be above the ask's old price, and the market matched the two before the ask's replace arrived. The agents send no account, so the market's self-match prevention, which is keyed on account, did not apply. Position checks never showed it, because a trade with oneself leaves the position unchanged.

`quote` now reads the agent's best working price on each side before sending anything (`TradingAgent.bestWorkingPrice`, which counts an order at its confirmed price and at the price of any replace in flight) and holds the bid at least one tick below its own lowest ask and the ask at least one tick above its own highest bid. A stranded order (F-005) is one of the agent's own and limits the other side in the same way. The trailing quote reaches its target a requote later than it used to.

`ScenarioRunSmokeTest` asserts the check that found it: the maker's traded quantity equals the takers' combined.

## Data Flow

```mermaid
sequenceDiagram
    participant U as Operator
    participant C as SimulatorCli
    participant R as ScenarioRunner
    participant L as MarketLink
    participant K as Kernel and agents
    participant P as WallClockPacer

    U->>C: run scenario.yaml --host --oe-port --md-port
    C->>C: load and validate
    C->>L: connect, probing both ports
    C->>R: run(scenario, link, stop)
    R->>L: open sessions for each agent
    R->>K: register agents, start observations
    R->>P: run(duration, stop)
    P-->>R: simulated time covered
    R->>K: stop agents, which cancel their orders
    R->>R: await the cancelled orders' final reports
    R->>L: log out sessions, await their closing
    R->>R: summary from the fill tally
    R->>L: close
    R-->>C: RunSummary
    C-->>U: summary, exit 0
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Wrong command line | Message and usage on stderr, exit 2 | Distinguishes a mistyped command from a bad scenario. |
| Invalid or unreadable scenario | Every problem on stderr, exit 1 | F-007. |
| A market port not accepting connections | `ScenarioRunException` naming the port, exit 1 | R-04. |
| A session not logging on | `ScenarioRunException` naming the agent and its sessions; opened sessions logged out; exit 1 | R-04. |
| `ACCELERATED` | `ScenarioRunException`, exit 1 | R-05. |
| An agent not stopping within the stop timeout | Warning logged; shutdown continues | A stuck agent must not keep the process alive. |
| A connector or the link throwing during shutdown | Warning logged; the rest of the shutdown continues | One failing session must not leave the others logged on. |
| Shutdown after a signal taking over thirty seconds | The hook gives up and the JVM exits with the signal's status | A bound on how long Ctrl-C can take. |

## Open Questions

- **The sibling market accepts a logon from a CompID it does not know.** It warns in its own log and the session stays up, so a scenario with more agents than the market has sessions starts normally. The run cannot tell. Whether the market should refuse such a logon is a question for the market project.
- **Positions can trail the tally at the end.** A stopped agent receives nothing, so a fill that beats its cancel is in the tally and not in its position (R-08). Waiting for cancel confirmations before stopping the agent would close the gap, at the cost of a slower shutdown and a wait that must be bounded.
- **Cancels are sent, not confirmed, before logout.** An order whose cancel the market has not processed when the session ends stays in the book, since the fixture market does not cancel on disconnect.
- **The summary reads agent state from the runner's thread.** It does so after every agent has stopped. A report while the run is going needs the state published safely (F-005 open question, ADR-010).
- **The shutdown hook halts the JVM.** Other shutdown hooks, such as a logging framework's flush, do not run after it.
- **The trailing quote lags by a requote.** A maker following a fast move shows a wide spread for one round trip. Sending the leading side, waiting for its confirmation, and then sending the trailing side at once would close the gap sooner.

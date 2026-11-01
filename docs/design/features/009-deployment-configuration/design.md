# Feature 009 — Deployment configuration: Design

## Summary

`DeploymentLoader`, in `simulator-config`, reads a `deployment.yaml` into an immutable `Deployment` the same way `ScenarioLoader` reads a scenario. `Deployment.sessionNames(scenario)` fits a deployment to a scenario, returning one name per agent or refusing with every misfit. `SimulatorCli` builds a `Deployment` from the file, or from its options when there is none, and from then on the two cases are the same: the deployment supplies the runner's session names and the market link's address, session mode, and request mode.

## Scope

**In scope (this slice):**
- The `deployment` block: topology A, session mode, market address, market-data request mode, session naming
- The JSON Schema, the loader, and fitting a deployment to a scenario
- `validate` and `run` taking a deployment file
- Shared session mode through the market link

**Out of scope:** see requirements.md. In short: managed markets, multi-process placement, TLS.

## Derivation Notes

| Question | Decision | Why |
|----------|----------|-----|
| How does an agent get a session? | A pattern with placeholders, plus a list of explicit names. | ADR-009 leaves it open. A pattern covers a scenario of any size in one line; explicit names cover the agent that must use a particular session. Together they need no per-agent list. |
| What does `{n}` count? | Every agent, in the scenario's order, whether or not it is named explicitly. | An agent's number then depends only on the scenario, not on which other agents were named. It is also exactly F-008's command-line rule, so the options and the default pattern agree. |
| When is a deployment checked against a scenario? | In a separate step, `Deployment.sessionNames(scenario)`. | A deployment is valid or not on its own, and serves many scenarios. Loading needs no scenario; fitting needs both. |
| How are command-line options and a file kept from diverging? | The options are turned into a `Deployment` (`Deployment.local`), and everything downstream takes a `Deployment`. | One path through the runner, so the two cannot behave differently. |
| May options override a deployment file? | No: market and session options are refused beside a file. | An override that silently wins is how a run ends up against the wrong market. The file is small enough to copy. |
| Where does the request mode sit? | `deployment.market.market_data_requests`. | It is a fact about the market — whether it serves every symbol of a request — so it belongs with the market, not with the sessions. |
| Where does the session for status requests sit? | `deployment.sessions.status_requests` (T-0088). | It says which of an agent's sessions carries a message, as `mode` says how many there are: a "where", so not the scenario's, and with the sessions. `none` is a value of it rather than a switch of its own, so that one key cannot contradict another. |
| What is the key for the request type called? | `sessions.status_request_type`, `subscribe` or `snapshot` (T-0088). | It names the FIX field it sets, `SubscriptionRequestType` (263), and FIX's own words for its two values, so a reader who knows the venue's FIX specification knows what is sent. A name for the effect, such as `status_updates`, would read oddly as `snapshot`, and would suggest that `snapshot` turns changes off, when the venue may still send them unasked. It sits beside `status_requests`, as both are about the same request. |
| Should `port_b` be allowed in shared mode? | No; it is refused. | A port that would be ignored suggests a market-data session that will not exist. |
| Unimplemented ADR-009 blocks: generic or specific message? | Specific, for `controller`, `processes`, and topology B and C (and `launch` until T-0057 built it). | A reader with ADR-009's example in hand should be told the block is known and not yet built, not that it is misspelt. |
| One exception type or two? | `DeploymentException` beside `ScenarioException`, sharing the `Problem` record. | The command reports each file under its own name; the shape of a problem is the same. |

## Implementation Approach

### Loading

`ScenarioLoader`'s YAML reading, schema loading, and wording of findings moved to a package-private `Documents` class, which both loaders use. `DeploymentLoader.parse` follows the same steps: read the tree, validate against `schemas/deployment.schema.json`, resolve. Its `describe` rewords the findings R-07 calls for by looking at the finding's keyword and property: an `additionalProperties` finding for `controller` or `processes`, and an `enum` finding at `topology`. Until T-0057 it reworded `launch` the same way; `launch` is now in the schema, and `resolve` checks what the schema cannot: that exactly one of `connect_to` and `launch` is given, exactly one of `jar` and `release`, split sessions, different ports, and positive durations. A launched market's address is the loopback address with the given ports, or 0 where the simulator chooses them when it starts the market; `Deployment.withMarket` gives the run the address with the ports it chose.

The resolver adds what the schema cannot say: `port_b` against the session mode, placeholders in the pattern, and the characters of names.

### The model

`Deployment` holds its source name, the `SessionMode` (the enum already in `simulator-agent-api`), a `MarketAddress`, a `MarketDataRequests` value, a `StatusRequests` and a `StatusRequestType` value (T-0088), and a `SessionNaming` of pattern, first number, and explicit names. `simulator-config` does not depend on the connector, so `MarketDataRequests` is its own two-valued enum, mapped to the connector's `SubscriptionRequestMode` in `ArtioMarketLink.Address.of`; `StatusRequests` (`ORDER_ENTRY`, `MARKET_DATA`, `NONE`) is mapped there to the connector's `TradingStatusRequests`, which `BootstrapConfig.withTradingStatusRequests` gives every connector, and `StatusRequestType` to `TradingStatusRequestType`, through `withTradingStatusRequestType`.

### Fitting

`sessionNames(scenario)` first checks each explicit name against the scenario and collects the valid ones by population and index. It then walks the scenario's agents in order, taking the explicit name or expanding the pattern, and records each name's first owner so that a second claim is a problem naming both agents. It returns the list or throws with every problem.

### The runner and the link

`ScenarioRunner.Options` no longer holds a prefix and a first number. It holds a function from a scenario to its agents' names; the command passes `deployment::sessionNames`, and `withSessions(prefix, first)` remains for callers that want the simple rule.

`ArtioMarketLink.Address` gains the session mode. In shared mode `connect` probes the one port, and `open` calls `createSharedConnector`.

### The command

`SimulatorCli.execute` reads the scenario and, if given, the deployment, collecting each file's refusal, so that problems in both are printed together. Only if both loaded does it fit them. `validate` then prints; `run` builds the runner's options and the link's address from the deployment.

### The smoke

`DeploymentSmokeTest` runs `scenarios/two-instruments-short.yaml` through `SimulatorCli.execute` twice, each against a fresh embedded market: under `deployments/plain.yaml`, which is all defaults, and under `deployments/renamed-combined.yaml`, which numbers from 0, names the market maker `SIM_AGENT3` outright, and combines market-data requests. The fixture market allocates its ports at start, so the test fills them into the files. Both runs must reach the duration, trade in both instruments (for each, some agent ends with a position and the three positions net to zero; which side the maker ends on is not asserted here, that belongs to the price-discovery smokes), show each agent under its deployment's name, balance the maker's traded quantity against the value traders', and leave no session logged on.

Shared session mode is covered at the loader and at the command, where a test asserts the link is asked for a shared address. It is not run against a market: the fixture market serves order entry and market data on separate ports, and a shared session needs one port serving both.

## Data Flow

```mermaid
sequenceDiagram
    participant U as Operator
    participant C as SimulatorCli
    participant S as ScenarioLoader
    participant D as DeploymentLoader
    participant R as ScenarioRunner
    participant L as ArtioMarketLink

    U->>C: run scenario.yaml deployment.yaml
    C->>S: load scenario
    C->>D: load deployment
    C->>D: sessionNames(scenario)
    D-->>C: one name per agent, or every misfit
    C->>L: connect(address, session mode, request mode)
    C->>R: run(scenario, link) with the names
    R-->>C: RunSummary
    C-->>U: summary, exit 0
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Deployment file unreadable, not YAML, or invalid | `DeploymentException` with every problem; the command exits 1 | R-01. |
| Scenario and deployment both invalid | Both refusals printed; exit 1 | One attempt shows everything. |
| Deployment does not fit the scenario | `DeploymentException` with every misfit, and a note of which scenario it was checked against; exit 1 | R-06. |
| Market options given beside a deployment file | Usage error, exit 2 | R-08. |
| `run` with neither a deployment file nor `--host` and ports | Usage error saying either is needed, exit 2 | |

## Open Questions

- **Shared mode has not met a market.** See above. It needs a market with a combined port, or a fixture that provides one.
- **The mapping from agents to sessions is by position.** `{n}` depends on the order of populations in the scenario file. Reordering populations renumbers agents. A deployment that must survive that uses `{population}` and `{index}`.
- **Connector settings are not in the file.** Reconnect backoff, the logon timeout, and the subscription confirmation timeout have documented property names in F-003 and no file to set them from. The deployment is the natural home.
- **A deployment cannot say how many sessions the market has.** So a scenario too large for the market is not caught before logon.
- **`{n}` and `first_number` beside ADR-009's `processes`.** When agents are placed across processes, a session's name must still be unique across all of them. Counting over the whole scenario already gives that.

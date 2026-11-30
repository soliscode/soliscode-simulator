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
| Where do protocols go, and by what are they chosen? | `deployment.protocols`, a default for each role and exceptions by population (T-0136, R-11). | Decided with the user on 2026-11-17: how a population connects is the deployment's business. By population, not by agent, since the agents of a population are one kind of participant; by role, since a venue's order entry and its market data are separate services with separate protocols. |
| Is a protocol a name, or a name with settings? | A mapping, `protocol` and the settings that protocol takes, in one form for every role. | Settings belong to a protocol: a binary protocol's keepalive is no setting of FIX's. One form, with no bare-name shorthand, keeps one path through the schema and the loader. |
| What does a population's entry inherit from the default? | Nothing within a role: the role's entry replaces the default's whole. | A setting inherited across protocols could be one the population's protocol does not take. |
| How does a loader in `simulator-config` know what the build has? | It is given a `ProtocolCatalog`, an interface of `simulator-config`'s; `simulator-app`'s `BuiltProtocols` answers it from the connector's registry, `WireProtocol`. | `simulator-config` does not depend on the connector (Artio). The registry stays the connector's, one list, so a protocol cannot be accepted by `validate` and lacked by the run. |
| Where is the binary port? | `connect_to.port_fixp` and `launch.ports.fixp`, beside the FIX ports (T-0138). | A port is where the market is, not how a population speaks: one market has one binary order-entry port, which every population on `fixp-1.1` dials. A protocol setting would let two populations name two ports for one acceptor. `fixp` names the session layer, which is what the port serves; another venue's application schema on FIXP uses the same port key. |
| How does `validate` know what a protocol cannot carry? | The catalog says, for a protocol in a role, what it carries and its field limits, and the loader stores them on the `Protocol` (T-0138). | The refusals of R-11's "Binary order entry" depend on the protocol, and `Deployment.sessionNames` has the scenario but no catalog. Storing the facts with the protocol keeps `simulator-config` free of the connector's types, as the names and settings are. |
| One exception type or two? | `DeploymentException` beside `ScenarioException`, sharing the `Problem` record. | The command reports each file under its own name; the shape of a problem is the same. |

## Implementation Approach

### Loading

`ScenarioLoader`'s YAML reading, schema loading, and wording of findings moved to a package-private `Documents` class, which both loaders use. `DeploymentLoader.parse` follows the same steps: read the tree, validate against `schemas/deployment.schema.json`, resolve. Its `describe` rewords the findings R-07 calls for by looking at the finding's keyword and property: an `additionalProperties` finding for `controller` or `processes`, and an `enum` finding at `topology`. Until T-0057 it reworded `launch` the same way; `launch` is now in the schema, and `resolve` checks what the schema cannot: that exactly one of `connect_to` and `launch` is given, exactly one of `jar` and `release`, split sessions, different ports, and positive durations. A launched market's address is the loopback address with the given ports, or 0 where the simulator chooses them when it starts the market; `Deployment.withMarket` gives the run the address with the ports it chose.

The resolver adds what the schema cannot say: `port_b` against the session mode, placeholders in the pattern, and the characters of names.

### The model

`Deployment` holds its source name, the `SessionMode` (the enum already in `simulator-agent-api`), a `MarketAddress`, a `MarketDataRequests` value, a `StatusRequests` and a `StatusRequestType` value (T-0088), and a `SessionNaming` of pattern, first number, and explicit names. `simulator-config` does not depend on the connector, so `MarketDataRequests` is its own two-valued enum, mapped to the connector's `SubscriptionRequestMode` in `ArtioMarketLink.Address.of`; `StatusRequests` (`ORDER_ENTRY`, `MARKET_DATA`, `NONE`) is mapped there to the connector's `TradingStatusRequests`, which `BootstrapConfig.withTradingStatusRequests` gives every connector, and `StatusRequestType` to `TradingStatusRequestType`, through `withTradingStatusRequestType`.

### Fitting

`sessionNames(scenario)` first checks each explicit name against the scenario and collects the valid ones by population and index. It then walks the scenario's agents in order, taking the explicit name or expanding the pattern, and records each name's first owner so that a second claim is a problem naming both agents. It returns the list or throws with every problem.

### Protocols

Built by T-0136 (R-11). The schema gives `deployment.protocols` its three keys: `order_entry` and `market_data` each a mapping of a required `protocol` and settings, each text, and `populations` a list of `{ population, order_entry, market_data }` with `population` and at least one of the others. The schema refuses unknown keys of `protocols` and of its entries; which settings a protocol takes in a role is the catalog's to say, below, so that the one list says it, and the loader checks a value of `requests`, `per-instrument` or `combined`.

`DeploymentLoader.load(file, catalog)` and `parse(source, yaml, catalog)` take a `ProtocolCatalog`: for a role (`Deployment.Role.ORDER_ENTRY`, `MARKET_DATA`), the names of the protocols the build has, and for a role and a protocol the settings it takes there (`settings(role, name)`). `resolve` checks each `protocol` against the catalog for its role, and each setting given against the protocol's in that role, and adds a problem at the place for each that fails (`deployment.protocols.populations[0].market_data.protocol: this build has no market-data protocol fix-5.0; it has fix-4.4, fix-5.0sp2`). `BundleLoader.load(directory, catalog)` passes its catalog on. `simulator-app`'s `BuiltProtocols.CATALOG` lists what `WireProtocol` has; `SimulatorCli` and `RunService` pass it. The tests of `simulator-config` give a catalog of their own.

`Deployment` holds a `Protocols`: the default `Protocol` for each role and the exceptions, by population, in file order. A `Protocol` is a name and the settings given, as text by key; the loader has checked both, so the model holds no protocol type of the connector's. `Deployment.local` (the command line's options) has the defaults.

`sessionNames(scenario)` refuses, with its own misfits, an exception whose population the scenario lacks, a population listed twice, and, in `shared` mode, a population whose two protocols differ, each at its place in the deployment. `Deployment.protocols(scenario)`, called once the deployment fits, as `partyIds` is, maps them: one `AgentProtocols` (the order-entry and market-data `Protocol`) per agent, in the scenario's order. `sessionNames` reports these misfits with its own, so `validate`, `run` and `BundleLoader` refuse them where they refuse a name that does not fit; `Bundle.agentProtocols()` gives the result.

**Binary order entry** (Built, T-0138, R-11). `ProtocolCatalog` gains two methods: `values(role, name, setting)`, the values a setting may take where the build fixes them (`application`: the names of `FixpApplications`, today `oe-sbe-v1`; empty for a free-form setting), and `traits(role, name, settings)`, a `Deployment.Traits` record of what the protocol carries and holds in that role with those settings: `carriesRfq`, `carriesTradingStatus`, `symbolLength` (0 for no limit) and `priceDecimals` (0 for none), with `requiredSettings`. `BuiltProtocols.CATALOG` answers from `WireProtocol` and, for `fixp-1.1`, from the named `FixpApplication`'s `limits()`: no RFQ, no status, 16, 9, `application` required. FIX protocols carry both and hold any symbol and decimal. The loader checks `application` against `values`, a required setting's absence, and `keepalive_interval` as a duration in whole milliseconds within its range, at their places, and stores the traits on each `Deployment.Protocol` (a new component, `traits`, which a `Protocol` made by hand, as in `Deployment.local`, gives as FIX's). `sessionNames(scenario)` then adds the misfits R-11 lists, each at the place of the population's protocol (or of `sessions.status_requests`, or `connect_to.port_fixp`), with the population and the reason: an RFQ kind (`AgentKind.RFQ_REQUESTER`, `RFQ_DEALER`) on order entry that does not carry RFQ; `status_requests` `ORDER_ENTRY` beside any population whose order-entry protocol does not carry trading status (`deployment.sessions.status_requests: population value_traders's order entry, fixp-1.1, cannot carry requests for trading status; give market_data or none`); a symbol of the population's instruments longer than `symbolLength`; a tick of them with more decimals than `priceDecimals`. For a launched market `sessionNames` leaves the symbols, and the ticks, which the launched release limits to 9 decimals already, to `MarketConfiguration.refusals`, which checks every instrument's beside its tick check ([F-010 design](../010-scenario-bundles/design.md), "Binary order entry"), so that a symbol is refused once. The schema gains `connect_to.port_fixp` and `launch.ports.fixp`; `resolve` refuses either equal to another port, and `sessionNames(scenario)` refuses `port_fixp` (and `ports.fixp`) beside no population on a protocol that needs it and requires `port_fixp` beside one. `Deployment.MarketAddress` gains `fixpPort` (0 for none), which `withMarket` fills for a launched market from its readiness file (F-010), and `ArtioMarketLink.Address.of` copies; `ArtioMarketLink.open` builds the order-entry `SessionEndpoint` at that port with the protocol's `FixpSettings` for an agent on `fixp-1.1`.


**Decided in the code** (T-0138 stage 2, 2026-11-29: what the design left open, taken as its reasoning implies):
- **`Traits` has a sixth component, `dialsFixpPort`:** whether the protocol's sessions go to the market's binary order-entry port. `resolve`'s checks of `port_fixp` and `ports.fixp` need it, and with it `simulator-config` names no protocol.
- **Whether a deployment needs the binary port** follows the populations' effective order entry against the scenario (Codex's branch review): `sessionNames(scenario)` requires `port_fixp` beside a population whose order entry goes to it and refuses `port_fixp` and `launch.ports.fixp` beside none; the loader checks only that either differs from the market's other ports. A deployment whose default is `fixp-1.1` but whose every population overrides it needs no binary port. `ArtioMarketLink.Address.of` gives the binary port only when some agent dials it (`Deployment.dialsFixpPort(scenario)`), so nothing is probed for no agent.
- **RFQ and trading status** are no part of `FixpApplication.limits()`: `BuiltProtocols` gives every `fixp-1.1` application neither, since no FIXP session of the connector sends them (the bootstrap refuses status requests on its order entry). Without a known `application`, the traits hold no symbol or price limit; the loader has refused the deployment already.
- **The keepalive range** is `Deployment.Protocol.MIN_KEEPALIVE_MILLIS` and `MAX_KEEPALIVE_MILLIS`, which `BuiltProtocolsTest` checks equal the connector's `FixpSettings`; `Protocol.keepaliveNanos(otherwise)` reads the setting, and `BuiltProtocols.fixpSettings(protocol)` makes the connector's settings.
- **Constructors kept for what has no FIXP:** `Protocol(name, settings)` gives FIX's traits, and `MarketAddress(host, oe, md, compId)` no binary port.
- **The messages.** A missing `application`: `fixp-1.1 needs the setting application, one of oe-sbe-v1`, at the protocol; one the build lacks: `this build has no application <x> for fixp-1.1; it has oe-sbe-v1`; an RFQ population: `population <p> is <Kind>, which trades by RFQ, and its order entry, fixp-1.1, cannot carry RFQ`; a symbol: `population <p> trades <s>, of <n> characters, and its order entry, fixp-1.1, holds a symbol of at most 16`; `port_fixp` missing, at `connect_to`, given with no such population, or equal to `port_a` or `port_b`, at `port_fixp`. The place of a population's protocol is its own entry's `order_entry` when it has one, else `protocols.order_entry`.
- **`validate`'s line** for a deployment that gives the binary port ends `, binary order entry at :<port_fixp>` (api-contracts 6.4).
- **`ArtioMarketLink`** probes the binary port when the address has one, and refuses an agent on `fixp-1.1` when it has none, naming `connect_to.port_fixp`.

The run passes them on as it passes names: `ScenarioRunner.Options.withProtocols(deployment::protocols)`, and the runner gives each agent's `AgentProtocols` to `MarketLink.open`, and to the summary and the report. `ArtioMarketLink` maps each to the connector's `WireProtocol` and builds the agent's two `SessionEndpoint`s with them, and the market-data `requests` setting, or `market.market_data_requests` when it is not given, to the connector's `SubscriptionRequestMode` for that agent's connector.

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
- **A market already running is not told the protocols** (T-0136). Its operator configures which protocol it takes from each session; a deployment that disagrees with it fails at logon or at the first message, not at `validate`. From T-0138 that includes which sessions are FIXP: the operator configures a FIXP session named `<agent>.OE` for each agent on `fixp-1.1`, and a market that lacks one refuses its `Negotiate` (credentials) at the first connection.
- **The first application schema is the market project's** (T-0138). A venue whose binary order entry is FIXP with another schema needs that schema added to the build, and the deployment names it in `application`, so nothing else changes. NYSE Pillar binary (T-0143) is not FIXP: the Pillar Stream Protocol is a protocol of its own, which reuses the simulator's binary transport where it can.
- **Connector settings are not in the file.** Reconnect backoff, the logon timeout, and the subscription confirmation timeout have documented property names in F-003 and no file to set them from. The deployment is the natural home.
- **A deployment cannot say how many sessions the market has.** So a scenario too large for the market is not caught before logon.
- **`{n}` and `first_number` beside ADR-009's `processes`.** When agents are placed across processes, a session's name must still be unique across all of them. Counting over the whole scenario already gives that.

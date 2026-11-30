# Feature 009 — Deployment configuration: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Purpose

ADR-009 splits configuration in two. A `scenario.yaml` says what runs (F-007). A `deployment.yaml` says where: which market, how sessions to it are made, and which session each agent uses. Until this feature only the first existed, and the `run` command (F-008) took the market's address and a session-naming rule as options. This feature delivers the first slice of the deployment file: enough to run one scenario, unchanged, against differently configured markets by changing only the deployment.

## Rules

### R-01 — A deployment is one YAML file with a schema version

A deployment is a YAML mapping with two required keys: `schema_version`, which must be `1`, and `deployment`. It is parsed with Jackson and validated against a JSON Schema (Draft 2020-12) shipped in `simulator-config` under `schemas/`, then checked for what a schema cannot express. A file that fails is refused with every problem found, each naming its place in the file, exactly as a scenario is (F-007 R-02, R-03).

### R-02 — The deployment says where the market is

`deployment.market` gives either `connect_to`, for a market already running, or `launch`, for one the simulator starts ([F-010](../010-scenario-bundles/requirements.md) R-05, T-0057). Exactly one of them is given; both together, or neither, are refused.

`deployment.market.connect_to` gives the market's `host`, its `port_a` (FIX order entry), its `port_b` (FIX market data), and optionally its `comp_id` (default `MARKET`). `port_fixp` (Built, T-0138) is the market's binary order-entry port, for FIXP 1.1 ([F-003](../003-market-connector/requirements.md) R-33): required when some population's order entry is `fixp-1.1` (R-11), refused when none is, and different from `port_a` and `port_b`.

`deployment.market.launch` says how to start the market as a separate process: its executable jar, given as a path (`jar`) or as a release of the market taken from the local Maven repository (`release`, the jar `com.soliscode:market-app:<release>:jar:boot`), exactly one of the two; its settings file (`settings`, default `market.yaml`); how long it has to become ready (`ready_timeout`, default `60s`) and to exit when stopped (`stop_timeout`, default `30s`); its heap (`heap`, default `1g`); its CompID (`comp_id`, default `MARKET`); and its ports (`ports.order_entry`, `ports.market_data`, and, Built, T-0138, `ports.fixp` for binary order entry, refused when no population's order entry is `fixp-1.1`), which the market chooses when it starts unless given. A launched market is on this machine and needs split sessions. Relative paths are relative to the deployment file's directory; in a bundle, the settings can only be the bundle's own `market.yaml`. Only `up` starts a market (F-010 R-07); `run` takes a scenario file and a market already running.

### R-03 — The deployment says how sessions are made

`deployment.sessions.mode` is `split` (the default) or `shared` (ADR-003).

`deployment.sessions.heartbeat_interval` is the FIX heartbeat interval every session proposes at logon ([F-003 R-06](../003-market-connector/requirements.md)), written as a duration: `30s`, `1m`. The default is `30s`. FIX carries the interval as a whole number of seconds, so a value that is not one (`1500ms`) is refused, not rounded, as is one outside `1s` to `3600s`, a bare number with no unit, and text that is not a duration. The option form of the `run` command has no option for it and uses the default.

- In `split` mode each agent has an order-entry session to `port_a` and a market-data session to `port_b`, named with the agent's name followed by `.OE` and `.MD`. `port_b` is required.
- In `shared` mode each agent has one session, to `port_a`, named with the agent's name, carrying both. `port_b` must not be given.

`deployment.sessions.status_requests` says which of an agent's sessions carries the connector's requests for its instruments' trading status (`SecurityStatusRequest`, 35=e, [F-003 R-22](../003-market-connector/requirements.md)): `order_entry` (the default), `market_data`, or `none`, when none is sent and the agent hears only what the market sends unasked. A venue may take the request on either session; FIX groups it with market data. In `shared` mode the one session carries them unless `none`. Any other value is refused. Added by T-0088. The option form of the `run` command has no option for it and uses the default.

`deployment.sessions.status_request_type` says what those requests ask for, as the FIX field they set, `SubscriptionRequestType` (263), names it: `subscribe` (the default, 263=1), where each instrument stands and every change after; or `snapshot` (263=0, every time, after a reconnect too), where it stands only, for a venue that answers a snapshot but refuses a subscription. With `snapshot` the agent hears of changes only from what the venue sends unasked. Any other value is refused. It has no effect with `status_requests: none`. Added by T-0088; the `run` command uses the default.

### R-04 — The deployment says how market data is requested

`deployment.market.market_data_requests` is `per-instrument` (the default) or `combined`: whether an agent's subscription to several instruments goes to the market as one request for each or as one request for all (F-003 R-07). `combined` is for a market that serves every symbol a request names.

### R-05 — The deployment names each agent's sessions

Each agent a scenario asks for needs a name: its id, and the stem of its session names. `deployment.sessions` gives them:

- `name_pattern` (default `SIM_AGENT{n}`) is the rule for an agent with no name of its own. In it `{n}` stands for a running number over all the scenario's agents, populations in file order and each population by index; `{population}` for the agent's population; and `{index}` for its index in that population.
- `first_number` (default 1) is the first agent's `{n}`.
- `names` lists names for individual agents, each entry giving a `population`, an `index`, and a `name`. A name given this way takes precedence over the pattern. `{n}` still counts every agent, named or not.

A name may contain only letters, digits, `_`, `-`, and `.`, since it becomes a FIX CompID.

### R-06 — A deployment must fit the scenario it is paired with

A deployment is checked against a scenario before anything connects:

- a population named under `names` must exist in the scenario;
- an index named there must be less than that population's count;
- an agent may be named only once;
- no two agents may end up with the same name, whether by the pattern or by name.

Every agent always ends up with a name, since the pattern covers any agent not named. A deployment that does not fit is refused with every such problem, each naming its place in the deployment file.

### R-07 — Parts of ADR-009 this slice does not implement are refused, not ignored

`deployment.topology` may be `A` or omitted; `B` and `C` are refused. `deployment.controller` and `deployment.processes` are refused, each with a message saying what it is for and that it is not supported yet. (`deployment.market.launch` was refused in the same way until T-0057; it is now accepted, R-02.) Any other unknown key, such as `tls`, is refused as unknown.

### R-08 — `validate` and `run` take a deployment file

- `simulator validate <scenario> <deployment>` checks both files and that they fit. Problems in both files are reported together. When all is well it prints a line for each file; the deployment's line gives the session mode, the market's address, and the session names the scenario's agents would get. It connects to nothing.
- `simulator run <scenario> <deployment>` runs the scenario under the deployment. The options that describe a market or name sessions (`--host`, `--oe-port`, `--md-port`, `--market-comp-id`, `--session-prefix`, `--first-session`, `--md-requests`) cannot be given with a deployment file. `--step-ms` can.
- `simulator run <scenario>` with those options, and no deployment file, still works as F-008 describes. The options amount to a deployment of split sessions named by prefix and number.

### R-09 — A deployment may be part of a bundle

Added by [F-010](../010-scenario-bundles/requirements.md) R-02. A scenario bundle is a directory holding a `scenario.yaml` and a `deployment.yaml`, and an instrument table and a `market.yaml` when used. The bundle's deployment has the keys this feature gives, and is checked against the bundle's scenario as R-06 says when the bundle is loaded. Its problems, and a misfit, are reported with the problems of the bundle's other files, each prefixed with its file name: `deployment.yaml (against scenario.yaml): deployment.sessions.names[0].population: ...`. `simulator validate <bundle directory>` checks a bundle; a bundle is not yet given to `run` (F-010's `up`, not built).

### R-10 — Each dealer's party id (Built, T-0122)

Added by T-0122 (2026-11-10). A client that chooses its dealers names each by the id the market knows its firm by (F-003 R-27, F-005 R-20). That id is where-information, as a session name is: it belongs to the deployment, never the scenario. Each agent's *party id* is:
- the `party_id` of its entry under `sessions.names`, when given (at most 16 letters, digits, `_`, `-` and `.`, so that a list naming dealers on every line fits a session's buffer, F-003 R-27; `name` stays required beside it);
- otherwise, when the deployment launches the market (`market.launch`), the firm id the simulator gives the agent in the market's configuration: its position in the scenario's order, from 1 ([api-contracts.md](../../system/api-contracts.md) 5.5; `Deployment.launchedFirmId`, which `MarketConfiguration` writes too), as text;
- otherwise none.

`party_id` beside `market.launch` is refused: the simulator writes the market's firms and their ids, so a different one would name a firm that is not there. Two agents with one party id are refused. When the scenario has a requester population with `panel_size` (F-007 R-14), every agent of its `RfqDealerAgent` populations must have a party id: one without is refused, naming the agent, where the deployment is checked against the scenario (`validate`, `run`, a bundle). `run` with the market's options on the command line, and no deployment, gives no party ids, so such a scenario is refused there.

### R-11 — Each population's protocols (Built, T-0136)

Added by T-0136 (2026-11-19). How an agent's sessions speak to the market is where-information, as their names are: a venue may take market data from some participants on one protocol and from others on another, and the same scenario runs under either. So the deployment, never the scenario, says which protocol each population's order-entry session and market-data session speak, and their settings, under `deployment.protocols`:

- `order_entry` and `market_data` give the protocol of every population that does not say otherwise, each a mapping of `protocol`, the protocol's name, and the settings that protocol takes. Both default to `{ protocol: fix-4.4 }`, what every agent spoke before T-0136.
- `populations` lists exceptions, each a `population` and its `order_entry`, its `market_data`, or both, in the same form. A role a population's entry gives replaces the default for that role whole: a setting it leaves out takes the setting's own default, not the default entry's.

The protocols are those the build has, in a registry kept by the connector ([F-003](../003-market-connector/requirements.md) R-32): today `fix-4.4` for both roles, and `fix-5.0sp2`, FIX 5.0 SP2 over FIXT.1.1, for market data; and `fixp-1.1`, FIXP 1.1 with SBE application messages, for order entry (Built, T-0138). A name the build lacks for the role it is given in, and a setting the protocol does not take, are refused at their place when the deployment is loaded, so by `validate` as by `run` and `up`, with a message naming the protocols the build has for that role. The settings are:

| Protocol | Role | Setting | Values | Default |
|----------|------|---------|--------|---------|
| `fix-4.4` | order entry | none | | |
| `fix-4.4`, `fix-5.0sp2` | market data | `requests` | `per-instrument` or `combined` | `market.market_data_requests` (R-04) |
| `fixp-1.1` (Built, T-0138) | order entry | `application` | the application schema: `oe-sbe-v1` | none: required |
| `fixp-1.1` | order entry | `keepalive_interval` | a duration in whole milliseconds, `100ms` to `1h` | `10s` |

Where the deployment is checked against the scenario (R-06): a population listed under `protocols.populations` must exist, and may be listed once; in `shared` mode, where one session carries both, each population's market-data protocol must be its order-entry protocol, so `fix-5.0sp2` is refused there. Every agent of a population speaks its population's protocols. `run` with the market's options on the command line, and no deployment, uses `fix-4.4` for both.

**Binary order entry** (Built, T-0138). `fixp-1.1` is FIXP 1.1 with SBE application messages, for order entry only ([F-003](../003-market-connector/requirements.md) R-33); its `application` names the schema the venue speaks, and a name the build lacks is refused at its place, naming the schemas it has. Its application schema carries orders, cancels and replaces and their answers, and nothing else, so where the deployment is checked against the scenario these are refused too, each naming the population and why:
- a population on `fixp-1.1` order entry whose kind uses RFQ (`RfqRequesterAgent`, `RfqDealerAgent`): RFQ has no form in its application schema;
- `sessions.status_requests: order_entry`, the default, given or not, when any population is on `fixp-1.1` order entry: the requests for trading status would go on its order-entry session, which cannot carry them; the message says to give `market_data` or `none` (the setting is the deployment's, for every population);
- a population whose instruments include the symbol of its order-entry protocol's check of order entry ([F-003](../003-market-connector/requirements.md) R-18: `SIM-ORDER-ENTRY-CHECK` on FIX, `SIM-OE-CHECK` on FIXP), reserved for any market, launched or running (`population takers trades SIM-OE-CHECK, the symbol the connector's check of order entry on its order entry, fixp-1.1, is sent with; it is reserved, and no instrument may take it`); decided after Codex's branch review of T-0138: an instrument of that name would be priced at the check's tick and the check would trade;
- a population on `fixp-1.1` order entry whose instruments include a symbol with a character other than printable US-ASCII, which its schema's fields cannot carry, for a launched market and a running one alike;
- a population on `fixp-1.1` order entry whose instruments include a symbol longer than its schema's symbol field (16 characters for `oe-sbe-v1`), or a tick with more decimals than its prices hold (9), naming the instrument; for a launched market every instrument of the scenario is checked so, since a market with binary order entry on refuses at its start any symbol it could not carry (F-010 R-06);
- `port_fixp` missing beside such a population, or given with none (R-02).
Shared mode is refused for it by the rule above, as its market data cannot be `fixp-1.1`. A deployment with no population on `fixp-1.1` is checked as before.

A market the simulator launches is told the protocol of every market-data session, and, for a population on `fixp-1.1`, that its order-entry session is FIXP (F-010 R-06); a market already running must be configured by whoever runs it to accept each session in the protocol the deployment gives it. The run's summary and its report say which protocols each agent's sessions spoke ([F-008](../008-running-a-scenario/requirements.md); [api-contracts.md](../../system/api-contracts.md) 6.4 and 6.8).

## Acceptance Criteria

| ID | Criterion | Verified by |
|----|-----------|-------------|
| AC-01 | A minimal deployment loads with its defaults: split sessions, `MARKET`, one request per instrument, `SIM_AGENT{n}` from 1. | Unit (`DeploymentLoaderTest`) |
| AC-02 | Every setting loads; both session modes and both request modes load; a deployment loads from a file. | Unit (`DeploymentLoaderTest`) |
| AC-03 | An unsupported version, a missing or out-of-range setting, an unknown key, ports that do not fit the session mode, a bad pattern, and a bad name are each refused at their place. | Unit (`DeploymentLoaderTest`) |
| AC-04 | ADR-009's example deployment is refused for its topology, `controller`, and `processes`, each with a message saying why. | Unit (`DeploymentLoaderTest`) |
| AC-05 | Agents are named by the default pattern in the scenario's order; by a pattern of population and index; and by explicit names, with the rest numbered as before. | Unit (`DeploymentLoaderTest`) |
| AC-06 | A deployment that names a missing population, an index out of range, or one agent twice, or leaves two agents with one name, is refused with every such problem. | Unit (`DeploymentLoaderTest`) |
| AC-07 | `validate` with both files reports both valid and the sessions the agents would get; reports problems in both files at once; refuses a deployment that does not fit; and connects to nothing. | Unit (`SimulatorCliTest`) |
| AC-08 | `run` with a deployment dials the market the deployment names, in its session mode and request mode; does not dial when the deployment does not fit; and refuses market options beside a deployment file. | Unit (`SimulatorCliTest`) |
| AC-09 | `run` without a deployment file behaves as before. | Unit (`SimulatorCliTest`), Integration (`ScenarioRunSmokeTest`) |
| AC-10 | One scenario file runs to its duration against the embedded market under two deployment files — one of defaults, one that gives the agents different sessions by pattern and by name and combines market-data requests — and under both it trades in both instruments, each agent under the name its deployment gives it, and leaves no session logged on. | Integration (`DeploymentSmokeTest`) |
| AC-11 | A bundle's deployment is loaded, checked against the bundle's scenario, and its problems reported with the bundle's others. | Unit (`BundleLoaderTest`, `SimulatorCliTest`) |
| AC-12 | `market.launch` loads with every key and with its defaults; `connect_to` and `launch` together, and neither, are refused; `jar` and `release` together, shared sessions, equal ports, a bad duration, a bad release, and a bad heap are each refused at their place; in a bundle the jar is relative to the bundle and settings other than its `market.yaml` are refused. | Unit (`DeploymentLoaderTest`, `BundleLoaderTest`) |
| AC-13 | `sessions.status_requests` loads as each of `order_entry` (also its default, and the command line's), `market_data` and `none`, and `sessions.status_request_type` as each of `subscribe` (also its default) and `snapshot`; any other value of either is refused at its place; each value reaches the address the connector is built from. | Unit (`DeploymentLoaderTest`, `ArtioMarketLinkAddressTest`) |
| AC-14 | T-0122, R-10. An agent's party id is its `party_id` under `sessions.names` where given, else its position in the scenario's order from 1 when the market is launched, else none. `party_id` beside `launch`, a bad or longer than 16 characters one, and two agents with one are refused at their place; the firm ids `MarketConfiguration` writes for a launched market are the party ids `partyIds` gives (`MarketConfigurationTest`); a scenario whose requesters have a panel is refused, naming each dealer agent without a party id, by `validate` and `run`, and with the command line's market options. | Unit (`DeploymentPartiesTest`, `SimulatorCliTest`, `MarketConfigurationTest`) |
| AC-15 | T-0136, R-11. A deployment without `protocols` gives every agent `fix-4.4` for both roles; defaults for each role and populations' exceptions load, an exception for one role keeping the default for the other, and a population's `requests` overriding `market.market_data_requests` for its agents alone. A protocol the build lacks for its role and an order-entry `fix-5.0sp2` are each refused at their place, naming the protocols the build has for the role; a setting the protocol does not take in that role, a bad `requests`, and an unknown key are each refused at their place. | Unit (`DeploymentProtocolsTest`) |
| AC-16 | T-0136, R-11. Against a scenario: a population under `protocols.populations` the scenario lacks, one listed twice, and `fix-5.0sp2` in shared mode are refused with every such problem; each agent is given its population's protocols in the scenario's order. `validate` refuses a deployment whose protocol the build lacks, and, when all is well, prints each population's protocols in the form [api-contracts.md](../../system/api-contracts.md) 6.4 gives, for a scenario and deployment and for a bundle. | Unit (`DeploymentProtocolsTest`, `SimulatorCliTest`) |
| AC-17 | T-0136, R-11. One scenario runs to its duration against the embedded market under a deployment that puts the market maker's market data on `fix-4.4` and the value traders' on `fix-5.0sp2`: both instruments trade, the value traders having traded on the market data their FIXT.1.1 sessions received, and the summary gives each agent's protocols. | Integration (`DeploymentSmokeTest`) |
| AC-18 | T-0136, R-11. `report-agents.csv`, rewritten with each report, has one row per agent in the scenario's order with its id, population, index, kind, two protocols, and the market-data events given to its mailbox over the run; `report.txt`'s `Protocols:` line counts the agents of each pair, most first; a run that writes a report through `up` has both. | Unit (`ReportWriterTest`), Integration (`UpCommandTest`) |
| AC-19 | T-0138, R-11, R-02. Built. `fixp-1.1` loads for order entry with `application: oe-sbe-v1` and with and without `keepalive_interval`; it is refused for market data, without `application`, with an `application` the build lacks (naming `oe-sbe-v1`), and with a `keepalive_interval` that is not whole milliseconds or is outside `100ms` to `1h`, each at its place. `connect_to.port_fixp` and `launch.ports.fixp` load beside a population on `fixp-1.1` and are refused without one; `port_fixp` is required beside one; equal ports are refused. Against a scenario, each refused with the population and the reason: an RFQ population on `fixp-1.1`; `status_requests` `order_entry`, given and by default, beside any population on it (`market_data` and `none` load); a symbol of 17 characters among such a population's instruments, and among any of a launched market's; a tick of 10 decimals; shared mode. `validate` prints the population's protocols with `oe=fixp-1.1`. | Unit (`DeploymentProtocolsTest`, `SimulatorCliTest`) |
| AC-20 | T-0138, R-11. Built. One scenario runs to its duration against the embedded market with binary order entry on, under a deployment that puts the value traders' order entry on `fixp-1.1` (`status_requests: market_data`, `port_fixp` the market's binary port): both instruments trade, the value traders' fills having come over FIXP, and the summary gives `oe=fixp-1.1` for them. | Integration (`DeploymentSmokeTest`) |

## Configuration

The deployment file. Keys marked * are required.

| Block | Key | Meaning |
|-------|-----|---------|
| top level | `schema_version` * | `1`. |
| `deployment` | `topology` | `A`, the default and the only value accepted. |
| `deployment.sessions` | `mode` | `split` (default) or `shared`. |
| | `heartbeat_interval` | The FIX heartbeat interval proposed at logon, a duration in whole seconds from `1s` to `3600s`; default `30s`. |
| | `status_requests` | The session that carries the requests for trading status: `order_entry` (default), `market_data`, or `none`. Added by T-0088. |
| | `status_request_type` | What those requests ask for: `subscribe` (default, 263=1) or `snapshot` (263=0). Added by T-0088. |
| | `name_pattern` | Default `SIM_AGENT{n}`. Placeholders `{n}`, `{population}`, `{index}`. |
| | `first_number` | The first agent's `{n}`; default 1. |
| | `names` | List of `{ population, index, name }`. |
| `deployment.market` * | `connect_to` | The market's address, below. Either this or `launch`. |
| | `launch` | How the simulator starts the market, below. Either this or `connect_to`. |
| | `market_data_requests` | `per-instrument` (default) or `combined`. |
| | `unreachable_limit` | How long a run goes on with no agent holding its sessions with the market before it fails ([F-008 R-14](../008-running-a-scenario/requirements.md)); a positive duration, default `60s`. Added by T-0071. |
| `deployment.market.connect_to` | `host` * | The market's host. |
| | `port_a` * | FIX order entry; in shared mode, the one port. |
| | `port_b` | FIX market data. Required in split mode, refused in shared mode. |
| | `port_fixp` | Binary order entry, FIXP 1.1. Required when a population's order entry is `fixp-1.1`, refused otherwise. Built, T-0138. |
| | `comp_id` | The market's CompID; default `MARKET`. |
| `deployment.market.launch` | `jar` | Path to the market's executable jar. Either this or `release`. |
| | `release` | A release of the market, such as `0.1.27`, whose jar is taken from the local Maven repository. Either this or `jar`. |
| | `settings` | The market's own settings, passed through; default `market.yaml`. In a bundle, only the bundle's `market.yaml`. |
| | `ready_timeout` | How long the market has to become ready; default `60s`. |
| | `stop_timeout` | How long the market has to exit when stopped, before it is killed; default `30s`. |
| | `heap` | The market's maximum heap, like `512m` or `2g`; default `1g`. |
| | `comp_id` | The CompID the market answers to; default `MARKET`. |
| | `ports` | `order_entry` and `market_data`, and `fixp` (Built, T-0138) when a population's order entry is `fixp-1.1`; chosen by the market when it starts unless given. |
| `deployment.protocols` | `order_entry` | Every population's order-entry protocol, `{ protocol, <settings> }`; default `{ protocol: fix-4.4 }`. Added by T-0136 (R-11). `fixp-1.1` with `application` and `keepalive_interval` (Built, T-0138). |
| | `market_data` | Every population's market-data protocol, `{ protocol, requests }`; default `{ protocol: fix-4.4 }`. |
| | `populations` | List of `{ population, order_entry, market_data }`, each giving one role or both. |

An example, for a market on the local machine whose sessions are `DESK1.OE`, `DESK1.MD`, and so on, with the market maker on a session of its own name:

```yaml
schema_version: 1
deployment:
  topology: A
  sessions:
    mode: split
    name_pattern: "DESK{n}"
    names:
      - { population: market_maker, index: 0, name: MM-PRIMARY }
  market:
    connect_to: { host: 127.0.0.1, port_a: 9876, port_b: 9877 }
    market_data_requests: combined
```

## Edge Cases

- **A pattern with no placeholder that distinguishes agents** — fine for a scenario with one agent, refused under R-06 for any other.
- **A name given to an agent that the pattern would also give to another** — refused under R-06; the message names both agents.
- **One deployment, many scenarios** — a deployment that names agents explicitly fits only scenarios that have those populations. One that uses only a pattern fits any scenario.
- **A market that knows fewer sessions than the scenario has agents** — not detected here. The sibling market lets an unknown CompID log on (F-008 open questions).
- **`shared` mode against a market with separate ports** — the deployment is valid; the run fails or misbehaves at the market. The fixture market has separate ports, so shared mode is not run against it; see design.md.

## Out of Scope (this slice)

- **`controller` and `processes`** — placing a run across processes and hosts. Topology B and C.
- **TLS** to the market.
- **Reconnect, logon timeout, and pacing step in the file** — connector settings (F-003) still have their defaults; the step is a `run` option.
- **Cross-checking against the market's own configuration** — ADR-009 has the validator compare ports with the market's config where it can parse it.
- **A default-local deployment that embeds the market** — ADR-009's `--scenario` with no deployment. `run` without a deployment file still needs the market's address.
- **Line and column on problems** — as F-007.

### ADR-009's example deployment

| Block | Supported? | Why not |
|-------|------------|---------|
| `schema_version` | Yes. | |
| `topology: B` | No; only `A`. | One process. Topology B needs the controller and agent processes to be separate. |
| `sessions.mode: split` | Yes. | |
| `market.connect_to` (`host`, `port_a`, `port_b`) | Yes. | |
| `market.launch` (commented out in the example) | Yes, with different keys, from T-0057. | ADR-009's sketch names the jar and a config; F-010 R-05 settled the keys. |
| `controller` | No. | No controller process or control plane yet. |
| `processes` | No. | No placement of agents across processes yet. |

The example is kept verbatim as a test resource and a test asserts it is refused for exactly those three reasons. `sessions.name_pattern`, `sessions.first_number`, `sessions.names`, `connect_to.comp_id`, and `market.market_data_requests` are this slice's additions; ADR-009 does not say how an agent is mapped to a session.

## Dependencies

| Feature | Relationship |
|---------|--------------|
| [F-007 — Scenario configuration](../007-scenario-configuration/requirements.md) | The scenario a deployment is fitted to, and the loading and reporting this feature reuses. |
| [F-008 — Running a scenario](../008-running-a-scenario/requirements.md) | The `validate` and `run` commands, which now take a deployment file. |
| [F-003 — MarketConnector](../003-market-connector/requirements.md) | Split and shared sessions, and the subscription request mode. |

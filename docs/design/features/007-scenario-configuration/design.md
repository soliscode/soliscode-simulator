# Feature 007 — Scenario configuration: Design

## Summary

`ScenarioLoader`, in `simulator-config`, reads a `scenario.yaml` into an immutable `Scenario`: it parses with Jackson's YAML support, validates against a JSON Schema with networknt's validator, then resolves defaults and converts prices to ticks while checking what the schema cannot. Three small builders turn a `Scenario` into a run: `ScenarioAgents` in `simulator-agents-core`, `ScenarioFundamentals` in `simulator-controller`, and `LocalScenario` in `simulator-app`, which combines them for one process.

## Scope

**In scope (this slice):**
- The `scenario`, `instruments`, and `populations` blocks, for the agent kinds that exist (six since T-0087)
- The JSON Schemas, the loader, and its error reporting
- Starting prices, and seeded and unseeded random streams
- Building the engine and agents from a loaded scenario in one process
- The three agent smokes driven from scenario files

**Out of scope:** see requirements.md. In short: deployment configuration, running a scenario from an entry point, events, latency, overrides, overlays.

## Derivation Notes

| Question | Decision | Why |
|----------|----------|-----|
| What validates shape? | A JSON Schema, Draft 2020-12, with each kind's parameter schema in a file of its own, pulled in by `$ref` under an `if` on `kind`. | ADR-009. The schema is also the documentation of the format, and a kind's parameters can later come from an agent SPI without changing the master schema's structure. |
| What does the schema not do? | Anything that needs two parts of the file: instrument references, duplicate ids, whole-tick prices, one setting against another. | JSON Schema cannot express them. A second pass in Java does. |
| How are all problems found at once? | The second pass runs even when the schema has failed, reading the tree leniently: a node of the wrong type counts as absent. | A misspelt key should not hide an unknown instrument further down. The schema has already reported the wrong type, so the second pass need not. |
| Unknown keys: ignore or refuse? | Refuse (`additionalProperties: false` throughout). | A misspelt setting silently falling back to its default is the worst failure a configuration format has. It also makes R-10 automatic: blocks not implemented are unknown keys. |
| Are prices in the file ticks or prices? | Prices, divided by `tick_size`, which defaults to 1. | ADR-009's examples give `tick_size: 0.01` and `r_bar: 100.0`. With the default, a file for a market whose tick is 1 reads as ticks, which is what the fixture market is. |
| One starting price, or separate settings? | One `starting_price` per instrument that defaults both the fundamental's start and mean and a maker's reference, each overridable. | The request behind this feature was to set an instrument's starting price in one place. The smokes need the override: the market opens at 100 and the value sits at 130. |
| What does the loader return? | Records with every default applied, prices in ticks, and per-instrument values already resolved for each instrument a population trades. | The builders then have no decisions to make and cannot disagree about a default. |
| Where are agents built? | `simulator-agents-core`, which now depends on `simulator-config`. | It is where the kinds are. In a distributed run agent processes build agents and the controller does not. |
| Where is the engine built? | `simulator-controller`. | It owns the engine, and agents must not reach it (F-006 R-06). |
| Where do the two meet? | `LocalScenario` in `simulator-app`, the only module that may depend on both. | Keeps `simulator-agents-core` free of the controller. |
| How does an agent get its id? | From its connector. | The connector's id is what the market and the kernel's mailboxes know the agent by. The scenario names populations, not sessions; mapping them is deployment's job, and here the caller's. |
| How are random streams derived? | `SeedSource` hashes the seed with a stream name and an index (SplitMix64 finaliser) into a `java.util.Random` seed. | Every agent and the engine get independent streams, and adding a population does not shift another's. Unseeded, it returns `new Random()`. |

## Implementation Approach

### Modules

```
simulator-config        Scenario, KindParameters, AgentKind, SeedSource,
                        ScenarioLoader, ScenarioException, schemas/*.json
simulator-agents-core   ScenarioAgents            (depends on config)
simulator-controller    ScenarioFundamentals      (depends on config)
simulator-app           LocalScenario             (depends on all three)
```

### Schemas

`schemas/scenario.schema.json` is the master. `schemas/agents/market-maker.schema.json`, `momentum.schema.json`, `noise.schema.json`, and `value.schema.json` each describe one kind's `parameters`. The master's population definition has, for each kind, an `if` on `kind` whose `then` applies that kind's schema to `parameters`; the `ValueAgent` branch also requires `private_signal`. The schemas are loaded once from the classpath.

### Loading

`ScenarioLoader.parse(source, yaml)`:

1. Jackson's `YAMLFactory`, with strict duplicate detection, reads the text into a tree. A syntax error becomes one problem with its line and column.
2. The schema validates the tree. Each finding becomes a `Problem` at its instance path, rewritten from `$.a.b[0]` to `a.b[0]`. Two findings are reworded, because the validator's text for them is obscure: a wrong `schema_version`, and an unknown `kind`.
3. `Resolver` walks the tree: instruments first, into a map by id, then populations. It adds problems as it finds them and builds the records as it goes.
4. If there are any problems, a `ScenarioException` carries them all. Otherwise the `Scenario` is returned.

Instruments are resolved before populations so that a population's instrument selection, reference prices, and observation noise can be resolved against the instrument's tick size and starting price. An instrument with a fault is still recorded, so that a population naming it is not also reported as naming an unknown instrument.

### The model

`Scenario` holds the header, a list of `InstrumentSpec` (with an optional `FundamentalSpec`), and a list of `PopulationSpec`. A population's settings are a `KindParameters`, a sealed interface with one record per kind, so a builder's `switch` over it is checked for completeness by the compiler. Maps in the records are keyed by instrument: a market maker's reference price, a noise trader's limit price, a value trader's observation noise in ticks.

### Building

`ScenarioAgents.build(scenario, connectors)` goes through the populations in file order. For each agent it asks the `ConnectorSource` for a connector, derives the agent's random stream from the population name and index, and constructs the kind with one `Parameters` per instrument (F-005 R-02a). A value trader's process parameters come from each instrument's `FundamentalSpec`.

`ScenarioFundamentals.engine(scenario, clock, mailbox)` adds a process for each instrument with a fundamental block. `subscribe(engine, population, agentId)` subscribes one agent to each of its population's instruments and returns the number of subscriptions; for a kind with no observations it does nothing and returns zero.

RFQ lists (T-0119, R-13): `KindParameters` reads `list_order_size` (or `list_order_notional`) per instrument as it reads `order_size`, through the same table and relative forms, defaulting to the instrument's `order_size`; and `list_share`, `list_lines_min`, `list_lines_max` and `list_quote_wait` once for the agent, as `request_rate_hz` is, into `RfqRequesterAgent.Lists` (`Lists.NONE` without `list_share`). The dealer's `list_pass_probability` and `list_response_time` go into its `Settings`. The kinds' JSON Schemas list the keys, so a key on the wrong kind is refused by the schema, and `ScenarioLoader`'s cross-field checks give the rest of R-13's refusals with their places. `ScenarioWriter` writes the list keys, `list_order_size` per instrument among them, only when `list_share` is above 0, so that a scenario without lists is written out as before and loads back; a dealer's `list_pass_probability` and `list_response_time` only where they differ from `pass_probability` and `response_time`, which they default to.

RFQ dealer selection (Built, T-0122, R-14): `KindParameters.RfqRequester` gains `panelSize`, `panelConcentration` and `recordWeight` (0, 0 and 1 without a panel), and `Requesting` gains `dealersMin` and `dealersMax` (3 and 5 by default). The per-instrument bounds are read by `Forms.number`, a literal, `per_instrument` or a table column with `times`, then rounded half up and refused below 1 (the loader's `count`); the checks of one population (bounds in order, `panel_size` against each maximum, a list's size) run as it is read, and the scenario-wide ones (`panel_size` against the dealer agents, every dealer trading every instrument the requesters ask about) once every population is read (`checkPanels`). `ScenarioAgents` turns them into the agent's `Panel` and bounds (F-005 design, "Dealer selection").

RFQ two-way (Built, T-0124, R-15): `KindParameters.RfqRequester` gains `twoWayShare`, `twoWayReferenceSize`, `twoWayReferenceBidOfferBps`, `twoWaySizePower` and `twoWayBidOfferPower` (0, 0, 0, 1 and 1 without two-way), and `Requesting` gains `bidOfferBps` (0 without), read by `Forms.number` as a literal, `per_instrument` or a table column with `times`, and kept in bp (not converted to ticks: the chance needs only its ratio to the reference). `KindParameters.RfqDealer` gains `twoWayPremium`, `NaN` when not given, which `ScenarioAgents` turns into `Settings`' `quotesTwoWay` false. The schemas list the keys; the loader's checks refuse them without `two_way_share`. `checkPanels`, the scenario-wide pass, also refuses a requester asking two-way where there are `RfqDealerAgent` populations and none gives `two_way_premium`.

RFQ counters (Built, T-0121, R-16): `KindParameters.RfqRequester` gains `Counters counters` (`share`, `referenceSize`, `referenceBidOfferBps`, `sizePower`, `bidOfferPower`, `fraction`; `Counters.NONE` without), and `Requesting` gains `counterMarginTicks` (0 without), read as `max_cost` is, by `Forms` in ticks or bp of the price, a literal, `per_instrument` or a table column with `times`. `bid_offer_bps` is read where `two_way_share` or `counter_share` is above 0. `KindParameters.RfqDealer` gains `counterRequoteProbability`, and `Dealing` gains `counterMinEdgeTicks`, `NaN` when not given, which `ScenarioAgents` passes on as it is: the dealer declines every counter then. The schemas list the keys; the loader's checks refuse them as R-16 says, and the scenario-wide pass that checks panels and two-way checks that some dealer population answers counters where a requester sends them.

What a dealer learns (Built, T-0123, R-17): `KindParameters.RfqDealer` gains `coverWeight` and `priceWeight`, read by `ScenarioLoader` beside `learning_rate` with the refusals R-17 lists, passed to `RfqDealerAgent.Settings` by `ScenarioAgents`, and written by `ScenarioWriter` where they differ from 1 and 0; `rfq-dealer.schema.json` gains both, 0 to 1.

RFQ timers (Built, T-0129, R-18): `KindParameters.RfqRequester` gains `Windows windows` (`responseWindowNanos`, `referenceSize`, `referenceBidOfferBps`, `sizePower`, `bidOfferPower`, `listResponseWindowNanos`; `Windows.NONE` without), read by `ScenarioLoader` in a `windows` pass beside the two-way and counter passes, with R-18's refusals. The formula is written once, as an instance method of `KindParameters.Windows` (`windowNanos(size, bidOfferBps)`, from its own window, references and powers), which the loader uses to refuse a `request_timeout` that is not longer than a window, naming the instrument, and `ScenarioAgents` uses to give the agent each instrument's window, so the agent and the loader cannot differ; the agent checks the timeout again, as it does `quote_wait`'s. `KindParameters.RfqDealer` gains `quoteLifeNanos` and `listQuoteLifeNanos` (0 without), read beside `response_time`. `ScenarioAgents` gives the requester each instrument's window (`RfqRequesterAgent.Parameters.responseWindowNanos`, from `windowNanos`) and the list's (`Lists.windowNanos`), and the dealer its lives (`RfqDealerAgent.Settings`). The schemas list the keys.

`LocalScenario.assemble` calls both and keeps the result. `agents(population)` and `agent(population, index, type)` give a test the agents it wants to watch; `startObservations` subscribes the value traders.

### The smokes

`TopologyAFixture.assemble(resource)` loads a scenario from the test classpath and assembles it on the fixture's clock, fill ledger, and connectors, handing out `SIM_AGENT1`, `SIM_AGENT2`, `SIM_AGENT3` to the agents in file order. `AgentBehavioursSmokeTest`, `FundamentalValueSmokeTest`, and `TwoInstrumentSmokeTest` each name a file under `scenarios/` and no longer construct an agent or an engine. Their assertions are unchanged, except that the two-instrument smoke also checks each market's opening mid against the starting price the file configures.

The smokes used to seed each agent separately (31, 37, and so on). They now carry one scenario seed, so their random streams differ from before. The assertions do not depend on particular draws.

## Data Flow

```mermaid
sequenceDiagram
    participant T as Test or runner
    participant L as ScenarioLoader
    participant S as JSON Schema
    participant A as LocalScenario
    participant F as ScenarioFundamentals
    participant G as ScenarioAgents
    participant K as Kernel

    T->>L: parse(scenario.yaml)
    L->>L: YAML to tree
    L->>S: validate(tree)
    S-->>L: findings
    L->>L: resolve defaults, ticks, references
    L-->>T: Scenario, or ScenarioException with every problem
    T->>A: assemble(scenario, clock, mailbox, connectors)
    A->>F: engine(scenario)
    A->>G: build(scenario, connectors)
    A-->>T: engine and agents
    T->>K: register agents
    T->>A: startObservations()
    A->>F: subscribe each value trader
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| File cannot be read | `ScenarioException` with one problem | One exception type for everything that stops a scenario loading. |
| Invalid YAML, or a repeated key | `ScenarioException` with the line and column | Nothing further can be checked. |
| Schema findings or resolver findings | `ScenarioException` with all of them | R-03. |
| A connector source returns `null` | `NullPointerException` naming the population | A bug in the caller, not in the scenario. |
| Asking a `Scenario` or `LocalScenario` for an instrument or population it does not have | `IllegalArgumentException` | A bug in the caller. |

## Open Questions

- **Problems have a path but no line.** Jackson's tree model does not keep source positions. ADR-009 wants file, line, and column for editor integration; that needs a parse that records positions by path.
- **Per-kind schemas belong with the kinds.** ADR-009 has each kind supply its schema through an `AgentFactory` SPI. Here `simulator-config` knows the six kinds, and so does the `switch` in `ScenarioAgents`. A fifth kind means touching three places.
- **A schema finding can appear more than once.** An `if`/`then` branch and a `oneOf` can each report the same fault in different words. The loader does not deduplicate.
- **Scenario names against market sessions.** The fixture hands connectors out in order. A real mapping from population and index to a FIX session is deployment configuration.
- **`count` above a handful is untested against a market.** The fixture market has three agents. Unit tests build larger populations; no smoke runs one.
- **Order sizes are in shares for every instrument a population trades.** A population trading a cheap and a dear instrument sends the same size in both. Sizing by notional, or per-instrument overrides in the file, is not designed.

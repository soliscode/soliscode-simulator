# Feature 007 — Scenario configuration: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Purpose

Until this feature every run was built in code: a test constructed the fundamental engine and each agent by hand, with their settings as Java constants. ADR-009 describes a `scenario.yaml` that says what runs — instruments, their fundamental value processes, and populations of agents — validated against a JSON Schema before anything starts. This feature delivers the first slice of it: enough to describe the runs the smokes build, to set each instrument's starting price in one place, and to refuse a bad file with every problem listed.

## Rules

### R-01 — A scenario is one YAML file with a schema version

A scenario is a YAML mapping with four required keys: `schema_version`, `scenario`, `instruments`, and `populations`. `schema_version` must be `1`. A file with any other version is refused, with a message that says which version this build reads.

### R-02 — The file is validated before anything is built

Loading parses the YAML with Jackson, validates the result against a JSON Schema (Draft 2020-12) shipped in `simulator-config` under `schemas/`, and then checks what a schema cannot express. A file that fails is refused with a `ScenarioException`. No engine, agent, or connector is touched before validation has passed.

### R-03 — Every problem is reported at once, with its place

A refused scenario reports every problem found, not the first. Each problem names its place in the file as a path of keys and list indices, such as `populations.makers.parameters.quote_size` or `instruments[2].id`. Problems reported include:

- an unsupported `schema_version`;
- an unknown agent `kind`;
- an instrument a population names that the scenario does not declare;
- an instrument declared twice;
- a parameter that is missing, misspelt, of the wrong type, or out of range;
- a price that is not a whole number of ticks;
- settings that contradict each other, such as a `long_window` no greater than the `short_window`.

Text that is not valid YAML is reported with the line and column of the fault. A mapping key that appears twice is treated as invalid YAML.

### R-04 — Prices are written as prices and held as ticks

An instrument may give a `tick_size`; without one a tick is `1`. Every price in the file — an instrument's `starting_price`, its fundamental `r_bar`, `initial_value` and `sigma_s`, a market maker's `reference_prices`, a noise trader's `limit_price`, a value trader's observation noise `sigma_n` — is written in price units and divided by the instrument's tick size on loading. A price an order can be sent at must come to a positive whole number of ticks. Settings whose names end in `_ticks` are already in ticks.

The division is done in decimal, on the number as written, so that a price that is a whole number of ticks gives exactly that number. Settings may also be given relative to price, as R-11 says.

### R-05 — Each instrument has a starting price

An instrument's `starting_price` is:

- the price a market maker quotes around before the market gives it a price to go on, and
- where the instrument's fundamental value starts, and the mean it reverts to, if the fundamental block does not say.

Either can be set explicitly instead. A fundamental block's `initial_value` sets where the value starts and its `r_bar` the mean. A market-maker population's `reference_prices` sets, per instrument, the price that population quotes around.

An instrument with no `starting_price` takes it from its fundamental `r_bar`. An instrument with neither is refused.

### R-06 — An instrument may have a fundamental value process

An instrument's `fundamental` block gives its process (F-006): `kappa`, the reversion rate per second of simulated time, is required, and so is the volatility, given as one of `sigma_s` (in price units), `sigma_s_bps`, or `daily_volatility_pct` (R-11). `r_bar` and `initial_value` are optional as R-05 says. `reflection` is `NON_NEGATIVE` (the default), for a price that cannot go below zero, or `NONE`. Two optional blocks add to the process (T-0073, F-006 R-09 and R-10): `jumps`, with `rate_per_hour` and a size as `size`, `size_bps`, or `variance_share`, and a `distribution` of `NORMAL` or `LAPLACE`; and `stochastic_volatility`, with `half_life` and `volatility_of_volatility`. An instrument without the block has no process and cannot be traded by a `ValueAgent`.

### R-07 — A population is a number of agents of one kind

Each entry under `populations` has a name (its key) and declares:

| Key | Meaning |
|-----|---------|
| `kind` | `MarketMakerAgent`, `MomentumAgent`, `NoiseAgent`, `ValueAgent`, `RfqRequesterAgent` or `RfqDealerAgent` (T-0087; api-contracts 4.4). |
| `count` | How many agents, at least one. |
| `instruments` | What they trade: `ALL`, `EXPLICIT([A, B])`, `WHERE(column=value)` (T-0088: the rows of the instrument table whose column holds the value, or one of several, `WHERE(tier=G\|S)`), or a YAML list of instrument ids. |
| `instruments_per_agent` | Optional. How many of those each agent trades; see below. |
| `parameters` | The kind's settings; see Configuration. |
| `private_signal` | `ValueAgent` only, and required for it: `sigma_n`, the observation noise, and `observation_rate_hz`. |
| `market_data` | Optional. `depth`, the book depth each agent subscribes to, 0 to 10; default 5. A depth of 0 means best bid and offer and is treated as 1. |
| `phases` | Optional (T-0088). How the agents act on the market's trading phases ([F-005](../005-agent-behaviours/requirements.md) R-14): `aware`, `call_order_probability`, `call_order_type`, `extended_hours_activity`, as [api-contracts.md](../../system/api-contracts.md) section 4.4 gives them. Without it the agents are unaware of phases. A key the kind does not act on is refused: all but `aware` for a `MarketMakerAgent`, the two call-order keys for a `NoiseAgent`. |

Every agent of a multi-instrument kind trades all the population's instruments, each on that instrument's own prices (F-005 R-02a), unless the population gives `instruments_per_agent`. Then agent `i` of `count` trades that many consecutive instruments of the population's list, starting at position `floor(i × n / count)` of the `n` and wrapping round to the start, so that the agents' windows are spread evenly and each instrument is traded by as nearly the same number of agents as the numbers allow (40 agents of 10 each over 100 instruments put four on every one). The windows must together cover every instrument, and a window may not be longer than the list. A `NoiseAgent` trades one instrument; a noise population that names several deals them out to its agents in turn, and takes no `instruments_per_agent`. The way of dividing instruments was chosen by the user on 2026-10-14 ([F-010](../010-scenario-bundles/design.md)).

A `ValueAgent` believes each instrument follows the process the scenario declares for it. It cannot be given a different belief in this slice.

### R-08 — A seed makes a run repeatable; no seed leaves it random

`scenario.seed` is optional. With a seed, each instrument's fundamental path and each agent's random choices come from generators derived from it, so they are the same on every run, and different agents and instruments get different streams. Without a seed, or with `seed: null`, every generator is seeded by the JVM and runs differ. This follows ADR-009: reproducibility is something a scenario opts into.

A seed fixes the random numbers, not the outcome of a run against a live market, where the timing of messages is not controlled.

### R-09 — A loaded scenario builds the run

From a loaded scenario and nothing else:

- `ScenarioFundamentals.engine` builds the fundamental engine with a process for each instrument that declares one;
- `ScenarioAgents.build` constructs every agent of every population, each on a connector the caller supplies; an agent's id is its connector's;
- `ScenarioFundamentals.subscribe` starts a value trader's observations of every instrument it trades, at the noise its population gives for each and the population's rate;
- `LocalScenario.assemble` does all of this for a run in one process.

Assembling starts nothing. The caller registers the agents with its kernel and starts the observations.

### R-10 — Parts of ADR-009 this slice does not implement are refused, not ignored

A file that uses a block this slice does not implement is refused, so that a scenario never runs with part of it silently dropped. `events`, `event_generators`, and `controls` are accepted only when empty. `latency`, `market_event_subscription`, `overrides`, `observability`, and `extends` are refused as unknown keys. An instrument selector other than `ALL`, `EXPLICIT` or `WHERE`, such as `MATCH(...)`, is refused by name.

`scenario.duration` and `scenario.time_mode` are validated and recorded on the loaded scenario. Loading does nothing with them; the `run` command of [F-008](../008-running-a-scenario/requirements.md) stops at the duration and runs `ACCELERATED` at `scenario.time_rate` (T-0081). `ACCELERATED` with an ongoing duration is refused, as ADR-009 requires, and so is `ACCELERATED` without a `time_rate` and a `time_rate` without `ACCELERATED`.

### R-11 — Instruments may come from a table, and settings may be relative to price

Added by [F-010](../010-scenario-bundles/requirements.md) (R-03, R-04), and specified in full in [api-contracts.md](../../system/api-contracts.md) sections 4.8 and 4.9.

- `instruments` may be `{ table: <file> }` in place of a list: every row of a CSV file beside the scenario is an instrument, its `symbol` the id and its `price` the starting price, with one `tick_size`, `lot_size`, `asset_class`, and `fundamental` block for them all. Every other column is a figure settings may read.
- A setting that may differ between instruments has an absolute key and, where it makes sense, a relative one: `half_spread_ticks` or `half_spread_bps`, `quote_size` or `quote_notional`. Either key takes a number for every instrument, `{ per_instrument: { ... } }`, or `{ column: <name>, times: <factor> }` reading the table. Two keys of one setting are refused.
- Expansion happens on loading. A computed number of ticks is rounded to the nearest tick and a computed size to the nearest lot, and neither goes below its minimum. The loaded `Scenario` holds the result, per instrument, so that a scenario written with relative forms and the same scenario written out in full are equal.
- An instrument's `lot_size` (default 1) is the step a size given as a notional amount is rounded to.

### R-12 — A loaded scenario can be written out in full

`ScenarioWriter` writes a loaded scenario as `scenario.yaml` text with every instrument listed and every setting in ticks and shares: one number where every instrument has the same value, `per_instrument` where they differ, and no relative or table form. Loading what it writes gives an equal `Scenario`. `validate --expand` prints it ([F-008](../008-running-a-scenario/requirements.md)).

### R-13 — RFQ lists are a requester population's parameters (Built, T-0119)

Added by T-0119 (2026-11-10). A requester population gives its mix of single requests and lists, and its lists' shape, in its `parameters` ([F-005](../005-agent-behaviours/requirements.md) R-19; [api-contracts.md](../../system/api-contracts.md) section 4.4 has them field by field):
- for the agent, as `request_rate_hz` and the waits are: `list_share` (0 to 1, default 0, no lists), `list_lines_min` and `list_lines_max` (whole numbers from 2 to 100, the minimum at most the maximum; defaults 5 and 15), and `list_quote_wait` (a duration, default `quote_wait`, shorter than `request_timeout`);
- for each instrument, as `order_size` is: `list_order_size`, or `list_order_notional` relative to price, each line's size, which may be a number, `per_instrument`, or a column of the instrument table with `times` (R-11); at most `max_position` in every instrument; default `order_size`.

A dealer population gives how it answers a list's lines: `list_pass_probability` (0 to 1, default `pass_probability`) and `list_response_time` (a duration, default `response_time`), for the agent. The list keys are refused for every other kind, as any key a kind does not implement is (R-10), and `list_lines_*`, `list_quote_wait` and `list_order_size` (or `list_order_notional`) are refused where `list_share` is 0 or absent, since nothing would read them. `ScenarioWriter` writes them, `list_order_size` in shares, only when `list_share` is above 0, so that the scenario loads back equal (R-12) and one without lists is written as before.

### R-14 — RFQ dealer selection is a requester population's parameters (Built, T-0122)

Added by T-0122 (2026-11-10). A requester population chooses the dealers it asks (F-005 R-20) when it gives `panel_size`, and its parameters say how ([api-contracts.md](../../system/api-contracts.md) section 4.4 has them field by field):
- for the agent, as `list_lines_min` is: `panel_size`, the dealers in each client's panel (a whole number, at least 1, at most the number of dealer agents in the scenario, and at least every instrument's `dealers_per_request_max`); `panel_concentration`, how much more a client asks its first panel dealers (a number from 0 to 10, default 0, an even panel); `record_weight`, how much a dealer's record with the client counts (a number from 0 to 10, default 1);
- for each instrument, as `order_size` is, a number, `per_instrument`, or a column of the instrument table with `times` (R-11), rounded half up to a whole number, which must then be at least 1 (0.6 is 1): `dealers_per_request_min` and `dealers_per_request_max`, how many it asks a request (the minimum at most the maximum; defaults 3 and 5, F-005 R-20's figures).

`panel_concentration`, `record_weight` and the `dealers_per_request_*` keys are refused without `panel_size`, since nothing would read them, and on every other kind, as any key a kind does not implement is (R-10). A scenario with `panel_size` and no `RfqDealerAgent` population, or fewer dealer agents than `panel_size`, is refused; so is one where a dealer agent does not trade every instrument the population asks about, since a panel is drawn from every dealer and a client would name one that cannot answer. With lists, the longest list, `list_lines_max` lines each naming the most `dealers_per_request_max`, must fit a session's buffer: `list_lines_max` × (86 + 34 × that) bytes at most 14,336 (F-003 R-26, R-27; 86 a line holds the group's 6-byte count, and the 2 KB left of 16 KB the header and trailer), else `list_lines_max` is refused. Whether every dealer agent has a party id is the deployment's (F-009 R-10), checked where the two meet. `ScenarioWriter` writes the keys, the per-instrument ones as whole numbers, only with `panel_size`, so that the scenario loads back equal (R-12) and one without a panel is written as before.

### R-15 — RFQ two-way requests are the RFQ populations' parameters (Built, T-0124)

Added by T-0124 (2026-11-11). A requester population asks two-way (F-005 R-21) when it gives `two_way_share`, and a dealer population quotes two-way when it gives `two_way_premium` ([api-contracts.md](../../system/api-contracts.md) section 4.4 has them field by field):
- the requester, for the agent, as `list_share` is: `two_way_share` (0 to 1, default 0, none), `two_way_reference_size` (a whole number, at least 1) and `two_way_reference_bid_offer_bps` (a number above 0), both required where `two_way_share` is above 0, and `two_way_size_power` and `two_way_bid_offer_power` (numbers from 0 to 4, default 1); for each instrument, as `order_size` is, a number, `per_instrument`, or a column of the instrument table with `times` (R-11): `bid_offer_bps`, the instrument's typical bid-offer in bp of the price, above 0, required where `two_way_share` is above 0;
- the dealer, for the agent: `two_way_premium` (a number, 0 or more; absent, the dealer declines two-way invitations).

The requester's keys other than `two_way_share` are refused where `two_way_share` is 0 or absent, since nothing would read them, and every two-way key on any other kind, as any key a kind does not implement is (R-10). A scenario with a requester population giving `two_way_share` and `RfqDealerAgent` populations of which none gives `two_way_premium` is refused, since every simulated dealer would decline every two-way request; a scenario with no dealer population is not, as its dealers are the market's. The check runs in the scenario-wide pass that checks panels (R-14). `ScenarioWriter` writes them, `bid_offer_bps` per instrument, only when `two_way_share` is above 0, and `two_way_premium` only when given, so that the scenario loads back equal (R-12) and one without them is written as before.

### R-16 — RFQ counters are the RFQ populations' parameters (Built, T-0121)

Added by T-0121 (2026-11-12). A requester population counters (F-005 R-22) when it gives `counter_share`, and a dealer population answers counters when it gives `counter_min_edge_ticks` or `counter_min_edge_bps` ([api-contracts.md](../../system/api-contracts.md) section 4.4 has them field by field):
- the requester:
  - for the agent, as `two_way_share` is: `counter_share` (0 to 1, default 0, none); `counter_reference_size` (a whole number, at least 1) and `counter_reference_bid_offer_bps` (a number above 0), both required where `counter_share` is above 0; `counter_size_power` and `counter_bid_offer_power` (numbers from 0 to 4, default 1); and `counter_fraction` (a number from 0 up to, but not including, 1; default 0.5);
  - for each instrument, as `max_cost_ticks` is (in ticks, in bp of the price as `counter_margin_bps`, per instrument, or from a column of the table with `times`, R-11): `counter_margin_ticks`, above 0, required where `counter_share` is above 0. `bid_offer_bps` (R-15) is required where `counter_share` is above 0, as where `two_way_share` is.
- the dealer: for each instrument, in the same forms, `counter_min_edge_ticks` or `counter_min_edge_bps` (0 or more; absent, the dealer declines every counter); and, for the agent, `counter_requote_probability` (0 to 1, default 0.5).

Refusals, as R-15's:
- The requester's keys other than `counter_share` are refused where `counter_share` is 0 or absent, since nothing would read them. `bid_offer_bps` is refused only where neither `two_way_share` nor `counter_share` is above 0.
- `counter_requote_probability` is refused on a dealer without a least edge.
- Every counter key is refused on any other kind, as any key a kind does not implement is (R-10).
- A scenario with a requester population giving `counter_share` and `RfqDealerAgent` populations of which none gives a least edge is refused, since every simulated dealer would decline every counter. A scenario with no dealer population is not, as its dealers are the market's. The check runs in the scenario-wide pass with R-14's and R-15's.

`ScenarioWriter` writes the requester's keys, `counter_margin_ticks` and `bid_offer_bps` per instrument, only when `counter_share` is above 0, and the dealer's only when it has a least edge, so that the scenario loads back equal (R-12) and one without them is written as before.

### R-17 — What a dealer learns is the dealer population's parameters (Built, T-0123)

Added by T-0123 (2026-11-12). A dealer population learns from a cover and from a price (F-005 R-23) by two keys for the agent, as `learning_rate` is ([api-contracts.md](../../system/api-contracts.md) section 4.4 has them field by field): `cover_weight` (0 to 1, default 1: a cover is a loss like any other) and `price_weight` (0 to 1, default 0: a price is not used). They are one each for the population, not per security: they say how a dealer weighs what it is told, which no column of a table measures, as `learning_rate` is one for the population; the table's figures reach the learning through the half spread it scales (R-11).

Refusals: each out of its range, naming its place; either on a population whose `learning_rate` is 0 or absent, since nothing would read it; and either on any other kind, as any key a kind does not implement is (R-10). `ScenarioWriter` writes each only where it differs from its default, so that a scenario loads back equal (R-12) and one without them is written as before.

### R-18 — RFQ timers are the RFQ populations' parameters (Built, T-0129)

Added by T-0129 (2026-11-16). A requester population sets its requests' windows, and a dealer population its quotes' life (F-005 R-24), by keys for the agent ([api-contracts.md](../../system/api-contracts.md) section 4.4 has them field by field):
- the requester: `response_window` (a duration above 0; absent, none); `response_window_reference_size` (a whole number, at least 1) and `response_window_reference_bid_offer_bps` (a number above 0); `response_window_size_power` and `response_window_bid_offer_power` (numbers from 0 to 4, default 0); and `list_response_window` (a duration above 0; absent, none). A power above 0 needs its reference, and the bid-offer power `bid_offer_bps` (R-15's, per instrument, from the table as before);
- the dealer: `quote_life` and `list_quote_life` (durations above 0; absent, none; `list_quote_life` is `quote_life` where not given).

Refusals, each naming its place: `response_window`'s other keys without it; a reference whose power is 0 or absent, since nothing would read it; a window or life under a millisecond, which the connector would send already past (F-003 R-31 writes them to the millisecond); `quote_wait` beside `response_window`, and `list_quote_wait` beside `list_response_window`, since nothing reads them then; `list_response_window` where `list_share` is 0 or absent; with a window, `request_timeout` is checked against the windows alone, not `quote_wait`'s default, which is not read; a `request_timeout` not longer than `list_response_window`, or than the longest window the formula gives any instrument (naming it); each out of its range; and every timer key on any other kind, as any key a kind does not implement is (R-10). `bid_offer_bps` is now read also with `response_window_bid_offer_power` above 0. `ScenarioWriter` writes them only where given (the powers only where above 0), so that the scenario loads back equal (R-12) and one without them is written as before.
## Acceptance Criteria

| ID | Criterion | Verified by |
|----|-----------|-------------|
| AC-01 | The minimal scenario of ADR-009 loads, with its starting price taken from `r_bar` and converted by its tick size. | Unit (`ScenarioLoaderTest`) |
| AC-02 | A scenario with every kind and two instruments with different tick sizes loads with defaults applied and prices in ticks. | Unit (`ScenarioLoaderTest`) |
| AC-03 | The starting price is where the fundamental value starts and what a market maker quotes around; each is overridable. | Unit (`ScenarioLoaderTest`, `ScenarioFundamentalsTest`, `ScenarioAgentsTest`) |
| AC-04 | Each refusal of R-03 is reported at its place: unsupported version, unknown kind, unknown instrument, duplicate instrument, missing parameter, out-of-range parameter, misspelt parameter. | Unit (`ScenarioLoaderTest`) |
| AC-05 | A file with many faults reports all of them in one refusal. | Unit (`ScenarioLoaderTest`) |
| AC-06 | Unimplemented blocks, contradictory settings, invalid YAML, and repeated keys are refused. | Unit (`ScenarioLoaderTest`) |
| AC-07 | Every population's agents are built with the right kind, count, instruments, and settings; noise agents are dealt one instrument each. | Unit (`ScenarioAgentsTest`) |
| AC-08 | With a seed the agents' arrival times and the fundamental paths repeat and differ from another seed's; without one they differ from run to run. | Unit (`ScenarioAgentsTest`, `ScenarioFundamentalsTest`) |
| AC-09 | The engine carries a process for each instrument that declares one, and a value trader is subscribed to every instrument its population trades. | Unit (`ScenarioFundamentalsTest`) |
| AC-10 | One call assembles the engine and the agents, and starts observations for the agents that have them. | Unit (`LocalScenarioTest`) |
| AC-11 | The agent-behaviours, price-discovery, and two-instrument smokes run from scenario files, with no agent or engine constructed in the test, and pass; in the two-instrument smoke each market opens at its own configured starting price. | Integration (`AgentBehavioursSmokeTest`, `FundamentalValueSmokeTest`, `TwoInstrumentSmokeTest`) |
| AC-12 | Instruments are read from a table, and each bad row is refused naming its line. Each form of R-11 expands per instrument with its rounding and minimums; two forms of one setting, a form a setting does not take, and a missing or extra `per_instrument` entry are refused. | Unit (`ScenarioFormsTest`) |
| AC-13 | With `instruments_per_agent`, each agent trades its own evenly spaced window and is observed on only that; windows that leave an instrument untraded or do not fit are refused. | Unit (`ScenarioFormsTest`, `ScenarioAgentsTest`, `LocalScenarioTest`) |
| AC-14 | A scenario written with table and relative forms equals the same scenario written out by hand, its agents send the same orders and its value traders get the same observations from the same seed, and every scenario the writer writes loads back equal. | Unit (`ScenarioFormsTest`, `ScenarioAgentsTest`, `LocalScenarioTest`) |
| AC-15 | `WHERE(column=value)` takes the table's rows whose column holds the value, or one of several, in table order, and is refused for a column the table lacks, when it selects nothing, and in a scenario without a table. A `phases` block gives its defaults when empty and its values when set; a value out of range, a key without `aware: true`, and a key the kind does not act on are refused; and the writer writes only the keys a kind acts on, so that phases and `WHERE` written out load back equal, every bundle among them. A population's `phases` reach its agents. (T-0088) | Unit (`ScenarioFormsTest`, `ScenarioAgentsTest`) |
| AC-16 | A fundamental block's `session_length`, with any form of the volatility, is kept on the loaded scenario and is the day the report scales measured volatility to (6h30m when none is given); blocks that give or imply different days are refused, and a scenario written out in full keeps its day (T-0088). | Unit (`ScenarioFormsTest`, `BundleRunTest`) |
| AC-17 | Met (T-0119, R-13). An RFQ scenario without lists, written out and loaded back, has no list key and is equal. A requester population with `list_share`, `list_lines_min`, `list_lines_max`, `list_quote_wait` and `list_order_size` from a table column with `times` builds agents with those lists and line sizes; written out and loaded back, it is equal. Without them the agents send no list. Each is refused, naming its place: out of its range, a minimum above the maximum, a `list_order_size` above `max_position`, `list_quote_wait` not shorter than `request_timeout`, the `list_lines_*`, `list_quote_wait` or `list_order_size` keys with no `list_share`, and a list key on a kind that has none. A dealer population's `list_pass_probability` and `list_response_time` reach its agents, and default to `pass_probability` and `response_time`; written out, they appear only where they differ from those, and load back equal. | Unit (`RfqScenarioTest`) |
| AC-18 | T-0122, R-14. A requester population with `panel_size`, `panel_concentration`, `record_weight`, and `dealers_per_request_min` and `_max` from a table column with `times`, builds agents with those panels and bounds; written out and loaded back, it is equal. Without `panel_size` the agents name no dealer, and a scenario without it is written as before. Each is refused, naming its place: `panel_size` below 1, above the dealer agents or below a `dealers_per_request_max`; a dealer agent that does not trade an instrument the population asks about; a `list_lines_max` whose longest list with its dealers would not fit 14,336 bytes; a `panel_concentration` or `record_weight` below 0 or above 10; a bound below 1 or a minimum above the maximum; any of the keys without `panel_size`; `panel_size` with no dealer population; and the keys on another kind. | Unit (`RfqPanelScenarioTest`) |
| AC-19 | T-0124, R-15. A requester population with `two_way_share`, its references and powers, and `bid_offer_bps` from a table column with `times` builds agents with those settings, the chance per instrument as F-005 R-21 gives it; a dealer population with `two_way_premium` builds dealers that quote two-way. `bid_offer_bps`, a reference or a power without `two_way_share` is refused, as is `two_way_share` above 0 without a reference or `bid_offer_bps` (`two_way_share: 0` asks none and needs neither), and each out of its range, naming its place: `two_way_share` outside 0 to 1, a `two_way_reference_size` below 1 or not whole, a `two_way_reference_bid_offer_bps` not above 0, a power outside 0 to 4, a `bid_offer_bps` not above 0 for some instrument (named), a negative `two_way_premium`; and each key on another kind, and a scenario asking two-way whose dealer populations all decline it; one with no dealer population is taken. Written out and loaded back, each is equal, and one without them is written as before. | Unit (`RfqTwoWayScenarioTest`) |
| AC-20 | T-0121, R-16. A requester population with `counter_share`, its references, powers and `counter_fraction`, `counter_margin_bps` from a table column with `times` and `bid_offer_bps`, builds agents that counter as F-005 R-22 gives; a dealer population with `counter_min_edge_bps` from a column and `counter_requote_probability` builds dealers that answer. Written out and loaded back, each is equal; a scenario without them is written as before. Each is refused, naming its place: a counter key other than `counter_share` without it; `counter_share` without its references, its margin or `bid_offer_bps`; a `counter_fraction` of 1; `counter_requote_probability` without a least edge; a counter key on another kind; and a scenario whose requesters counter where no dealer population answers. | Unit (`RfqCountersScenarioTest`) |
| AC-21 | T-0123, R-17. A dealer population with `learning_rate`, `cover_weight` and `price_weight` builds dealers with those settings; without them, `cover_weight` 1 and `price_weight` 0. Written out and loaded back, each is equal, and a scenario without them is written as before. Each is refused, naming its place: outside 0 to 1, on a population whose `learning_rate` is 0 or absent, and on another kind. | Unit (`RfqLearningScenarioTest`) |
| AC-22 | T-0129, R-18. A requester population with `response_window`, its references and powers and `bid_offer_bps` from a table column with `times`, and `list_response_window`, builds agents with those windows, each instrument's as F-005 R-24 gives (`response_window` × (size / reference)^power × (bid-offer / reference)^power, to the millisecond, at least one; with powers 0 the same for every instrument); a dealer population with `quote_life` and `list_quote_life` builds dealers with those lives, `list_quote_life` defaulting to `quote_life`. Written out and loaded back, each is equal; a scenario without them is written as before. Each is refused, naming its place: a reference or power without `response_window`; a power above 0 without its reference, a reference whose power is 0 or absent, or the bid-offer power without `bid_offer_bps`; a window or life under a millisecond; `quote_wait` beside `response_window` and `list_quote_wait` beside `list_response_window`; `list_response_window` without lists; a `request_timeout` not longer than a window; a window, life or power out of its range; and each timer key on another kind. With a window, a `request_timeout` shorter than `quote_wait`'s default is taken, and builds a requester that chooses at the window. | Unit (`RfqTimersScenarioTest`, `ScenarioAgentsTest`) |

## Configuration

The scenario file. Keys marked * are required.

| Block | Key | Meaning |
|-------|-----|---------|
| top level | `schema_version` * | `1`. |
| `scenario` | `id` * | Run identifier prefix. |
| | `description` | Free text. |
| | `seed` | Integer, or `null` for an unseeded run (the default). |
| | `duration` | Simulated time, such as `30s`, `1m`, `6h30m`, `7d`; or `ongoing` or absent for a run that goes until stopped. Recorded only. |
| | `time_mode` | `WALL_CLOCK` (default) or `ACCELERATED` ([F-008](../008-running-a-scenario/requirements.md) R-05). |
| | `time_rate` | Simulated seconds a wall-clock second; required with `ACCELERATED`, refused without it (T-0081). |
| `instruments[]` | `id` * | Symbol, unique in the scenario. |
| | `asset_class` | Recorded only. |
| | `tick_size` | Price of one tick; default 1. |
| | `lot_size` | The step a notional size is rounded to; default 1. |
| | `starting_price` | See R-05. Required unless `fundamental.r_bar` is given. |
| `instruments` as a table | `table` *, `tick_size`, `lot_size`, `asset_class`, `fundamental` | R-11. |
| `instruments[].fundamental` | `kappa` * | Reversion per second. |
| | `sigma_s`, `sigma_s_bps`, or `daily_volatility_pct` * | Volatility: in price units, in basis points of price, or as a percentage over a session. |
| | `session_length` | Any form of the volatility; the trading day: a `daily_volatility_pct` is spread over it, and the report scales the volatility it measures to it. Default `6h30m`. Every block that gives or implies one must agree. |
| | `r_bar` | Long-term mean; default the starting price. |
| | `initial_value` | Value at the start; default the starting price. |
| | `reflection` | `NON_NEGATIVE` (default) or `NONE`. |
| | `jumps` | `rate_per_hour` *; one of `size`, `size_bps`, `variance_share` *; `distribution` (`NORMAL`, default, or `LAPLACE`). T-0073. |
| | `stochastic_volatility` | `half_life` * and `volatility_of_volatility` *. T-0073. |
| any population | `instruments_per_agent` | R-07. |
| `MarketMakerAgent` parameters | `half_spread_ticks` or `_bps` *, `quote_size` or `quote_notional` *, `inventory_limit` or `_notional` * | Distance from fair value to each quote, size shown, and the position beyond which a side is withdrawn. |
| | `skew_lot_size` or `skew_lot_notional`, `skew_ticks_per_lot` or `skew_bps_per_lot`, `max_skew_ticks` or `max_skew_bps` | Inventory skew; defaults are the quote size, 1, and the half spread. |
| | `requote_interval` | Default `100ms`. |
| | `reference_prices` | Map of instrument to the price to quote around; default each instrument's starting price. |
| `MomentumAgent` parameters | `short_window` *, `long_window` *, `order_size` or `order_notional` *, `max_position` or `max_position_notional` *, `wakeup_rate_hz` * | As F-005. |
| `NoiseAgent` parameters | `wakeup_rate_hz` *, `order_size` or `order_notional` * | Arrival rate and order size. |
| | `order_type` | `MARKET` (default) or `LIMIT`. |
| | `limit_price` | With `LIMIT`; default the instrument's starting price. |
| | `stop_after_wakeups` | Default 0, never. |
| `ValueAgent` parameters | `threshold_ticks` or `threshold_bps` *, `order_size` or `order_notional` *, `max_position` or `max_position_notional` *, `wakeup_rate_hz` * | As F-006. |
| `private_signal` | `sigma_n` or `sigma_n_bps` *, `observation_rate_hz` * | Observation noise, in price units or basis points, and rate. |
| `market_data` | `depth` | Default 5. |
| `phases` | `aware`, `call_order_probability`, `call_order_type`, `extended_hours_activity` | T-0088: how the agents act on the market's trading phases; defaults `true`, 0, `LIMIT`, 1. A key the kind does not act on is refused. |

## Edge Cases

- **An empty file, or a file that is a list** — refused with one message saying what a scenario is.
- **`ALL` in a scenario with one instrument** — that instrument.
- **A population naming an instrument twice** — refused.
- **`reference_prices` for an instrument the population does not trade** — refused, as a likely misspelling.
- **`limit_price` without `order_type: LIMIT`** — refused.
- **A fundamental process with `NON_NEGATIVE` reflection and a negative mean or start** — refused.
- **More agents than the caller has connectors** — the caller's connector source decides. The Topology A fixture has three and fails with a message naming the scenario.

## Out of Scope (this slice)

Each of these is part of ADR-009 and left for a later slice:

- **`deployment.yaml`** — its first slice is [F-009](../009-deployment-configuration/requirements.md): market address, session mode, and session names. Launching a market and placing processes are still to come.
- **Running a scenario** — delivered in [F-008](../008-running-a-scenario/requirements.md): the `validate` and `run` commands, which act on `duration`.
- **`events`, `event_generators`, `controls`** — need the event timeline of ADR-007 and the control plane.
- **Per-population `latency` and `market_event_subscription`** — ADR-008.
- **`market_data.trades` and `market_data.incremental`** — the agent kinds subscribe with trades and full refreshes; only depth is configurable.
- **`overrides`** — per-agent variation within a population. Two populations do the same job for now, as the price-discovery scenario's `sharper` and `duller` show.
- **The `MATCH` selector and instrument attributes beyond id** — ADR-005.
- **Base and overlay files (`extends`)** — ADR-009 defers it itself.
- **`observability`** — ADR-010.
- **Line and column on validation problems** — problems carry a path. Only YAML syntax errors carry a line and column.
- **Per-kind schemas supplied by an `AgentFactory` SPI** — the kinds' parameter schemas are files in `simulator-config`, referenced from the master schema by `$ref`.
- **A value trader with wrong beliefs** — a `ValueAgent`'s view of the process is always the scenario's.
- **Parameters in basis points** — built by F-010 as R-11 describes: the kinds still take ticks, and a scenario's basis points are converted on loading. ADR-009's own key names (`spread_bps`) differ from the ones built (`half_spread_bps`).

### ADR-009's example scenarios

| Example | Loaded by a test? | Why not |
|---------|-------------------|---------|
| The minimal smoke-test scenario | Yes, verbatim (`adr-009-smoke-test.yaml`). | |
| The RMSC03-equivalent scenario | No. | Uses `latency`, `market_event_subscription`, `market_data.trades`, `observability`, and parameters in basis points; its market maker and value trader blocks omit settings the kinds require. |
| The `overrides` fragment | No. | `overrides` is not implemented, and it is a fragment, not a scenario. |
| The ongoing `continuous-demo` fragment | No. | A fragment with no instruments or populations. `duration: ongoing` itself is accepted. |
| The `controls` fragment | No. | `controls` is accepted only when empty. |
| `deployment.yaml` | No. | Deployment configuration is out of scope. |

## Dependencies

| Feature | Relationship |
|---------|--------------|
| [F-005 — Agent behaviours](../005-agent-behaviours/requirements.md) | The kinds a population can name, and the per-instrument settings they are built with. |
| [F-006 — Fundamental value process](../006-fundamental-value/requirements.md) | The engine and processes an instrument's `fundamental` block configures, and the observations `private_signal` subscribes. |
| [F-004 — Topology A smoke](../004-topology-a-smoke/requirements.md) | The fixture the scenario-driven smokes run on. |

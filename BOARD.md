# Simulator BOARD

Next task ID: T-0035

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0034

id: T-0034
feature: F-007 Scenario configuration (first slice)
component: simulator-config + simulator-controller + simulator-integration-test + docs
tags: scenario, configuration, yaml, json-schema, feature-spec
blocked-by: []
created: 2026-10-08
updated: 2026-10-08

**Scenario configuration, first slice — instruments, their starting prices, and the agent population from a file**

Nothing in the simulator can be configured from a file. `simulator-config` is empty, and every agent and the fundamental engine are constructed in code inside tests. ADR-009 designs a `scenario.yaml` validated against a JSON Schema: a block of instruments, each with its fundamental process, and a list of agent populations, each with a kind, a count, an instrument selection, and kind-specific parameters. This task builds the first slice of that: enough to describe the runs the smokes build by hand today, and to set each instrument's starting price in one place.

In scope: the `scenario`, `instruments`, and `populations` blocks for the agent kinds that exist (`MarketMakerAgent`, `MomentumAgent`, `NoiseAgent`, `ValueAgent`), and building a fundamental engine and agents from a loaded scenario in one process. Not in scope: `deployment.yaml` and anything about where a scenario runs; `event_generators` (ADR-007); per-population latency (ADR-008); the `ALL` and `MATCH` instrument selectors beyond what is trivial; base-plus-overlay composition; an application entry point or CLI that runs a scenario.

Blocked by T-0033: a scenario with two instruments at different prices cannot be expressed until agents take prices per instrument.

Acceptance criteria:
- [ ] `docs/design/features/007-scenario-configuration/requirements.md` and `design.md` exist, covering this slice and naming what later slices add
- [ ] A `scenario.yaml` is parsed with Jackson's YAML support and validated against a JSON Schema (Draft 2020-12) shipped under `simulator-config/src/main/resources/schemas/`, per ADR-009
- [ ] Each instrument declares a starting price, and its fundamental process (mean, reversion, volatility, floor); the starting price is where the fundamental value starts and what a market maker quotes around before the market gives it a price, unless either is set explicitly
- [ ] Each population declares a kind, a count, the instruments it trades, and the kind's parameters; value agents declare their observation noise and rate
- [ ] A scenario may give a seed; with one, the fundamental paths and the agents' random choices are the same from run to run, and without one they are not
- [ ] An invalid scenario is rejected before anything is built, with every problem reported at once and each message naming the place in the file: unknown agent kind, unknown instrument, missing or out-of-range parameter, duplicate instrument, unsupported `schema_version`
- [ ] A loaded scenario builds the fundamental engine, subscribes the value agents, and constructs the agent population against supplied connectors, with no agent or engine constructed by hand
- [ ] Unit tests cover parsing, each validation failure above, the starting-price defaults and their overrides, and the seeded and unseeded cases
- [ ] The price-discovery and agent-behaviours smokes are driven from scenario files instead of hand-built agents and still pass, and a scenario with two instruments starts each at its own configured price
- [ ] The example scenarios in ADR-009 that this slice claims to support are loaded by a test; any that it does not support are listed in the F-007 docs with the reason
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

## In Progress

_(empty)_

## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

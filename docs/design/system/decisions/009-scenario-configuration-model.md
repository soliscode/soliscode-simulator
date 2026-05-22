ADR-009: Scenario and Configuration Model
Status: Proposed
Deciders: TBD
Date: 2026-05-22
Depends on: ADR-001 (wall-clock vs accelerated time), ADR-002 (controller / agent process tier separation), ADR-003 (`simulator.topology`, `simulator.sessions.mode`), ADR-005 (`InstrumentSelector`, population blocks), ADR-006 (per-instrument OU parameters, per-agent observation parameters), ADR-007 (`events:`, `event_generators:`), ADR-008 (`MarketDataSubscription`, `MarketEventSubscription`, `LatencyProfile`)

Context
Every prior ADR has accumulated commitments onto the scenario configuration surface. This ADR consolidates: how the user expresses a complete simulation run, how the configuration is split between deployment-time concerns and scenario-time concerns, how the "simple to complex spectrum" called out in the handoff is supported, how configurations are validated, and how the controller exposes kernel-level `ControlEvent`s for operator commands during a run.

The constituency this ADR serves is broader than the prior eight. Scenario authoring will be done by:

1. **Researchers** writing reproducible-experiment scenarios with specific populations and event scripts.
2. **Engineers** running smoke tests during inner-loop development (Topology A, single-instrument, ten agents, no events).
3. **Operators** running scale tests in production-like topologies (Topology C, multi-machine, thousands of agents, full event flow).
4. **Demo authors** building scripted narrative scenarios for stakeholder demonstrations.

A configuration format that serves only one of these constituencies fails. A minimal scenario must fit on a screen so a developer can author it inline; a complex production-scale scenario must remain manageable when it grows to thousands of lines and dozens of populations.

The constraints:

- **Deployment is not scenario.** `simulator.topology` (A/B/C), `simulator.sessions.mode` (split/shared), per-process agent placement, per-host JVM settings — these are *deployment* concerns. The same scenario YAML runs across all of them; a scenario does not pick topology, the deployment plan does. This separation was committed in ADR-003 and is load-bearing here.
- **The controller is the configuration consumer.** The simulation controller (ADR-002 Tier 2) loads scenario and deployment configuration at startup, validates it, distributes resolved configuration to agent processes, and is the sole party that interprets configuration semantics. Agent processes never read the source YAML; they receive an already-resolved subset of it over the control plane.
- **No reproducibility mandate.** The user has explicitly disclaimed seeded-RNG requirements (handoff prompt). Stochastic features (event generators, latency jitter) are unseeded by default. Scenarios that *do* want reproducibility opt in via explicit seed configuration. The configuration model supports both modes without making either the default.

Survey of Existing Simulators

ABIDES (JPM, 2019) — Configuration is *executable Python*. A scenario is a Python module (`rmsc03.py`) that constructs the agent population and the kernel in code. Invocation is `python -u abides.py -c rmsc03 -t ABM -d 20200603 -s 1234 -l rmsc03_two_hour`. Code-based scenarios have maximum flexibility — arbitrary Python is available for parameter sweeps, dynamic population sizing, custom oracles — at the cost of having no validation surface, no static analysis, no UI tooling, and no separation between "scenario authoring" and "platform extension". A scenario that needs a one-off agent kind just defines it inline; this is convenient but means scenarios accumulate platform-extension code that no validation catches. [ABIDES RMSC03 wiki](https://github.com/abides-sim/abides/wiki/RMSC03)

MAXE (Oxford-Man, 2020) — XML configuration in a `Simulation.xml` file. Parameters for the simulation engine, agent population, and logging are declared as XML elements. No native validation surface (no XSD shipped); structure is validated at parse time by the C++ code that consumes it. Verbose for large populations; reasonable for small experimental scenarios. [MAXE GitHub](https://github.com/maxe-team/maxe)

Simudyne (commercial) — YAML scenario configuration with a UI editor. Authors compose scenarios from named populations and named instrument lists; configurations support template inheritance for environment variants. Closed source; the format details are not public, but the published documentation describes a separation between "model" (the agent kinds and the market) and "scenario" (the parameters and event scripts). [Simudyne capital markets overview](https://simudyne.com/resources/agent-based-simulation-in-capital-markets/)

QuantReplay (open-source) — YAML configuration for venue, instrument, and replay-script definitions. Designed for trading-application testing rather than multi-agent scenarios; the configuration surface targets the *exchange-and-feed* side. Useful precedent for instrument-catalogue structure. [QuantReplay](https://github.com/Quod-Financial/quantreplay)

SHIFT — No scenario configuration in the platform sense. Each trader is its own program; coordination happens via the brokerage center's startup configuration (port assignments, session credentials). The "scenario" is whatever set of trader processes the operator launches. [SHIFT FSC](https://fsc.stevens.edu/high-frequency-trading-simulation-system/)

Mainstream configuration patterns (Spring Boot, Kubernetes/Helm, Kustomize) — YAML is the de-facto configuration language for modern systems. Two layered patterns dominate:
- **Helm-style templating** — text-substitution templating (Go templates) with a `values.yaml` per environment. Powerful, somewhat opaque, hard to validate before rendering.
- **Kustomize-style overlays** — a `base/` directory with shared resources, `overlays/dev/`, `overlays/prod/` directories that patch the base. No templating; pure YAML merges. Validation is straightforward because each layer is a complete YAML document. [Kustomize base/overlay patterns](https://oneuptime.com/blog/post/2026-02-09-kustomize-base-overlay-inheritance/view), [Helm vs Kustomize 2025](https://justinpolidori.com/posts/20250815_helm_kustomize/)

JSON Schema validation in Java — Mature tooling: Jackson YAML factory parses YAML into the same object model as JSON; networknt/json-schema-validator validates the parsed document against a schema. This is the conventional Java approach to typed configuration. The market project uses Jackson + Spring Boot config binding for the same purpose. [networknt JSON Schema Validator](https://github.com/networknt/json-schema-validator), [Trabe — YAML + JSON Schema validation](https://medium.com/trabe/application-config-with-yaml-and-json-schema-validation-94a870855314)

Survey takeaway: the published market simulators converge on YAML for scenarios (MAXE's XML notwithstanding — XML is the older paradigm); code-based scenarios (ABIDES) are powerful but have no validation, no UI, and no separation between authoring and platform extension. The mainstream Java/Kubernetes ecosystem has standardised on YAML + JSON Schema for typed configuration with validation; the overlay/base separation (Kustomize-style) is a maturity feature that pays off in large configuration estates.

Options Considered

Option A: Code-based scenarios (ABIDES-style)
Scenarios are Java classes that the controller loads via `ServiceLoader`. Maximum expressiveness; no validation surface.
Pros: Arbitrary Java available for parameter sweeps, custom logic, dynamic population sizing. Compiled, so type errors surface at build time. Same extensibility surface as the agent SPI (ADR-004).
Cons: No external tooling — UIs, validators, web editors all require parsing source code. Non-engineers cannot author scenarios. Code-based scenarios mix scenario-authoring intent with platform-extension code; a research scenario that adds a one-off agent kind by defining it inline is a maintenance liability. Diff-friendliness is poor — a parameter change is a Java compilation event, not a YAML diff.

Option B: Single-file YAML scenarios (Recommended for v1)
A scenario is a single YAML file with a defined schema. The controller parses, validates against a JSON Schema, and runs. Simple, declarative, validatable, diff-friendly, UI-tractable. The "simple-to-complex spectrum" is the file's line count.
Pros: Every constituency can author. Validation is decoupled from parsing — a malformed scenario fails fast before the controller starts the run. Diffs are readable. The schema itself is documentation. Java tooling (Jackson + networknt) is standard.
Cons: A 5000-line scenario file is unwieldy. Common patterns (a baseline RMSC03-equivalent population reused across experiments) must be duplicated across files; there is no inheritance.

Option C: YAML with base + overlay (Kustomize-style)
Same YAML format as Option B, plus a documented merge mechanism: an overlay file declares its base, and merge rules combine them at load time before validation. Schema applies to the merged document.
Pros: Single source of truth for the common case. Experiment overlays are minimal — just the differences from the base. Validation still applies (the merged document is checked). Scales to large configuration estates without per-scenario file bloat.
Cons: Merge semantics need careful specification — what does it mean to "override a list in an overlay"? Authors must understand the merge rules to predict the final document. Tooling cost is non-trivial; a v1 implementation is overkill if scenarios stay small.

Option D: YAML + templating (Helm-style)
YAML files contain templating expressions; a renderer expands them with values from an environment file. Validation happens post-render.
Pros: Conditional logic available (loops, conditionals, computed values). Mature ecosystem (Jinja2 in Python, Mustache in Java, Go templates).
Cons: Pre-render YAML is not valid YAML; it cannot be validated until after rendering, which means errors surface late. Templated YAML is famously hard to read in the wild. The conditional logic available encourages scenario authors to put strategy *logic* in the YAML, which conflicts with the principle that strategy lives in agent code (ADR-005 SPI). Rejected.

Decision
Adopt Option B for v1, with a forward-compatible structure that admits Option C (base + overlay) as a deferred extension without changing the v1 schema.

Configuration language and tooling
- YAML 1.2 as the source format.
- Jackson with `YAMLFactory` for parsing — same library and version the market project uses.
- networknt/json-schema-validator for schema validation.
- JSON Schemas committed under `simulator-config/src/main/resources/schemas/` and shipped on the controller's classpath. Schemas use Draft 2020-12.
- Per-kind agent parameter schemas are referenced by `$ref` from the master scenario schema; the agent SPI (ADR-004) exposes a per-kind `parameterSchema()` accessor that returns the schema resource path, used by the controller to compose the full validation schema at startup.

The deployment-vs-scenario split
Two files; two responsibilities:

`scenario.yaml` — *what* runs. Authored by researchers, demo authors, smoke-test authors. Identical across topologies.

```yaml
schema_version: 1
scenario:
  id: rmsc03-equivalent           # human-readable run identifier prefix
  description: "ABIDES RMSC03 reference population, single instrument, 6.5h"
  duration: "6h30m"               # simulated time; "ongoing" / null for run-until-stopped
  time_mode: WALL_CLOCK           # or ACCELERATED with speedup; ACCELERATED + ongoing rejected
  seed: null                      # null = unseeded (default per ADR-001/007 policy)

instruments:
  - id: AAPL
    asset_class: EQUITY
    tick_size: 0.01
    fundamental:                  # ADR-006
      r_bar: 100.0
      kappa: 0.0001
      sigma_s: 0.0005
      reflection: NON_NEGATIVE
  - id: MSFT
    asset_class: EQUITY
    tick_size: 0.01
    fundamental:
      r_bar: 250.0
      kappa: 0.0001
      sigma_s: 0.0010

populations:                      # ADR-005
  market_makers:
    kind: MarketMakerAgent
    count: 1
    instruments: ALL              # ADR-005 selector
    parameters:
      spread_bps: 5
      inventory_limit: 10000
      quote_size: 100
    market_data:                  # ADR-008
      depth: 10
      trades: true
      incremental: true
    market_event_subscription:    # ADR-007 + ADR-008
      scopes: [INSTRUMENTS(traded), BROAD]
      informed: false
    latency:                      # ADR-008
      base_ns: 0
      jitter: { kind: FIXED }
      parity_group: public-md

  value_traders:
    kind: ValueAgent
    count: 100
    instruments: EXPLICIT([AAPL, MSFT])
    parameters:
      threshold_bps: 10
      order_size: 100
    private_signal:               # ADR-006
      sigma_n: 0.01
      observation_rate_hz: 1.0
    market_data:
      depth: 0                    # BBO only
      trades: true
    market_event_subscription:
      scopes: [INSTRUMENTS(traded), BROAD]
      informed: false
    latency:
      base_ns: 100us
      jitter: { kind: NORMAL, stddev: 10us }
      parity_group: public-md

  momentum_traders:
    kind: MomentumAgent
    count: 25
    instruments: EXPLICIT([AAPL, MSFT])
    parameters:
      short_window: 20
      long_window: 50
      order_size: 100
    market_data: { depth: 0, trades: true }
    latency: { base_ns: 100us, parity_group: public-md }

  noise_traders:
    kind: NoiseAgent
    count: 5000
    instruments: EXPLICIT([AAPL, MSFT])
    parameters:
      wakeup_rate_hz: 0.5
      order_size: 100
    market_data: { depth: 0, trades: true }
    latency: { base_ns: 500us, jitter: { kind: NORMAL, stddev: 50us }, parity_group: public-md }

events: []                        # ADR-007 — empty for the no-event control condition

event_generators: []              # ADR-007 — empty for unseeded background flow

observability:                    # ADR-010 (preview)
  metrics_sample_rate_hz: 1
  scenario_report_format: [JSON, CSV]
```

`deployment.yaml` — *where* it runs. Authored by engineers and operators. Independent of scenario.

```yaml
schema_version: 1
deployment:
  topology: B                     # ADR-003
  sessions:
    mode: split                   # ADR-003

  market:                         # ADR-003 external-vs-managed; exactly one of connect_to or launch
    connect_to:                   # external mode — market started by operator
      host: market.local
      port_a: 9876                # FIX order entry
      port_b: 9877                # FIX market data
    # alternatively, managed mode (mutually exclusive with connect_to):
    # launch:
    #   jar: "/opt/market/market-app-1.0.0-SNAPSHOT.jar"
    #   # or: maven_coords: "com.soliscode:market-app:1.0.0-SNAPSHOT"
    #   config_yaml: "/opt/market/configs/topology-a-local.yaml"
    #   jvm_opts: ["-Xmx8g", "-XX:+UseZGC"]
    #   port_a: 9876              # exposed for the simulator's connect step
    #   port_b: 9877
    #   ready_check:
    #     kind: TCP_PROBE
    #     target: "127.0.0.1:9876"
    #     timeout: "60s"
    #     interval: "1s"
    #   shutdown_grace: "30s"     # how long to wait for clean market shutdown after agents stop

  controller:
    host: controller.local
    aeron_channel: "aeron:ipc"

  processes:
    - host: agent-host-1
      jvm_opts: ["-Xmx16g", "-XX:+UseZGC"]
      agents:
        # references populations defined in scenario.yaml
        - { population: market_makers, range: ALL }
        - { population: value_traders, range: "0:50" }
    - host: agent-host-2
      jvm_opts: ["-Xmx16g", "-XX:+UseZGC"]
      agents:
        - { population: value_traders, range: "50:100" }
        - { population: momentum_traders, range: ALL }
    - host: agent-host-3
      jvm_opts: ["-Xmx32g", "-XX:+UseZGC"]
      agents:
        - { population: noise_traders, range: ALL }
```

A scenario file is meaningful without a deployment file (the controller's `--scenario` flag with a default-local deployment runs Topology A on `localhost` with an embedded market); a deployment file requires a scenario. The two are validated separately and composed at controller startup.

The `market:` block — external vs. managed
The `deployment.market:` block selects between the two market deployment modes committed by ADR-003. It contains **exactly one** of two sub-blocks; the validator rejects deployments where both or neither are present (or where Topology A is paired with `connect_to:` — Topology A is necessarily managed and embedded in the simulator JVM).

| Sub-block | Mode | Semantics |
|-----------|------|-----------|
| `connect_to:` | External | Operator (or external orchestrator: docker compose, Kubernetes, CI fixture) started the market; simulator just dials its FIX acceptor. Fields: `host`, `port_a`, `port_b`, optional `tls`. |
| `launch:` | Managed | Simulator's controller spawns the market from market-project JARs at scenario start and shuts it down at scenario end. The operator supplies a complete market-config YAML; the simulator hands it to the market launch command verbatim. |

`launch:` fields:
- `jar:` — absolute path to the market application JAR (mutually exclusive with `maven_coords:`)
- `maven_coords:` — Maven coordinates the controller can resolve (`com.soliscode:market-app:1.0.0-SNAPSHOT`) when running with a local repository or Nexus access (mutually exclusive with `jar:`)
- `config_yaml:` — path to the operator-authored market-config YAML. The simulator does **not** parse or modify this file; it is handed to the market launch command (`java -jar … --spring.config.location=<config_yaml>` or equivalent). The market's configuration schema, profiles, and validation are entirely the market's concern.
- `jvm_opts:` — list of JVM options to apply to the launched market process.
- `port_a:`, `port_b:` — the simulator must know which ports to connect to once the market is up. These are *informational* for the simulator (it does not pass them to the market — they must already be configured in `config_yaml` to match) but the validator cross-checks them against any explicit binding in `config_yaml` it can parse.
- `ready_check:` — how the controller verifies the market is up before launching agents. The starter form is `TCP_PROBE` with `target`, `timeout`, and `interval`; an `HTTP_PROBE` variant against the market's Actuator health endpoint is a near-term extension. Without a successful probe the controller fails the scenario before any agent is started.
- `shutdown_grace:` — how long the controller waits for the market to exit cleanly after all agents have STOPPED before sending `SIGKILL`. Default 30s.

The `simulator.topology` field (`A`/`B`/`C`) and the market's chosen topology (inside `config_yaml`) are independent in managed mode: the simulator's topology controls how the simulator deploys *itself* (process layout, FIX-session routing); the market's config controls how the market deploys itself. The two must be compatible — a simulator in Topology C cannot point at a single-process market unless that market exposes a reachable FIX endpoint — but the validator does not parse the market's config to verify the pairing. Operators are expected to author matching pairs; mismatches surface at controller startup as failed ready-check or as connection refused.

For Topology A the entire `market.launch:` form is unnecessary — the simulator embeds the market via Spring (ADR-003). A Topology A deployment may omit the `market:` block entirely, in which case the controller's local-default Topology A behaviour applies (embedded market, ports auto-assigned on loopback). For explicit Topology A managed deployments that want non-default ports or custom market configuration, the `market.launch:` form is still usable; `jar:` is then interpreted as "the market-app JAR to load via Spring" and the launch happens in-process rather than as a subprocess.

The simple-to-complex spectrum
The same schema spans from a minimal smoke-test scenario to a full production-scale one. The simple end:

```yaml
schema_version: 1
scenario:
  id: smoke-test
  duration: "1m"
  time_mode: WALL_CLOCK
instruments:
  - id: TEST
    asset_class: EQUITY
    tick_size: 0.01
    fundamental: { r_bar: 100, kappa: 0.0001, sigma_s: 0.0005 }
populations:
  noise:
    kind: NoiseAgent
    count: 10
    instruments: EXPLICIT([TEST])
    parameters: { wakeup_rate_hz: 1, order_size: 1 }
events: []
```

This is a working scenario. Every block above is optional except `scenario`, `instruments`, and `populations` (each population block must declare `kind`, `count`, `instruments`, and `parameters` minimally). Every other field has a documented schema default. A 10-line scenario runs.

The complex end is the RMSC03-equivalent example shown above (~80 lines), or a scenario that spans 50 instruments, 5000 agents in seven populations, with a scripted earnings calendar and a Hawkes-driven background news generator (~500 lines). The schema scales linearly with the number of distinct entities; population structure means scaling agent counts is independent of file size (a `count: 5000` block is one block, not 5000 entries).

Validation
- Schema validation at controller startup. The full merged scenario + deployment is validated against the master JSON Schema, with per-kind agent parameter schemas pulled in by `$ref`.
- Semantic validation after schema validation: instruments referenced in populations must exist in the `instruments:` catalogue; population names referenced in deployment must exist; per-population latency `parity_group` references must resolve; instrument selectors (`EXPLICIT([X])`) must reference existing instruments; events scripted in `events:` must have payloads matching their declared category schema; the simulation controller's deployment placement plan must satisfy per-process footprint limits (ADR-005).
- A `simulator-cli validate scenario.yaml deployment.yaml` command runs both validation passes without launching the run. It is the inner-loop test for scenario authoring. Validation errors carry source-location information (file, line, column) for editor/IDE integration.

Defaults and population-level overrides
Where a field is the same for every agent in a population, it lives at the population block level. Where individual agents need different values, an `overrides:` sub-block selects them:

```yaml
populations:
  value_traders:
    kind: ValueAgent
    count: 100
    instruments: EXPLICIT([AAPL])
    parameters: { threshold_bps: 10, order_size: 100 }
    private_signal: { sigma_n: 0.01, observation_rate_hz: 1.0 }
    latency: { base_ns: 100us }
    overrides:
      - selector: { range: "0:5" }   # first five agents
        private_signal: { sigma_n: 0.001 }   # less-noisy signal — almost informed
      - selector: { range: "5:6" }   # one specific agent
        latency: { base_ns: 0, parity_group: "hft-colocated" }
```

Overrides apply to a contiguous range of agents in the population, identified by index. A deeper override mechanism (overrides per-agent-id, overrides by tag) is a deferred extension; the v1 range-based mechanism covers the most common patterns.

Time configuration
`time_mode` takes one of two values:
- `WALL_CLOCK` (default): simulated time advances at the same rate as wall-clock time. Heartbeats and timers tick on `System.nanoTime`. Production-realistic.
- `ACCELERATED`: simulated time advances at a configurable speedup factor, driven by the market's configurable clock signal broadcast by the controller (ADR-001, ADR-003). Speedup factor expressed as `speedup: 10x` etc. In accelerated mode, Artio's `EpochNanoClock` is driven by the controller (ADR-003), so FIX heartbeats move at the simulation clock rate, not real time.

The market under test must be configured to honour the same clock signal; the controller validates this at startup by exchanging a clock-mode handshake message and refuses to run if the market does not echo the requested mode.

Duration: bounded and ongoing modes
`scenario.duration` takes one of two forms:
- A simulated-time duration expressed as an ISO-8601-style string (`"6h30m"`, `"30s"`, `"7d"`): a **bounded** scenario. The controller terminates by issuing `STOP` at that point. This is the form shown in the examples above and is the default expectation for research scenarios.
- The literal value `ongoing` (or equivalently `null`): an **ongoing** scenario. The scenario runs until the operator issues a `STOP` ControlEvent — via the controller's admin API, by signal (`SIGTERM`/`SIGINT` to the controller process), or by a scripted `controls:` entry at a known wall-clock time. Useful for long-running demos, soak tests, continuous-stress environments, and dev environments where the simulator stays up between iterations.

Example ongoing scenario:

```yaml
schema_version: 1
scenario:
  id: continuous-demo
  description: "Trading floor demo, runs until stopped"
  duration: ongoing
  time_mode: WALL_CLOCK
```

Validation rule: `duration: ongoing` together with `time_mode: ACCELERATED` is **rejected** at config-validation time. The combination is semantically incoherent — a speedup factor on a duration that never ends means "advance simulated time faster than wall clock, forever", which is well-defined mathematically but introduces edge cases the platform does not commit to support (clock-broadcast cadence interacting with periodic checkpoint reports per ADR-010, JVM long-uptime numerical drift on the accelerated clock, etc.). Operators who want compressed-time soak testing run a *bounded* accelerated scenario with a long simulated duration (e.g. `duration: "30d"`, `time_mode: ACCELERATED`, `speedup: 100x`) which terminates cleanly. The platform may revisit this in a future ADR if a concrete use case for ongoing+accelerated arises.

Event timestamps in ongoing scenarios
Scripted `events:` entries support two timestamp forms:
- **Absolute**: `at: "2026-06-01T09:30:00"` — a specific simulated wall-clock time. Works in bounded scenarios; meaningless in ongoing scenarios (the run may have started at any wall-clock time, and the simulated wall-clock has no fixed anchor). The validator warns when an absolute timestamp is used in an ongoing scenario.
- **Relative**: `at: "+1h"`, `at: "+30m"`, `at: "+15s"` — offset from scenario start. The natural form for ongoing scenarios; also valid in bounded scenarios. Multiple relative events at the same offset are processed in declaration order at that offset.

`event_generators:` are unchanged for ongoing mode — their arrival processes (Poisson, Hawkes) run indefinitely by construction. ADR-007 commits the implementation discipline that the `EventTimeline` must be implemented as a *lazy* / *live* data structure for ongoing-mode correctness.

Termination semantics
- Bounded scenarios terminate when simulated time reaches `duration`, via a `STOP` ControlEvent issued by the controller.
- Ongoing scenarios terminate only via an operator-issued `STOP`. The mechanisms are: the controller's admin API (`POST /controller/stop` or equivalent CLI), a UNIX signal (`SIGTERM`/`SIGINT`) handler installed by the controller that issues `STOP` cleanly before exit, or a scripted `controls:` entry (`- at: "+8h"\n  category: STOP`) — though the third form is functionally a bounded scenario in disguise and should be expressed as `duration: "8h"` instead.

In all cases, `STOP` triggers each agent's `onStop` lifecycle handler (ADR-004), graceful FIX logout via the connector (ADR-003), the controller's per-run report generation (ADR-010 — or in ongoing mode, the final checkpoint report), and process shutdown.

ControlEvent taxonomy
The controller delivers kernel-level control messages to agent processes through the Aeron control plane (ADR-008). These are distinct from `MarketEvent`s (ADR-007) — control events are operational, not semantic. The starter ControlEvent categories are:

| Category | Semantics | Effect on agent |
|----------|-----------|----------------|
| `CLOCK_ADVANCE` | In accelerated mode, the controller broadcasts the new current simulated time. Agent process schedulers advance to this time. | Internal — agent's `onWakeup` may fire as scheduled events come due. |
| `HALT` | The controller has decided the simulation should pause. Agents stop processing market data and execution reports until `RESUME`. | `onControl(HALT)` called; the agent typically cancels resting orders. |
| `RESUME` | Counterpart to `HALT`. | `onControl(RESUME)` called; the agent may resubmit orders. |
| `STOP` | Scenario complete or controller-initiated termination. | `onControl(STOP)` triggers the agent's `onStop` path through the lifecycle state machine (ADR-004). |
| `RELOAD_CONFIG` | The controller has updated a subset of configuration that may apply mid-run (e.g. per-event-category default jump distribution). | `onControl(RELOAD_CONFIG)` called; the agent may re-read its parameters. |
| `INJECT_MARKET_EVENT` | An operator command from the controller's CLI/admin interface injecting a `MarketEvent` into the timeline at the current simulated time. Internally this is a controller-side action that produces a normal `MarketEvent` delivery (ADR-007); the agent sees only `onMarketEvent`, not `onControl`. The category is listed here for completeness — it never reaches `onControl` and exists only as a controller-internal command type. | (None — produces a `MarketEvent` on the normal channel) |

The ControlEvent category enum, like the MarketEvent category enum (ADR-007), is open via the SPI extension mechanism. Custom control categories may be added by user code if needed; the platform reserves the names above.

ControlEvents may be issued by the controller mid-run via an admin API (a small REST-or-CLI surface on the controller process, defined in the implementation, not this ADR) or as a scheduled action in a `controls:` block in the scenario YAML:

```yaml
controls:
  - at: "1h"                 # one hour into the run
    category: HALT
  - at: "1h05m"
    category: RESUME
  - at: "3h"
    category: INJECT_MARKET_EVENT
    event:                   # nested MarketEvent payload per ADR-007 schema
      category: NEWS
      instruments: [AAPL]
      payload: { headline: "Flash crash drill", sentiment: NEGATIVE, magnitude: 0.8 }
      fundamental_impact: { AAPL: { jump: -5.0 } }
```

Scenarios are not required to declare any controls; the `controls:` block defaults to empty. The admin API allows ad-hoc operator injection during a run.

Forward compatibility for overlays (Option C)
The single-file v1 format is overlay-friendly by design:
- Lists are merged by *replacement* (a `populations:` block in an overlay fully replaces the base's `populations:`), unless a list element has a named identifier (`id:`, `kind:`, `name:`) in which case elements are merged by identifier.
- Maps are merged recursively. An overlay's `populations.value_traders.parameters.threshold_bps: 20` overrides the base's value without touching the other keys.
- Overlays declare `extends: ./base/rmsc03.yaml` at top level. The controller resolves the path, merges, and validates the merged document.

The v1 implementation may ship without overlay support — `extends:` simply errors out as unrecognised. A second-wave addition implements the merge engine without breaking v1 files.

Consequences

The `simulator-config` module hosts JSON Schemas, the configuration parser, the validator, and the merge engine (when added). It depends on Jackson and networknt JSON Schema Validator. It is annotation-free Java; Spring wiring is in `simulator-app`.

A `simulator-cli` module ships with two primary commands: `validate <scenario> <deployment>` (offline validation, no run) and `run <scenario> <deployment>` (launch a run). Validation errors surface with file/line/column for IDE integration. A `--dry-run` flag on `run` performs validation, resolves selectors, computes per-process placement footprints, and reports without actually launching the agent processes.

Per-kind agent parameter schemas are exposed via the `AgentFactory` SPI (ADR-004 extension): `AgentFactory.parameterSchema()` returns a JSON Schema resource path. The controller pulls these schemas into the master validation schema at startup via `$ref` resolution. This means user-supplied agent kinds carry their own validation along with their behaviour.

ADR-010 (Observability) commits the per-run metadata bundle: scenario file hash, deployment file hash, controller version, agent process versions, seed (if any), start time, end time, configured topology. This metadata is the join key between the scenario configuration and the resulting metrics — every metric emitted during a run is tagged with the run identifier.

The `scenario.duration` field is the *simulated* duration for bounded scenarios. In wall-clock mode this equals real elapsed time; in accelerated mode it differs by the speedup factor. The controller terminates the run by issuing a `STOP` ControlEvent when simulated time reaches `duration`. Scenarios may also terminate early via an admin-issued `STOP`. The literal `ongoing` (or `null`) form selects ongoing mode — see "Duration: bounded and ongoing modes" above. Ongoing scenarios terminate only via operator-issued `STOP`; this interacts with the per-run report generation (ADR-010 commits a checkpoint-report mechanism for ongoing mode rather than a single end-of-run report).

The decision to keep deployment and scenario as separate files is operationally consequential: the same scenario YAML is the input to a unit test (Topology A), a CI smoke test (Topology B), and a production benchmark run (Topology C). Only the deployment file changes. This is the cross-topology invariance promised in ADR-003.

The decision *not* to support code-based scenarios at the platform level is also consequential: research scenarios with custom logic must extend the platform via the agent SPI (ADR-004), the event SPI (ADR-007), or the arrival-process SPI (ADR-007), and reference their extensions from YAML. This keeps the configuration surface declarative and tooling-friendly at the cost of a slightly higher bar for one-off custom scenarios. Authors who genuinely need imperative scenario construction can write a wrapper program that emits YAML and pipes it to the controller — the configuration boundary remains stable.

The deliberate exclusion of Helm-style templating (Option D) preserves the property that every scenario file is valid YAML and validatable without rendering. The cost is that scenarios cannot declare conditional logic ("if topology is A, use 10 noise traders; else 5000"). The recommended pattern for conditional behaviour is multiple scenario files with shared base + overlay (Option C, deferred), not templating.

Overlay support (Option C) is the next configuration-side evolution. The v1 schema is designed to accept overlays without modification when the merge engine ships. Scenarios that grow past a few hundred lines or that participate in parameter sweeps will pull harder on the overlay mechanism; the v1 single-file format is adequate until then.

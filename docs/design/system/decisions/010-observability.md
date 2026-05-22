ADR-010: Observability
Status: Proposed
Deciders: TBD
Date: 2026-05-22
Depends on: ADR-002 (controller as metrics collector), ADR-004 (per-agent counters), ADR-006 (controller-side fundamental metrics), ADR-007 (event metrics), ADR-008 (latency histograms + parity alarm), ADR-009 (per-run metadata)

Context
Every ADR from 004 onward has accumulated commitments onto the observability surface. This ADR consolidates: the per-tier metrics taxonomy, the aggregation pipeline from agent processes to controller, the instrumentation library, the live-monitoring and post-run reporting surfaces, the per-run metadata bundle, and how the simulator's observability stack relates to the market under test's existing setup. It is also the consumer of last resort for several validation-style commitments — the parity-violation alarm from ADR-008, the price-vs-fundamental deviation from ADR-006, the event→price-reaction correlation from ADR-007 — which only make sense if there is somewhere for them to be observed.

The simulator's observability has three distinct constituencies:

1. **Engineers debugging the simulator itself** — need real-time visibility into per-process internals: queue depths, mailbox overflow, handler errors, FIX session health, JVM GC. The market under test has the same need, served by Micrometer + Prometheus + Grafana per market ADR-006.
2. **Researchers validating a scenario produced realistic dynamics** — need a per-run report with the standard stylised-fact statistics (return autocorrelation, volatility clustering, fat-tailedness) plus per-event reaction summaries (price-vs-fundamental over event windows). Post-run, batch-style, often CSV-into-pandas.
3. **Operators running scale tests and demos** — need a live dashboard during a run that surfaces aggregate progress, the controller's health, scenario phase, and any parity-violation / overflow / error alarms in time to react.

Each constituency wants different shapes of the same underlying data. A single instrumentation surface that emits to multiple consumers is the lower-cost path.

Three constraints from prior ADRs:

- **Controller is the central collector** (ADR-002). Agent processes emit; the controller aggregates and reports. The trading path is unaffected.
- **Aeron over SBE is the inter-process control transport** (ADR-008). Metrics streams travel the same channel as `MarketEvent` and `PrivateSignal` but with a distinct SBE template id.
- **Per-run metadata is committed by ADR-009**. The metadata bundle (scenario hash, deployment hash, versions, seed, times, topology) is the join key between configuration and metrics — every metric must carry the run identifier.

Survey of Existing Simulators

ABIDES (JPM, 2019) — All observability is *log-based*. Every trading agent logs significant activity: orders placed, acceptances, executions, cancellations, holdings changes, mark-to-market events. Logs are written to per-agent files at simulation end (the simulation kernel returns an `end_state` containing agent objects whose internal state can be inspected). The convention is to load the logs into pandas DataFrames post-run for analysis. Sample log-parsing and visualization code ships with the project. No live metrics surface. [ABIDES wiki](https://github.com/abides-sim/abides/wiki/), [ABIDES paper](https://arxiv.org/pdf/1904.12066)

MAXE (Oxford-Man, 2020) — Logging is via specialised "logging agents" — agents whose only behaviour is to subscribe to events and write them out. Output is configurable as human-readable text or CSV. Multiple logging agents can run simultaneously, each subscribed to a different slice. No live metrics; analysis is post-run. [MAXE DeepWiki](https://deepwiki.com/maxe-team/maxe/1-maxe-overview)

Simudyne (commercial) — Built-in metrics surface with live dashboards. Scenario runs produce summary reports with aggregate metrics per population per instrument. Cross-scenario comparison is a first-class workflow ("baseline vs. intervention"). [Simudyne capital markets](https://simudyne.com/resources/agent-based-simulation-in-capital-markets/)

SHIFT (Stevens Institute) — No built-in observability. Each trader process logs whatever its author writes; aggregation across traders is the operator's problem. [SHIFT FSC](https://fsc.stevens.edu/high-frequency-trading-simulation-system/)

Market under test (this project's `../market`) — Micrometer + Prometheus + StatsD + Grafana. Spring Boot Actuator exposes the Prometheus endpoint. The `market-metrics-prometheus` and `market-metrics-statsd` modules are optional; both can be loaded simultaneously via Spring auto-configuration. Per-component metrics are instrumented inline using Micrometer's `Counter`, `Gauge`, `Timer`, and `DistributionSummary` primitives. This is the simulator's natural reference: same JVM ecosystem, same idioms, same dashboards.

Trading-system observability literature — Convergent on three KPI categories: technical (latency, throughput, queue depth, GC, error rate), business (orders/sec, fill rate, slippage, P&L, inventory), and data quality (market-data gap rate, sequence-number desync, sub-quote anomalies). Standard pairing: Micrometer instrumentation, Prometheus scrape, Grafana dashboard, optional OpenTelemetry tracing for cross-process call chains. [Luxoft on trading monitoring](https://www.luxoft.com/blog/role-of-monitoring-for-trading-systems), [Trading-system latency standards](https://www.luxalgo.com/blog/latency-standards-in-trading-systems/), [Custom metrics with Micrometer](https://www.trinitylogic.co.uk/blog/java-custom-metrics-micrometer-counters-gauges)

Stylised-fact validation literature — A simulator's outputs are validated against the empirical stylised facts of real markets: (a) near-zero return autocorrelation at short lags, (b) slow-decaying autocorrelation of absolute (or squared) returns — volatility clustering, (c) heavy-tailed return distributions with aggregational Gaussianity, (d) persistent order-flow autocorrelation, (e) volume clustering. A complete observability stack for an agent-based simulator must compute these per-run, per-instrument. [How stylised facts shape simulation](https://hackernoon.com/how-stylised-facts-shape-the-future-of-financial-market-simulation), Cont 2001 (empirical properties)

Options Considered

Option A: Log-based only (ABIDES / MAXE shape)
Each agent process writes structured logs to disk. Post-run analysis loads logs into a DataFrame for any statistic the researcher cares about.
Pros: Simplest implementation. No transport, no aggregation pipeline. Maximum flexibility — any post-hoc statistic is a DataFrame query.
Cons: No live metrics. Scale-test runs at thousands of agents produce gigabytes of logs per process; aggregation across processes requires another batch tool. Engineer debugging is blind in real time; operators have no live dashboard. This is the ABIDES model and it limits the simulator to "publish, then post-hoc analyse" workflows.

Option B: Micrometer + Prometheus per process, no controller aggregation
Each agent process exposes a Prometheus endpoint. Prometheus scrapes each process. Grafana dashboards aggregate.
Pros: Standard industry stack. Mirrors the market under test exactly. Live monitoring works out of the box. No bespoke transport.
Cons: Per-scenario report (the researcher's primary deliverable) is awkward to produce — Prometheus is a time-series store, not a per-run summarising tool. Cross-process aggregation is implicit in PromQL queries, not an artefact. Per-run metadata is not a Prometheus first-class concept.

Option C: Controller-aggregated SBE-over-Aeron metrics stream, with optional Prometheus export from the controller
Each agent process emits Micrometer metrics; a periodic export task encodes a Micrometer snapshot into SBE and publishes to the controller over the same Aeron channel that carries `MarketEvent`s. The controller composes per-process snapshots into an aggregate, writes a per-run report at scenario end, and optionally exports aggregate metrics to Prometheus for live dashboarding.
Pros: Per-scenario report is a first-class artefact — one JSON + CSV bundle per run. The controller is the single point of truth for scenario-level metrics, matching its role from ADR-002. Cross-process aggregation happens at the controller, so PromQL is not the only path to a "total orders/sec" view. Optional Prometheus export means live dashboards still work for operators.
Cons: Bespoke SBE schema for metrics streams (one more schema to maintain). Per-process Micrometer is still needed for engineer debugging at process level; the controller can't fully replace local Prometheus scraping if engineers want to debug a specific process in isolation.

Option D: Dual-emit hybrid — Micrometer locally with a Prometheus endpoint, *and* SBE stream to controller for aggregation (Recommended)
Both Option B and Option C, sharing one Micrometer instrumentation surface. The local Prometheus endpoint serves engineer debugging and operator dashboards on a per-process basis. The SBE-over-Aeron snapshot stream feeds controller-side aggregation, scenario reports, and parity-violation alarming. Both consumers are driven from the same Micrometer registry composite — no double instrumentation.
Pros: Each constituency gets the shape they need. Local debugging works without the controller; controller works without local Prometheus scraping. Mirrors the market's Micrometer surface and adds the controller-aggregation tier on top. The dual-emit cost is paid once at the registry boundary, not per metric.
Cons: Two transport endpoints per agent process (one HTTP for Prometheus, one Aeron for the controller). Slightly more deployment surface — Prometheus scrapes are optional and only configured when needed.

Decision
Adopt Option D: dual-emit Micrometer instrumentation. Each agent process maintains a `CompositeMeterRegistry` composed of (a) a `PrometheusMeterRegistry` exposed on a per-process HTTP endpoint via Spring Boot Actuator (mirroring the market) and (b) a `SimulatorAeronRegistry` that periodically snapshots its data into SBE messages and publishes to the controller over Aeron. The controller aggregates per-process snapshots, computes scenario-run statistics, writes a per-run report bundle at scenario end, and optionally re-exports aggregate metrics to a downstream Prometheus instance.

Instrumentation library
Micrometer 1.x (same major as the market). The instrumentation idioms (`Counter`, `Gauge`, `Timer`, `DistributionSummary`) are identical to the market's. Mature tag/label support. The `CompositeMeterRegistry` mechanism lets us emit to multiple sinks without duplicating instrumentation calls.

Per-tier metrics taxonomy

**Agent-process tier**: emitted from inside each agent process. Naming convention: `simulator.<scope>.<metric>` with tags as appropriate. Concrete starter metrics:

| Metric | Type | Tags | Source |
|--------|------|------|--------|
| `simulator.agent.orders_submitted` | Counter | `agent_kind`, `population`, `instrument` | TradingAgent base |
| `simulator.agent.orders_cancelled` | Counter | `agent_kind`, `population`, `instrument` | TradingAgent base |
| `simulator.agent.executions_received` | Counter | `agent_kind`, `population`, `instrument` | TradingAgent base |
| `simulator.agent.rejections_received` | Counter | `agent_kind`, `population`, `instrument`, `reason` | TradingAgent base |
| `simulator.agent.position` | Gauge | `agent_kind`, `population`, `instrument` | TradingAgent base |
| `simulator.agent.pnl` | Gauge | `agent_kind`, `population` | TradingAgent base (mark-to-market) |
| `simulator.agent.queue_depth` | Gauge | `agent_kind`, `population` | ADR-004 kernel |
| `simulator.agent.queue_overflow` | Counter | `agent_kind`, `population`, `lane` (`must_deliver` / `best_effort`) | ADR-004 kernel |
| `simulator.agent.handler_errors` | Counter | `agent_kind`, `population`, `handler` | ADR-004 kernel |
| `simulator.agent.handler_latency` | Timer | `agent_kind`, `population`, `handler` | ADR-004 kernel |
| `simulator.agent.mailbox_delivery_latency` | Timer | `agent_kind`, `population`, `channel`, `parity_group` | ADR-008 LatencyApplier |
| `simulator.process.session_state` | Gauge | `process_id`, `session_id`, `state` (`READY`/`DEGRADED`/`DISCONNECTED`) | ADR-003 connector |
| `simulator.process.fix_messages` | Counter | `process_id`, `direction` (`in`/`out`), `msg_type` | ADR-003 connector |
| `simulator.process.heap_used`, `gc_pause_ns`, ... | Gauge / Timer | `process_id` | JVM (Spring Boot Actuator) |

**Controller tier**: emitted from the simulation controller. The controller is the sole owner of these.

| Metric | Type | Tags | Source |
|--------|------|------|--------|
| `simulator.fundamental.r_t` | Gauge | `instrument` | ADR-006 FundamentalEngine |
| `simulator.fundamental.jump_applied` | Counter | `instrument`, `event_category` | ADR-006/007 |
| `simulator.fundamental.price_vs_fundamental_deviation` | Gauge | `instrument` | ADR-006 (computed from market-data feed + fundamental) |
| `simulator.events.fired` | Counter | `category`, `scope_type` | ADR-007 |
| `simulator.events.public_delivery_latency` | Timer | `category`, `parity_group` | ADR-007/008 |
| `simulator.events.informed_lead_time_actual` | Timer | `category` | ADR-007 |
| `simulator.events.price_reaction_window` | DistributionSummary | `category`, `instrument`, `window` | ADR-007 (computed post-event over a configurable window) |
| `simulator.controller.agent_processes_alive` | Gauge | — | ADR-002 |
| `simulator.controller.scenario_phase` | Gauge | `phase` (`STARTING`/`RUNNING`/`STOPPING`/`STOPPED`) | ADR-009 |
| `simulator.controller.simulated_time` | Gauge | — | ADR-001 (current simulated time) |
| `simulator.controller.parity_violation` | Counter | `parity_group`, `channel` | ADR-008 |

**Scenario-run tier**: computed by the controller at scenario end, written to the per-run report. Not emitted as time-series.

Per-instrument stylised-fact statistics:
- Return autocorrelation at lags `[1, 5, 10, 30, 60]` seconds and `[1, 5, 30]` minutes
- Absolute-return autocorrelation at the same lags
- Squared-return autocorrelation at the same lags
- Kurtosis at sampling intervals `[1m, 5m, 30m]`
- Hill estimator of tail index at the 95th, 99th percentile
- Order-flow imbalance autocorrelation at lags `[1, 5, 30, 60]` seconds

Per-population aggregate statistics:
- Total orders submitted, cancelled, executed; total executed quantity; gross notional
- Inventory distribution (P10/P50/P90 final inventory across agents in the population)
- P&L distribution (P10/P50/P90 final P&L across agents)
- Mean and P99 handler latency per handler

Per-event correlation:
- For each `MarketEvent` fired, the price movement on each affected instrument over windows `[10s, 1m, 5m, 30m]` after `effectiveTime` — both absolute and relative to `r̄`.

These statistics are the simulator's headline deliverable for researchers. They validate "did the scenario produce realistic dynamics" without requiring the researcher to write the boilerplate.

Aggregation pipeline

Each agent process runs a periodic snapshot task (default 1 Hz of wall-clock time) that polls its Micrometer registry and emits an SBE-encoded snapshot to the controller over Aeron. The schema is one SBE message per process per snapshot, carrying a list of `(metric_name, tag_set, value_or_distribution)` entries. The controller subscribes to the snapshot stream from every agent process, deduplicates by `(process_id, metric, tags)`, and maintains an in-memory aggregate across processes.

In wall-clock mode the snapshot cadence is real time. In accelerated mode it remains real wall-clock time — observability cadence does *not* accelerate, because monitoring is for the operator at real-time speeds. Simulated-time metrics (`simulated_time`, `r_t`) are reported with the *simulated* timestamp; emit cadence is wall-clock.

The controller exports the aggregate to a downstream Prometheus instance if the deployment configures one (`deployment.controller.prometheus_export.url`). Without a downstream Prometheus the controller still computes and writes the per-run report; live dashboarding falls back to per-process Prometheus scraping.

Per-run report format
Every scenario run produces a single ZIP archive `{run_id}.zip` under `deployment.controller.report_directory`. Contents:

```
{run_id}.zip
├── metadata.json                — per-run metadata bundle (ADR-009)
├── scenario_resolved.yaml       — final scenario after selector resolution
├── deployment.yaml              — verbatim deployment as run
├── report.json                  — aggregate metrics summary + stylised facts
├── alarms.json                  — any parity_violation or other alarms raised
├── events.csv                   — chronological list of every MarketEvent fired
├── controls.csv                 — chronological list of every ControlEvent issued
├── metrics/
│   ├── agent/{agent_kind}/{metric}.csv   — per-agent-kind metric time-series
│   ├── instrument/{instrument}/r_t.csv   — fundamental-value time-series
│   ├── instrument/{instrument}/price_vs_fundamental.csv
│   └── ...
├── fundamentals/{instrument}.csv         — full r(t) including jump events
└── fix_logs/{process_id}/                — per-process Artio archive logs (when enabled)
```

`metadata.json` includes:

```
{
  "run_id": "<uuid>",
  "scenario_id": "rmsc03-equivalent",
  "scenario_hash": "<sha256 of scenario.yaml>",
  "deployment_hash": "<sha256 of deployment.yaml>",
  "controller_version": "<git sha + version string>",
  "agent_versions": [{ "process_id": "...", "version": "..." }],
  "seed": null,
  "start_time_wall_clock": "2026-05-22T14:30:00Z",
  "end_time_wall_clock": "2026-05-22T21:00:00Z",
  "duration_simulated": "6h30m",
  "topology": "B",
  "sessions_mode": "split",
  "instruments_count": 2,
  "agents_count": 5126,
  "events_fired": 47,
  "alarms_raised": 0
}
```

`report.json` carries the per-instrument stylised-fact statistics, per-population aggregates, and per-event correlation analyses defined above. It is the file a researcher loads first when comparing scenarios.

The CSV files are the raw time-series; pandas can read them in two lines. The JSON files are the structured summaries; jq, Python, or anything else reads them trivially.

Ongoing-mode observability
ADR-009 introduces `duration: ongoing` for scenarios that run until operator-stopped. The "single ZIP at scenario end" model above does not apply: there is no scenario end until an operator issues `STOP`, and the time-series CSVs would grow without bound. Ongoing-mode scenarios use a three-part adaptation:

**Checkpoint reports.** The scenario declares a checkpoint cadence in scenario configuration:

```yaml
observability:
  metrics_sample_rate_hz: 1
  scenario_report_format: [JSON, CSV]
  checkpoint:
    cadence: "1h"          # required for ongoing scenarios; no default
    keep_last: 24          # retain the 24 most recent checkpoints, GC the older ones
```

There is no default `checkpoint.cadence` — the scenario author must specify one for ongoing scenarios (the validator rejects an `ongoing` scenario whose `observability.checkpoint.cadence` is unset). This is deliberate: a checkpoint cadence trades disk usage against report freshness, and the right value depends on the scenario's lifetime, expected agent count, and event rate. Forcing the author to choose surfaces the decision rather than hiding it behind a default.

At each cadence interval, the controller writes a checkpoint ZIP `{run_id}-checkpoint-{N}.zip` to the report directory, where `N` is a monotonically increasing index. The checkpoint contains the same structure as the bounded-scenario report ZIP (`metadata.json`, `report.json`, `alarms.json`, `events.csv`, `metrics/*.csv`, `fundamentals/*.csv`, etc.), but:
- `metadata.end_time_wall_clock` is the checkpoint time, not the scenario end.
- `metadata.duration_simulated` is the simulated time elapsed *so far*.
- `report.json` reflects statistics computed over the entire run-so-far (see rolling windows below).
- The CSVs are snapshots of the time-series up to the checkpoint time, with rotation applied per below.

A `{run_id}-current` symbolic link (or sentinel file on Windows) always points to the most recent checkpoint, so operator tooling can fetch the latest report without knowing the index. On scenario `STOP`, a final checkpoint is written and the link is updated; this is the equivalent of the bounded-scenario end-of-run report.

`keep_last: N` is a retention knob — only the most recent `N` checkpoints are kept on disk; older ones are deleted as new ones land. Defaults to keeping all when unset. The deleted-and-rewritten cycle means downstream consumers of the report directory must not assume checkpoint files are immutable.

**CSV rotation.** The per-metric time-series CSVs under `metrics/`, `fundamentals/`, and similar grow continuously while the scenario runs. To bound disk usage between checkpoints, each CSV is rotated when it exceeds a configurable size threshold (default: `csv_rotation_size: 256MiB`) or a configurable time window (default: `csv_rotation_window: "1d"` of simulated time), whichever comes first. A rotated CSV gets a `.001`, `.002`, ... suffix; an index file `metrics/INDEX.csv` records the time range covered by each segment.

Each checkpoint ZIP captures *the rotation segments produced since the previous checkpoint*, not the entire run history. This is the key design constraint that keeps each checkpoint a bounded size — the full run's time-series data lives across the sequence of checkpoint ZIPs, not duplicated in each. A `simulator-cli stitch` command (deferred to implementation) concatenates the per-checkpoint CSV segments into a single per-run time-series file for downstream analysis.

**Rolling-window stylised-fact statistics.** The bounded-scenario `report.json` computes stylised facts over the entire run. For ongoing scenarios, the same statistics are computed over a configured rolling window (default: `stylised_facts_window: "1h"` of simulated time, or `"1d"` for daily-cadence checkpoints) at each checkpoint. The window slides; checkpoint `N`'s `report.json` reflects the rolling statistics ending at checkpoint time `N`. Authors who want cumulative-run statistics in ongoing mode can post-process the stitched CSVs separately.

The `report.json` schema for ongoing-mode checkpoints adds a `window:` block declaring the rolling-window length and the simulated-time range it covers; otherwise the schema is identical to the bounded-scenario form. Downstream tooling that loads the JSON can treat both forms uniformly, conditional on the presence of `window:`.

This three-part adaptation lets ongoing scenarios run for arbitrary lengths with bounded disk usage and fresh-enough reports. It is the observability counterpart to ADR-007's lazy `EventTimeline` and ADR-009's `duration: ongoing` — three commitments that together make the ongoing-mode pathway coherent across the design.

Parity-violation alarm wiring (from ADR-008)
The `simulator.controller.parity_violation` counter is the centralised view of every parity violation detected. The controller has a configured alarm threshold (default: 0 — any violation alarms). On alarm:

1. An `alarms.json` entry is written with the violation's details (timestamp, parity group, channel, affected agents, observed delta).
2. The controller's log emits an ERROR-level message.
3. If `scenario.fail_on_parity_violation: true` (recommended default), the controller issues a `STOP` ControlEvent and ends the scenario as `FAILED`. The run is closed with `alarms_raised > 0` in the metadata.

This is the structural enforcement of ADR-008's parity guarantee promised earlier. A parity violation is *not* a soft anomaly; it is a hard correctness failure and the scenario aborts.

Live dashboards
A starter Grafana dashboard JSON ships with the simulator under `simulator-dashboards/`. Panels:
- Aggregate orders / cancels / executions per second, per population
- Per-process queue depth, queue overflow rate
- Per-channel mailbox-delivery latency P50 / P95 / P99
- Per-instrument `r_t` and observed mid-price, overlaid
- Event firing timeline with category-colored markers
- Parity-violation alarm count (should be flat at zero)
- Per-process JVM heap, GC pause, thread count
- Scenario phase progression

The dashboard targets a downstream Prometheus + Grafana stack. For deployments without that stack, the controller's text-mode status display (refreshed every second in the controller terminal) covers the most important metrics; researchers can still run analyses post-hoc from the per-run report.

Relationship to the market's observability
The simulator does *not* attempt to monitor the market under test. The market emits its own Micrometer / Prometheus stream per market ADR-006; that stream is independent. An operator running an end-to-end test against both can subscribe a single Prometheus instance to both the market's and the simulator's metrics, joining at the dashboard level (`scenario_id` for the simulator + market-side `market_phase` tag).

A future second-wave addition can compute correlated metrics across both — e.g. "the market's pre-trade-rejection rate during a scenario's earnings event" — but that crosses the simulator/market boundary at the observation layer only, not at the trading-path layer. The trading path remains strictly FIX-via-Artio per ADR-003.

Consequences

The `simulator-metrics` module hosts `SimulatorAeronRegistry`, the metric SBE schemas, the snapshot encoder, and the controller-side aggregator. It depends on Micrometer 1.x, the Aeron client (via the existing control-plane infrastructure), and Jackson (for JSON report writing). It is annotation-free Java; Spring auto-configuration for the Prometheus surface lives in `simulator-app`.

The `simulator-report` module hosts the post-run report generator. It depends on Apache Commons Math (for the stylised-fact statistics — autocorrelation, Hill estimator) and on a CSV library (univocity-parsers or Apache Commons CSV) for time-series export. The ZIP packaging uses standard JDK `java.util.zip`. The module's entry point is callable both from inline (the controller's end-of-scenario hook) and standalone (`simulator-cli report <run-output-directory>` regenerates a `report.json` from previously-written CSV files).

A `simulator-dashboards` module ships Grafana dashboard JSON files. These are versioned alongside the metric names; renaming a metric in instrumentation requires updating the corresponding Grafana panel. A `dashboard` test verifies that every Grafana panel's `expr` references a metric that exists in the master metric catalogue.

The decision to dual-emit (Prometheus locally + SBE to controller) imposes a small per-snapshot serialization cost twice per metric. For agent processes hosting 500 agents emitting ~20 metrics each, this is ~10,000 metric updates per snapshot cycle. At 1 Hz this is negligible; at higher cadences (10 Hz, 100 Hz) the cost becomes measurable and the cadence should be reduced.

The Prometheus surface is on the Actuator port per market convention; the Aeron snapshot publication uses the same control-plane Aeron channel as `MarketEvent` and `PrivateSignal`, demuxed by SBE template id at the controller-side subscriber (ADR-008). One Aeron channel per process — operationally tight.

The decision *not* to expose log-based observability as the primary surface — diverging from ABIDES and MAXE — is consequential: researchers familiar with those tools will need to learn the simulator's report format. Mitigated by the per-run CSVs, which load into pandas with one line and serve the same workflow without needing the simulator's tooling.

The decision to make `fail_on_parity_violation: true` the recommended default makes parity violation a *hard* gate. Scenarios that accept some parity tolerance (none expected in practice; this would be a research artefact) explicitly set it to `false`. The platform's default is to fail loudly because parity violations represent silent correctness bugs in the latency model and are not safely ignorable.

The post-run report bundle is intentionally self-contained: scenario, deployment, metadata, alarms, time-series, and the structured summary are all in one ZIP. This is the smallest unit for sharing a simulation run between researchers, reproducing a finding from an analysis, or archiving a benchmark result. No external Prometheus, no external Grafana, and no external metadata store is required to interpret the bundle.

The market's own Micrometer + Prometheus stream is *not* merged into the simulator's report bundle by default. Joining the two requires a downstream observability stack (a shared Prometheus, or an operator-side join in pandas after the fact). The simulator does not claim ownership of the market's metrics; the market owns its own.

This completes the design ADRs. The simulator's design surface — time model, concurrency model, market connectivity, agent architecture, agent taxonomy, valuation model, event model, information model, scenario configuration model, observability — is now fully specified across ADRs 001 through 010. The next phase is feature specification (ADR-derived feature documents under `docs/design/features/`), Maven scaffolding (multi-module project structure), and implementation, starting with the simulation kernel and agent process bootstrap.

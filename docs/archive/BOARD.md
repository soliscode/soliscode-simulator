# Simulator BOARD

> **Archived 2026-10-26 (T-0084).** Tasks are now GitLab issues in [soliscode/soliscode-simulator](https://gitlab.com/soliscode/soliscode-simulator/-/issues); issue #N is task T-N padded to four digits (#25 is T-0025), and every task here was migrated to its issue. Links in this file were written from the repository root. Nothing here is current.

Next task ID: T-0085

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0084

id: T-0084
feature: none (Claude tooling)
component: CLAUDE.md + AGENTS.md + .claude + .ai + .gitignore
tags: tooling, claude, settings, skills
blocked-by: []
created: 2026-10-25
updated: 2026-10-25

**Bring the simulator's Claude tooling in line with the market's and webui's: short instructions, procedures as skills, safe settings, a guard hook**

From the review of the three projects' Claude tooling on 2026-10-25. The simulator keeps everything in a 301-line CLAUDE.md and a 330-line AGENTS.md copied from it by hand (a 53-line difference checked by `diff`), has no skills Claude Code loads (`.ai/skills/` is not a skill directory; its `fix-protocol` references are byte-for-byte the market's skill), commits blanket permissions (`Bash(*)`, `Edit(*)`, `Write(*)`, `WebFetch(*)`) in `.claude/settings.json`, tracks `.claude/settings.local.json` in git with neither it nor `.mcp.json` in `.gitignore`, and guards nothing by hook. The market and webui keep CLAUDE.md to about 120 to 150 lines, make AGENTS.md a pointer, put procedures in `.claude/skills/` (webui: `proceed`, `gates`, `release`, `codex-review`; market: `gitlab-task`, `release`), commit hooks rather than permissions (webui), and block edits to generated code with a `PreToolUse` hook (webui). This task changes the simulator only; the market's and webui's changes are theirs.

Decided at the start, with the user: whether the simulator stays on `BOARD.md` or moves to GitLab issues; whether GitLab is reached through `glab` only or also the GitLab MCP server (which decides whether `.mcp.json` is removed, ignored, or committed with its token from the environment); and the merge style. This task writes the skills for the tracker the user chooses. If the choice is GitLab issues, moving the board's open tasks there is part of this task.

Acceptance criteria:
- [ ] The three decisions above are made with the user and recorded in CLAUDE.md
- [ ] AGENTS.md is a pointer to CLAUDE.md and the skills, with the standard a Codex review holds to (as webui's is), and the rule that the two files are kept in step, with its `diff` check, is gone
- [ ] CLAUDE.md is cut to what Claude cannot learn from the repository: the hard rules, the build and gate commands, the design constraints, and pointers; the task workflow moves into a skill, and nothing a rule says is lost (each moved rule is found in its new place)
- [ ] Skills in `.claude/skills/`, each with a description saying when it applies: `proceed` (a task from start to finish, as "proceed with T-####" means today), `commit-and-merge` or the equivalent for the chosen tracker, `gates` (the install gate, the ErrorProne count, and `verify`, one Maven build at a time), and `fix-protocol`, identical to the market's, with the `.ai/skills` copies removed. A skill with effects outside the repository (a push, a merge, a GitLab write) is started only by the user (`disable-model-invocation: true`) or says it asks first
- [ ] A `code-reviewer` agent (read-only tools) and a review skill that runs Codex when it is available and the agent otherwise, holding one standard, as webui's do
- [ ] `.ai/references` and `.ai/templates` are each removed or moved under `docs/`, by whether anything in the simulator uses them, and CLAUDE.md's "AI Tooling" section says what is left
- [ ] `.claude/settings.json` holds the `$schema`, the hooks, and `deny` rules, and no blanket allows: a `Read` deny on `~/.m2/settings.xml` (with Maven still reading it), and a deny for printing it; the allows move to `.claude/settings.local.json`, which is untracked (`git rm --cached`) and in `.gitignore` with `.claude/scheduled_tasks.lock`, and `.mcp.json` as decided
- [ ] A `PreToolUse` hook refuses edits under `target/` (the generated Artio codecs among them) and to any other generated file, with the reason; tried and shown to block an edit there and allow one elsewhere
- [ ] The `LSP` tool's `findReferences` is checked again on a class used across modules; CLAUDE.md's Java Tooling section says what it found and is written so the market's can use the same words
- [ ] The simulator's memory holds only the simulator's: the Apple Notes memory is moved out
- [ ] The install gate passes, and a fresh session started in the repository loads the skills and the hook (shown by `/skills` or a skill's use, and the hook's refusal)

### T-0073

id: T-0073
feature: F-006 Fundamental value / F-010 (return behaviour)
component: simulator-controller + simulator-config + docs
tags: fundamental, volatility, jumps, stochastic-volatility
blocked-by: []
created: 2026-10-22
updated: 2026-10-22

**Give the fundamental value jumps and volatility that changes over time**

T-0059 measured NASDAQ Mini over two 3-hour runs on market release 0.1.17. Volatility is close to the table's, but returns are nearly Gaussian (median excess kurtosis of 1-minute returns 0.5 to 1.4, pooled 3.8 to 4.1, against roughly 5 to 20 or more for real large stocks), and the clustering of volatility is short and unstable (autocorrelation of absolute 1-minute returns 0.16 to 0.31 at lag 1, gone by 30 minutes, against real clustering that lasts hours). What tails there are come from symbols that happen to trade thinly, and which symbols those are changes between runs of the same fundamental; the busiest symbols are Gaussian. With the fundamental held almost still, 91 of 100 symbols stopped trading, so the agents add no movement of their own. The user decided on 2026-10-22 to put the tails and the clustering into the fundamental: jumps, and a variance that moves over time. Correlation between symbols (zero in every run) is not part of this task; constitution row 108 stays as it is.

Acceptance criteria:
- [ ] The fundamental can have jumps: arrivals at a rate and sizes from a distribution, both set in the scenario per instrument, absolutely or relative to the instrument table like the other parameters (F-010), using the process's existing `jump`
- [ ] The fundamental's volatility can vary over time: a variance process per instrument whose long-run level is the volatility the scenario gives today, so a symbol's daily volatility still matches the table on average, with its speed and its own volatility set in the scenario
- [ ] Both are off unless the scenario asks for them: existing scenarios run unchanged, and a key the code does not implement is refused
- [ ] The scenario format, schema, loader, `validate --expand`, and api-contracts say what the new keys are and mean; F-006 says what is built
- [ ] Unit tests check the processes' moments against the parameters: the jump rate and size distribution, the long-run variance, and the decay of the autocorrelation of absolute increments, all seeded and deterministic
- [ ] NASDAQ Mini is given values for both, chosen and justified in the bundle's comments, and a run of at least 3 hours is measured with T-0059's analysis: kurtosis and clustering are compared with T-0059's figures and the approximate real ones, and per-symbol volatility still matches the table. The figures go in F-010
- [ ] The install gate, with no new ErrorProne findings, and `verify` of the integration tests pass

### T-0080

id: T-0080
feature: F-010 Scenario bundles (a new market)
component: scenarios + docs (+ simulator modules where the market needs it)
tags: bundles, nyse, equities, auctions
blocked-by: []
created: 2026-10-23
updated: 2026-10-23

**An NYSE bundle: NYSE-listed stocks with NYSE's trading day, auctions, and market structure**

The user asked on 2026-10-23 for simulations of other markets, NYSE first. NASDAQ Mini (T-0057) is the pattern: a scenario bundle in `scenarios/`, with an instrument table, a scenario, a deployment that launches the market, and a `market.yaml`, run by `up`. NYSE differs from NASDAQ in ways the market may or may not be able to model: a trading day with a pre-open and an opening auction at 9:30 ET, continuous trading to a closing auction at 16:00 ET, one designated market maker per symbol alongside other liquidity providers, round lots of 100 shares with odd lots, tick sizes of $0.01 (smaller below $1), and limit-up/limit-down price bands. Blocked by T-0079 so that its `market.yaml` pins every setting from the start.

Acceptance criteria:
- [ ] What NYSE's market structure needs is set against what the market can do (its features 016 and 035 for phases and auctions, 033 for instrument groups, its price bands and lot sizes) and what the simulator's agents can do; what is modelled, what is approximated, and what is left out is written in the bundle's description and F-010, and anything the market lacks is asked of it in market-requests.md
- [ ] `scenarios/<name>/` holds the bundle: an instrument table of NYSE-listed stocks with figures typical of each, marked approximate and where they came from, as NASDAQ Mini's is; a scenario whose populations give each symbol a designated maker and other liquidity; a deployment that launches the release the build tests against; and a `market.yaml` setting every market setting (T-0079), with NYSE's trading day, auctions, and bands where the market supports them
- [ ] `validate` passes on it, and no class, schema, or production resource names it or its symbols (`BundlesNotNamedInCodeTest`)
- [ ] It is run by `up` long enough to pass through the opening auction, continuous trading, and the closing auction (or as much of the day as the market models), with the load and the timings recorded; its report shows every symbol traded, with spreads and volatilities against the table's; whatever falls short is explained
- [ ] F-010's requirements and design describe the bundle, as they do NASDAQ Mini
- [ ] The install gate passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes

### T-0081

id: T-0081
feature: F-010 Scenario bundles (a new market)
component: scenarios + docs (+ simulator modules where the market needs it)
tags: bundles, treasuries, fixed-income, rates
blocked-by: []
created: 2026-10-23
updated: 2026-10-23

**A U.S. Treasury market bundle: on-the-run Treasuries on a general interdealer order book, not a particular venue**

The user asked on 2026-10-23 for a simulation of the U.S. Treasury market, a general one rather than a specific venue (BrokerTec, eSpeed, and the like). It differs from an equity market throughout: prices in points and fractions of a point (32nds, and halves and quarters of a 32nd), quantities in face value (typically $1 million lots), near-24-hour trading from Sunday evening to Friday evening New York time with an end of day at 17:00 New York (the market's administrative cut, 0.1.19), a handful of benchmark securities (the on-the-run 2-, 3-, 5-, 7-, 10-, 20-, and 30-year notes and bonds, perhaps bills) whose prices move together along the yield curve, and dealers as the main liquidity providers. The market holds prices as the wire price times 10,000, which cannot represent a 32nd of a point (0.03125) or smaller fractions exactly. Blocked by T-0079 so that its `market.yaml` pins every setting from the start.

Acceptance criteria:
- [ ] How Treasury prices and quantities are represented, between the scenario, the agents, FIX, and the market, is decided with the user: for example prices in a unit of a fraction of a point, or decimal prices rounded to the market's precision, and face value in lots; the choice and what it costs are written in F-010, and anything the market lacks is asked of it in market-requests.md
- [ ] What the Treasury market's structure needs is set against what the market and the agents can do (continuous trading through the week, the daily administrative cut, tick sizes by tenor, moves correlated along the curve, dealer quoting, and the market's RFQ engine, feature 011, if client-to-dealer trading is in scope); what is modelled, approximated, or left out is written in the bundle's description and F-010, with simulator work it needs either done here or filed with the user's agreement
- [ ] `scenarios/<name>/` holds the bundle: an instrument table of the benchmark securities (coupon, maturity, price or yield, typical spread and volatility), marked approximate and where it came from; a scenario of dealers and other participants; a deployment that launches the release the build tests against; and a `market.yaml` setting every market setting (T-0079), with the market's week and end of day
- [ ] `validate` passes on it, and no class, schema, or production resource names it or its securities (`BundlesNotNamedInCodeTest`)
- [ ] It is run by `up` across at least one end of day, with the load and the timings recorded; its report shows every security traded, with spreads and volatilities against the table's; whatever falls short is explained
- [ ] F-010's requirements and design describe the bundle
- [ ] The install gate passes with 0 new Checkstyle / ErrorProne / NullAway findings, and `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` passes

## In Progress

## Blocked

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

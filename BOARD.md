# Simulator BOARD

Next task ID: T-0076

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0075

id: T-0075
feature: F-003 Market connector (test stability)
component: simulator-integration-test
tags: flake, tests, reconnect, logon
blocked-by: []
created: 2026-10-22
updated: 2026-10-22

**Make `ReconnectSmokeTest` reliable: its first order after a reconnect can be lost in the market's post-logon window**

In T-0071's first `mvn -pl simulator-integration-test,simulator-admin-ui -am verify` (2026-10-22, load average about 21 to 31, log `runs/t0071-verify.log`, git-ignored), `ReconnectSmokeTest.connectorReconnectsAfterMarketDropsOrderEntrySession` failed at line 124: "post-reconnect order acknowledged" did not complete within 15 s. The market dropped `SIM_AGENT1.OE`, the connector logged it on again 0.6 s later (22:28:57.506, `intSessionId=3`), and the agent's first order on the new session was never answered. Run alone afterwards it passed 3 times in 3. The market's `docs/tech-design/reference/standalone-venue.md` ("After a logon") says order entry still has a short window after each logon in which a message can be lost without a reject, and that a client should treat its first order as unconfirmed and send it again if no answer comes within a few seconds, or first send a request that is always answered. The test sends one order and waits for it.

Acceptance criteria:
- [ ] The failure's cause is confirmed from its kept log as the post-logon window, or another cause is found
- [ ] The test is changed so that the window neither fails it nor lets it pass without showing that the new session carries orders: for example, the agent sends again an order unanswered after a few seconds, or the test first waits for a request that is always answered; no timeout is lengthened as the whole of the fix
- [ ] If the agents themselves can lose their first order after a reconnect in a real run, that is recorded (F-003) and either handled or filed with the user's agreement; and if the window is the market's to close, it is recorded in market-requests.md
- [ ] 10 consecutive runs of `mvn -pl simulator-integration-test -am verify` pass, with the load recorded
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` passes with 0 new Checkstyle / ErrorProne / NullAway findings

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

## In Progress

## Blocked

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

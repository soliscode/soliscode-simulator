# Simulator BOARD

Next task ID: T-0029

This is the active board for the agent-based market simulator. All outstanding work — planned, in progress, blocked — lives here. Completed tasks are archived in [BOARD-DONE.md](BOARD-DONE.md).

Status is determined solely by which `## Column` heading a task sits under; there is no separate status field. See [CLAUDE.md](CLAUDE.md) for the full task-tracking and per-task branching rules.

## Planned

### T-0028

id: T-0028
feature: F-003 MarketConnector (reconnect)
component: simulator-connector + simulator-integration-test
tags: connector, reconnect, market-data, subscription
blocked-by: []
created: 2026-10-08
updated: 2026-10-08

**Restore market-data subscriptions after a market-data session reconnects**

T-0022 made the connector re-establish a dropped session, but only the session. A `MarketDataRequest` sent before the drop is gone on the market side, and the connector does not send it again, so an agent that subscribed in `onStart` silently stops receiving market data after its market-data session reconnects. The agent sees `DEGRADED` then `READY` and has no way to tell that its subscriptions were lost. F-003 R-10 documents this as a limit; this task removes it.

T-0022's smoke also drops only the order-entry session. A dropped market-data session takes the same reconnect path but has never been exercised end to end.

Acceptance criteria:
- [ ] The connector remembers each active market-data subscription it has sent
- [ ] When the market-data session is re-established after a drop, the connector re-sends those subscriptions before the agent is told the connector is `READY`, each under a new `MDReqID`
- [ ] Subscriptions are re-sent only for a market-data session that actually dropped; a reconnect of the order-entry session alone sends no `MarketDataRequest`
- [ ] In shared-session mode, where one session carries both, a reconnect re-sends the subscriptions once
- [ ] If re-sending a subscription fails, the failure is logged and surfaced — the agent is not left believing it is subscribed
- [ ] Unit tests cover re-subscription on a market-data drop, no re-subscription on an order-entry drop, and shared mode
- [ ] A Topology A smoke subscribes an agent, has the market drop its market-data session, and asserts the agent receives `MarketDataEvent`s again after the reconnect without re-subscribing itself
- [ ] F-003 R-10 and the F-004 reconnect section updated; the "subscriptions are not re-issued" limit removed
- [ ] `mvn -Djacoco.check.skip=true -DskipTests install` and `mvn -pl simulator-integration-test -am verify` pass with 0 new Checkstyle / ErrorProne / NullAway findings

## In Progress

_(empty)_

## Blocked

_(empty)_

## Done

See [BOARD-DONE.md](BOARD-DONE.md).

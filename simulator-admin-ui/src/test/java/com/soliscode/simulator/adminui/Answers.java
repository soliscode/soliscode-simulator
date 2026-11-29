/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.adminui;

/** What the stub orchestrator service answers in the plugin tests, as the real one does. */
final class Answers {

    static final String RUN_ID = "small-20261015-143005";
    static final String BUNDLES = """
            [ { "name": "broken", "valid": false, "problems": ["scenario.yaml: x", "deployment.yaml: y"],
                "scenarioId": null, "instruments": 0, "agents": 0, "launches": false },
              { "name": "small", "valid": true, "problems": [], "scenarioId": "small", "instruments": 2,
                "agents": 3, "launches": true } ]
            """;
    static final String RUNS = """
            [ { "runId": "%s", "bundle": "/b/small", "scenarioId": "small", "state": "RUNNING",
                "since": "2026-10-15T14:30:05Z", "runDirectory": "/r/%s", "marketLaunched": true,
                "marketPid": 4242, "orderEntryPort": 9880, "marketDataPort": 9881, "agents": 3,
                "failure": null } ]
            """.formatted(RUN_ID, RUN_ID);
    static final String FAILED_RUNS = RUNS.replace("\"RUNNING\"", "\"FAILED\"")
            .replace("\"failure\": null", "\"failure\": \"the market exited during the run, with status 137\"");
    static final String AGENTS = """
            [ { "agentId": "SIM_AGENT1", "population": "makers", "index": 0, "kind": "MarketMakerAgent",
                "state": "RUNNING", "fills": 53, "traded": 530, "failed": false },
              { "agentId": "SIM_AGENT2", "population": "noise", "index": 0, "kind": "NoiseAgent",
                "state": "FAILED", "fills": 16, "traded": 160, "failed": true } ]
            """;
    static final String LOG = """
            [ "starting", "VENUE_READY: order-entry-port=9880" ]
            """;

    private Answers() { }

    /** A stub that answers every read the data-source plugin makes. */
    static StubService serving() {
        return new StubService()
                .answer("GET /api/bundles", 200, BUNDLES)
                .answer("GET /api/runs", 200, RUNS)
                .answer("GET /api/runs/" + RUN_ID + "/agents", 200, AGENTS)
                .answer("GET /api/runs/" + RUN_ID + "/market-log?lines=100", 200, LOG);
    }
}

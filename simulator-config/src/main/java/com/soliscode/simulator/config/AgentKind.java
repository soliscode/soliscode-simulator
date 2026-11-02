package com.soliscode.simulator.config;

import org.jspecify.annotations.Nullable;

/** The agent kinds a scenario can name in a population's {@code kind}. */
public enum AgentKind {

    MARKET_MAKER("MarketMakerAgent"),
    MOMENTUM("MomentumAgent"),
    NOISE("NoiseAgent"),
    VALUE("ValueAgent"),
    RFQ_REQUESTER("RfqRequesterAgent"),
    RFQ_DEALER("RfqDealerAgent");

    private final String scenarioName;

    AgentKind(final String scenarioNameArg) {
        this.scenarioName = scenarioNameArg;
    }

    /** The name as written in a scenario file, which is the agent's class name. */
    public String scenarioName() {
        return scenarioName;
    }

    /** The kind a scenario file names, or {@code null} if it names none of them. */
    public static @Nullable AgentKind fromScenarioName(final String name) {
        for (final AgentKind kind : values()) {
            if (kind.scenarioName.equals(name)) {
                return kind;
            }
        }
        return null;
    }
}

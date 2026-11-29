/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.config;

import org.jspecify.annotations.Nullable;

/** The agent kinds a scenario can name in a population's {@code kind}. */
public enum AgentKind {

    /** Quotes both sides of the book around a reference price. */
    MARKET_MAKER("MarketMakerAgent"),
    /** Trades on the crossing of a short and a long moving average. */
    MOMENTUM("MomentumAgent"),
    /** Sends orders at random, in one instrument. */
    NOISE("NoiseAgent"),
    /** Trades on its estimate of fundamental value. */
    VALUE("ValueAgent"),
    /** Asks dealers for quotes, and trades on the best. */
    RFQ_REQUESTER("RfqRequesterAgent"),
    /** Answers requests for quotes. */
    RFQ_DEALER("RfqDealerAgent");

    private final String scenarioName;

    AgentKind(final String scenarioNameArg) {
        this.scenarioName = scenarioNameArg;
    }

    /**
     * The name as written in a scenario file, which is the agent's class name.
     *
     * @return the name, such as {@code MarketMakerAgent}
     */
    public String scenarioName() {
        return scenarioName;
    }

    /**
     * The kind a scenario file names, or {@code null} if it names none of them.
     *
     * @param name the population's {@code kind}, as written
     * @return the kind, or {@code null}
     */
    public static @Nullable AgentKind fromScenarioName(final String name) {
        for (final AgentKind kind : values()) {
            if (kind.scenarioName.equals(name)) {
                return kind;
            }
        }
        return null;
    }
}

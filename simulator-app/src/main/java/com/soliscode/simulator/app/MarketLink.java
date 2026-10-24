package com.soliscode.simulator.app;

import java.util.function.Consumer;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;

/**
 * A run's connection to the market: the source of each agent's
 * connector, and whatever those connectors share underneath.
 */
public interface MarketLink extends AutoCloseable {

    /**
     * Open an agent's sessions and return its connector, ready to trade.
     *
     * @param agent   the agent's id, which is also its session name
     * @param kernel  the kernel, for stamping inbound events
     * @param mailbox where the connector delivers the agent's events
     * @throws ScenarioRunException if a session cannot be established,
     *                              naming the session
     */
    MarketConnector open(AgentId agent, KernelHandle kernel, MailboxSink mailbox);

    /**
     * Be told, once, if the link stops working under every agent at once,
     * such as when its FIX runtime loses its media driver (T-0066). A run
     * that is told so ends, and fails with the reason. Links that cannot
     * fail that way tell nothing.
     */
    default void onLost(final Consumer<String> listener) {
        // Nothing to report.
    }

    /**
     * Wait until every session of the connectors the caller has
     * disconnected has closed: the market answered its {@code Logout},
     * or the link gave up on it. Nothing more reaches the agents'
     * mailboxes from those sessions after this returns (T-0077). A link
     * whose sessions close as they are disconnected returns at once.
     *
     * @return {@code true} if every one has closed
     */
    default boolean awaitDisconnected() {
        return true;
    }

    /** Release everything the link holds. Connectors are disconnected by the caller first. */
    @Override
    void close();
}

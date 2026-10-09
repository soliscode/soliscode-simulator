package com.soliscode.simulator.app;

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

    /** Release everything the link holds. Connectors are disconnected by the caller first. */
    @Override
    void close();
}

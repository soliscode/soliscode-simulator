/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app;

import java.util.function.Consumer;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.config.Deployment;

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
     * @return the agent's connector, its sessions established
     * @throws ScenarioRunException if a session cannot be established,
     *                              naming the session
     */
    MarketConnector open(AgentId agent, KernelHandle kernel, MailboxSink mailbox);

    /**
     * Open an agent's sessions in the protocols its deployment gives it
     * (T-0136, F-009 R-11). {@link ArtioMarketLink} speaks each. A link
     * that speaks only FIX 4.4, as a test's may, opens FIX 4.4 sessions as
     * {@link #open(AgentId, KernelHandle, MailboxSink)} does and refuses
     * any other protocol, so that the summary and the report never name a
     * protocol the sessions did not speak.
     *
     * @param agent     the agent's id, which is also its session name
     * @param protocols what the agent's sessions speak
     * @param kernel    the kernel, for stamping inbound events
     * @param mailbox   where the connector delivers the agent's events
     * @return the agent's connector, its sessions established
     * @throws UnsupportedOperationException if the link speaks only FIX
     *         4.4 and either protocol is another
     */
    default MarketConnector open(final AgentId agent, final Deployment.AgentProtocols protocols,
                                 final KernelHandle kernel, final MailboxSink mailbox) {
        if (!protocols.equals(Deployment.AgentProtocols.FIX_4_4)) {
            throw new UnsupportedOperationException("this market link speaks only FIX 4.4, with no settings, not "
                    + protocols + " for " + agent.value());
        }
        return open(agent, kernel, mailbox);
    }

    /**
     * Drop an agent's connection as a network fault would, for the drops
     * a scenario asks for (T-0131, F-008 R-15): every session of its
     * connector, with no {@code Logout}; the connector reconnects under
     * its policy. Called on the scheduler's thread.
     *
     * @param agent an agent whose connector this link opened
     * @return whether it dropped: false if the agent's connector was not
     *         {@code READY}, as while it reconnects, or this link opened
     *         none for it
     */
    boolean drop(AgentId agent);

    /**
     * Whether the connectors this link opens reconnect after a drop
     * ({@code simulator.connector.reconnect.enabled}, F-003 R-10). A run
     * whose scenario drops connections needs them to (T-0131).
     *
     * @return whether a dropped connector reconnects
     */
    boolean reconnects();

    /**
     * Be told, once, if the link stops working under every agent at once,
     * such as when its FIX runtime loses its media driver (T-0066). A run
     * that is told so ends, and fails with the reason. Links that cannot
     * fail that way tell nothing.
     *
     * @param listener given the reason the link stopped working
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

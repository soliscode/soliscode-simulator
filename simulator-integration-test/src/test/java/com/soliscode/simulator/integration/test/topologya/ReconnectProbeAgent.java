package com.soliscode.simulator.integration.test.topologya;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.Agent;
import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ConnectorNotReadyException;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.OrderType;
import com.soliscode.simulator.agent.api.SessionStateEvent;
import com.soliscode.simulator.agent.api.Side;
import com.soliscode.simulator.agent.api.TimeInForce;

/**
 * Agent for the reconnect smoke (T-0022). It reacts to the session-state
 * events the connector delivers, as an agent would in production:
 *
 * <ul>
 *   <li>on {@code DEGRADED} it tries to submit an order and records how
 *       that failed;</li>
 *   <li>on the {@code READY} that follows a {@code DEGRADED} it submits a
 *       resting LIMIT buy and records the id.</li>
 * </ul>
 *
 * <p>The market can lose an order sent in the moments after a logon,
 * without a reject (its {@code standalone-venue.md}, "After a logon";
 * T-0075), so the test can have the agent send it again ({@link
 * #resubmit}). Every id sent after the reconnect is recorded.</p>
 *
 * <p>It records every session state and execution report it is handed.
 * Handlers run on the kernel's drain thread; the recorded values are
 * read from the test thread.
 */
final class ReconnectProbeAgent extends Agent {

    private final MarketConnector connector;
    private final Order order;

    private final List<String> sessionStates = new CopyOnWriteArrayList<>();
    private final List<ExecutionReportEvent> reports = new CopyOnWriteArrayList<>();
    private volatile boolean degradedSeen;
    @Nullable private volatile ConnectorNotReadyException submitFailureWhileDegraded;
    @Nullable private volatile ClOrdId unexpectedlyAcceptedWhileDegraded;
    private final List<ClOrdId> ordersAfterReconnect = new CopyOnWriteArrayList<>();

    ReconnectProbeAgent(final AgentId idArg,
                        final MarketConnector connectorArg,
                        final String instrument,
                        final long quantity,
                        final long limitPriceTicks) {
        super(idArg);
        this.connector = Objects.requireNonNull(connectorArg, "connector");
        this.order = new Order(
                instrument, Side.BUY, OrderType.LIMIT, TimeInForce.DAY, quantity, limitPriceTicks, null);
    }

    /** Connector states delivered to the agent, in order. */
    List<String> sessionStates() {
        return List.copyOf(sessionStates);
    }

    List<ExecutionReportEvent> reports() {
        return List.copyOf(reports);
    }

    /** How the submit attempted on {@code DEGRADED} failed, or {@code null} if it has not yet. */
    @Nullable ConnectorNotReadyException submitFailureWhileDegraded() {
        return submitFailureWhileDegraded;
    }

    /** Set only if a submit on {@code DEGRADED} was wrongly accepted. */
    @Nullable ClOrdId unexpectedlyAcceptedWhileDegraded() {
        return unexpectedlyAcceptedWhileDegraded;
    }

    /** Ids of the orders submitted once the connector was {@code READY} again, the first first. */
    List<ClOrdId> ordersAfterReconnect() {
        return List.copyOf(ordersAfterReconnect);
    }

    /**
     * Send the post-reconnect order again, as a client should when the
     * market has not answered it. Called from the test thread; the
     * connector's sends are safe from any thread.
     */
    void resubmit() {
        ordersAfterReconnect.add(connector.submit(order));
    }

    @Override
    public void onSessionState(final SessionStateEvent e) {
        sessionStates.add(e.newState());
        if (MarketConnectorState.DEGRADED.name().equals(e.newState())) {
            degradedSeen = true;
            try {
                unexpectedlyAcceptedWhileDegraded = connector.submit(order);
            } catch (final ConnectorNotReadyException failure) {
                submitFailureWhileDegraded = failure;
            }
        } else if (MarketConnectorState.READY.name().equals(e.newState())
                && degradedSeen && ordersAfterReconnect.isEmpty()) {
            ordersAfterReconnect.add(connector.submit(order));
        }
    }

    @Override
    public void onExecutionReport(final ExecutionReportEvent e) {
        reports.add(e);
    }
}

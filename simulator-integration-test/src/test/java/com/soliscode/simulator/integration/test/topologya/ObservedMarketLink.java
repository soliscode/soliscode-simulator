/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.integration.test.topologya;

import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.function.Function;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.ExecutionReportEvent;
import com.soliscode.simulator.agent.api.KernelHandle;
import com.soliscode.simulator.agent.api.MailboxSink;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.OrderCancelRejectEvent;
import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.MarketLink;

/**
 * A link to the market, as the command line opens it, that a test can
 * watch (T-0077): it keeps every execution report and cancel
 * reject each agent's connector delivers, in the order delivered, so that a test whose
 * counts do not add up can say which reports it was given; and it says
 * when each agent holds its sessions, which is when {@link
 * ArtioMarketLink#open} returns the agent's connector, READY.
 */
final class ObservedMarketLink implements MarketLink {

    private final MarketLink delegate;
    private final Queue<String> reports;
    private final Consumer<AgentId> opened;

    private ObservedMarketLink(final MarketLink delegateArg, final Queue<String> reportsArg,
                               final Consumer<AgentId> openedArg) {
        this.delegate = Objects.requireNonNull(delegateArg, "delegate");
        this.reports = reportsArg;
        this.opened = openedArg;
    }

    /**
     * Links to the market as the command line does, each recording the
     * reports into {@code reports} and telling {@code opened} of each
     * agent whose sessions are open.
     */
    static Function<ArtioMarketLink.Address, MarketLink> observing(final Queue<String> reports,
                                                                   final Consumer<AgentId> opened) {
        return address -> new ObservedMarketLink(ArtioMarketLink.connect(address), reports, opened);
    }

    /** A queue to record reports into. */
    static Queue<String> newRecord() {
        return new ConcurrentLinkedQueue<>();
    }

    @Override
    public MarketConnector open(final AgentId agent, final KernelHandle kernel, final MailboxSink mailbox) {
        final MarketConnector connector = delegate.open(agent, kernel, (target, event) -> {
            if (event instanceof ExecutionReportEvent e) {
                reports.add(String.format("%s %s %s %s clOrdId=%s orig=%s last=%d@%d cum=%d leaves=%d%s",
                        target.value(), e.instrument(), e.side(), e.execType(), e.clOrdId(), e.origClOrdId(),
                        e.lastQty(), e.lastPriceTicks(), e.cumQty(), e.leavesQty(),
                        e.text() == null ? "" : " text=" + e.text()));
            } else if (event instanceof OrderCancelRejectEvent e) {
                reports.add(String.format("%s CANCEL_REJECT clOrdId=%s orig=%s reason=%d%s", target.value(),
                        e.clOrdId(), e.origClOrdId(), e.rejectReason(), e.text() == null ? "" : " text=" + e.text()));
            }
            mailbox.enqueue(target, event);
        });
        opened.accept(agent);
        return connector;
    }

    @Override
    public void onLost(final Consumer<String> listener) {
        delegate.onLost(listener);
    }

    @Override
    public boolean awaitDisconnected() {
        return delegate.awaitDisconnected();
    }

    @Override
    public boolean drop(final AgentId agent) {
        return delegate.drop(agent);
    }

    @Override
    public boolean reconnects() {
        return delegate.reconnects();
    }

    @Override
    public void close() {
        delegate.close();
    }
}

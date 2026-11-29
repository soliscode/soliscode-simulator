/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.report;

import java.util.List;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.DealerQuote;
import com.soliscode.simulator.agent.api.MarketConnector;
import com.soliscode.simulator.agent.api.MarketConnectorState;
import com.soliscode.simulator.agent.api.MarketDataSubscriptionRequest;
import com.soliscode.simulator.agent.api.Order;
import com.soliscode.simulator.agent.api.QuoteAcceptance;
import com.soliscode.simulator.agent.api.QuoteCounter;
import com.soliscode.simulator.agent.api.QuoteId;
import com.soliscode.simulator.agent.api.QuoteReqId;
import com.soliscode.simulator.agent.api.QuoteStatusReqId;
import com.soliscode.simulator.agent.api.ReplaceRequest;
import com.soliscode.simulator.agent.api.RfqRequest;

/** A connector that sends nothing and answers with ids of its own, or the ones a test sets. */
final class StubConnector implements MarketConnector {

    /** The id the next request or list is given, if set; then cleared. */
    @Nullable String nextRequest;
    /** The id the next acceptance is given, if set; then cleared. */
    @Nullable String nextAcceptance;
    private final AgentId id;
    private int next;

    StubConnector(final AgentId idArg) {
        this.id = idArg;
    }

    @Override
    public void connect() {
    }

    @Override
    public void disconnect() {
    }

    @Override
    public ClOrdId submit(final Order order) {
        throw new UnsupportedOperationException();
    }

    @Override
    public ClOrdId cancel(final CancelRequest request) {
        throw new UnsupportedOperationException();
    }

    @Override
    public ClOrdId replace(final ReplaceRequest request) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void subscribe(final MarketDataSubscriptionRequest request) {
    }

    @Override
    public QuoteReqId requestQuote(final RfqRequest request) {
        final String set = nextRequest;
        nextRequest = null;
        return new QuoteReqId(set != null ? set : id.value() + "-R" + ++next);
    }

    @Override
    public QuoteReqId requestQuoteList(final List<RfqRequest> lines) {
        final String set = nextRequest;
        nextRequest = null;
        return new QuoteReqId(set != null ? set : id.value() + "-L" + ++next);
    }

    @Override
    public ClOrdId acceptQuote(final QuoteAcceptance acceptance) {
        final String set = nextAcceptance;
        nextAcceptance = null;
        return new ClOrdId(set != null ? set : id.value() + "-A" + ++next);
    }

    @Override
    public void passQuote(final QuoteId quote, final String instrument) {
    }

    @Override
    public QuoteId sendQuote(final DealerQuote quote) {
        return new QuoteId(id.value() + "-Q" + ++next);
    }

    @Override
    public void withdrawQuote(final QuoteReqId request, final QuoteId quote, final String instrument) {
    }

    @Override
    public void declineRequest(final QuoteReqId request, final String instrument) {
    }

    @Override
    public ClOrdId counterQuote(final QuoteCounter counter) {
        return new ClOrdId(id.value() + "-K" + ++next);
    }

    @Override
    public ClOrdId acceptCounter(final QuoteId ownQuote, final String instrument, final long priceTicks) {
        return new ClOrdId(id.value() + "-KA" + ++next);
    }

    @Override
    public void declineCounter(final QuoteId ownQuote, final String instrument) {
    }

    @Override
    public MarketConnectorState state() {
        return MarketConnectorState.READY;
    }

    @Override
    public QuoteStatusReqId requestQuoteStatus(final String instrument) {
        return new QuoteStatusReqId("status-" + instrument);
    }

    @Override
    public AgentId agentId() {
        return id;
    }
}

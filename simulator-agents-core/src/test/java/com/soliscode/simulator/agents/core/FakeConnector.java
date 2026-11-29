/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.CancelRequest;
import com.soliscode.simulator.agent.api.ClOrdId;
import com.soliscode.simulator.agent.api.ConnectorNotReadyException;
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

/**
 * Capture-only {@link MarketConnector} for agent unit tests. Hands out
 * sequential ids, records every request, and can be switched to refuse
 * requests the way a connector that is not {@code READY} does.
 */
final class FakeConnector implements MarketConnector {

    private final AgentId agentId;
    private final List<Sent> sent = new ArrayList<>();
    private final List<MarketDataSubscriptionRequest> subscriptions = new ArrayList<>();
    private final List<RfqSent> rfq = new ArrayList<>();
    private MarketConnectorState state = MarketConnectorState.READY;
    private int nextId = 1;
    private boolean broken;
    private boolean refusing;

    FakeConnector() {
        this("AGENT");
    }

    FakeConnector(final String agentIdArg) {
        this.agentId = new AgentId(agentIdArg);
    }

    @Override
    public void connect() {
        state = MarketConnectorState.READY;
    }

    @Override
    public void disconnect() {
        state = MarketConnectorState.STOPPED;
    }

    @Override
    public ClOrdId submit(final Order order) {
        if (broken) {
            throw new IllegalStateException("connector bug");
        }
        final ClOrdId id = nextId();
        sent.add(new Sent(id, order, null, null));
        return id;
    }

    @Override
    public ClOrdId cancel(final CancelRequest request) {
        final ClOrdId id = nextId();
        sent.add(new Sent(id, null, request, null));
        return id;
    }

    @Override
    public ClOrdId replace(final ReplaceRequest request) {
        final ClOrdId id = nextId();
        sent.add(new Sent(id, null, null, request));
        return id;
    }

    @Override
    public void subscribe(final MarketDataSubscriptionRequest request) {
        requireReady();
        subscriptions.add(request);
    }

    @Override
    public QuoteReqId requestQuote(final RfqRequest request) {
        final QuoteReqId id = new QuoteReqId(nextId().value());
        rfq.add(new RfqSent(id.value(), "R", request));
        return id;
    }

    /** A list (T-0119), recorded as "RL" with its lines. */
    @Override
    public QuoteReqId requestQuoteList(final List<RfqRequest> lines) {
        final QuoteReqId id = new QuoteReqId(nextId().value());
        rfq.add(new RfqSent(id.value(), "RL", List.copyOf(lines)));
        return id;
    }

    @Override
    public ClOrdId acceptQuote(final QuoteAcceptance acceptance) {
        final ClOrdId id = nextId();
        rfq.add(new RfqSent(id.value(), "ACCEPT", acceptance));
        return id;
    }

    @Override
    public void passQuote(final QuoteId quote, final String instrument) {
        rfq.add(new RfqSent(nextId().value(), "PASS", quote));
    }

    @Override
    public QuoteId sendQuote(final DealerQuote quote) {
        final QuoteId id = new QuoteId(nextId().value());
        rfq.add(new RfqSent(id.value(), "S", quote));
        return id;
    }

    @Override
    public void withdrawQuote(final QuoteReqId request, final QuoteId quote, final String instrument) {
        rfq.add(new RfqSent(nextId().value(), "Z", quote));
    }

    @Override
    public void declineRequest(final QuoteReqId request, final String instrument) {
        rfq.add(new RfqSent(nextId().value(), "AG", request));
    }

    @Override
    public QuoteStatusReqId requestQuoteStatus(final String instrument) {
        final QuoteStatusReqId id = new QuoteStatusReqId(nextId().value());
        rfq.add(new RfqSent(id.value(), "a", instrument));
        return id;
    }

    /** A counter (T-0121), recorded as "COUNTER" with the {@link QuoteCounter}. */
    @Override
    public ClOrdId counterQuote(final QuoteCounter counter) {
        final ClOrdId id = nextId();
        rfq.add(new RfqSent(id.value(), "COUNTER", counter));
        return id;
    }

    /** A dealer's accept of a counter (T-0121), recorded as "ACCEPT_COUNTER" with an {@link AcceptedCounter}. */
    @Override
    public ClOrdId acceptCounter(final QuoteId ownQuote, final String instrument, final long priceTicks) {
        final ClOrdId id = nextId();
        rfq.add(new RfqSent(id.value(), "ACCEPT_COUNTER", new AcceptedCounter(ownQuote, priceTicks)));
        return id;
    }

    /** A dealer's decline of a counter (T-0121), recorded as "DECLINE_COUNTER" with its quote. */
    @Override
    public void declineCounter(final QuoteId ownQuote, final String instrument) {
        rfq.add(new RfqSent(nextId().value(), "DECLINE_COUNTER", ownQuote));
    }

    /** What a dealer's accept of a counter names. */
    record AcceptedCounter(QuoteId quote, long priceTicks) { }

    /** The RFQ messages sent, in order. */
    List<RfqSent> rfq() {
        return List.copyOf(rfq);
    }

    /** The RFQ messages of one kind: R, ACCEPT, PASS, S, Z or AG. */
    List<RfqSent> rfq(final String kind) {
        return rfq.stream().filter(r -> r.kind().equals(kind)).toList();
    }

    void clearRfq() {
        rfq.clear();
    }

    @Override
    public MarketConnectorState state() {
        return state;
    }

    @Override
    public AgentId agentId() {
        return agentId;
    }

    /** Make every later submit throw something no agent expects, as a bug would. */
    void breakSubmits() {
        this.broken = true;
    }

    /**
     * Refuse every request from now on as a connector does whose session has just dropped, while {@link #state}
     * still reports the state it was set to: the race between an agent's check and its send.
     */
    void refuseSends() {
        this.refusing = true;
    }

    void setState(final MarketConnectorState newState) {
        this.state = newState;
    }

    /** Everything sent, in order. */
    List<Sent> sent() {
        return List.copyOf(sent);
    }

    Sent last() {
        return sent.get(sent.size() - 1);
    }

    List<Order> orders() {
        return sent.stream().filter(s -> s.order() != null).map(Sent::order).toList();
    }

    List<CancelRequest> cancels() {
        return sent.stream().filter(s -> s.cancel() != null).map(Sent::cancel).toList();
    }

    List<ReplaceRequest> replaces() {
        return sent.stream().filter(s -> s.replace() != null).map(Sent::replace).toList();
    }

    List<MarketDataSubscriptionRequest> subscriptions() {
        return List.copyOf(subscriptions);
    }

    void clear() {
        sent.clear();
    }

    private ClOrdId nextId() {
        requireReady();
        return new ClOrdId("ID-" + nextId++);
    }

    private void requireReady() {
        if (state != MarketConnectorState.READY) {
            throw new ConnectorNotReadyException(state);
        }
        if (refusing) {
            throw new ConnectorNotReadyException(MarketConnectorState.DEGRADED);
        }
    }

    /** One request and the id the connector returned for it; exactly one of the three is set. */
    record Sent(ClOrdId id, @Nullable Order order, @Nullable CancelRequest cancel, @Nullable ReplaceRequest replace) { }

    /** One RFQ message, the id the connector gave it, and what was sent: the request record or the id named. */
    record RfqSent(String id, String kind, Object payload) { }
}

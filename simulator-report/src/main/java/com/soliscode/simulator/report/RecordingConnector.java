/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.report;

import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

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

/**
 * An agent's connector that tells the {@link RfqTape} of each RFQ call
 * the agent makes (#116): every call goes to the connector unchanged,
 * and once it has returned the tape is told, with the agent and the
 * simulated time; and of each status request it sends (T-0131), so that
 * a business reject of one is not taken for a request's; and of each list
 * a client sends (T-0119). A call that
 * throws is not told of. The tape is told
 * after the call so that this thread never waits for an Artio library's
 * lock while holding the tape's.
 */
final class RecordingConnector implements MarketConnector {

    private final MarketConnector delegate;
    private final RfqTape tape;
    private final LongSupplier clock;
    private final AgentId agent;

    RecordingConnector(final MarketConnector delegateArg, final RfqTape tapeArg, final LongSupplier clockArg) {
        this.delegate = Objects.requireNonNull(delegateArg, "delegate");
        this.tape = Objects.requireNonNull(tapeArg, "tape");
        this.clock = Objects.requireNonNull(clockArg, "clock");
        this.agent = delegateArg.agentId();
    }

    @Override
    public void connect() {
        delegate.connect();
    }

    @Override
    public void disconnect() {
        delegate.disconnect();
    }

    @Override
    public ClOrdId submit(final Order order) {
        return delegate.submit(order);
    }

    @Override
    public ClOrdId cancel(final CancelRequest request) {
        return delegate.cancel(request);
    }

    @Override
    public ClOrdId replace(final ReplaceRequest request) {
        return delegate.replace(request);
    }

    @Override
    public void subscribe(final MarketDataSubscriptionRequest request) {
        delegate.subscribe(request);
    }

    @Override
    public QuoteReqId requestQuote(final RfqRequest request) {
        final QuoteReqId id = delegate.requestQuote(request);
        tape.requested(agent, id, request, clock.getAsLong());
        return id;
    }

    @Override
    public QuoteReqId requestQuoteList(final List<RfqRequest> lines) {
        final QuoteReqId id = delegate.requestQuoteList(lines);
        tape.requestedList(agent, id, lines, clock.getAsLong());
        return id;
    }

    @Override
    public ClOrdId acceptQuote(final QuoteAcceptance acceptance) {
        final ClOrdId id = delegate.acceptQuote(acceptance);
        tape.accepted(agent, acceptance.quote(), id, clock.getAsLong());
        return id;
    }

    @Override
    public void passQuote(final QuoteId quote, final String instrument) {
        delegate.passQuote(quote, instrument);
        tape.passed(agent, quote, clock.getAsLong());
    }

    @Override
    public QuoteId sendQuote(final DealerQuote quote) {
        final QuoteId id = delegate.sendQuote(quote);
        tape.quoted(agent, quote, id, clock.getAsLong());
        return id;
    }

    @Override
    public void withdrawQuote(final QuoteReqId request, final QuoteId quote, final String instrument) {
        delegate.withdrawQuote(request, quote, instrument);
        tape.dealt(agent, instrument, quote, false, clock.getAsLong());
    }

    @Override
    public void declineRequest(final QuoteReqId request, final String instrument) {
        delegate.declineRequest(request, instrument);
        tape.dealt(agent, instrument, null, true, clock.getAsLong());
    }

    @Override
    public QuoteStatusReqId requestQuoteStatus(final String instrument) {
        final QuoteStatusReqId id = delegate.requestQuoteStatus(instrument);
        tape.statusAsked(agent, id, clock.getAsLong());
        return id;
    }

    /** A client's counter (T-0121): the tape claims its id for the request, as an acceptance's. */
    @Override
    public ClOrdId counterQuote(final QuoteCounter counter) {
        final ClOrdId id = delegate.counterQuote(counter);
        tape.countered(agent, counter.quote(), id, clock.getAsLong());
        return id;
    }

    /** A dealer's accept of a counter (T-0121). */
    @Override
    public ClOrdId acceptCounter(final QuoteId ownQuote, final String instrument, final long priceTicks) {
        final ClOrdId id = delegate.acceptCounter(ownQuote, instrument, priceTicks);
        tape.counterAnswered(agent, instrument, true, clock.getAsLong());
        return id;
    }

    /** A dealer's decline of a counter (T-0121). */
    @Override
    public void declineCounter(final QuoteId ownQuote, final String instrument) {
        delegate.declineCounter(ownQuote, instrument);
        tape.counterAnswered(agent, instrument, false, clock.getAsLong());
    }

    @Override
    public MarketConnectorState state() {
        return delegate.state();
    }

    @Override
    public AgentId agentId() {
        return agent;
    }
}

/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agent.api;

import java.util.List;

/**
 * The agent's only outbound surface to the market. One connector per
 * agent (F-003 R-01).
 *
 * <p>Outbound calls ({@link #submit}, {@link #cancel}, {@link #replace},
 * {@link #subscribe})
 * are synchronous-but-non-blocking — they encode the message and hand
 * off to the underlying transport without waiting for acknowledgement.
 * The agent receives execution reports, market data, and session-state
 * changes asynchronously via the kernel's per-agent mailbox (F-002).
 *
 * <p>Implementations are thread-safe with respect to concurrent calls
 * from the agent's drain thread (outbound) and the transport's I/O
 * thread (inbound).
 */
public interface MarketConnector {

    /**
     * Initiate session logon. Idempotent — calling while {@link #state()}
     * is already {@link MarketConnectorState#CONNECTING} or {@link
     * MarketConnectorState#READY} is a no-op.
     */
    void connect();

    /**
     * Initiate graceful disconnect (FIX Logout on each constituent
     * session). Idempotent — calling while {@link #state()} is already
     * {@link MarketConnectorState#STOPPING} or {@link
     * MarketConnectorState#STOPPED} is a no-op.
     */
    void disconnect();

    /**
     * Submit an order. Encodes a FIX {@code NewOrderSingle} (35=D) and
     * sends it on the agent's order-entry session.
     *
     * @param order the order to send
     * @return the generated {@link ClOrdId} the agent can correlate with
     *         subsequent {@link ExecutionReportEvent} deliveries.
     * @throws ConnectorNotReadyException if {@link #state()} is not
     *         {@link MarketConnectorState#READY}, or if the outbound
     *         buffer is full (back-pressure).
     */
    ClOrdId submit(Order order);

    /**
     * Submit a cancel request. Encodes a FIX {@code OrderCancelRequest}
     * (35=F) and sends it on the agent's order-entry session.
     *
     * @param request the order to cancel
     * @return the generated {@link ClOrdId} of the cancel request itself.
     * @throws ConnectorNotReadyException if {@link #state()} is not
     *         {@link MarketConnectorState#READY}.
     */
    ClOrdId cancel(CancelRequest request);

    /**
     * Submit a cancel-replace request amending a working order's
     * quantity and/or price. Encodes a FIX {@code
     * OrderCancelReplaceRequest} (35=G) and sends it on the agent's
     * order-entry session.
     *
     * <p>The market answers with an {@link ExecutionReportEvent} of
     * {@link ExecType#REPLACED} carrying the returned id as its {@code
     * clOrdId} and the original as its {@code origClOrdId}, or with an
     * {@link OrderCancelRejectEvent} if it refuses.
     *
     * @param request the order to amend and its new terms
     * @return the generated {@link ClOrdId} of the replacement, which
     *         identifies the order once the replace is accepted.
     * @throws ConnectorNotReadyException if {@link #state()} is not
     *         {@link MarketConnectorState#READY}, or if the outbound
     *         buffer is full (back-pressure).
     */
    ClOrdId replace(ReplaceRequest request);

    /**
     * Subscribe to market data. Encodes a FIX {@code MarketDataRequest}
     * (35=V) and sends it on the agent's market-data session.
     *
     * <p>Returning normally means the request was sent, not that the
     * subscription is in effect. The connector keeps the subscription
     * alive from then on: it re-sends the request if no market data
     * arrives, and restores it after a reconnect. If it cannot be
     * established, the agent receives a {@link
     * MarketDataSubscriptionFailedEvent}.
     *
     * @param request the instruments and the kind of data
     * @throws ConnectorNotReadyException if {@link #state()} is not
     *         {@link MarketConnectorState#READY}.
     */
    void subscribe(MarketDataSubscriptionRequest request);

    /**
     * Ask dealers for quotes (T-0087). Encodes a FIX {@code QuoteRequest}
     * (35=R) and sends it on the agent's order-entry session.
     *
     * @param request the instrument, side, size, dealers and window
     * @return the request's id, which the market's messages about it carry
     * @throws ConnectorNotReadyException if not {@link MarketConnectorState#READY}, or under back-pressure
     */
    QuoteReqId requestQuote(RfqRequest request);

    /**
     * Ask dealers for quotes on a list of securities in one request
     * (T-0119): a FIX {@code QuoteRequest} (35=R) with a {@code
     * NoRelatedSym} entry for each line, in order, each line quoted,
     * accepted and passed on as a request of its own. The market's
     * messages about a line carry the list's id and the line's instrument.
     *
     * <p>A connector that cannot send a list throws {@link
     * UnsupportedOperationException}; the default does.
     *
     * @param lines two or more, each a different instrument
     * @return the list's id
     * @throws IllegalArgumentException   if there are fewer than two lines, or an instrument is on two
     * @throws ConnectorNotReadyException if not {@link MarketConnectorState#READY}, or under back-pressure
     */
    default QuoteReqId requestQuoteList(final List<RfqRequest> lines) {
        throw new UnsupportedOperationException("this connector sends no RFQ list");
    }

    /**
     * Accept a quote shown (T-0087): a FIX {@code QuoteResponse} (35=AJ),
     * {@code QuoteRespType} 1, naming the market's quote.
     *
     * @param acceptance the quote shown and the side and size to take
     * @return the acceptance's {@code QuoteRespID}, under which the fill comes as {@code ClOrdID}
     * @throws ConnectorNotReadyException if not {@link MarketConnectorState#READY}, or under back-pressure
     */
    ClOrdId acceptQuote(QuoteAcceptance acceptance);

    /**
     * Pass on a quote shown, ending its request (T-0087): a FIX {@code
     * QuoteResponse} (35=AJ), {@code QuoteRespType} 6, naming the market's quote.
     *
     * @param quote      the market's id of the quote shown
     * @param instrument the quote's instrument
     * @throws ConnectorNotReadyException if not {@link MarketConnectorState#READY}, or under back-pressure
     */
    void passQuote(QuoteId quote, String instrument);

    /**
     * Quote, or revise a quote, in answer to an invitation (T-0087): a
     * FIX {@code Quote} (35=S) under a new {@code QuoteID}.
     *
     * @param quote the quote, answering the market's id of the invitation
     * @return the quote's id, under which a fill of it comes as {@code ClOrdID}
     * @throws ConnectorNotReadyException if not {@link MarketConnectorState#READY}, or under back-pressure
     */
    QuoteId sendQuote(DealerQuote quote);

    /**
     * Withdraw a quote (T-0087): a FIX {@code QuoteCancel} (35=Z), {@code
     * QuoteCancelType} 1, Cancel for Symbol, naming the instrument and the quote.
     *
     * @param request    the market's id of the invitation the quote answered
     * @param quote      the dealer's own id of the quote
     * @param instrument the quote's instrument
     * @throws ConnectorNotReadyException if not {@link MarketConnectorState#READY}, or under back-pressure
     */
    void withdrawQuote(QuoteReqId request, QuoteId quote, String instrument);

    /**
     * Decline an invitation (T-0087): a FIX {@code QuoteRequestReject}
     * (35=AG), {@code QuoteRequestRejectReason} 10, Pass.
     *
     * @param request    the market's id of the invitation
     * @param instrument the instrument it asks about
     * @throws ConnectorNotReadyException if not {@link MarketConnectorState#READY}, or under back-pressure
     */
    void declineRequest(QuoteReqId request, String instrument);

    /**
     * Ask where everything of the session's in an instrument stands
     * (T-0131, F-003 R-24): a FIX {@code QuoteStatusRequest} (35=a) naming
     * the instrument and no quote, {@code SubscriptionRequestType} 0.
     *
     * @param instrument the instrument's symbol
     * @return the request's id, which each report of the answer carries back
     * @throws ConnectorNotReadyException if not {@link MarketConnectorState#READY}, or under back-pressure
     */
    QuoteStatusReqId requestQuoteStatus(String instrument);

    /**
     * Counter a quote shown (T-0121, F-003 R-29): a FIX {@code
     * QuoteResponse} (35=AJ), {@code QuoteRespType} 2, naming the market's
     * quote, with the side, the size and the counter's {@code Price}. A
     * connector that takes no counters throws {@link
     * UnsupportedOperationException}; the default does.
     *
     * @param counter the quote shown, and the side, size and price of the counter
     * @return the counter's {@code QuoteRespID}, under which its fill comes as {@code ClOrdID} if it is accepted
     * @throws ConnectorNotReadyException if not {@link MarketConnectorState#READY}, or under back-pressure
     */
    default ClOrdId counterQuote(final QuoteCounter counter) {
        throw new UnsupportedOperationException("this connector sends no counter");
    }

    /**
     * Accept a counter on one of the dealer's own quotes (T-0121): a FIX
     * {@code QuoteResponse} (35=AJ), {@code QuoteRespType} 1, naming its
     * quote, at the counter's price. The fill comes under the quote's id.
     *
     * @param ownQuote   the dealer's own id of the quote countered
     * @param instrument the quote's instrument
     * @param priceTicks the counter's price, in ticks
     * @return the accept's {@code QuoteRespID}
     * @throws ConnectorNotReadyException if not {@link MarketConnectorState#READY}, or under back-pressure
     */
    default ClOrdId acceptCounter(final QuoteId ownQuote, final String instrument, final long priceTicks) {
        throw new UnsupportedOperationException("this connector answers no counter");
    }

    /**
     * Decline a counter on one of the dealer's own quotes (T-0121): a FIX
     * {@code QuoteResponse} (35=AJ), {@code QuoteRespType} 6, Pass, naming
     * its quote, which stands.
     *
     * @param ownQuote   the dealer's own id of the quote countered
     * @param instrument the quote's instrument
     * @throws ConnectorNotReadyException if not {@link MarketConnectorState#READY}, or under back-pressure
     */
    default void declineCounter(final QuoteId ownQuote, final String instrument) {
        throw new UnsupportedOperationException("this connector answers no counter");
    }

    /**
     * Current aggregate state.
     *
     * @return the connector's state now
     */
    MarketConnectorState state();

    /**
     * The agent this connector serves.
     *
     * @return the agent's id
     */
    AgentId agentId();
}

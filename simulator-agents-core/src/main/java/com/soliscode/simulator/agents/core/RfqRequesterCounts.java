/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.agents.core;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import com.soliscode.simulator.agent.api.AgentId;
import com.soliscode.simulator.agent.api.MarketConnector;

/**
 * The counts an {@link RfqRequesterAgent} keeps of what it sent and what came of it (T-0087 on), kept apart
 * from its logic. The agent's handlers alone add to them, and any thread may read them (T-0155). Outside the
 * package the getters are the requester's own: this base is not public.
 */
abstract class RfqRequesterCounts extends TradingAgent {

    final AtomicLong requestsSent = new AtomicLong();
    final AtomicLong requestsRefused = new AtomicLong();
    final AtomicLong requestsQuoted = new AtomicLong();
    final AtomicLong quotesShown = new AtomicLong();
    final AtomicLong acceptancesSent = new AtomicLong();
    final AtomicLong traded = new AtomicLong();
    final AtomicLong acceptancesRefused = new AtomicLong();
    final AtomicLong passed = new AtomicLong();
    final AtomicLong endedByMarket = new AtomicLong();
    final AtomicLong forgotten = new AtomicLong();
    final AtomicLong invitationsDeclined = new AtomicLong();
    final AtomicLong statusRequests = new AtomicLong();
    final AtomicLong statusRefused = new AtomicLong();
    final AtomicLong requestsRecovered = new AtomicLong();
    final AtomicLong requestsLost = new AtomicLong();
    final AtomicLong listsSent = new AtomicLong();
    final AtomicLong listLinesSent = new AtomicLong();
    final AtomicLong listLinesRefused = new AtomicLong();
    final AtomicLong listLinesQuoted = new AtomicLong();
    final AtomicLong listQuotesShown = new AtomicLong();
    final AtomicLong listAcceptancesSent = new AtomicLong();
    final AtomicLong listLinesTraded = new AtomicLong();
    final AtomicLong listAcceptancesRefused = new AtomicLong();
    final AtomicLong listLinesPassed = new AtomicLong();
    final AtomicLong listLinesEndedByMarket = new AtomicLong();
    final AtomicLong listLinesForgotten = new AtomicLong();
    final AtomicLong dealersNamed = new AtomicLong();
    final AtomicLong listDealersNamed = new AtomicLong();
    final AtomicLong twoWaySent = new AtomicLong();
    final AtomicLong windowsAsked = new AtomicLong();
    final AtomicLong quotesExpired = new AtomicLong();
    final AtomicLong twoWayTraded = new AtomicLong();
    final AtomicLong countersSent = new AtomicLong();
    final AtomicLong listCountersSent = new AtomicLong();
    final AtomicLong countersAccepted = new AtomicLong();
    final AtomicLong countersRequoted = new AtomicLong();
    final AtomicLong countersDeclined = new AtomicLong();
    final AtomicLong countersRefused = new AtomicLong();
    final AtomicLong requotesTraded = new AtomicLong();

    RfqRequesterCounts(final AgentId idArg, final MarketConnector connectorArg, final List<String> instrumentsArg) {
        super(idArg, connectorArg, instrumentsArg);
    }

    /** Adds one to a list's line's count if {@code line}, or else to a single request's. */
    static void count(final boolean line, final AtomicLong lineCount, final AtomicLong singleCount) {
        (line ? lineCount : singleCount).incrementAndGet();
    }

    /** {@return requests sent} */
    public final long requestsSent() {
        return requestsSent.get();
    }

    /** {@return requests the market refused ({@code QuoteRequestReject})} */
    public final long requestsRefused() {
        return requestsRefused.get();
    }

    /** {@return requests shown at least one quote} */
    public final long requestsQuoted() {
        return requestsQuoted.get();
    }

    /** {@return quotes shown, over every request} */
    public final long quotesShown() {
        return quotesShown.get();
    }

    /** {@return acceptances sent} */
    public final long acceptancesSent() {
        return acceptancesSent.get();
    }

    /** {@return requests that traded} */
    public final long traded() {
        return traded.get();
    }

    /** {@return acceptances the market refused} */
    public final long acceptancesRefused() {
        return acceptancesRefused.get();
    }

    /** {@return requests it passed on} */
    public final long passed() {
        return passed.get();
    }

    /** {@return requests the market ended without a trade: expired, every dealer passed, ended by the market} */
    public final long endedByMarket() {
        return endedByMarket.get();
    }

    /** {@return requests forgotten after its timeout} */
    public final long forgotten() {
        return forgotten.get();
    }

    /** {@return invitations to quote it declined: a requester does not quote} */
    public final long invitationsDeclined() {
        return invitationsDeclined.get();
    }

    /** {@return status requests sent after a reconnect of order entry (T-0131, F-005 R-18)} */
    public final long statusRequests() {
        return statusRequests.get();
    }

    /** {@return status requests refused: by the market (5, a business reject), or not sent by the connector} */
    public final long statusRefused() {
        return statusRefused.get();
    }

    /** {@return requests the market reported open after a reconnect, and that it took up} */
    public final long requestsRecovered() {
        return requestsRecovered.get();
    }

    /** {@return requests ended after a reconnect because the market did not report them open, or would not say} */
    public final long requestsLost() {
        return requestsLost.get();
    }

    /** {@return lists sent (T-0119)} */
    public final long listsSent() {
        return listsSent.get();
    }

    /** {@return lines sent on its lists} Its single requests' counts above count no line. */
    public final long listLinesSent() {
        return listLinesSent.get();
    }

    /** {@return lines the market refused} */
    public final long listLinesRefused() {
        return listLinesRefused.get();
    }

    /** {@return lines shown at least one quote} */
    public final long listLinesQuoted() {
        return listLinesQuoted.get();
    }

    /** {@return quotes shown, over every line} */
    public final long listQuotesShown() {
        return listQuotesShown.get();
    }

    /** {@return acceptances sent on lines} */
    public final long listAcceptancesSent() {
        return listAcceptancesSent.get();
    }

    /** {@return lines that traded} */
    public final long listLinesTraded() {
        return listLinesTraded.get();
    }

    /** {@return acceptances on lines the market refused} */
    public final long listAcceptancesRefused() {
        return listAcceptancesRefused.get();
    }

    /** {@return lines it passed on} */
    public final long listLinesPassed() {
        return listLinesPassed.get();
    }

    /** {@return lines the market ended without a trade} */
    public final long listLinesEndedByMarket() {
        return listLinesEndedByMarket.get();
    }

    /** {@return lines forgotten after the timeout} */
    public final long listLinesForgotten() {
        return listLinesForgotten.get();
    }

    /** {@return dealers named over its single requests (T-0122): the sum of each request's} */
    public final long dealersNamed() {
        return dealersNamed.get();
    }

    /** {@return dealers named over its lists, a list counted once} */
    public final long listDealersNamed() {
        return listDealersNamed.get();
    }

    /** {@return single requests it asked two-way (T-0124): among {@link #requestsSent()}} */
    public final long twoWaySent() {
        return twoWaySent.get();
    }

    /** {@return single requests and list lines it sent with a window (T-0129, F-005 R-24)} */
    public final long windowsAsked() {
        return windowsAsked.get();
    }

    /** {@return quotes shown to it, live, that the market said expired (T-0129)} */
    public final long quotesExpired() {
        return quotesExpired.get();
    }

    /** {@return two-way requests that traded: among {@link #traded()}} */
    public final long twoWayTraded() {
        return twoWayTraded.get();
    }

    /** {@return counters sent (T-0121, F-005 R-22), on single requests and lines} */
    public final long countersSent() {
        return countersSent.get();
    }

    /** {@return counters sent on lines, among {@link #countersSent()}} */
    public final long listCountersSent() {
        return listCountersSent.get();
    }

    /** {@return counters the dealer accepted: filled at the counter's price} */
    public final long countersAccepted() {
        return countersAccepted.get();
    }

    /** {@return counters the dealer answered with a new quote} */
    public final long countersRequoted() {
        return countersRequoted.get();
    }

    /** {@return counters ended with the quote standing: declined, or the dealer's window passed} */
    public final long countersDeclined() {
        return countersDeclined.get();
    }

    /** {@return counters refused by the market, or whose quote went without a re-quote} */
    public final long countersRefused() {
        return countersRefused.get();
    }

    /** {@return re-quotes it traded} */
    public final long requotesTraded() {
        return requotesTraded.get();
    }
}

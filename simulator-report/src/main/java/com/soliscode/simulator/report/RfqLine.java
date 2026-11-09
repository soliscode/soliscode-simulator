package com.soliscode.simulator.report;

import java.util.List;
import java.util.Objects;

/**
 * One instrument's RFQ figures over one period (#116, F-010 R-08). An
 * outcome is counted in the period its request was settled in; {@code
 * open} is as of the period's end. A mean the period gave nothing to
 * measure is {@code NaN}.
 *
 * @param symbol             the instrument
 * @param sent               requests the clients sent
 * @param refused            requests refused by the market
 * @param traded             requests traded on the client's acceptance
 * @param passed             requests the client passed on
 * @param expired            requests the market ended without a trade
 * @param forgotten          requests still open when the client asked again
 * @param open               requests sent and not yet settled
 * @param quoted             settled requests, other than refused, shown at
 *                           least one quote
 * @param quotesShown        quotes shown to the clients, revisions included
 * @param drew               settled requests other than refused, by the
 *                           quotes they drew: 0 to 4, and 5 or more
 * @param drawnQuotes        the quotes those requests drew, in all
 * @param accepted           acceptances the clients sent
 * @param acceptancesRefused acceptances the market refused
 * @param invitations        invitations to dealers
 * @param dealerQuoted       invitations a dealer quoted
 * @param dealerDeclined     invitations a dealer declined
 * @param revisions          quotes sent for an invitation already quoted
 * @param withdrawals        quotes withdrawn
 * @param quotedToValueBps   the mean distance of a quote shown from value,
 *                           on the dealer's side, in bp of the value
 * @param tradedToValueBps   the same for an RFQ fill to a client
 * @param rfqVolume          quantity traded by RFQ, from the clients' fills
 * @param requestsRecovered  clients' requests open at a reconnect that an
 *                           answer said were still open (T-0131)
 * @param requestsLost       clients' requests open at a reconnect that no
 *                           answer said were, within its wait
 * @param quotesRecovered    dealers' quotes live at a reconnect that an
 *                           answer said were still live
 * @param quotesLost         dealers' quotes live at a reconnect that an
 *                           answer said were not, the dealer withdrew, or
 *                           no answer named within its wait
 */
public record RfqLine(String symbol, long sent, long refused, long traded, long passed, long expired,
                      long forgotten, long open, long quoted, long quotesShown, List<Long> drew, long drawnQuotes,
                      long accepted, long acceptancesRefused, long invitations, long dealerQuoted,
                      long dealerDeclined, long revisions, long withdrawals, double quotedToValueBps,
                      double tradedToValueBps, long rfqVolume, long requestsRecovered, long requestsLost,
                      long quotesRecovered, long quotesLost) {

    /** How many counts {@link #drew} has: 0 to 4 quotes, and 5 or more. */
    public static final int DREW_BUCKETS = 6;

    public RfqLine {
        Objects.requireNonNull(symbol, "symbol");
        drew = List.copyOf(drew);
        if (drew.size() != DREW_BUCKETS) {
            throw new IllegalArgumentException("drew needs " + DREW_BUCKETS + " counts, had " + drew.size());
        }
    }

    /** Settled requests other than refused: those {@link #drew} counts. */
    public long settledAnswered() {
        return traded + passed + expired + forgotten;
    }

    /** The mean of the quotes each settled request, other than refused, drew; {@code NaN} if none settled. */
    public double quotesPerRequest() {
        final long n = settledAnswered();
        return n == 0L ? Double.NaN : (double) drawnQuotes / n;
    }

    /** Traded over quoted; {@code NaN} if none was quoted. */
    public double hitRatio() {
        return quoted == 0L ? Double.NaN : (double) traded / quoted;
    }
}

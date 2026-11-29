/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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
 * @param open               single requests sent and not yet settled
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
 * @param lists              the lists' lines in the instrument, counted apart
 *                           from the single requests, which the counts above
 *                           from {@code sent} to {@code tradedToValueBps}
 *                           are of (T-0119); {@code rfqVolume}, the recoveries
 *                           and the dealers' counts take in lines too
 * @param twoWay             the single requests asked two-way, among those
 *                           counted above (T-0124); from T-0124 {@code
 *                           quotedToValueBps} and {@code tradedToValueBps}
 *                           are of one-way requests only
 * @param counters           the clients' counters on the instrument's single
 *                           requests and lines, and the dealers' answers (T-0121)
 * @param covers             the clients' trades that had a cover, and its
 *                           distance from the trade (T-0123)
 * @param timers             the requests and lines sent with a window, how
 *                           they ended, and the dealers' quotes sent with a
 *                           life (T-0129)
 */
public record RfqLine(String symbol, long sent, long refused, long traded, long passed, long expired,
                      long forgotten, long open, long quoted, long quotesShown, List<Long> drew, long drawnQuotes,
                      long accepted, long acceptancesRefused, long invitations, long dealerQuoted,
                      long dealerDeclined, long revisions, long withdrawals, double quotedToValueBps,
                      double tradedToValueBps, long rfqVolume, long requestsRecovered, long requestsLost,
                      long quotesRecovered, long quotesLost, Lists lists, TwoWay twoWay, Counters counters,
                      Covers covers, Timers timers) {

    /** How many counts {@link #drew} has: 0 to 4 quotes, and 5 or more. */
    public static final int DREW_BUCKETS = 6;

    /**
     * Copies the counts and checks that every part is given.
     *
     * @throws IllegalArgumentException if {@code drew} does not have {@link #DREW_BUCKETS} counts
     */
    public RfqLine {
        Objects.requireNonNull(symbol, "symbol");
        Objects.requireNonNull(lists, "lists");
        Objects.requireNonNull(twoWay, "twoWay");
        Objects.requireNonNull(counters, "counters");
        Objects.requireNonNull(covers, "covers");
        Objects.requireNonNull(timers, "timers");
        drew = List.copyOf(drew);
        if (drew.size() != DREW_BUCKETS) {
            throw new IllegalArgumentException("drew needs " + DREW_BUCKETS + " counts, had " + drew.size());
        }
    }

    /**
     * An instrument's figures with no timer (T-0123's fields).
     *
     * @param symbolArg             the instrument
     * @param sentArg               requests the clients sent
     * @param refusedArg            requests refused by the market
     * @param tradedArg             requests traded on the client's acceptance
     * @param passedArg             requests the client passed on
     * @param expiredArg            requests the market ended without a trade
     * @param forgottenArg          requests still open when the client asked again
     * @param openArg               single requests sent and not yet settled
     * @param quotedArg             settled requests, other than refused, shown a quote
     * @param quotesShownArg        quotes shown to the clients, revisions included
     * @param drewArg               settled requests by the quotes they drew
     * @param drawnQuotesArg        the quotes those requests drew, in all
     * @param acceptedArg           acceptances the clients sent
     * @param acceptancesRefusedArg acceptances the market refused
     * @param invitationsArg        invitations to dealers
     * @param dealerQuotedArg       invitations a dealer quoted
     * @param dealerDeclinedArg     invitations a dealer declined
     * @param revisionsArg          quotes sent for an invitation already quoted
     * @param withdrawalsArg        quotes withdrawn
     * @param quotedToValueBpsArg   the mean distance of a quote shown from value, in bp
     * @param tradedToValueBpsArg   the same for an RFQ fill to a client
     * @param rfqVolumeArg          quantity traded by RFQ
     * @param requestsRecoveredArg  requests open at a reconnect found still open
     * @param requestsLostArg       requests open at a reconnect not found open
     * @param quotesRecoveredArg    quotes live at a reconnect found still live
     * @param quotesLostArg         quotes live at a reconnect found not live
     * @param listsArg              the lists' lines in the instrument
     * @param twoWayArg             the single requests asked two-way
     * @param countersArg           the clients' counters and the dealers' answers
     * @param coversArg             the clients' trades that had a cover
     */
    public RfqLine(final String symbolArg, final long sentArg, final long refusedArg, final long tradedArg,
                   final long passedArg, final long expiredArg, final long forgottenArg, final long openArg,
                   final long quotedArg, final long quotesShownArg, final List<Long> drewArg,
                   final long drawnQuotesArg, final long acceptedArg, final long acceptancesRefusedArg,
                   final long invitationsArg, final long dealerQuotedArg, final long dealerDeclinedArg,
                   final long revisionsArg, final long withdrawalsArg, final double quotedToValueBpsArg,
                   final double tradedToValueBpsArg, final long rfqVolumeArg, final long requestsRecoveredArg,
                   final long requestsLostArg, final long quotesRecoveredArg, final long quotesLostArg,
                   final Lists listsArg, final TwoWay twoWayArg, final Counters countersArg,
                   final Covers coversArg) {
        this(symbolArg, sentArg, refusedArg, tradedArg, passedArg, expiredArg, forgottenArg, openArg, quotedArg,
                quotesShownArg, drewArg, drawnQuotesArg, acceptedArg, acceptancesRefusedArg, invitationsArg,
                dealerQuotedArg, dealerDeclinedArg, revisionsArg, withdrawalsArg, quotedToValueBpsArg,
                tradedToValueBpsArg, rfqVolumeArg, requestsRecoveredArg, requestsLostArg, quotesRecoveredArg,
                quotesLostArg, listsArg, twoWayArg, countersArg, coversArg, Timers.NONE);
    }

    /**
     * An instrument's figures with no cover measured (T-0121's fields).
     *
     * @param symbolArg             the instrument
     * @param sentArg               requests the clients sent
     * @param refusedArg            requests refused by the market
     * @param tradedArg             requests traded on the client's acceptance
     * @param passedArg             requests the client passed on
     * @param expiredArg            requests the market ended without a trade
     * @param forgottenArg          requests still open when the client asked again
     * @param openArg               single requests sent and not yet settled
     * @param quotedArg             settled requests, other than refused, shown a quote
     * @param quotesShownArg        quotes shown to the clients, revisions included
     * @param drewArg               settled requests by the quotes they drew
     * @param drawnQuotesArg        the quotes those requests drew, in all
     * @param acceptedArg           acceptances the clients sent
     * @param acceptancesRefusedArg acceptances the market refused
     * @param invitationsArg        invitations to dealers
     * @param dealerQuotedArg       invitations a dealer quoted
     * @param dealerDeclinedArg     invitations a dealer declined
     * @param revisionsArg          quotes sent for an invitation already quoted
     * @param withdrawalsArg        quotes withdrawn
     * @param quotedToValueBpsArg   the mean distance of a quote shown from value, in bp
     * @param tradedToValueBpsArg   the same for an RFQ fill to a client
     * @param rfqVolumeArg          quantity traded by RFQ
     * @param requestsRecoveredArg  requests open at a reconnect found still open
     * @param requestsLostArg       requests open at a reconnect not found open
     * @param quotesRecoveredArg    quotes live at a reconnect found still live
     * @param quotesLostArg         quotes live at a reconnect found not live
     * @param listsArg              the lists' lines in the instrument
     * @param twoWayArg             the single requests asked two-way
     * @param countersArg           the clients' counters and the dealers' answers
     */
    public RfqLine(final String symbolArg, final long sentArg, final long refusedArg, final long tradedArg,
                   final long passedArg, final long expiredArg, final long forgottenArg, final long openArg,
                   final long quotedArg, final long quotesShownArg, final List<Long> drewArg,
                   final long drawnQuotesArg, final long acceptedArg, final long acceptancesRefusedArg,
                   final long invitationsArg, final long dealerQuotedArg, final long dealerDeclinedArg,
                   final long revisionsArg, final long withdrawalsArg, final double quotedToValueBpsArg,
                   final double tradedToValueBpsArg, final long rfqVolumeArg, final long requestsRecoveredArg,
                   final long requestsLostArg, final long quotesRecoveredArg, final long quotesLostArg,
                   final Lists listsArg, final TwoWay twoWayArg, final Counters countersArg) {
        this(symbolArg, sentArg, refusedArg, tradedArg, passedArg, expiredArg, forgottenArg, openArg, quotedArg,
                quotesShownArg, drewArg, drawnQuotesArg, acceptedArg, acceptancesRefusedArg, invitationsArg,
                dealerQuotedArg, dealerDeclinedArg, revisionsArg, withdrawalsArg, quotedToValueBpsArg,
                tradedToValueBpsArg, rfqVolumeArg, requestsRecoveredArg, requestsLostArg, quotesRecoveredArg,
                quotesLostArg, listsArg, twoWayArg, countersArg, Covers.NONE);
    }

    /**
     * An instrument's figures with no counter among them (T-0124's fields).
     *
     * @param symbolArg             the instrument
     * @param sentArg               requests the clients sent
     * @param refusedArg            requests refused by the market
     * @param tradedArg             requests traded on the client's acceptance
     * @param passedArg             requests the client passed on
     * @param expiredArg            requests the market ended without a trade
     * @param forgottenArg          requests still open when the client asked again
     * @param openArg               single requests sent and not yet settled
     * @param quotedArg             settled requests, other than refused, shown a quote
     * @param quotesShownArg        quotes shown to the clients, revisions included
     * @param drewArg               settled requests by the quotes they drew
     * @param drawnQuotesArg        the quotes those requests drew, in all
     * @param acceptedArg           acceptances the clients sent
     * @param acceptancesRefusedArg acceptances the market refused
     * @param invitationsArg        invitations to dealers
     * @param dealerQuotedArg       invitations a dealer quoted
     * @param dealerDeclinedArg     invitations a dealer declined
     * @param revisionsArg          quotes sent for an invitation already quoted
     * @param withdrawalsArg        quotes withdrawn
     * @param quotedToValueBpsArg   the mean distance of a quote shown from value, in bp
     * @param tradedToValueBpsArg   the same for an RFQ fill to a client
     * @param rfqVolumeArg          quantity traded by RFQ
     * @param requestsRecoveredArg  requests open at a reconnect found still open
     * @param requestsLostArg       requests open at a reconnect not found open
     * @param quotesRecoveredArg    quotes live at a reconnect found still live
     * @param quotesLostArg         quotes live at a reconnect found not live
     * @param listsArg              the lists' lines in the instrument
     * @param twoWayArg             the single requests asked two-way
     */
    public RfqLine(final String symbolArg, final long sentArg, final long refusedArg, final long tradedArg,
                   final long passedArg, final long expiredArg, final long forgottenArg, final long openArg,
                   final long quotedArg, final long quotesShownArg, final List<Long> drewArg,
                   final long drawnQuotesArg, final long acceptedArg, final long acceptancesRefusedArg,
                   final long invitationsArg, final long dealerQuotedArg, final long dealerDeclinedArg,
                   final long revisionsArg, final long withdrawalsArg, final double quotedToValueBpsArg,
                   final double tradedToValueBpsArg, final long rfqVolumeArg, final long requestsRecoveredArg,
                   final long requestsLostArg, final long quotesRecoveredArg, final long quotesLostArg,
                   final Lists listsArg, final TwoWay twoWayArg) {
        this(symbolArg, sentArg, refusedArg, tradedArg, passedArg, expiredArg, forgottenArg, openArg, quotedArg,
                quotesShownArg, drewArg, drawnQuotesArg, acceptedArg, acceptancesRefusedArg, invitationsArg,
                dealerQuotedArg, dealerDeclinedArg, revisionsArg, withdrawalsArg, quotedToValueBpsArg,
                tradedToValueBpsArg, rfqVolumeArg, requestsRecoveredArg, requestsLostArg, quotesRecoveredArg,
                quotesLostArg, listsArg, twoWayArg, Counters.NONE);
    }

    /**
     * An instrument's figures with no two-way request among them (T-0119's fields).
     *
     * @param symbolArg             the instrument
     * @param sentArg               requests the clients sent
     * @param refusedArg            requests refused by the market
     * @param tradedArg             requests traded on the client's acceptance
     * @param passedArg             requests the client passed on
     * @param expiredArg            requests the market ended without a trade
     * @param forgottenArg          requests still open when the client asked again
     * @param openArg               single requests sent and not yet settled
     * @param quotedArg             settled requests, other than refused, shown a quote
     * @param quotesShownArg        quotes shown to the clients, revisions included
     * @param drewArg               settled requests by the quotes they drew
     * @param drawnQuotesArg        the quotes those requests drew, in all
     * @param acceptedArg           acceptances the clients sent
     * @param acceptancesRefusedArg acceptances the market refused
     * @param invitationsArg        invitations to dealers
     * @param dealerQuotedArg       invitations a dealer quoted
     * @param dealerDeclinedArg     invitations a dealer declined
     * @param revisionsArg          quotes sent for an invitation already quoted
     * @param withdrawalsArg        quotes withdrawn
     * @param quotedToValueBpsArg   the mean distance of a quote shown from value, in bp
     * @param tradedToValueBpsArg   the same for an RFQ fill to a client
     * @param rfqVolumeArg          quantity traded by RFQ
     * @param requestsRecoveredArg  requests open at a reconnect found still open
     * @param requestsLostArg       requests open at a reconnect not found open
     * @param quotesRecoveredArg    quotes live at a reconnect found still live
     * @param quotesLostArg         quotes live at a reconnect found not live
     * @param listsArg              the lists' lines in the instrument
     */
    public RfqLine(final String symbolArg, final long sentArg, final long refusedArg, final long tradedArg,
                   final long passedArg, final long expiredArg, final long forgottenArg, final long openArg,
                   final long quotedArg, final long quotesShownArg, final List<Long> drewArg,
                   final long drawnQuotesArg, final long acceptedArg, final long acceptancesRefusedArg,
                   final long invitationsArg, final long dealerQuotedArg, final long dealerDeclinedArg,
                   final long revisionsArg, final long withdrawalsArg, final double quotedToValueBpsArg,
                   final double tradedToValueBpsArg, final long rfqVolumeArg, final long requestsRecoveredArg,
                   final long requestsLostArg, final long quotesRecoveredArg, final long quotesLostArg,
                   final Lists listsArg) {
        this(symbolArg, sentArg, refusedArg, tradedArg, passedArg, expiredArg, forgottenArg, openArg, quotedArg,
                quotesShownArg, drewArg, drawnQuotesArg, acceptedArg, acceptancesRefusedArg, invitationsArg,
                dealerQuotedArg, dealerDeclinedArg, revisionsArg, withdrawalsArg, quotedToValueBpsArg,
                tradedToValueBpsArg, rfqVolumeArg, requestsRecoveredArg, requestsLostArg, quotesRecoveredArg,
                quotesLostArg, listsArg, TwoWay.NONE);
    }

    /**
     * An instrument's figures with no list's line among them (#116's and T-0131's fields).
     *
     * @param symbolArg             the instrument
     * @param sentArg               requests the clients sent
     * @param refusedArg            requests refused by the market
     * @param tradedArg             requests traded on the client's acceptance
     * @param passedArg             requests the client passed on
     * @param expiredArg            requests the market ended without a trade
     * @param forgottenArg          requests still open when the client asked again
     * @param openArg               single requests sent and not yet settled
     * @param quotedArg             settled requests, other than refused, shown a quote
     * @param quotesShownArg        quotes shown to the clients, revisions included
     * @param drewArg               settled requests by the quotes they drew
     * @param drawnQuotesArg        the quotes those requests drew, in all
     * @param acceptedArg           acceptances the clients sent
     * @param acceptancesRefusedArg acceptances the market refused
     * @param invitationsArg        invitations to dealers
     * @param dealerQuotedArg       invitations a dealer quoted
     * @param dealerDeclinedArg     invitations a dealer declined
     * @param revisionsArg          quotes sent for an invitation already quoted
     * @param withdrawalsArg        quotes withdrawn
     * @param quotedToValueBpsArg   the mean distance of a quote shown from value, in bp
     * @param tradedToValueBpsArg   the same for an RFQ fill to a client
     * @param rfqVolumeArg          quantity traded by RFQ
     * @param requestsRecoveredArg  requests open at a reconnect found still open
     * @param requestsLostArg       requests open at a reconnect not found open
     * @param quotesRecoveredArg    quotes live at a reconnect found still live
     * @param quotesLostArg         quotes live at a reconnect found not live
     */
    public RfqLine(final String symbolArg, final long sentArg, final long refusedArg, final long tradedArg,
                   final long passedArg, final long expiredArg, final long forgottenArg, final long openArg,
                   final long quotedArg, final long quotesShownArg, final List<Long> drewArg,
                   final long drawnQuotesArg, final long acceptedArg, final long acceptancesRefusedArg,
                   final long invitationsArg, final long dealerQuotedArg, final long dealerDeclinedArg,
                   final long revisionsArg, final long withdrawalsArg, final double quotedToValueBpsArg,
                   final double tradedToValueBpsArg, final long rfqVolumeArg, final long requestsRecoveredArg,
                   final long requestsLostArg, final long quotesRecoveredArg, final long quotesLostArg) {
        this(symbolArg, sentArg, refusedArg, tradedArg, passedArg, expiredArg, forgottenArg, openArg, quotedArg,
                quotesShownArg, drewArg, drawnQuotesArg, acceptedArg, acceptancesRefusedArg, invitationsArg,
                dealerQuotedArg, dealerDeclinedArg, revisionsArg, withdrawalsArg, quotedToValueBpsArg,
                tradedToValueBpsArg, rfqVolumeArg, requestsRecoveredArg, requestsLostArg, quotesRecoveredArg,
                quotesLostArg, Lists.NONE, TwoWay.NONE);
    }

    /**
     * Settled requests other than refused: those {@link #drew} counts.
     *
     * @return traded, passed, expired and forgotten requests
     */
    public long settledAnswered() {
        return traded + passed + expired + forgotten;
    }

    /**
     * The mean of the quotes each settled request, other than refused, drew; {@code NaN} if none settled.
     *
     * @return quotes drawn a settled request, or {@code NaN}
     */
    public double quotesPerRequest() {
        final long n = settledAnswered();
        return n == 0L ? Double.NaN : (double) drawnQuotes / n;
    }

    /**
     * Traded over quoted; {@code NaN} if none was quoted.
     *
     * @return the share of quoted requests traded, or {@code NaN}
     */
    public double hitRatio() {
        return quoted == 0L ? Double.NaN : (double) traded / quoted;
    }

    /**
     * One instrument's two-way requests over the period (T-0124, F-010
     * design, "The report: two-way"): single requests, each also counted
     * in the instrument's single requests. A mean the period gave nothing
     * to measure is {@code NaN}.
     *
     * @param sent             two-way requests the clients sent
     * @param refused          those refused by the market
     * @param quoted           settled ones, other than refused, shown at least one quote
     * @param traded           those traded on the client's acceptance
     * @param quotesShown      quotes shown for them: tradeable, with both prices
     * @param dealerQuoted     two-way invitations a dealer quoted, at its first quote
     * @param widthBps         the mean of a two-way quote shown's offer less its bid, in bp of the value
     * @param tradedToValueBps the mean distance of a two-way fill from value, on the dealer's side, in bp
     */
    public record TwoWay(long sent, long refused, long quoted, long traded, long quotesShown, long dealerQuoted,
                         double widthBps, double tradedToValueBps) {

        /** No two-way request. */
        public static final TwoWay NONE = new TwoWay(0L, 0L, 0L, 0L, 0L, 0L, Double.NaN, Double.NaN);

        /**
         * Traded over quoted; {@code NaN} if none was quoted.
         *
         * @return the share of quoted two-way requests traded, or {@code NaN}
         */
        public double hitRatio() {
            return quoted == 0L ? Double.NaN : (double) traded / quoted;
        }
    }

    /**
     * One instrument's counters over the period (T-0121, F-010 design, "The
     * report: counters"): the clients' on single requests and lines alike,
     * counted when sent, and the dealers' answers, counted when sent. A mean
     * the period gave nothing to measure is {@code NaN}.
     *
     * @param sent                  counters the clients sent
     * @param accepted              counters a dealer accepted
     * @param requoted              counters a dealer answered with a re-quote
     * @param declined              counters a dealer declined
     * @param improvementBps        the mean improvement of a fill at an accepted counter over the quote it
     *                              countered, in bp of the value, in the client's favour
     * @param requoteImprovementBps the same for a fill on a re-quote
     */
    public record Counters(long sent, long accepted, long requoted, long declined, double improvementBps,
                           double requoteImprovementBps) {

        /** No counter. */
        public static final Counters NONE = new Counters(0L, 0L, 0L, 0L, Double.NaN, Double.NaN);

        /**
         * Counters with none of the three answers: expired, refused, their quote gone; at least 0.
         *
         * @return counters sent less those accepted, re-quoted and declined, at least 0
         */
        public long unanswered() {
            return Math.max(0L, sent - accepted - requoted - declined);
        }
    }

    /**
     * The clients' trades that had a cover (T-0123, F-010 design, "The
     * report: covers"): another quote shown and still live on the side
     * traded at the fill, single requests' and lines'.
     *
     * @param trades     trades with a cover
     * @param distanceBps the mean distance from the fill to the cover, in bp of
     *                   the value, in the client's favour: 0 or more when it
     *                   took the best quote
     */
    public record Covers(long trades, double distanceBps) {

        /** None measured. */
        public static final Covers NONE = new Covers(0L, Double.NaN);
    }

    /**
     * The timers (T-0129, F-010 design, "The report: timers"): single
     * requests and lines together.
     *
     * @param requests          requests and lines sent with a window
     * @param windowSeconds     their mean window, in seconds; {@code NaN} for none
     * @param endedUnquoted     those the market ended without a trade, no quote shown
     * @param endedQuotesExpired those it ended without a trade after every quote shown expired or was removed, one
     *                          at least expired
     * @param quotes            the dealers' quotes sent with a life, revisions and re-quotes included
     * @param quotesExpired     those the market said expired while each was its dealer's live quote
     */
    public record Timers(long requests, double windowSeconds, long endedUnquoted, long endedQuotesExpired,
                         long quotes, long quotesExpired) {

        /** No timer. */
        public static final Timers NONE = new Timers(0L, Double.NaN, 0L, 0L, 0L, 0L);

        /**
         * Whether anything was timed: else the columns are left empty.
         *
         * @return whether a request or a quote was sent with a timer
         */
        public boolean any() {
            return requests > 0L || quotes > 0L;
        }
    }

    /**
     * Counters over the requests and lines sent (T-0121); {@code NaN} if none was sent.
     *
     * @return the share of requests and lines countered, or {@code NaN}
     */
    public double counteredShare() {
        final long requests = sent + lists.linesSent();
        return requests == 0L ? Double.NaN : (double) counters.sent() / requests;
    }

    /**
     * One instrument's list lines over the period (T-0119, F-010 design,
     * "Lists"): each line is a request of its own, counted by the rules of
     * a single request. A mean the period gave nothing to measure is
     * {@code NaN}.
     *
     * @param linesSent          lines the clients sent in lists
     * @param linesRefused       lines refused by the market
     * @param linesQuoted        settled lines, other than refused, shown at
     *                           least one quote
     * @param linesTraded        lines traded on the client's acceptance
     * @param linesPassed        lines the client passed on
     * @param linesExpired       lines the market ended without a trade
     * @param linesForgotten     lines still open when the client asked again
     *                           in the security
     * @param quotesShown        quotes shown to the clients for lines
     * @param drawnQuotes        the quotes the settled lines, other than
     *                           refused, drew, in all
     * @param accepted           acceptances the clients sent on lines
     * @param acceptancesRefused those the market refused
     * @param quotedToValueBps   the mean distance of a quote shown for a line
     *                           from value, on the dealer's side, in bp
     * @param tradedToValueBps   the same for a line's fill
     * @param dealerListLines    invitations to dealers that are a list's lines
     *                           (they carry a list)
     */
    public record Lists(long linesSent, long linesRefused, long linesQuoted, long linesTraded, long linesPassed,
                        long linesExpired, long linesForgotten, long quotesShown, long drawnQuotes, long accepted,
                        long acceptancesRefused, double quotedToValueBps, double tradedToValueBps,
                        long dealerListLines) {

        /** No line. */
        public static final Lists NONE = new Lists(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, Double.NaN,
                Double.NaN, 0L);

        /**
         * Settled lines other than refused.
         *
         * @return traded, passed, expired and forgotten lines
         */
        public long settledAnswered() {
            return linesTraded + linesPassed + linesExpired + linesForgotten;
        }

        /**
         * The mean of the quotes each settled line, other than refused, drew; {@code NaN} if none settled.
         *
         * @return quotes drawn a settled line, or {@code NaN}
         */
        public double quotesPerLine() {
            final long n = settledAnswered();
            return n == 0L ? Double.NaN : (double) drawnQuotes / n;
        }

        /**
         * Lines traded over lines quoted; {@code NaN} if none was quoted.
         *
         * @return the share of quoted lines traded, or {@code NaN}
         */
        public double hitRatio() {
            return linesQuoted == 0L ? Double.NaN : (double) linesTraded / linesQuoted;
        }
    }
}

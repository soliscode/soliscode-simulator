/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.report;

import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * RFQ by dealer over the whole run (T-0122, F-010 R-08): each dealer's
 * invitations, quotes and wins, each client's requests by the dealers they
 * named, and how many dealers a request named. The F-010 design,
 * "Dealers", says how it counts.
 *
 * @param dealers            a row per dealer agent, in the order the run described them
 * @param panels             a row per client and dealer it named, clients in that order, dealers by first named
 * @param requestsSent       single requests the clients sent
 * @param requestDealers     dealers named over them
 * @param listsSent          lists the clients sent
 * @param listDealers        dealers named over them, a list counted once
 * @param interval           over the last interval ended, a row per dealer that quoted or was told an outcome in
 *                           it (T-0123); its invitations, quoted and declined are not counted there, and are 0
 * @param quotedInterval     the same for the last interval ended in which a dealer quoted, for the summary: the
 *                           run's last interval may be a moment in which fills come and nobody quotes
 */
public record RfqDealers(List<Dealer> dealers, List<Panel> panels, long requestsSent, long requestDealers,
                         long listsSent, long listDealers, List<Dealer> interval, List<Dealer> quotedInterval) {

    /** No RFQ. */
    public static final RfqDealers NONE = new RfqDealers(List.of(), List.of(), 0L, 0L, 0L, 0L);

    /** Copies the lists. */
    public RfqDealers {
        dealers = List.copyOf(dealers);
        panels = List.copyOf(panels);
        interval = List.copyOf(interval);
        quotedInterval = List.copyOf(quotedInterval);
    }

    /**
     * With the last interval's dealers taken for the last one quoted in.
     *
     * @param dealersArg        a row per dealer agent, in the order the run described them
     * @param panelsArg         a row per client and dealer it named
     * @param requestsSentArg   single requests the clients sent
     * @param requestDealersArg dealers named over them
     * @param listsSentArg      lists the clients sent
     * @param listDealersArg    dealers named over them, a list counted once
     * @param intervalArg       over the last interval ended, a row per dealer that quoted or was told an outcome
     */
    public RfqDealers(final List<Dealer> dealersArg, final List<Panel> panelsArg, final long requestsSentArg,
                      final long requestDealersArg, final long listsSentArg, final long listDealersArg,
                      final List<Dealer> intervalArg) {
        this(dealersArg, panelsArg, requestsSentArg, requestDealersArg, listsSentArg, listDealersArg, intervalArg,
                intervalArg);
    }

    /**
     * Without the last interval's dealers (T-0122's fields).
     *
     * @param dealersArg        a row per dealer agent, in the order the run described them
     * @param panelsArg         a row per client and dealer it named
     * @param requestsSentArg   single requests the clients sent
     * @param requestDealersArg dealers named over them
     * @param listsSentArg      lists the clients sent
     * @param listDealersArg    dealers named over them, a list counted once
     */
    public RfqDealers(final List<Dealer> dealersArg, final List<Panel> panelsArg, final long requestsSentArg,
                      final long requestDealersArg, final long listsSentArg, final long listDealersArg) {
        this(dealersArg, panelsArg, requestsSentArg, requestDealersArg, listsSentArg, listDealersArg, List.of(),
                List.of());
    }

    /**
     * Mean dealers a single request named; NaN with none sent.
     *
     * @return dealers named over single requests sent, or NaN
     */
    public double meanRequestDealers() {
        return requestsSent == 0L ? Double.NaN : (double) requestDealers / requestsSent;
    }

    /**
     * Mean dealers a list named; NaN with none sent.
     *
     * @return dealers named over lists sent, or NaN
     */
    public double meanListDealers() {
        return listsSent == 0L ? Double.NaN : (double) listDealers / listsSent;
    }

    /**
     * One dealer's side.
     *
     * @param dealer      the agent's id
     * @param population  its population
     * @param partyId     its party id; null for none
     * @param invitations invitations it was told of, a list's lines each one
     * @param listLines   those that are a list's lines
     * @param quoted      invitations it quoted
     * @param declined    invitations it declined
     * @param won         invitations it traded on: its quotes filled, each once
     * @param covered     the market's {@code QuoteResponse} 4 (Cover) on a quote of its live (T-0123)
     * @param tradedAway  the market's 5 (Done Away) on one
     * @param quotes      quotes it sent, revisions and re-quotes included, each once whatever its sides
     * @param spreadToValueBps its quotes' sides' mean distance from value on its side, in bp of the value; NaN
     *                    with none measured
     */
    public record Dealer(String dealer, String population, @Nullable String partyId, long invitations,
                         long listLines, long quoted, long declined, long won, long covered, long tradedAway,
                         long quotes, double spreadToValueBps) {

        /** Checks that the dealer and its population are given. */
        public Dealer {
            Objects.requireNonNull(dealer, "dealer");
            Objects.requireNonNull(population, "population");
        }

        /**
         * Without what it was told and its spread (T-0122's fields).
         *
         * @param dealerArg      the agent's id
         * @param populationArg  its population
         * @param partyIdArg     its party id; null for none
         * @param invitationsArg invitations it was told of, a list's lines each one
         * @param listLinesArg   those that are a list's lines
         * @param quotedArg      invitations it quoted
         * @param declinedArg    invitations it declined
         * @param wonArg         invitations it traded on
         */
        public Dealer(final String dealerArg, final String populationArg, final @Nullable String partyIdArg,
                      final long invitationsArg, final long listLinesArg, final long quotedArg,
                      final long declinedArg, final long wonArg) {
            this(dealerArg, populationArg, partyIdArg, invitationsArg, listLinesArg, quotedArg, declinedArg, wonArg,
                    0L, 0L, 0L, Double.NaN);
        }

        /**
         * The share of its invitations it quoted: quoted / invitations; NaN with none.
         *
         * @return quoted over invitations, or NaN
         */
        public double quoteRatio() {
            return invitations == 0L ? Double.NaN : (double) quoted / invitations;
        }

        /**
         * The share of its quoted invitations it won: won / quoted; NaN with none quoted.
         *
         * @return won over quoted, or NaN
         */
        public double hitRatio() {
            return quoted == 0L ? Double.NaN : (double) won / quoted;
        }
    }

    /**
     * One client's requests naming one dealer.
     *
     * @param client           the client's id
     * @param clientPopulation its population
     * @param dealer           the dealer's agent id, or the party id where no agent has it
     * @param named            the client's requests and list lines naming it
     * @param clientRequests   the client's requests and list lines sent
     */
    public record Panel(String client, String clientPopulation, String dealer, long named, long clientRequests) {

        /** Checks that the client, its population and the dealer are given. */
        public Panel {
            Objects.requireNonNull(client, "client");
            Objects.requireNonNull(clientPopulation, "clientPopulation");
            Objects.requireNonNull(dealer, "dealer");
        }

        /**
         * The share of the client's requests naming the dealer: named / clientRequests; NaN with none sent.
         *
         * @return named over the client's requests, or NaN
         */
        public double share() {
            return clientRequests == 0L ? Double.NaN : (double) named / clientRequests;
        }
    }
}

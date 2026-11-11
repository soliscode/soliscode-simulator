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
 */
public record RfqDealers(List<Dealer> dealers, List<Panel> panels, long requestsSent, long requestDealers,
                         long listsSent, long listDealers) {

    /** No RFQ. */
    public static final RfqDealers NONE = new RfqDealers(List.of(), List.of(), 0L, 0L, 0L, 0L);

    public RfqDealers {
        dealers = List.copyOf(dealers);
        panels = List.copyOf(panels);
    }

    /** Mean dealers a single request named; NaN with none sent. */
    public double meanRequestDealers() {
        return requestsSent == 0L ? Double.NaN : (double) requestDealers / requestsSent;
    }

    /** Mean dealers a list named; NaN with none sent. */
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
     */
    public record Dealer(String dealer, String population, @Nullable String partyId, long invitations,
                         long listLines, long quoted, long declined, long won) {

        public Dealer {
            Objects.requireNonNull(dealer, "dealer");
            Objects.requireNonNull(population, "population");
        }

        /** quoted / invitations; NaN with none. */
        public double quoteRatio() {
            return invitations == 0L ? Double.NaN : (double) quoted / invitations;
        }

        /** won / quoted; NaN with none quoted. */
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

        public Panel {
            Objects.requireNonNull(client, "client");
            Objects.requireNonNull(clientPopulation, "clientPopulation");
            Objects.requireNonNull(dealer, "dealer");
        }

        /** named / clientRequests; NaN with none sent. */
        public double share() {
            return clientRequests == 0L ? Double.NaN : (double) named / clientRequests;
        }
    }
}
